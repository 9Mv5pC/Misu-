package com.example.misu.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.example.MainActivity
import com.example.R
import com.example.misu.coresecurity.ClientSessionResumeStore
import com.example.misu.coresecurity.ClosedSessionSecurityManager
import com.example.misu.coresecurity.toHex
import com.example.misu.coresync.ClockSyncEngine
import com.example.misu.coresync.DriftController
import com.example.misu.coresync.MisuProtocolStateMachine
import com.example.misu.coresync.MonotonicClock
import com.example.misu.coresync.PingSample
import com.example.misu.coresync.SystemMonotonicClock
import com.example.misu.data.AudioTrackRepository
import com.example.misu.data.SettingsRepository
import com.example.misu.model.ClientJoinStep
import com.example.misu.model.ConnectedPeer
import com.example.misu.model.DiscoveredHost
import com.example.misu.model.MessageType
import com.example.misu.model.PairingRequest
import com.example.misu.model.ProtocolMessage
import com.example.misu.model.ProtocolPhase
import com.example.misu.model.QrPairingPayload
import com.example.misu.model.RepeatMode
import com.example.misu.model.SavedClientSession
import com.example.misu.model.SessionRole
import com.example.misu.model.SessionState
import com.example.misu.model.TrackMetadata
import com.example.misu.network.IncomingControlFrame
import com.example.misu.network.WifiNetworkHelper
import com.example.misu.network.WifiTransport
import com.example.misu.util.MisuLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.bouncycastle.crypto.agreement.srp.SRP6Client
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyPair
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Bridge over the media player so production uses the single ExoPlayer instance
 * and unit tests can supply a deterministic player implementation.
 */
interface MisuMediaPlayerBridge {
    suspend fun isPlaying(): Boolean
    suspend fun currentPositionMs(): Long
    suspend fun durationMs(): Long
    suspend fun isEnded(): Boolean
    suspend fun play()
    suspend fun pause()
    suspend fun seekTo(positionMs: Long)
    suspend fun setPlaybackSpeed(speed: Float)
    suspend fun setVolume(volume: Float)
    suspend fun prepareTrackAndWait(track: TrackMetadata): Boolean
    suspend fun stopAndClear()
}

/**
 * Abstraction over system STREAM_MUSIC volume control so unit tests can also
 * verify the ExoPlayer.volume fallback when AudioManager.setStreamVolume is blocked.
 */
interface SystemVolumeBridge {
    fun readStreamMusicFraction(): Float
    fun applyStreamMusicFraction(fraction: Float): Boolean
}

class AndroidSystemVolumeBridge(context: Context) : SystemVolumeBridge {
    private val audioManager: AudioManager? =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    override fun readStreamMusicFraction(): Float {
        val am = audioManager ?: return 0.7f
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return (cur.toFloat() / max.toFloat()).coerceIn(0f, 1f)
    }

    override fun applyStreamMusicFraction(fraction: Float): Boolean {
        val clamped = fraction.coerceIn(0f, 1f)
        val am = audioManager ?: return false
        return try {
            if (am.isVolumeFixed) return false
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val target = (clamped * max).roundToInt().coerceIn(0, max)
            val before = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (target != before) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            }
            val after = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            after == target
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * Single Source of Truth Orchestrator & Single ExoPlayer Manager (§2, §3, §4, §5, §6, §7, §8).
 * Contains ZERO mock/fake/dummy timers, peers, or tracks. Every state transition and metric
 * comes from the real ExoPlayer, real TLS 1.3 sockets, real SAF files, and real monotonic clock.
 */
class MisuSessionOrchestrator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val exoPlayerProvider: () -> ExoPlayer?,
    private val clock: MonotonicClock = SystemMonotonicClock,
    private val clockEpochMsProvider: () -> Long = { System.currentTimeMillis() },
    private val resumeStore: ClientSessionResumeStore = ClientSessionResumeStore(context),
    private val volumeBridge: SystemVolumeBridge = AndroidSystemVolumeBridge(context),
    private val playerBridgeOverride: MisuMediaPlayerBridge? = null,
    private val deviceKeyPairOverride: KeyPair? = null,
    private val deviceIdOverride: String? = null,
    private val wifiIpOverrideProvider: (() -> String?)? = null,
    private val nsdDiscoveredHostsOverrideProvider: (suspend (String) -> List<DiscoveredHost>)? = null,
    private val autoRestoreSavedSessionOnInit: Boolean = true,
    private val pingBurstSpacingMs: Long = 40L,
    private val autoReconnectOnSocketDrop: Boolean = true
) {
    val securityManager = ClosedSessionSecurityManager(
        clockEpochMsProvider = clockEpochMsProvider,
        deviceIdentityKeyPairOverride = deviceKeyPairOverride
    )
    val clockSyncEngine = ClockSyncEngine(clock, maxWindowSize = 15)
    val driftController = DriftController()
    val stateMachine = MisuProtocolStateMachine()
    val trackRepository = AudioTrackRepository(context)
    val settingsRepository = SettingsRepository(context)
    val wifiHelper = WifiNetworkHelper(context)
    val wifiTransport = WifiTransport(
        securityManager = securityManager,
        trackRepository = trackRepository,
        scope = scope,
        monotonicClock = clock
    ) {
        wifiHelper.findWifiNetwork()
    }

    private val seqCounter = AtomicLong(1L)
    private val pendingPings = ConcurrentHashMap<Long, Long>() // pingSeq -> t0ClientSendNanos
    private val pendingClientNames = ConcurrentHashMap<String, String>()
    private val pendingClientPublicKeys = ConcurrentHashMap<String, String>()
    private val peerSendMutexes = ConcurrentHashMap<String, Mutex>()
    private val peerInboundChannels = ConcurrentHashMap<String, Channel<IncomingControlFrame>>()
    private val hostPeersMutex = Mutex()
    private val hostVolumeBroadcastChannel = Channel<Float>(Channel.CONFLATED)

    private var activeSrpClient: SRP6Client? = null
    private var pendingClientPin: String = ""
    private var pendingClientQrSecretHex: String = ""
    private var pendingClientCertPin: String? = null
    private var lastConnectedHostIp: String = ""
    private var lastConnectedHostPort: Int = 0
    private var clientApprovedForReconnect: Boolean = false
    private var lastHostMessageReceivedNanos: Long = 0L
    private var pendingAutoPlayFileId: String? = null
    private var pendingManualSyncBurst: CompletableDeferred<Boolean>? = null
    private var pendingPositionSyncAck: CompletableDeferred<Boolean>? = null
    private var pendingResumeAckWaiter: CompletableDeferred<Boolean>? = null

    private var hostStartJob: Job? = null
    private var clientJoinJob: Job? = null
    private var clientLoadJob: Job? = null
    private var clientClockSyncJob: Job? = null
    private var manualSyncJob: Job? = null
    private var qrCountdownJob: Job? = null
    private var heartbeatLoopJob: Job? = null
    private var positionBroadcastJob: Job? = null
    private var hostVolumeBroadcastJob: Job? = null
    private var playerPositionPollJob: Job? = null
    private var readyTimeoutJob: Job? = null
    private var reconnectJob: Job? = null
    private var scheduledPlayJob: Job? = null
    private var exoPlayerReadyWaiter: CompletableDeferred<Boolean>? = null

    private val _sessionState = MutableStateFlow(
        SessionState(
            localDeviceId = deviceIdOverride ?: resumeStore.getOrCreateStableDeviceId(),
            localDeviceName = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase(Locale.ROOT) }} ${Build.MODEL}",
            wifiIpAddress = resolveWifiIp(),
            syncedVolumeFraction = volumeBridge.readStreamMusicFraction(),
            hardwareOutputLatencyMs = queryHardwareOutputLatencyMs(),
            batteryExemptionGranted = isIgnoringBatteryOptimizations()
        )
    )
    val sessionState: StateFlow<SessionState> = _sessionState.asStateFlow()

    var onSessionActiveChanged: ((Boolean) -> Unit)? = null

    init {
        scope.launch {
            settingsRepository.settingsFlow.collect { prefs ->
                _sessionState.update { it.copy(manualLatencyOffsetMs = prefs.manualLatencyOffsetMs) }
            }
        }
        scope.launch {
            wifiTransport.incomingFrames.collect { frame ->
                dispatchInboundFramePerPeer(frame)
            }
        }
        scope.launch {
            wifiTransport.peerDisconnected.collect { peerKey ->
                handleSocketDisconnect(peerKey)
            }
        }
        startPlayerPositionPoller()
        if (autoRestoreSavedSessionOnInit) {
            scope.launch {
                attemptAutoResumeSavedSessionIfPresent()
            }
        }
    }

    private fun resolveWifiIp(): String? = wifiIpOverrideProvider?.invoke() ?: wifiHelper.resolveWifiInterfaceIpv4()

    private fun dispatchInboundFramePerPeer(frame: IncomingControlFrame) {
        val channel = peerInboundChannels.getOrPut(frame.peerId) {
            val ch = Channel<IncomingControlFrame>(Channel.UNLIMITED)
            scope.launch(Dispatchers.Default) {
                for (item in ch) {
                    try {
                        handleIncomingFrame(item)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        MisuLogger.logError("PROTOCOL", "Ignored malformed/error message ${item.message.type}: ${e.message}")
                    }
                }
            }
            ch
        }
        channel.trySend(frame)
    }

    private fun activePlayerBridge(): MisuMediaPlayerBridge? {
        playerBridgeOverride?.let { return it }
        val player = exoPlayerProvider() ?: return null
        return object : MisuMediaPlayerBridge {
            override suspend fun isPlaying(): Boolean = withContext(Dispatchers.Main) { player.isPlaying }
            override suspend fun currentPositionMs(): Long = withContext(Dispatchers.Main) {
                player.currentPosition.coerceAtLeast(0L)
            }
            override suspend fun durationMs(): Long = withContext(Dispatchers.Main) {
                player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
            }
            override suspend fun isEnded(): Boolean = withContext(Dispatchers.Main) {
                player.playbackState == Player.STATE_ENDED
            }
            override suspend fun play() {
                withContext(Dispatchers.Main) { player.play() }
            }
            override suspend fun pause() {
                withContext(Dispatchers.Main) { player.pause() }
            }
            override suspend fun seekTo(positionMs: Long) {
                withContext(Dispatchers.Main) { player.seekTo(positionMs) }
            }
            override suspend fun setPlaybackSpeed(speed: Float) {
                withContext(Dispatchers.Main) { player.playbackParameters = PlaybackParameters(speed) }
            }
            override suspend fun setVolume(volume: Float) {
                withContext(Dispatchers.Main) { player.volume = volume.coerceIn(0f, 1f) }
            }
            override suspend fun prepareTrackAndWait(track: TrackMetadata): Boolean {
                return prepareExoPlayerDirectlyAndWait(player, track)
            }
            override suspend fun stopAndClear() {
                withContext(Dispatchers.Main) {
                    player.playbackParameters = PlaybackParameters(1.00f)
                    player.stop()
                    player.clearMediaItems()
                }
            }
        }
    }

    fun attachPlayerListener(player: ExoPlayer) {
        player.repeatMode = Player.REPEAT_MODE_OFF
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    exoPlayerReadyWaiter?.complete(true)
                    val dur = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
                    _sessionState.update { state ->
                        state.copy(trackDurationMs = if (dur > 0) dur else (state.currentTrack?.durationMs ?: 0L))
                    }
                } else if (playbackState == Player.STATE_ENDED) {
                    val state = _sessionState.value
                    if (state.role == SessionRole.HOST) {
                        scope.launch {
                            hostHandleTrackEnded()
                        }
                    } else if (state.role == SessionRole.CLIENT) {
                        player.playbackParameters = PlaybackParameters(1.00f)
                        player.pause()
                        _sessionState.update {
                            it.copy(isPlaying = false, playbackSpeed = 1.00f)
                        }
                    } else {
                        scope.launch {
                            soloHandleTrackEnded()
                        }
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _sessionState.update { it.copy(isPlaying = isPlaying) }
            }

            override fun onPlayerError(error: PlaybackException) {
                exoPlayerReadyWaiter?.complete(false)
                stateMachine.transitionTo(ProtocolPhase.ERROR)
                MisuLogger.logError("EXOPLAYER", "PlaybackException: ${error.message}")
                _sessionState.update {
                    it.copy(
                        phase = ProtocolPhase.ERROR,
                        isPlaying = false,
                        errorMessage = error.localizedMessage ?: "ExoPlayer error"
                    )
                }
            }
        })
    }

    private fun queryHardwareOutputLatencyMs(): Int {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val framesPerBuffer = am?.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 256
            val sampleRate = am?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000
            // 2 buffers pipeline estimate from AudioManager hardware properties
            ((framesPerBuffer * 2 * 1000) / sampleRate.coerceAtLeast(8000)).coerceIn(5, 120)
        } catch (_: Throwable) {
            20
        }
    }

    fun refreshSystemStatus(wifiLockHeld: Boolean, wakeLockHeld: Boolean) {
        _sessionState.update {
            it.copy(
                wifiIpAddress = resolveWifiIp(),
                batteryExemptionGranted = isIgnoringBatteryOptimizations(),
                wifiLockHeld = wifiLockHeld,
                wakeLockHeld = wakeLockHeld
            )
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        } catch (_: Throwable) {
            false
        }
    }

    // =========================================================================
    // HOST FLOW
    // =========================================================================

    /**
     * Starts a real Host session bound strictly to the Wi-Fi interface IP on a random port.
     */
    fun startHostSession() {
        hostStartJob?.cancel()
        hostStartJob = scope.launch {
            // Ensure any previous client state/timers/cache are cleaned before becoming Host
            clientJoinJob?.cancel()
            clientLoadJob?.cancel()
            clientClockSyncJob?.cancel()
            reconnectJob?.cancel()
            scheduledPlayJob?.cancel()
            heartbeatLoopJob?.cancel()
            positionBroadcastJob?.cancel()
            readyTimeoutJob?.cancel()
            qrCountdownJob?.cancel()
            manualSyncJob?.cancel()
            hostVolumeBroadcastJob?.cancel()
            resumeStore.clearSession()
            clientApprovedForReconnect = false
            pendingClientPin = ""
            pendingClientQrSecretHex = ""
            pendingClientCertPin = null
            pendingAutoPlayFileId = null
            pendingManualSyncBurst = null
            pendingPositionSyncAck = null
            pendingResumeAckWaiter = null
            activeSrpClient = null
            pendingPings.clear()
            driftController.reset()
            wifiHelper.stopNsdDiscovery()

            val wifiIp = resolveWifiIp()
            if (wifiIp.isNullOrBlank()) {
                stateMachine.transitionTo(ProtocolPhase.ERROR)
                _sessionState.update {
                    it.copy(
                        phase = ProtocolPhase.ERROR,
                        errorMessage = "No active Wi-Fi interface IP found. Connect to Wi-Fi or enable Host Hotspot."
                    )
                }
                return@launch
            }

            withContext(Dispatchers.Default) {
                securityManager.prepareHostTlsCertificate(wifiIp)
            }

            val portResult = wifiTransport.startHostServer(wifiIp)
            if (portResult.isFailure) {
                val err = portResult.exceptionOrNull()?.message ?: "Failed to bind Wi-Fi TLS server"
                stateMachine.transitionTo(ProtocolPhase.ERROR)
                _sessionState.update { it.copy(phase = ProtocolPhase.ERROR, errorMessage = err) }
                return@launch
            }

            val boundPort = portResult.getOrThrow()
            val sessionId = "misu-" + UUID.randomUUID().toString().replace("-", "").take(10)
            val rotatingNsd = wifiHelper.generateRotatingNsdId()
            val (qr, pin) = withContext(Dispatchers.Default) {
                securityManager.initializeNewHostSession(
                    hostWifiIp = wifiIp,
                    port = boundPort,
                    sessionId = sessionId
                )
            }

            wifiHelper.startNsdAdvertising(
                rotatingServiceId = rotatingNsd,
                port = boundPort,
                sessionTag = WifiNetworkHelper.computeNsdSessionTag(sessionId)
            )
            stateMachine.reset()
            stateMachine.transitionTo(ProtocolPhase.PAIRING)
            val hasExistingTrack = _sessionState.value.currentTrack != null
            if (hasExistingTrack) {
                stateMachine.transitionTo(ProtocolPhase.READY)
            }
            onSessionActiveChanged?.invoke(true)

            _sessionState.update { state ->
                state.copy(
                    role = SessionRole.HOST,
                    phase = if (state.currentTrack != null) ProtocolPhase.READY else ProtocolPhase.PAIRING,
                    connectedHostDeviceId = state.localDeviceId,
                    connectedHostDeviceName = state.localDeviceName,
                    wifiIpAddress = wifiIp,
                    boundPort = boundPort,
                    rotatingNsdId = rotatingNsd,
                    sessionId = sessionId,
                    sessionEpoch = securityManager.getActiveEpoch(),
                    joinWindowOpen = true,
                    qrPayload = qr,
                    qrRemainingSeconds = 180,
                    pakePinCode = pin,
                    pakeFailedAttempts = 0,
                    pakePinLocked = false,
                    certSha256 = securityManager.tlsCertSha256,
                    pendingApprovals = emptyList(),
                    connectedPeers = emptyList(),
                    isReconnecting = false,
                    reconnectingHostName = "",
                    isSyncingClock = false,
                    errorMessage = null
                )
            }

            startQrExpiryCountdown()
            startHostHeartbeatAndSupervisionLoop()
            startHostPositionBroadcastLoop()
            startHostVolumeBroadcastLoop()
        }
    }

    /**
     * Refreshes the Host's single-use 3-minute QR code and generates a fresh 6-digit SRP-6a PIN.
     * If the Wi-Fi / Hotspot interface IP changed or the server was not yet bound, re-binds the server.
     * Otherwise keeps the active TLS certificate and connected peers' AEAD keys intact.
     */
    fun refreshHostQrAndPin() {
        val current = _sessionState.value
        val latestWifiIp = resolveWifiIp()
        if (current.boundPort <= 0 || (!latestWifiIp.isNullOrBlank() && latestWifiIp != current.wifiIpAddress)) {
            startHostSession()
            return
        }
        val wifiIp = latestWifiIp ?: current.wifiIpAddress ?: return
        val port = current.boundPort
        val sessionId = current.sessionId.ifEmpty { "misu-" + UUID.randomUUID().toString().take(8) }

        scope.launch {
            val (qr, pin) = withContext(Dispatchers.Default) {
                securityManager.refreshQrAndPinOnly(
                    hostWifiIp = wifiIp,
                    port = port,
                    sessionId = sessionId
                )
            }
            _sessionState.update {
                it.copy(
                    wifiIpAddress = wifiIp,
                    qrPayload = qr,
                    qrRemainingSeconds = 180,
                    pakePinCode = pin,
                    pakeFailedAttempts = 0,
                    pakePinLocked = false,
                    certSha256 = securityManager.tlsCertSha256,
                    errorMessage = null
                )
            }
            startQrExpiryCountdown()
        }
    }

    fun setJoinWindowOpen(open: Boolean) {
        _sessionState.update { it.copy(joinWindowOpen = open) }
        MisuLogger.logSecurity(true, "JOIN_WINDOW", if (open) "Join Window OPENED" else "Join Window CLOSED")
    }

    /**
     * Loads a real user-picked SAF audio file on the Host, prepares it in the single ExoPlayer
     * instance, and broadcasts LOAD (with SHA-256 and 5-minute HMAC file token) to all connected clients.
     */
    fun loadHostSafAudioFile(uri: Uri) {
        scope.launch {
            pendingAutoPlayFileId = null
            scheduledPlayJob?.cancel()
            driftController.reset()
            stateMachine.transitionTo(ProtocolPhase.LOADING)
            _sessionState.update {
                it.copy(
                    phase = ProtocolPhase.LOADING,
                    playbackSpeed = 1.00f,
                    syncErrorMs = 0.0,
                    errorMessage = null,
                    readyWaitTimedOut = false
                )
            }

            val importResult = trackRepository.importSafAudioUri(uri)
            if (importResult.isFailure) {
                val msg = importResult.exceptionOrNull()?.message ?: "Failed to read audio file"
                stateMachine.transitionTo(ProtocolPhase.ERROR)
                _sessionState.update { it.copy(phase = ProtocolPhase.ERROR, errorMessage = msg) }
                return@launch
            }

            prepareAndBroadcastHostTrack(importResult.getOrThrow())
        }
    }

    suspend fun prepareAndBroadcastHostTrack(
        track: TrackMetadata,
        autoPlayWhenPeersReady: Boolean = false
    ) {
        val preparedOk = prepareTrackInExoPlayerAndWait(track)
        if (!preparedOk) {
            pendingAutoPlayFileId = null
            stateMachine.transitionTo(ProtocolPhase.ERROR)
            _sessionState.update {
                it.copy(
                    phase = ProtocolPhase.ERROR,
                    errorMessage = "ExoPlayer could not prepare selected audio file"
                )
            }
            return
        }

        val queue = (_sessionState.value.trackQueue + track).distinctBy { it.fileId }
        val index = queue.indexOfFirst { it.fileId == track.fileId }.coerceAtLeast(0)
        var peersToLoad: List<ConnectedPeer> = emptyList()
        hostPeersMutex.withLock {
            val hasPeers = _sessionState.value.connectedPeers.isNotEmpty()
            pendingAutoPlayFileId = if (autoPlayWhenPeersReady && hasPeers) track.fileId else null
            stateMachine.transitionTo(if (hasPeers) ProtocolPhase.LOADING else ProtocolPhase.READY)
            _sessionState.update { state ->
                val resetPeers = state.connectedPeers.map { peer ->
                    peer.copy(
                        phase = ProtocolPhase.LOADING,
                        downloadProgressPercent = 0,
                        bytesDownloaded = 0L,
                        sha256Verified = false,
                        codecVerified = false
                    )
                }
                peersToLoad = resetPeers
                state.copy(
                    currentTrack = track,
                    trackQueue = queue,
                    currentQueueIndex = index,
                    trackDurationMs = track.durationMs,
                    playbackPositionMs = 0L,
                    isPlaying = false,
                    phase = if (hasPeers) ProtocolPhase.LOADING else ProtocolPhase.READY,
                    readyWaitTimedOut = false,
                    connectedPeers = resetPeers
                )
            }
        }

        if (peersToLoad.isNotEmpty()) {
            broadcastLoadToAllApprovedPeers(track, peersToLoad)
            broadcastPeerRosterToAllClients()
            startReadyWaitTimeoutTimer()
        } else if (autoPlayWhenPeersReady) {
            hostPlaySynchronized(forceStartAnyway = true)
        }
    }

    private suspend fun broadcastLoadToAllApprovedPeers(
        track: TrackMetadata,
        peers: List<ConnectedPeer> = _sessionState.value.connectedPeers
    ) {
        if (peers.isEmpty()) return
        coroutineScope {
            for (peer in peers) {
                launch {
                    sendLoadToPeer(peer.deviceId, track)
                }
            }
        }
    }

    private suspend fun sendLoadToPeer(peerId: String, track: TrackMetadata) {
        val state = _sessionState.value
        val fileToken = securityManager.issueShortLivedFileToken(peerId, track.fileId)
        val payload = JSONObject().apply {
            put("fileId", track.fileId)
            put("title", track.title)
            put("artist", track.artist)
            put("durationMs", track.durationMs)
            put("sizeBytes", track.sizeBytes)
            put("sha256", track.sha256)
            put("mimeType", track.mimeType)
            put("fileToken", fileToken)
            put("port", state.boundPort)
        }.toString()

        sendEncryptedControlMessage(
            targetPeerId = peerId,
            type = MessageType.LOAD,
            plaintextPayload = payload
        )
    }

    private fun startReadyWaitTimeoutTimer() {
        readyTimeoutJob?.cancel()
        readyTimeoutJob = scope.launch {
            delay(20_000L) // 20s timeout waiting for all peers to download & report READY
            val notAllReady = _sessionState.value.connectedPeers.any {
                it.phase != ProtocolPhase.READY &&
                    it.phase != ProtocolPhase.PLAYING &&
                    it.phase != ProtocolPhase.PAUSED
            }
            if (notAllReady) {
                _sessionState.update { it.copy(readyWaitTimedOut = true) }
            }
        }
    }

    private suspend fun broadcastPeerRosterToAllClients() {
        val state = _sessionState.value
        if (state.role != SessionRole.HOST || state.connectedPeers.isEmpty()) return
        val peersArray = JSONArray()
        for (peer in state.connectedPeers) {
            peersArray.put(
                JSONObject().apply {
                    put("deviceId", peer.deviceId)
                    put("deviceName", peer.deviceName)
                    put("phase", peer.phase.name)
                    put("syncErrorMs", peer.syncErrorMs)
                    put("minRttMs", peer.minRttMs)
                }
            )
        }
        val payload = JSONObject().apply {
            put("hostDeviceId", state.localDeviceId)
            put("hostDeviceName", state.localDeviceName)
            put("hostPhase", state.phase.name)
            put("peers", peersArray)
        }.toString()
        broadcastEncryptedControlMessage(state.connectedPeers, MessageType.PEER_LIST, payload)
    }

    /**
     * Host approves a pending join request after confirming the 4-digit SAS code.
     */
    fun approveJoinRequest(request: PairingRequest) {
        scope.launch {
            var approved = false
            var currentTrackSnapshot: TrackMetadata? = null
            var stateSnapshot = _sessionState.value
            hostPeersMutex.withLock {
                val state = _sessionState.value
                val alreadyInPeers = state.connectedPeers.any { it.deviceId == request.deviceId }
                if (!alreadyInPeers && state.connectedPeers.size >= state.maxConnectedDevices) {
                    approved = false
                } else {
                    securityManager.approveDevice(request.deviceId, request.publicKeyHex)
                    val peer = ConnectedPeer(
                        deviceId = request.deviceId,
                        deviceName = request.deviceName,
                        phase = if (state.currentTrack != null) ProtocolPhase.LOADING else ProtocolPhase.PAIRING,
                        sasCode = request.sasCode,
                        publicKeyHex = request.publicKeyHex,
                        lastHeartbeatNanos = clock.elapsedRealtimeNanos()
                    )
                    _sessionState.update { current ->
                        current.copy(
                            pendingApprovals = current.pendingApprovals.filterNot { it.deviceId == request.deviceId },
                            connectedPeers = current.connectedPeers.filterNot { it.deviceId == request.deviceId } + peer
                        )
                    }
                    stateSnapshot = _sessionState.value
                    currentTrackSnapshot = stateSnapshot.currentTrack
                    approved = true
                }
            }
            if (!approved) {
                rejectJoinRequest(request)
                return@launch
            }

            // Send PAIR_APPROVED over the already-authenticated TLS 1.3 socket with the current AEAD session key
            sendPairApprovedMessageToPeer(
                peerId = request.deviceId,
                state = stateSnapshot,
                isResume = false
            )
            wifiTransport.promotePeerToActiveHeartbeatTimeout(request.deviceId)
            broadcastPeerRosterToAllClients()

            // Late-joiner / active track handling: send LOAD now; READY handler syncs playback position once downloaded
            if (currentTrackSnapshot != null) {
                sendLoadToPeer(request.deviceId, currentTrackSnapshot)
                startReadyWaitTimeoutTimer()
            }
        }
    }

    private suspend fun sendPairApprovedMessageToPeer(
        peerId: String,
        state: SessionState,
        isResume: Boolean
    ) {
        val approvedJson = JSONObject().apply {
            put("sessionId", state.sessionId)
            put("epoch", securityManager.getActiveEpoch())
            put("sessionKeyHex", securityManager.exportCurrentSessionKeyHex())
            put("certSha256", securityManager.tlsCertSha256)
            put("hostDeviceId", state.localDeviceId)
            put("hostDeviceName", state.localDeviceName)
            put("isResume", isResume)
            put("repeatMode", state.repeatMode.name)
            put("volumeFraction", state.syncedVolumeFraction.toDouble())
        }.toString()

        sendMutexFor(peerId).withLock {
            val msg = ProtocolMessage(
                sessionId = state.sessionId,
                epoch = securityManager.getActiveEpoch(),
                seq = seqCounter.getAndIncrement(),
                senderId = state.localDeviceId,
                type = MessageType.PAIR_APPROVED,
                payloadJson = approvedJson
            )
            wifiTransport.sendToPeer(peerId, msg)
        }
    }

    fun rejectJoinRequest(request: PairingRequest) {
        scope.launch {
            _sessionState.update { current ->
                current.copy(
                    pendingApprovals = current.pendingApprovals.filterNot { it.deviceId == request.deviceId }
                )
            }
            val msg = ProtocolMessage(
                sessionId = _sessionState.value.sessionId,
                epoch = securityManager.getActiveEpoch(),
                seq = seqCounter.getAndIncrement(),
                senderId = _sessionState.value.localDeviceId,
                type = MessageType.PAIR_REJECTED,
                payloadJson = JSONObject().put("reason", "Rejected by Host").toString()
            )
            wifiTransport.sendToPeer(request.deviceId, msg)
            wifiTransport.closePeer(request.deviceId)
        }
    }

    /**
     * Kicks a connected device, revokes its public key, closes its socket, and immediately
     * rotates the HKDF session key & epoch for all remaining devices (§7.6).
     */
    fun kickPeer(deviceId: String) {
        scope.launch {
            val state = _sessionState.value
            sendEncryptedControlMessage(
                targetPeerId = deviceId,
                type = MessageType.KICK,
                plaintextPayload = JSONObject().put("reason", "Kicked by Host").toString()
            )
            wifiTransport.closePeer(deviceId)
            peerInboundChannels.remove(deviceId)?.close()

            var remainingPeers: List<ConnectedPeer> = emptyList()
            var becameReadyAfterRemoval = false
            val newEpoch: Int
            val newKeyHex: String
            hostPeersMutex.withLock {
                newEpoch = securityManager.kickDeviceAndRotateSessionKey(deviceId)
                stateMachine.rotateEpoch()
                newKeyHex = securityManager.exportCurrentSessionKeyHex()

                val filtered = _sessionState.value.connectedPeers.filterNot { it.deviceId == deviceId }
                remainingPeers = filtered
                val shouldTransitionReady = _sessionState.value.phase == ProtocolPhase.LOADING &&
                    _sessionState.value.currentTrack != null &&
                    areAllPeersReady(filtered)
                if (shouldTransitionReady) {
                    stateMachine.transitionTo(ProtocolPhase.READY)
                    becameReadyAfterRemoval = true
                }
                _sessionState.update { current ->
                    current.copy(
                        sessionEpoch = newEpoch,
                        connectedPeers = filtered,
                        phase = if (shouldTransitionReady) ProtocolPhase.READY else current.phase
                    )
                }
            }

            // Broadcast new rotated session key to remaining allowlisted peers over their TLS 1.3 sockets
            val rotatePayload = JSONObject().apply {
                put("newEpoch", newEpoch)
                put("newSessionKeyHex", newKeyHex)
            }.toString()

            coroutineScope {
                for (remaining in remainingPeers) {
                    launch {
                        sendMutexFor(remaining.deviceId).withLock {
                            val msg = ProtocolMessage(
                                sessionId = state.sessionId,
                                epoch = newEpoch,
                                seq = seqCounter.getAndIncrement(),
                                senderId = state.localDeviceId,
                                type = MessageType.KEY_ROTATE,
                                payloadJson = rotatePayload
                            )
                            wifiTransport.sendToPeer(remaining.deviceId, msg)
                        }
                    }
                }
            }
            broadcastPeerRosterToAllClients()
            if (becameReadyAfterRemoval && pendingAutoPlayFileId == _sessionState.value.currentTrack?.fileId) {
                pendingAutoPlayFileId = null
                hostPlaySynchronized(forceStartAnyway = true)
            }
        }
    }

    private fun areAllPeersReady(peers: List<ConnectedPeer>): Boolean {
        return peers.all {
            it.phase == ProtocolPhase.READY ||
                it.phase == ProtocolPhase.PLAYING ||
                it.phase == ProtocolPhase.PAUSED
        }
    }

    /**
     * Checks whether the Host can start playback:
     * Enabled when a track is loaded and all approved peers are READY (or timeout elapsed and startAnyway is used).
     */
    fun canHostStartPlayback(forceStartAnyway: Boolean = false): Boolean {
        val state = _sessionState.value
        if (state.currentTrack == null) return false
        if (state.connectedPeers.isEmpty()) return true
        return areAllPeersReady(state.connectedPeers) || (forceStartAnyway && state.readyWaitTimedOut)
    }

    fun hostCycleRepeatMode() {
        val current = _sessionState.value.repeatMode
        val next = when (current) {
            RepeatMode.OFF -> RepeatMode.REPEAT_ONE
            RepeatMode.REPEAT_ONE -> RepeatMode.REPEAT_ALL
            RepeatMode.REPEAT_ALL -> RepeatMode.OFF
        }
        hostSetRepeatMode(next)
    }

    fun hostSetRepeatMode(mode: RepeatMode) {
        val state = _sessionState.value
        if (state.role == SessionRole.CLIENT) return
        _sessionState.update { it.copy(repeatMode = mode) }
        MisuLogger.logInfo("REPEAT", "Host set repeat mode to ${mode.name}")
        if (state.role == SessionRole.HOST && state.connectedPeers.isNotEmpty()) {
            scope.launch {
                val payload = JSONObject().put("repeatMode", mode.name).toString()
                broadcastEncryptedControlMessage(_sessionState.value.connectedPeers, MessageType.REPEAT_MODE, payload)
            }
        }
    }

    fun setDeviceOrHostVolumeFraction(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        val state = _sessionState.value
        if (state.role == SessionRole.CLIENT) {
            // Client volume is controlled by Host when connected in a Host session
            return
        }
        scope.launch {
            applyLocalVolumeFraction(clamped)
        }
        _sessionState.update { it.copy(syncedVolumeFraction = clamped) }
        if (state.role == SessionRole.HOST) {
            hostVolumeBroadcastChannel.trySend(clamped)
        }
    }

    private suspend fun applyLocalVolumeFraction(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        val bridge = activePlayerBridge()
        val streamApplied = volumeBridge.applyStreamMusicFraction(clamped)
        if (streamApplied) {
            bridge?.setVolume(1.0f)
        } else {
            bridge?.setVolume(clamped)
            MisuLogger.logInfo("VOLUME", "STREAM_MUSIC blocked/unavailable; applied player.volume=${"%.2f".format(Locale.US, clamped)} fallback")
        }
    }

    /**
     * Triggers a manual clock & playback position sync for either Host (all peers) or Client.
     */
    fun triggerManualSync() {
        val state = _sessionState.value
        when (state.role) {
            SessionRole.CLIENT -> runManualClockResyncAndAlign()
            SessionRole.HOST -> triggerHostManualSyncAllPeers()
            SessionRole.NONE -> {
                _sessionState.update {
                    it.copy(
                        isSyncingClock = false,
                        syncErrorMs = 0.0,
                        lastManualSyncErrorMs = 0.0,
                        lastManualSyncRttMs = 0.0,
                        manualSyncCompletedCount = it.manualSyncCompletedCount + 1
                    )
                }
            }
        }
    }

    private fun triggerHostManualSyncAllPeers() {
        manualSyncJob?.cancel()
        manualSyncJob = scope.launch {
            val state = _sessionState.value
            if (state.role != SessionRole.HOST) return@launch
            if (state.connectedPeers.isEmpty()) {
                _sessionState.update {
                    it.copy(
                        isSyncingClock = false,
                        syncErrorMs = 0.0,
                        lastManualSyncErrorMs = 0.0,
                        lastManualSyncRttMs = 0.0,
                        manualSyncCompletedCount = it.manualSyncCompletedCount + 1
                    )
                }
                return@launch
            }
            _sessionState.update { it.copy(isSyncingClock = true) }
            try {
                val hostPos = activePlayerBridge()?.currentPositionMs() ?: state.playbackPositionMs
                val payload = JSONObject().apply {
                    put("hostTimeNanos", clock.elapsedRealtimeNanos())
                    put("positionMs", hostPos)
                    put("isPlaying", state.isPlaying)
                }.toString()
                MisuLogger.logInfo("CLOCK_SYNC", "Host triggered manual resync for ${state.connectedPeers.size} peer(s)")
                broadcastEncryptedControlMessage(state.connectedPeers, MessageType.SYNC_TRIGGER, payload)
                delay(1_200L)
                val latestPeers = _sessionState.value.connectedPeers
                val maxErr = latestPeers.maxOfOrNull { abs(it.syncErrorMs) } ?: 0.0
                val maxRtt = latestPeers.maxOfOrNull { it.minRttMs } ?: 0.0
                _sessionState.update {
                    it.copy(
                        syncErrorMs = maxErr,
                        lastManualSyncErrorMs = maxErr,
                        lastManualSyncRttMs = maxRtt,
                        manualSyncCompletedCount = it.manualSyncCompletedCount + 1
                    )
                }
                MisuLogger.logInfo("CLOCK_SYNC", "Host manual sync complete: max peer error=${"%.2f".format(Locale.US, maxErr)} ms")
            } finally {
                _sessionState.update { it.copy(isSyncingClock = false) }
            }
        }
    }

    /**
     * Host schedules synchronized PLAY across all ready devices:
     * Computes `startAtHostTime = elapsedRealtimeNanos() + leadTime`, broadcasts AEAD-encrypted PLAY,
     * pre-seeks ExoPlayer, sleeps until ~20ms before target, spin-waits on a high-priority thread,
     * and calls play() at the exact nanosecond target (§4).
     */
    fun hostPlaySynchronized(forceStartAnyway: Boolean = false) {
        val state = _sessionState.value
        if (state.role == SessionRole.CLIENT) return
        if (!canHostStartPlayback(forceStartAnyway)) return

        scope.launch {
            pendingAutoPlayFileId = null
            val bridge = activePlayerBridge() ?: return@launch
            val rawPosMs = if (bridge.isEnded() ||
                (state.trackDurationMs > 0L && bridge.currentPositionMs() >= state.trackDurationMs - 200L)
            ) {
                bridge.seekTo(0L)
                0L
            } else {
                bridge.currentPositionMs()
            }
            val posMs = rawPosMs
            val localLatencyNanos = (state.hardwareOutputLatencyMs + state.manualLatencyOffsetMs)
                .coerceAtLeast(0) * 1_000_000L
            val leadNanos = if (state.connectedPeers.isEmpty()) {
                maxOf(50_000_000L, localLatencyNanos + 30_000_000L)
            } else {
                maxOf(450_000_000L, localLatencyNanos + 200_000_000L)
            }
            val startAtHostNanos = clock.elapsedRealtimeNanos() + leadNanos

            val payload = JSONObject().apply {
                put("startAtHostTimeNanos", startAtHostNanos)
                put("positionMs", posMs)
            }.toString()

            val currentPeers = _sessionState.value.connectedPeers
            broadcastEncryptedControlMessage(currentPeers, MessageType.PLAY, payload)

            stateMachine.transitionTo(ProtocolPhase.PLAYING)
            _sessionState.update {
                it.copy(
                    phase = ProtocolPhase.PLAYING,
                    connectedPeers = it.connectedPeers.map { p -> p.copy(phase = ProtocolPhase.PLAYING) }
                )
            }
            broadcastPeerRosterToAllClients()

            scheduleExactLocalPlay(
                targetLocalMonotonicNanos = startAtHostNanos -
                    ((state.hardwareOutputLatencyMs + state.manualLatencyOffsetMs) * 1_000_000L),
                positionMs = posMs
            )
        }
    }

    suspend fun hostHandleTrackEnded() {
        val state = _sessionState.value
        if (state.role != SessionRole.HOST) return
        scheduledPlayJob?.cancel()
        val bridge = activePlayerBridge()

        when (state.repeatMode) {
            RepeatMode.REPEAT_ONE -> {
                bridge?.pause()
                bridge?.seekTo(0L)
                scheduleHostRestartFromZero(state)
            }
            RepeatMode.REPEAT_ALL -> {
                val queue = state.trackQueue
                if (queue.size > 1) {
                    val nextIdx = (state.currentQueueIndex + 1) % queue.size
                    val nextTrack = queue[nextIdx]
                    bridge?.pause()
                    switchQueueTrack(nextTrack, nextIdx, autoPlayWhenReady = true)
                } else {
                    bridge?.pause()
                    bridge?.seekTo(0L)
                    scheduleHostRestartFromZero(state)
                }
            }
            RepeatMode.OFF -> {
                bridge?.pause()
                bridge?.seekTo(0L)
                val payload = JSONObject().apply {
                    put("positionMs", 0L)
                    put("hostTimeNanos", clock.elapsedRealtimeNanos())
                }.toString()
                broadcastEncryptedControlMessage(state.connectedPeers, MessageType.PAUSE, payload)
                stateMachine.transitionTo(ProtocolPhase.PAUSED)
                _sessionState.update {
                    it.copy(
                        phase = ProtocolPhase.PAUSED,
                        isPlaying = false,
                        playbackPositionMs = 0L,
                        playbackSpeed = 1.00f,
                        connectedPeers = it.connectedPeers.map { p -> p.copy(phase = ProtocolPhase.PAUSED) }
                    )
                }
                broadcastPeerRosterToAllClients()
            }
        }
    }

    private suspend fun soloHandleTrackEnded() {
        val state = _sessionState.value
        val bridge = activePlayerBridge() ?: return
        when (state.repeatMode) {
            RepeatMode.REPEAT_ONE -> {
                bridge.seekTo(0L)
                bridge.play()
                _sessionState.update { it.copy(isPlaying = true, playbackPositionMs = 0L) }
            }
            RepeatMode.REPEAT_ALL -> {
                val queue = state.trackQueue
                if (queue.size > 1) {
                    val nextIdx = (state.currentQueueIndex + 1) % queue.size
                    val nextTrack = queue[nextIdx]
                    prepareAndBroadcastHostTrack(nextTrack, autoPlayWhenPeersReady = true)
                } else {
                    bridge.seekTo(0L)
                    bridge.play()
                    _sessionState.update { it.copy(isPlaying = true, playbackPositionMs = 0L) }
                }
            }
            RepeatMode.OFF -> {
                bridge.pause()
                bridge.seekTo(0L)
                _sessionState.update { it.copy(isPlaying = false, playbackPositionMs = 0L) }
            }
        }
    }

    private suspend fun scheduleHostRestartFromZero(state: SessionState) {
        val peers = _sessionState.value.connectedPeers
        val localLatencyNanos = (state.hardwareOutputLatencyMs + state.manualLatencyOffsetMs)
            .coerceAtLeast(0) * 1_000_000L
        val leadNanos = if (peers.isEmpty()) {
            maxOf(50_000_000L, localLatencyNanos + 30_000_000L)
        } else {
            maxOf(500_000_000L, localLatencyNanos + 250_000_000L)
        }
        val startAtHostNanos = clock.elapsedRealtimeNanos() + leadNanos
        val payload = JSONObject().apply {
            put("startAtHostTimeNanos", startAtHostNanos)
            put("positionMs", 0L)
        }.toString()
        broadcastEncryptedControlMessage(peers, MessageType.PLAY, payload)

        stateMachine.transitionTo(ProtocolPhase.PLAYING)
        _sessionState.update {
            it.copy(
                phase = ProtocolPhase.PLAYING,
                playbackPositionMs = 0L,
                connectedPeers = it.connectedPeers.map { p -> p.copy(phase = ProtocolPhase.PLAYING) }
            )
        }
        broadcastPeerRosterToAllClients()
        scheduleExactLocalPlay(
            targetLocalMonotonicNanos = startAtHostNanos -
                ((state.hardwareOutputLatencyMs + state.manualLatencyOffsetMs) * 1_000_000L),
            positionMs = 0L
        )
    }

    fun hostPauseSynchronized() {
        val state = _sessionState.value
        if (state.role == SessionRole.CLIENT) return

        scope.launch {
            pendingAutoPlayFileId = null
            scheduledPlayJob?.cancel()
            val bridge = activePlayerBridge()
            bridge?.pause()
            val posMs = bridge?.currentPositionMs() ?: state.playbackPositionMs

            val payload = JSONObject().apply {
                put("positionMs", posMs)
                put("hostTimeNanos", clock.elapsedRealtimeNanos())
            }.toString()

            broadcastEncryptedControlMessage(_sessionState.value.connectedPeers, MessageType.PAUSE, payload)

            stateMachine.transitionTo(ProtocolPhase.PAUSED)
            _sessionState.update {
                it.copy(
                    phase = ProtocolPhase.PAUSED,
                    isPlaying = false,
                    playbackPositionMs = posMs,
                    connectedPeers = it.connectedPeers.map { p -> p.copy(phase = ProtocolPhase.PAUSED) }
                )
            }
            broadcastPeerRosterToAllClients()
        }
    }

    fun hostSeekSynchronized(targetPositionMs: Long) {
        val state = _sessionState.value
        if (state.role == SessionRole.CLIENT) return

        scope.launch {
            val bridge = activePlayerBridge()
            val clamped = targetPositionMs.coerceIn(0L, state.trackDurationMs.coerceAtLeast(1L))
            bridge?.seekTo(clamped)
            _sessionState.update { it.copy(playbackPositionMs = clamped) }

            val payload = JSONObject().apply {
                put("positionMs", clamped)
                put("hostTimeNanos", clock.elapsedRealtimeNanos())
            }.toString()

            broadcastEncryptedControlMessage(_sessionState.value.connectedPeers, MessageType.SEEK, payload)
        }
    }

    fun hostSkipPreviousOrRestart() {
        val state = _sessionState.value
        if (state.role == SessionRole.CLIENT) return
        if (state.playbackPositionMs > 3_000L || state.currentQueueIndex <= 0) {
            hostSeekSynchronized(0L)
        } else {
            val prevTrack = state.trackQueue.getOrNull(state.currentQueueIndex - 1) ?: return
            switchQueueTrack(prevTrack, state.currentQueueIndex - 1)
        }
    }

    fun hostSkipNext() {
        val state = _sessionState.value
        if (state.role == SessionRole.CLIENT) return
        val nextIdx = state.currentQueueIndex + 1
        val nextTrack = state.trackQueue.getOrNull(nextIdx)
        if (nextTrack != null) {
            switchQueueTrack(nextTrack, nextIdx)
        } else {
            hostSeekSynchronized(0L)
        }
    }

    private fun switchQueueTrack(
        track: TrackMetadata,
        newIndex: Int,
        autoPlayWhenReady: Boolean = false
    ) {
        scope.launch {
            scheduledPlayJob?.cancel()
            driftController.reset()
            stateMachine.transitionTo(ProtocolPhase.LOADING)
            _sessionState.update { it.copy(currentQueueIndex = newIndex) }
            prepareAndBroadcastHostTrack(track, autoPlayWhenPeersReady = autoPlayWhenReady)
        }
    }

    // =========================================================================
    // CLIENT FLOW
    // =========================================================================

    fun startClientNsdDiscovery() {
        val localWifiIp = resolveWifiIp()
        _sessionState.update { state ->
            state.copy(
                wifiIpAddress = localWifiIp,
                discoveredHosts = emptyList(),
                errorMessage = if (state.role != SessionRole.CLIENT || state.clientJoinStep == ClientJoinStep.IDLE) {
                    null
                } else {
                    state.errorMessage
                }
            )
        }
        wifiHelper.startNsdDiscovery(scope) { host ->
            _sessionState.update { state ->
                if (state.rotatingNsdId.isNotBlank() && host.rotatingNsdId == state.rotatingNsdId) {
                    return@update state
                }
                val list = (state.discoveredHosts.filterNot { it.rotatingNsdId == host.rotatingNsdId } + host)
                val isolationSuspected = list.any { !it.reachable }
                state.copy(
                    discoveredHosts = list,
                    clientIsolationSuspected = isolationSuspected
                )
            }
        }
    }

    fun stopClientNsdDiscovery() {
        wifiHelper.stopNsdDiscovery()
    }

    /**
     * Joins a Host session by scanning a real QR code (`QrPairingPayload`):
     * - Checks QR expiry before connecting
     * - Connects to `qr.ip:qr.port` with strict TLS 1.3 `qr.certSha256` certificate pinning
     * - Performs HMAC-SHA256 challenge-response (never sending the 128-bit secret in plaintext)
     */
    fun joinSessionWithQr(qr: QrPairingPayload) {
        clientJoinJob?.cancel()
        clientJoinJob = scope.launch {
            val now = clockEpochMsProvider()
            if (qr.isExpired(now)) {
                MisuLogger.logSecurity(false, "QR_JOIN", "Scanned QR code is expired")
                stateMachine.transitionTo(ProtocolPhase.ERROR)
                _sessionState.update {
                    it.copy(
                        phase = ProtocolPhase.ERROR,
                        clientJoinStep = ClientJoinStep.FAILED,
                        errorMessage = "Scanned QR code has expired. Ask Host to refresh the QR code."
                    )
                }
                return@launch
            }
            if (qr.certSha256.isBlank()) {
                MisuLogger.logSecurity(false, "QR_JOIN", "Scanned QR code missing TLS certificate pin")
                stateMachine.transitionTo(ProtocolPhase.ERROR)
                _sessionState.update {
                    it.copy(
                        phase = ProtocolPhase.ERROR,
                        clientJoinStep = ClientJoinStep.FAILED,
                        errorMessage = "Invalid QR code: missing TLS certificate pin."
                    )
                }
                return@launch
            }

            reconnectJob?.cancel()
            resumeStore.clearSession()
            stateMachine.reset()
            stateMachine.transitionTo(ProtocolPhase.PAIRING)
            onSessionActiveChanged?.invoke(true)

            pendingClientQrSecretHex = qr.secretHex
            pendingClientCertPin = qr.certSha256
            pendingClientPin = ""
            lastConnectedHostIp = qr.ip
            lastConnectedHostPort = qr.port

            _sessionState.update {
                it.copy(
                    role = SessionRole.CLIENT,
                    phase = ProtocolPhase.PAIRING,
                    sessionId = qr.sessionId,
                    connectedHostDeviceId = "",
                    connectedHostDeviceName = "",
                    connectedPeers = emptyList(),
                    isReconnecting = false,
                    reconnectingHostName = "",
                    clientJoinStep = ClientJoinStep.CONNECTING,
                    errorMessage = null,
                    clientSasCode = "",
                    clientDownloadPercent = 0,
                    clientDownloadedBytes = 0L,
                    clientTotalBytes = 0L
                )
            }

            val connectResult = wifiTransport.connectToHost(
                hostIp = qr.ip,
                port = qr.port,
                expectedCertSha256 = qr.certSha256
            )

            if (connectResult.isFailure) {
                val isolation = wifiHelper.isSameSubnetClientIsolationSuspected(
                    localWifiIp = resolveWifiIp(),
                    targetHostIp = qr.ip
                )
                val errMsg = connectResult.exceptionOrNull()?.message ?: "TLS connection failed"
                stateMachine.transitionTo(ProtocolPhase.ERROR)
                _sessionState.update {
                    it.copy(
                        phase = ProtocolPhase.ERROR,
                        clientJoinStep = ClientJoinStep.FAILED,
                        clientIsolationSuspected = isolation,
                        errorMessage = errMsg
                    )
                }
                return@launch
            }

            val state = _sessionState.value
            val helloPayload = JSONObject().apply {
                put("deviceName", state.localDeviceName)
                put("publicKeyHex", securityManager.localPublicKeyHex)
                put("authMode", "QR")
            }.toString()

            val helloMsg = ProtocolMessage(
                sessionId = qr.sessionId,
                epoch = 1,
                seq = seqCounter.getAndIncrement(),
                senderId = state.localDeviceId,
                type = MessageType.HELLO,
                payloadJson = helloPayload
            )
            val sendRes = wifiTransport.sendToPeer("HOST", helloMsg)
            if (sendRes.isFailure) {
                stateMachine.transitionTo(ProtocolPhase.ERROR)
                _sessionState.update {
                    it.copy(
                        phase = ProtocolPhase.ERROR,
                        clientJoinStep = ClientJoinStep.FAILED,
                        errorMessage = sendRes.exceptionOrNull()?.message ?: "Failed to send HELLO"
                    )
                }
            }
        }
    }

    /**
     * Joins a Host session via Manual IP + Port + 6-digit PIN using real BouncyCastle RFC 5054 SRP-6a PAKE.
     * The PIN is never transmitted over the wire.
     */
    fun joinSessionWithManualPin(hostIp: String, port: Int, pinCode: String) {
        clientJoinJob?.cancel()
        clientJoinJob = scope.launch {
            val trimmedIp = hostIp.trim()
            val trimmedPin = pinCode.trim()
            if (trimmedIp.isEmpty() || port <= 0 || trimmedPin.length != 6) {
                _sessionState.update {
                    it.copy(
                        clientJoinStep = ClientJoinStep.FAILED,
                        errorMessage = "Enter a valid Host Wi-Fi IP, Port, and 6-digit PIN"
                    )
                }
                return@launch
            }

            reconnectJob?.cancel()
            resumeStore.clearSession()
            stateMachine.reset()
            stateMachine.transitionTo(ProtocolPhase.PAIRING)
            onSessionActiveChanged?.invoke(true)

            pendingClientPin = trimmedPin
            pendingClientQrSecretHex = ""
            pendingClientCertPin = null
            lastConnectedHostIp = trimmedIp
            lastConnectedHostPort = port

            _sessionState.update {
                it.copy(
                    role = SessionRole.CLIENT,
                    phase = ProtocolPhase.PAIRING,
                    connectedHostDeviceId = "",
                    connectedHostDeviceName = "",
                    connectedPeers = emptyList(),
                    isReconnecting = false,
                    reconnectingHostName = "",
                    clientJoinStep = ClientJoinStep.CONNECTING,
                    errorMessage = null,
                    clientSasCode = "",
                    clientDownloadPercent = 0,
                    clientDownloadedBytes = 0L,
                    clientTotalBytes = 0L
                )
            }

            val connectResult = wifiTransport.connectToHostForPakeBootstrap(
                hostIp = trimmedIp,
                port = port
            )

            if (connectResult.isFailure) {
                val isolation = wifiHelper.isSameSubnetClientIsolationSuspected(
                    localWifiIp = resolveWifiIp(),
                    targetHostIp = trimmedIp
                )
                stateMachine.transitionTo(ProtocolPhase.ERROR)
                _sessionState.update {
                    it.copy(
                        phase = ProtocolPhase.ERROR,
                        clientJoinStep = ClientJoinStep.FAILED,
                        clientIsolationSuspected = isolation,
                        errorMessage = connectResult.exceptionOrNull()?.message ?: "Connection failed"
                    )
                }
                return@launch
            }

            val serverCertHash = connectResult.getOrThrow()
            pendingClientCertPin = serverCertHash

            val state = _sessionState.value
            val pakeInitPayload = JSONObject().apply {
                put("deviceName", state.localDeviceName)
                put("publicKeyHex", securityManager.localPublicKeyHex)
            }.toString()

            val msg = ProtocolMessage(
                sessionId = state.sessionId,
                epoch = 1,
                seq = seqCounter.getAndIncrement(),
                senderId = state.localDeviceId,
                type = MessageType.PAIR_PAKE_INIT,
                payloadJson = pakeInitPayload
            )
            val sendRes = wifiTransport.sendToPeer("HOST", msg)
            if (sendRes.isFailure) {
                stateMachine.transitionTo(ProtocolPhase.ERROR)
                _sessionState.update {
                    it.copy(
                        phase = ProtocolPhase.ERROR,
                        clientJoinStep = ClientJoinStep.FAILED,
                        errorMessage = sendRes.exceptionOrNull()?.message ?: "Failed to initiate PAKE"
                    )
                }
                return@launch
            }
            _sessionState.update { it.copy(clientJoinStep = ClientJoinStep.VERIFYING) }
        }
    }

    // =========================================================================
    // INCOMING PROTOCOL MESSAGE DISPATCHER
    // =========================================================================

    private suspend fun handleIncomingFrame(frame: IncomingControlFrame) {
        val msg = frame.message
        if (msg.protocolVersion != ProtocolMessage.PROTOCOL_VERSION) {
            MisuLogger.logSecurity(false, "PROTOCOL_VER", "Unsupported version ${msg.protocolVersion}")
            return
        }

        val currentRole = _sessionState.value.role
        if (currentRole == SessionRole.HOST) {
            handleHostIncomingMessage(frame.peerId, msg, frame.receivedAtNanos)
        } else if (currentRole == SessionRole.CLIENT) {
            lastHostMessageReceivedNanos = frame.receivedAtNanos
            handleClientIncomingMessage(msg, frame.receivedAtNanos)
        }
    }

    private suspend fun handleHostIncomingMessage(
        clientDeviceId: String,
        msg: ProtocolMessage,
        receivedAtNanos: Long
    ) {
        val state = _sessionState.value

        when (msg.type) {
            MessageType.HELLO -> {
                if (!state.joinWindowOpen) {
                    MisuLogger.logSecurity(false, "JOIN_WINDOW", "Rejected $clientDeviceId: Join window is closed")
                    sendPlainErrorAndClose(clientDeviceId, "Host Join Window is closed")
                    return
                }
                if (state.connectedPeers.size >= state.maxConnectedDevices) {
                    MisuLogger.logSecurity(false, "MAX_DEVICES", "Rejected $clientDeviceId: max devices (${state.maxConnectedDevices}) reached")
                    sendPlainErrorAndClose(clientDeviceId, "Session is full (${state.maxConnectedDevices} devices)")
                    return
                }

                val json = JSONObject(msg.payloadJson)
                val deviceName = json.optString("deviceName", clientDeviceId)
                val pubKeyHex = json.optString("publicKeyHex", "")
                pendingClientNames[clientDeviceId] = deviceName
                pendingClientPublicKeys[clientDeviceId] = pubKeyHex

                val challengeResult = securityManager.issueQrChallenge(clientDeviceId)
                if (challengeResult.isFailure) {
                    sendPlainErrorAndClose(
                        clientDeviceId,
                        challengeResult.exceptionOrNull()?.message ?: "QR expired or already used"
                    )
                    return
                }

                val challengePayload = JSONObject().apply {
                    put("challengeNonceHex", challengeResult.getOrThrow())
                    put("sessionId", state.sessionId)
                }.toString()

                wifiTransport.sendToPeer(
                    clientDeviceId,
                    ProtocolMessage(
                        sessionId = state.sessionId,
                        epoch = state.sessionEpoch,
                        seq = seqCounter.getAndIncrement(),
                        senderId = state.localDeviceId,
                        type = MessageType.PAIR_QR_CHALLENGE,
                        payloadJson = challengePayload
                    )
                )
            }

            MessageType.PAIR_QR_RESPONSE -> {
                val json = JSONObject(msg.payloadJson)
                val hmacHex = json.optString("hmacHex", "")
                val certPin = json.optString("certSha256", "")
                val pubKeyHex = pendingClientPublicKeys[clientDeviceId].orEmpty()
                val deviceName = pendingClientNames[clientDeviceId] ?: clientDeviceId

                val verifyResult = securityManager.verifyQrChallengeResponse(
                    clientDeviceId = clientDeviceId,
                    clientPublicKeyHex = pubKeyHex,
                    clientHmacHex = hmacHex,
                    clientPinnedCertSha256 = certPin
                )
                if (verifyResult.isFailure) {
                    sendPlainErrorAndClose(
                        clientDeviceId,
                        verifyResult.exceptionOrNull()?.message ?: "QR challenge verification failed"
                    )
                    return
                }

                // Mark QR as consumed in UI state and queue Host SAS approval dialog
                val sas = securityManager.deriveFourDigitSas(
                    sessionId = state.sessionId,
                    clientDeviceId = clientDeviceId,
                    clientPublicKeyHex = pubKeyHex
                )
                val request = PairingRequest(
                    deviceId = clientDeviceId,
                    deviceName = deviceName,
                    sasCode = sas,
                    publicKeyHex = pubKeyHex,
                    requestedAtEpochMs = clockEpochMsProvider()
                )
                sendMutexFor(clientDeviceId).withLock {
                    wifiTransport.sendToPeer(
                        clientDeviceId,
                        ProtocolMessage(
                            sessionId = state.sessionId,
                            epoch = state.sessionEpoch,
                            seq = seqCounter.getAndIncrement(),
                            senderId = state.localDeviceId,
                            type = MessageType.PAIR_APPROVAL_WAIT,
                            payloadJson = JSONObject().put("sasCode", sas).put("sessionId", state.sessionId).toString()
                        )
                    )
                }
                _sessionState.update { current ->
                    current.copy(
                        qrPayload = securityManager.getActiveQrPayload(),
                        pendingApprovals = current.pendingApprovals.filterNot { it.deviceId == clientDeviceId } + request
                    )
                }
            }

            MessageType.PAIR_PAKE_INIT -> {
                if (!state.joinWindowOpen) {
                    sendPlainErrorAndClose(clientDeviceId, "Host Join Window is closed")
                    return
                }
                if (state.connectedPeers.size >= state.maxConnectedDevices) {
                    sendPlainErrorAndClose(clientDeviceId, "Session is full")
                    return
                }
                val json = JSONObject(msg.payloadJson)
                pendingClientNames[clientDeviceId] = json.optString("deviceName", clientDeviceId)
                pendingClientPublicKeys[clientDeviceId] = json.optString("publicKeyHex", "")

                val srpStart = securityManager.startSrp6ServerHandshake(clientDeviceId)
                if (srpStart.isFailure) {
                    _sessionState.update {
                        it.copy(
                            pakeFailedAttempts = securityManager.getFailedPinAttempts(),
                            pakePinLocked = securityManager.isPinCurrentlyVoided()
                        )
                    }
                    sendPlainErrorAndClose(
                        clientDeviceId,
                        srpStart.exceptionOrNull()?.message ?: "PIN locked"
                    )
                    return
                }

                val (saltHex, serverBHex) = srpStart.getOrThrow()
                val respPayload = JSONObject().apply {
                    put("sessionId", state.sessionId)
                    put("saltHex", saltHex)
                    put("serverBHex", serverBHex)
                    put("certSha256", securityManager.tlsCertSha256)
                }.toString()

                wifiTransport.sendToPeer(
                    clientDeviceId,
                    ProtocolMessage(
                        sessionId = state.sessionId,
                        epoch = state.sessionEpoch,
                        seq = seqCounter.getAndIncrement(),
                        senderId = state.localDeviceId,
                        type = MessageType.PAIR_PAKE_SERVER_B,
                        payloadJson = respPayload
                    )
                )
            }

            MessageType.PAIR_PAKE_CLIENT_M1 -> {
                val json = JSONObject(msg.payloadJson)
                val clientAHex = json.optString("clientAHex", "")
                val clientM1Hex = json.optString("clientM1Hex", "")

                val verifyResult = securityManager.verifySrp6ClientProof(
                    clientDeviceId = clientDeviceId,
                    clientAHex = clientAHex,
                    clientM1Hex = clientM1Hex
                )

                _sessionState.update {
                    it.copy(
                        pakeFailedAttempts = securityManager.getFailedPinAttempts(),
                        pakePinLocked = securityManager.isPinCurrentlyVoided()
                    )
                }

                if (verifyResult.isFailure) {
                    sendPlainErrorAndClose(
                        clientDeviceId,
                        verifyResult.exceptionOrNull()?.message ?: "Wrong PIN"
                    )
                    return
                }

                val serverM2Hex = verifyResult.getOrThrow()
                val pubKeyHex = pendingClientPublicKeys[clientDeviceId].orEmpty()
                val deviceName = pendingClientNames[clientDeviceId] ?: clientDeviceId
                val sas = securityManager.deriveFourDigitSas(
                    sessionId = state.sessionId,
                    clientDeviceId = clientDeviceId,
                    clientPublicKeyHex = pubKeyHex
                )
                val request = PairingRequest(
                    deviceId = clientDeviceId,
                    deviceName = deviceName,
                    sasCode = sas,
                    publicKeyHex = pubKeyHex,
                    requestedAtEpochMs = clockEpochMsProvider()
                )
                sendMutexFor(clientDeviceId).withLock {
                    wifiTransport.sendToPeer(
                        clientDeviceId,
                        ProtocolMessage(
                            sessionId = state.sessionId,
                            epoch = state.sessionEpoch,
                            seq = seqCounter.getAndIncrement(),
                            senderId = state.localDeviceId,
                            type = MessageType.PAIR_APPROVAL_WAIT,
                            payloadJson = JSONObject()
                                .put("sasCode", sas)
                                .put("sessionId", state.sessionId)
                                .put("serverM2Hex", serverM2Hex)
                                .toString()
                        )
                    )
                }
                _sessionState.update { current ->
                    current.copy(
                        pendingApprovals = current.pendingApprovals.filterNot { it.deviceId == clientDeviceId } + request
                    )
                }
            }

            MessageType.PAIR_RESUME -> {
                if (!securityManager.isDeviceAllowlisted(clientDeviceId)) {
                    sendPlainRejectedAndClose(clientDeviceId, "Removed from session by Host")
                    return
                }
                val json = JSONObject(msg.payloadJson)
                val deviceName = json.optString("deviceName", pendingClientNames[clientDeviceId] ?: clientDeviceId)
                val pubKeyHex = json.optString("publicKeyHex", pendingClientPublicKeys[clientDeviceId].orEmpty())
                val sas = securityManager.deriveFourDigitSas(
                    sessionId = state.sessionId,
                    clientDeviceId = clientDeviceId,
                    clientPublicKeyHex = pubKeyHex
                )
                val nowNanos = clock.elapsedRealtimeNanos()
                var resumedStateSnapshot = _sessionState.value
                var capacityExceeded = false
                hostPeersMutex.withLock {
                    val current = _sessionState.value
                    val existing = current.connectedPeers.find { it.deviceId == clientDeviceId }
                    if (existing == null && current.connectedPeers.size >= current.maxConnectedDevices) {
                        capacityExceeded = true
                    } else {
                        val updatedPeer = ConnectedPeer(
                            deviceId = clientDeviceId,
                            deviceName = deviceName,
                            phase = if (current.currentTrack != null) ProtocolPhase.LOADING else ProtocolPhase.PAIRING,
                            sasCode = sas,
                            publicKeyHex = pubKeyHex.ifBlank { existing?.publicKeyHex.orEmpty() },
                            lastHeartbeatNanos = nowNanos
                        )
                        _sessionState.update { latest ->
                            latest.copy(
                                connectedPeers = latest.connectedPeers.filterNot { it.deviceId == clientDeviceId } + updatedPeer
                            )
                        }
                        resumedStateSnapshot = _sessionState.value
                    }
                }
                if (capacityExceeded) {
                    sendPlainErrorAndClose(clientDeviceId, "Session is full (${state.maxConnectedDevices} devices)")
                    return
                }

                MisuLogger.logSecurity(true, "PAIR_RESUME", "Resumed authenticated session for $clientDeviceId")
                sendPairApprovedMessageToPeer(
                    peerId = clientDeviceId,
                    state = resumedStateSnapshot,
                    isResume = true
                )
                wifiTransport.promotePeerToActiveHeartbeatTimeout(clientDeviceId)
                broadcastPeerRosterToAllClients()

                val track = resumedStateSnapshot.currentTrack
                if (track != null) {
                    sendLoadToPeer(clientDeviceId, track)
                    startReadyWaitTimeoutTimer()
                }
            }

            MessageType.SYNC_PING -> {
                if (!securityManager.isDeviceAllowlisted(clientDeviceId)) return
                val t1HostReceiveNanos = receivedAtNanos
                val decrypted = securityManager.decryptAndVerifyAead(
                    ciphertextHex = msg.ciphertextHex,
                    sessionId = state.sessionId,
                    epoch = msg.epoch,
                    seq = msg.seq,
                    senderId = clientDeviceId
                ).getOrNull() ?: return

                val json = JSONObject(decrypted)
                val pingSeq = json.optLong("pingSeq", 0L)
                val t0ClientSendNanos = json.optLong("t0", 0L)
                val t2HostSendNanos = clock.elapsedRealtimeNanos()

                val pongPayload = JSONObject().apply {
                    put("pingSeq", pingSeq)
                    put("t0", t0ClientSendNanos)
                    put("t1", t1HostReceiveNanos)
                    put("t2", t2HostSendNanos)
                }.toString()

                _sessionState.update { current ->
                    current.copy(
                        connectedPeers = current.connectedPeers.map { peer ->
                            if (peer.deviceId == clientDeviceId) {
                                peer.copy(lastHeartbeatNanos = receivedAtNanos)
                            } else peer
                        }
                    )
                }

                sendEncryptedControlMessage(
                    targetPeerId = clientDeviceId,
                    type = MessageType.SYNC_PONG,
                    plaintextPayload = pongPayload
                )
            }

            MessageType.SYNC_POSITION_REQ -> {
                if (!securityManager.isDeviceAllowlisted(clientDeviceId)) return
                securityManager.decryptAndVerifyAead(
                    ciphertextHex = msg.ciphertextHex,
                    sessionId = state.sessionId,
                    epoch = msg.epoch,
                    seq = msg.seq,
                    senderId = clientDeviceId
                ).getOrNull() ?: return
                sendStateSnapshotToPeer(clientDeviceId, isSyncResponse = true)
            }

            MessageType.READY -> {
                if (!securityManager.isDeviceAllowlisted(clientDeviceId)) return
                val decrypted = securityManager.decryptAndVerifyAead(
                    ciphertextHex = msg.ciphertextHex,
                    sessionId = state.sessionId,
                    epoch = msg.epoch,
                    seq = msg.seq,
                    senderId = clientDeviceId
                ).getOrNull() ?: return

                val json = JSONObject(decrypted)
                val sha256Ok = json.optBoolean("sha256Verified", false)
                val codecOk = json.optBoolean("codecVerified", false)
                val exoReady = json.optBoolean("exoPlayerPrepared", false)
                val readyFileId = json.optString("fileId", "")
                if (!sha256Ok || !codecOk || !exoReady) {
                    MisuLogger.logSecurity(false, "READY_VERIFY", "Client $clientDeviceId sent READY without passing all checks")
                    return
                }

                var shouldSyncPlaying = false
                var shouldSendPausedSnapshot = false
                var shouldAutoPlaySwitch = false
                var staleTrackReady = false
                hostPeersMutex.withLock {
                    val current = _sessionState.value
                    val activeFileId = current.currentTrack?.fileId
                    if (activeFileId != null && readyFileId.isNotBlank() && readyFileId != activeFileId) {
                        staleTrackReady = true
                    } else {
                        val peerTargetPhase = when (current.phase) {
                            ProtocolPhase.PLAYING -> ProtocolPhase.PLAYING
                            ProtocolPhase.PAUSED -> ProtocolPhase.PAUSED
                            else -> ProtocolPhase.READY
                        }
                        val updatedPeers = current.connectedPeers.map { peer ->
                            if (peer.deviceId == clientDeviceId) {
                                peer.copy(
                                    phase = peerTargetPhase,
                                    downloadProgressPercent = 100,
                                    sha256Verified = true,
                                    codecVerified = true,
                                    lastHeartbeatNanos = clock.elapsedRealtimeNanos()
                                )
                            } else peer
                        }
                        val allReady = areAllPeersReady(updatedPeers)
                        val nextHostPhase = when {
                            current.phase == ProtocolPhase.PLAYING -> {
                                shouldSyncPlaying = true
                                ProtocolPhase.PLAYING
                            }
                            current.phase == ProtocolPhase.PAUSED -> {
                                shouldSendPausedSnapshot = true
                                ProtocolPhase.PAUSED
                            }
                            allReady && current.currentTrack != null -> {
                                stateMachine.transitionTo(ProtocolPhase.READY)
                                if (pendingAutoPlayFileId != null && pendingAutoPlayFileId == activeFileId) {
                                    shouldAutoPlaySwitch = true
                                }
                                ProtocolPhase.READY
                            }
                            else -> current.phase
                        }
                        _sessionState.update { latest ->
                            latest.copy(
                                connectedPeers = updatedPeers,
                                phase = nextHostPhase
                            )
                        }
                    }
                }
                if (staleTrackReady) {
                    MisuLogger.logInfo("READY", "Ignored stale READY from $clientDeviceId for fileId=$readyFileId")
                    return
                }

                broadcastPeerRosterToAllClients()

                if (shouldSyncPlaying) {
                    val hostPosMs = activePlayerBridge()?.currentPositionMs() ?: _sessionState.value.playbackPositionMs
                    val currentState = _sessionState.value
                    val hostLatencyNanos = (currentState.hardwareOutputLatencyMs + currentState.manualLatencyOffsetMs)
                        .coerceAtLeast(0) * 1_000_000L
                    val leadNanos = maxOf(450_000_000L, hostLatencyNanos + 200_000_000L)
                    val startAtHostNanos = clock.elapsedRealtimeNanos() + leadNanos
                    val playPayload = JSONObject().apply {
                        put("startAtHostTimeNanos", startAtHostNanos)
                        put("positionMs", hostPosMs + (leadNanos / 1_000_000L))
                    }.toString()
                    sendEncryptedControlMessage(
                        targetPeerId = clientDeviceId,
                        type = MessageType.PLAY,
                        plaintextPayload = playPayload
                    )
                } else if (shouldSendPausedSnapshot) {
                    sendStateSnapshotToPeer(clientDeviceId)
                } else if (shouldAutoPlaySwitch) {
                    pendingAutoPlayFileId = null
                    hostPlaySynchronized(forceStartAnyway = true)
                }
            }

            MessageType.HEARTBEAT -> {
                if (!securityManager.isDeviceAllowlisted(clientDeviceId)) return
                val decrypted = securityManager.decryptAndVerifyAead(
                    ciphertextHex = msg.ciphertextHex,
                    sessionId = state.sessionId,
                    epoch = msg.epoch,
                    seq = msg.seq,
                    senderId = clientDeviceId
                ).getOrNull() ?: return

                val json = JSONObject(decrypted)
                val syncErrorMs = json.optDouble("syncErrorMs", 0.0)
                val offsetMs = json.optDouble("clockOffsetMs", 0.0)
                val minRttMs = json.optDouble("minRttMs", 0.0)
                val dlPct = json.optInt("downloadPercent", 100)

                _sessionState.update { current ->
                    current.copy(
                        connectedPeers = current.connectedPeers.map { peer ->
                            if (peer.deviceId == clientDeviceId) {
                                peer.copy(
                                    syncErrorMs = syncErrorMs,
                                    clockOffsetMs = offsetMs,
                                    minRttMs = minRttMs,
                                    downloadProgressPercent = dlPct,
                                    lastHeartbeatNanos = clock.elapsedRealtimeNanos()
                                )
                            } else peer
                        }
                    )
                }
            }

            MessageType.LOAD,
            MessageType.PLAY,
            MessageType.PAUSE,
            MessageType.SEEK,
            MessageType.POSITION,
            MessageType.STATE_SNAPSHOT,
            MessageType.KICK,
            MessageType.KEY_ROTATE,
            MessageType.REPEAT_MODE,
            MessageType.PEER_LIST,
            MessageType.VOLUME_SYNC,
            MessageType.SYNC_TRIGGER,
            MessageType.SESSION_ENDED,
            MessageType.SYNC_PONG -> {
                MisuLogger.logSecurity(
                    false,
                    "HOST_ONLY_CMD",
                    "Rejected Host-only command ${msg.type.name} from client $clientDeviceId"
                )
            }

            else -> Unit
        }
    }

    private fun isTrustedHostSender(senderId: String): Boolean {
        val state = _sessionState.value
        if (senderId.isBlank() || senderId == state.localDeviceId) return false
        val expectedHost = state.connectedHostDeviceId
        return expectedHost.isBlank() || senderId == expectedHost
    }

    private suspend fun handleClientIncomingMessage(msg: ProtocolMessage, receivedAtNanos: Long) {
        val state = _sessionState.value

        when (msg.type) {
            MessageType.PAIR_QR_CHALLENGE -> {
                val json = JSONObject(msg.payloadJson)
                val challengeNonce = json.getString("challengeNonceHex")
                val sessionId = json.optString("sessionId", state.sessionId)
                val certPin = pendingClientCertPin.orEmpty()

                val hmacHex = securityManager.computeClientQrChallengeResponse(
                    qrSecretHex = pendingClientQrSecretHex,
                    challengeNonceHex = challengeNonce,
                    clientDeviceId = state.localDeviceId,
                    clientPublicKeyHex = securityManager.localPublicKeyHex,
                    pinnedCertSha256 = certPin
                )
                val respJson = JSONObject().apply {
                    put("hmacHex", hmacHex)
                    put("certSha256", certPin)
                }.toString()

                wifiTransport.sendToPeer(
                    "HOST",
                    ProtocolMessage(
                        sessionId = sessionId,
                        epoch = msg.epoch,
                        seq = seqCounter.getAndIncrement(),
                        senderId = state.localDeviceId,
                        type = MessageType.PAIR_QR_RESPONSE,
                        payloadJson = respJson
                    )
                )
                _sessionState.update {
                    it.copy(sessionId = sessionId, clientJoinStep = ClientJoinStep.VERIFYING)
                }
            }

            MessageType.PAIR_PAKE_SERVER_B -> {
                val json = JSONObject(msg.payloadJson)
                val sessionId = json.getString("sessionId")
                val saltHex = json.getString("saltHex")
                val serverBHex = json.getString("serverBHex")
                val certSha256 = json.optString("certSha256", "").trim()
                val observedPin = pendingClientCertPin.orEmpty().trim()
                if (observedPin.isBlank() || !certSha256.equals(observedPin, ignoreCase = true)) {
                    MisuLogger.logSecurity(false, "PAKE_CERT_PIN", "Host PAKE certSha256 did not match TLS socket cert")
                    stateMachine.transitionTo(ProtocolPhase.ERROR)
                    _sessionState.update {
                        it.copy(
                            phase = ProtocolPhase.ERROR,
                            clientJoinStep = ClientJoinStep.FAILED,
                            errorMessage = "TLS certificate mismatch during PAKE handshake"
                        )
                    }
                    wifiTransport.stop()
                    return
                }

                val srpClient = securityManager.createSrp6Client()
                activeSrpClient = srpClient
                val proofResult = securityManager.computeSrp6ClientProof(
                    srpClient = srpClient,
                    sessionId = sessionId,
                    pinCode = pendingClientPin,
                    saltHex = saltHex,
                    serverBHex = serverBHex
                )
                if (proofResult.isFailure) {
                    _sessionState.update {
                        it.copy(
                            clientJoinStep = ClientJoinStep.FAILED,
                            errorMessage = proofResult.exceptionOrNull()?.message ?: "SRP-6a error"
                        )
                    }
                    return
                }
                val (clientAHex, clientM1Hex) = proofResult.getOrThrow()
                val m1Payload = JSONObject().apply {
                    put("clientAHex", clientAHex)
                    put("clientM1Hex", clientM1Hex)
                }.toString()

                wifiTransport.sendToPeer(
                    "HOST",
                    ProtocolMessage(
                        sessionId = sessionId,
                        epoch = msg.epoch,
                        seq = seqCounter.getAndIncrement(),
                        senderId = state.localDeviceId,
                        type = MessageType.PAIR_PAKE_CLIENT_M1,
                        payloadJson = m1Payload
                    )
                )
                _sessionState.update { it.copy(sessionId = sessionId, clientJoinStep = ClientJoinStep.VERIFYING) }
            }

            MessageType.PAIR_APPROVAL_WAIT -> {
                val json = JSONObject(msg.payloadJson)
                val serverSas = json.optString("sasCode", "")
                val sessionId = json.optString("sessionId", state.sessionId)
                val serverM2Hex = json.optString("serverM2Hex", "")
                if (pendingClientQrSecretHex.isEmpty()) {
                    val srpClient = activeSrpClient
                    if (srpClient == null || !securityManager.verifySrp6ServerEvidence(srpClient, serverM2Hex)) {
                        MisuLogger.logSecurity(false, "PAKE_M2", "Host SRP-6a M2 verification failed")
                        stateMachine.transitionTo(ProtocolPhase.ERROR)
                        _sessionState.update {
                            it.copy(
                                phase = ProtocolPhase.ERROR,
                                clientJoinStep = ClientJoinStep.FAILED,
                                errorMessage = "Host PIN verification failed (M2 mismatch)"
                            )
                        }
                        wifiTransport.stop()
                        return
                    }
                }
                val localSas = securityManager.deriveFourDigitSas(
                    sessionId = sessionId,
                    clientDeviceId = state.localDeviceId,
                    clientPublicKeyHex = securityManager.localPublicKeyHex,
                    hostCertSha256 = pendingClientCertPin.orEmpty()
                )
                if (serverSas.isNotBlank() && serverSas != localSas) {
                    MisuLogger.logSecurity(false, "SAS_CHECK", "Client computed SAS $localSas != server SAS $serverSas")
                    stateMachine.transitionTo(ProtocolPhase.ERROR)
                    _sessionState.update {
                        it.copy(
                            phase = ProtocolPhase.ERROR,
                            clientJoinStep = ClientJoinStep.FAILED,
                            errorMessage = "Security code mismatch between Host and Client"
                        )
                    }
                    wifiTransport.stop()
                    return
                }
                _sessionState.update {
                    val nextStep = if (it.clientJoinStep.ordinal < ClientJoinStep.APPROVED.ordinal) {
                        ClientJoinStep.VERIFYING
                    } else {
                        it.clientJoinStep
                    }
                    it.copy(
                        sessionId = sessionId,
                        clientSasCode = localSas,
                        clientJoinStep = nextStep
                    )
                }
            }

            MessageType.PAIR_APPROVED -> {
                val json = JSONObject(msg.payloadJson)
                val sessionId = json.getString("sessionId")
                val epoch = json.getInt("epoch")
                val sessionKeyHex = json.getString("sessionKeyHex")
                val certSha256 = json.optString("certSha256", pendingClientCertPin.orEmpty())
                val hostDeviceId = json.optString("hostDeviceId", msg.senderId).ifBlank { msg.senderId }
                val hostDeviceName = json.optString("hostDeviceName", "Misu Host").ifBlank { "Misu Host" }
                val isResume = json.optBoolean("isResume", false)
                val repeatMode = runCatching {
                    RepeatMode.valueOf(json.optString("repeatMode", RepeatMode.OFF.name))
                }.getOrDefault(state.repeatMode)
                val syncedVolume = if (json.has("volumeFraction")) {
                    json.optDouble("volumeFraction", state.syncedVolumeFraction.toDouble()).toFloat().coerceIn(0f, 1f)
                } else {
                    state.syncedVolumeFraction
                }

                securityManager.installClientSessionKey(sessionKeyHex, epoch)
                if (isResume) {
                    stateMachine.reset()
                    stateMachine.syncEpoch(epoch)
                    stateMachine.transitionTo(ProtocolPhase.PAIRING)
                } else {
                    stateMachine.syncEpoch(epoch)
                }

                pendingClientCertPin = certSha256
                clientApprovedForReconnect = true
                wifiTransport.setClientActiveHeartbeatTimeout()

                if (json.has("volumeFraction")) {
                    applyLocalVolumeFraction(syncedVolume)
                }

                resumeStore.saveSession(
                    SavedClientSession(
                        hostSessionId = sessionId,
                        hostDeviceId = hostDeviceId,
                        hostDeviceName = hostDeviceName,
                        hostIp = lastConnectedHostIp,
                        hostPort = lastConnectedHostPort,
                        certSha256 = certSha256,
                        deviceId = state.localDeviceId,
                        deviceName = state.localDeviceName,
                        resumeKeyHex = sessionKeyHex,
                        epoch = epoch,
                        savedAtEpochMs = clockEpochMsProvider()
                    )
                )

                _sessionState.update {
                    it.copy(
                        sessionId = sessionId,
                        sessionEpoch = epoch,
                        certSha256 = certSha256,
                        connectedHostDeviceId = hostDeviceId,
                        connectedHostDeviceName = hostDeviceName,
                        repeatMode = repeatMode,
                        syncedVolumeFraction = syncedVolume,
                        isReconnecting = false,
                        reconnectingHostName = "",
                        errorMessage = null,
                        clientJoinStep = ClientJoinStep.APPROVED,
                        resumeNavigateToPlayerTick = if (isResume) it.resumeNavigateToPlayerTick + 1L else it.resumeNavigateToPlayerTick
                    )
                }
                pendingResumeAckWaiter?.complete(true)

                // Perform real 15-sample NTP clock sync burst over the socket
                startClientClockSyncBurst()
                startClientHeartbeatLoop()
            }

            MessageType.PAIR_REJECTED,
            MessageType.ERROR -> {
                val reason = runCatching { JSONObject(msg.payloadJson).optString("reason") }.getOrNull()
                    .orEmpty()
                    .ifBlank { "Rejected by Host" }
                val isPinLocked = reason.contains("3", ignoreCase = true) || reason.contains("locked", ignoreCase = true)
                val shouldWipeSaved = msg.type == MessageType.PAIR_REJECTED ||
                    reason.contains("banned", ignoreCase = true) ||
                    reason.contains("removed", ignoreCase = true) ||
                    reason.contains("allowlist", ignoreCase = true) ||
                    reason.contains("Session", ignoreCase = true)
                pendingResumeAckWaiter?.complete(false)
                if (shouldWipeSaved) {
                    clientApprovedForReconnect = false
                    reconnectJob?.cancel()
                    resumeStore.clearSession()
                }
                stateMachine.transitionTo(ProtocolPhase.ERROR)
                _sessionState.update {
                    it.copy(
                        phase = ProtocolPhase.ERROR,
                        pakePinLocked = isPinLocked,
                        isReconnecting = false,
                        reconnectingHostName = "",
                        clientJoinStep = ClientJoinStep.FAILED,
                        errorMessage = reason
                    )
                }
                wifiTransport.stop()
            }

            MessageType.KEY_ROTATE -> {
                if (!isTrustedHostSender(msg.senderId)) {
                    MisuLogger.logSecurity(false, "HOST_AUTH", "Rejected KEY_ROTATE from non-host '${msg.senderId}'")
                    return
                }
                val json = JSONObject(msg.payloadJson)
                val newEpoch = json.getInt("newEpoch")
                val newKeyHex = json.getString("newSessionKeyHex")
                securityManager.installClientSessionKey(newKeyHex, newEpoch)
                stateMachine.syncEpoch(newEpoch)
                _sessionState.update { it.copy(sessionEpoch = newEpoch) }
                resumeStore.loadSession()?.let { saved ->
                    resumeStore.saveSession(saved.copy(resumeKeyHex = newKeyHex, epoch = newEpoch))
                }
            }

            MessageType.SYNC_PONG -> {
                if (!isTrustedHostSender(msg.senderId)) {
                    MisuLogger.logSecurity(false, "HOST_AUTH", "Rejected SYNC_PONG from non-host '${msg.senderId}'")
                    return
                }
                val t3ClientReceiveNanos = receivedAtNanos
                val decrypted = securityManager.decryptAndVerifyAead(
                    ciphertextHex = msg.ciphertextHex,
                    sessionId = state.sessionId,
                    epoch = msg.epoch,
                    seq = msg.seq,
                    senderId = msg.senderId
                ).getOrNull() ?: return

                val json = JSONObject(decrypted)
                val pingSeq = json.optLong("pingSeq", -1L)
                val t0 = pendingPings.remove(pingSeq) ?: json.optLong("t0", 0L)
                val t1 = json.optLong("t1", 0L)
                val t2 = json.optLong("t2", 0L)
                if (t0 > 0L && t1 > 0L && t2 > 0L) {
                    val sample = PingSample(
                        t0ClientSendNanos = t0,
                        t1HostReceiveNanos = t1,
                        t2HostSendNanos = t2,
                        t3ClientReceiveNanos = t3ClientReceiveNanos
                    )
                    clockSyncEngine.recordSample(sample)
                    val sampleCount = clockSyncEngine.sampleCount()
                    _sessionState.update {
                        it.copy(
                            clockOffsetMs = clockSyncEngine.currentOffsetMs(),
                            minRttMs = clockSyncEngine.minRttMs(),
                            pingSampleCount = sampleCount
                        )
                    }
                    if (sampleCount >= 15) {
                        pendingManualSyncBurst?.complete(true)
                    }
                }
            }

            MessageType.SYNC_TRIGGER -> {
                if (!isTrustedHostSender(msg.senderId)) {
                    MisuLogger.logSecurity(false, "HOST_AUTH", "Rejected SYNC_TRIGGER from non-host '${msg.senderId}'")
                    return
                }
                securityManager.decryptAndVerifyAead(
                    ciphertextHex = msg.ciphertextHex,
                    sessionId = state.sessionId,
                    epoch = msg.epoch,
                    seq = msg.seq,
                    senderId = msg.senderId
                ).getOrNull() ?: return
                runManualClockResyncAndAlign()
            }

            MessageType.REPEAT_MODE -> {
                if (!isTrustedHostSender(msg.senderId)) {
                    MisuLogger.logSecurity(false, "HOST_AUTH", "Rejected REPEAT_MODE from non-host '${msg.senderId}'")
                    return
                }
                val decrypted = securityManager.decryptAndVerifyAead(
                    ciphertextHex = msg.ciphertextHex,
                    sessionId = state.sessionId,
                    epoch = msg.epoch,
                    seq = msg.seq,
                    senderId = msg.senderId
                ).getOrNull() ?: return
                val modeName = JSONObject(decrypted).optString("repeatMode", RepeatMode.OFF.name)
                val mode = runCatching { RepeatMode.valueOf(modeName) }.getOrNull() ?: return
                _sessionState.update { it.copy(repeatMode = mode, lastSequenceNumber = msg.seq) }
            }

            MessageType.PEER_LIST -> {
                if (!isTrustedHostSender(msg.senderId)) {
                    MisuLogger.logSecurity(false, "HOST_AUTH", "Rejected PEER_LIST from non-host '${msg.senderId}'")
                    return
                }
                val decrypted = securityManager.decryptAndVerifyAead(
                    ciphertextHex = msg.ciphertextHex,
                    sessionId = state.sessionId,
                    epoch = msg.epoch,
                    seq = msg.seq,
                    senderId = msg.senderId
                ).getOrNull() ?: return
                val json = JSONObject(decrypted)
                val hostId = json.optString("hostDeviceId", msg.senderId)
                val hostName = json.optString("hostDeviceName", "Misu Host")
                val hostPhase = runCatching {
                    ProtocolPhase.valueOf(json.optString("hostPhase", ProtocolPhase.READY.name))
                }.getOrDefault(ProtocolPhase.READY)
                val hostPeer = ConnectedPeer(
                    deviceId = hostId,
                    deviceName = "$hostName (Host)",
                    phase = hostPhase
                )
                val peersArr = json.optJSONArray("peers") ?: JSONArray()
                val otherPeers = buildList {
                    for (i in 0 until peersArr.length()) {
                        val obj = peersArr.optJSONObject(i) ?: continue
                        val pid = obj.optString("deviceId", "")
                        if (pid.isBlank() || pid == state.localDeviceId || pid == hostId) continue
                        val pname = obj.optString("deviceName", pid)
                        val pphase = runCatching {
                            ProtocolPhase.valueOf(obj.optString("phase", ProtocolPhase.READY.name))
                        }.getOrDefault(ProtocolPhase.READY)
                        add(
                            ConnectedPeer(
                                deviceId = pid,
                                deviceName = pname,
                                phase = pphase,
                                syncErrorMs = obj.optDouble("syncErrorMs", 0.0),
                                minRttMs = obj.optDouble("minRttMs", 0.0)
                            )
                        )
                    }
                }
                _sessionState.update {
                    it.copy(
                        connectedHostDeviceId = hostId,
                        connectedHostDeviceName = hostName,
                        connectedPeers = listOf(hostPeer) + otherPeers,
                        lastSequenceNumber = msg.seq
                    )
                }
            }

            MessageType.VOLUME_SYNC -> {
                if (!isTrustedHostSender(msg.senderId)) {
                    MisuLogger.logSecurity(false, "HOST_AUTH", "Rejected VOLUME_SYNC from non-host '${msg.senderId}'")
                    return
                }
                val decrypted = securityManager.decryptAndVerifyAead(
                    ciphertextHex = msg.ciphertextHex,
                    sessionId = state.sessionId,
                    epoch = msg.epoch,
                    seq = msg.seq,
                    senderId = msg.senderId
                ).getOrNull() ?: return
                val vol = JSONObject(decrypted).optDouble("volumeFraction", -1.0).toFloat()
                if (vol.isNaN() || vol < 0f) return
                val clamped = vol.coerceIn(0f, 1f)
                applyLocalVolumeFraction(clamped)
                _sessionState.update {
                    it.copy(
                        syncedVolumeFraction = clamped,
                        lastSequenceNumber = msg.seq
                    )
                }
            }

            MessageType.LOAD -> {
                if (!isTrustedHostSender(msg.senderId)) {
                    MisuLogger.logSecurity(false, "HOST_AUTH", "Rejected LOAD from non-host '${msg.senderId}'")
                    return
                }
                val decrypted = securityManager.decryptAndVerifyAead(
                    ciphertextHex = msg.ciphertextHex,
                    sessionId = state.sessionId,
                    epoch = msg.epoch,
                    seq = msg.seq,
                    senderId = msg.senderId
                ).getOrNull() ?: return

                if (!stateMachine.acceptMessage(msg.seq, msg.epoch, MessageType.LOAD)) return
                handleClientLoadCommand(JSONObject(decrypted))
            }

            MessageType.PLAY -> {
                if (!isTrustedHostSender(msg.senderId)) {
                    MisuLogger.logSecurity(false, "HOST_AUTH", "Rejected PLAY from non-host '${msg.senderId}'")
                    return
                }
                val decrypted = securityManager.decryptAndVerifyAead(
                    ciphertextHex = msg.ciphertextHex,
                    sessionId = state.sessionId,
                    epoch = msg.epoch,
                    seq = msg.seq,
                    senderId = msg.senderId
                ).getOrNull() ?: return

                if (!stateMachine.acceptMessage(msg.seq, msg.epoch, MessageType.PLAY)) return
                val json = JSONObject(decrypted)
                val startAtHostNanos = json.getLong("startAtHostTimeNanos")
                val positionMs = json.getLong("positionMs")

                val localTargetNanos = clockSyncEngine.hostTimeToLocalTargetNanos(
                    startAtHostTimeNanos = startAtHostNanos,
                    hardwareOutputLatencyMs = state.hardwareOutputLatencyMs,
                    manualLatencyOffsetMs = state.manualLatencyOffsetMs
                )
                _sessionState.update {
                    it.copy(phase = ProtocolPhase.PLAYING, lastSequenceNumber = msg.seq)
                }
                scheduleExactLocalPlay(localTargetNanos, positionMs)
            }

            MessageType.PAUSE -> {
                if (!isTrustedHostSender(msg.senderId)) {
                    MisuLogger.logSecurity(false, "HOST_AUTH", "Rejected PAUSE from non-host '${msg.senderId}'")
                    return
                }
                val decrypted = securityManager.decryptAndVerifyAead(
                    ciphertextHex = msg.ciphertextHex,
                    sessionId = state.sessionId,
                    epoch = msg.epoch,
                    seq = msg.seq,
                    senderId = msg.senderId
                ).getOrNull() ?: return

                if (!stateMachine.acceptMessage(msg.seq, msg.epoch, MessageType.PAUSE)) return
                scheduledPlayJob?.cancel()
                driftController.reset()
                val json = JSONObject(decrypted)
                val positionMs = json.optLong("positionMs", 0L)
                activePlayerBridge()?.let { bridge ->
                    bridge.pause()
                    bridge.setPlaybackSpeed(1.00f)
                    bridge.seekTo(positionMs)
                }
                _sessionState.update {
                    it.copy(
                        phase = ProtocolPhase.PAUSED,
                        isPlaying = false,
                        playbackPositionMs = positionMs,
                        playbackSpeed = 1.00f,
                        syncErrorMs = 0.0,
                        lastSequenceNumber = msg.seq
                    )
                }
            }

            MessageType.SEEK -> {
                if (!isTrustedHostSender(msg.senderId)) {
                    MisuLogger.logSecurity(false, "HOST_AUTH", "Rejected SEEK from non-host '${msg.senderId}'")
                    return
                }
                val decrypted = securityManager.decryptAndVerifyAead(
                    ciphertextHex = msg.ciphertextHex,
                    sessionId = state.sessionId,
                    epoch = msg.epoch,
                    seq = msg.seq,
                    senderId = msg.senderId
                ).getOrNull() ?: return

                if (!stateMachine.acceptMessage(msg.seq, msg.epoch, MessageType.SEEK)) return
                val json = JSONObject(decrypted)
                val positionMs = json.getLong("positionMs")
                activePlayerBridge()?.seekTo(positionMs)
                _sessionState.update {
                    it.copy(
                        playbackPositionMs = positionMs,
                        lastSequenceNumber = msg.seq
                    )
                }
            }

            MessageType.POSITION -> {
                if (!isTrustedHostSender(msg.senderId)) {
                    MisuLogger.logSecurity(false, "HOST_AUTH", "Rejected POSITION from non-host '${msg.senderId}'")
                    return
                }
                val decrypted = securityManager.decryptAndVerifyAead(
                    ciphertextHex = msg.ciphertextHex,
                    sessionId = state.sessionId,
                    epoch = msg.epoch,
                    seq = msg.seq,
                    senderId = msg.senderId
                ).getOrNull() ?: return

                if (!stateMachine.acceptMessage(msg.seq, msg.epoch, MessageType.POSITION)) return
                val json = JSONObject(decrypted)
                val hostPosMs = json.getLong("positionMs")
                val hostTimeNanos = json.getLong("hostTimeNanos")
                val hostPlaying = json.optBoolean("isPlaying", false)
                val hostOutputLatencyMs = json.optInt("hostOutputLatencyMs", 0)

                if (!hostPlaying) return
                if (scheduledPlayJob?.isActive == true || state.phase != ProtocolPhase.PLAYING) return
                val bridge = activePlayerBridge() ?: return
                if (!bridge.isPlaying()) return
                val nowLocalNanos = clock.elapsedRealtimeNanos()
                val nowEstimatedHostNanos = nowLocalNanos + clockSyncEngine.currentOffsetNanos()
                val elapsedSinceHostBeaconMs = (nowEstimatedHostNanos - hostTimeNanos) / 1_000_000.0
                val clientOutputLatencyMs = state.hardwareOutputLatencyMs + state.manualLatencyOffsetMs
                val expectedPosMs = hostPosMs + elapsedSinceHostBeaconMs -
                    hostOutputLatencyMs + clientOutputLatencyMs

                val actualPosMs = bridge.currentPositionMs().toDouble()

                val driftReport = driftController.evaluateDrift(
                    expectedHostPositionMs = expectedPosMs,
                    actualClientPositionMs = actualPosMs
                )

                if (driftReport.triggeredHardSeek) {
                    bridge.seekTo(expectedPosMs.toLong().coerceAtLeast(0L))
                    bridge.setPlaybackSpeed(1.00f)
                } else {
                    bridge.setPlaybackSpeed(driftReport.targetSpeed)
                }

                _sessionState.update {
                    it.copy(
                        syncErrorMs = driftReport.driftMs,
                        playbackSpeed = driftReport.targetSpeed,
                        lastSequenceNumber = msg.seq
                    )
                }
            }

            MessageType.STATE_SNAPSHOT -> {
                if (!isTrustedHostSender(msg.senderId)) {
                    MisuLogger.logSecurity(false, "HOST_AUTH", "Rejected STATE_SNAPSHOT from non-host '${msg.senderId}'")
                    return
                }
                val decrypted = securityManager.decryptAndVerifyAead(
                    ciphertextHex = msg.ciphertextHex,
                    sessionId = state.sessionId,
                    epoch = msg.epoch,
                    seq = msg.seq,
                    senderId = msg.senderId
                ).getOrNull() ?: return

                val json = JSONObject(decrypted)
                val posMs = json.optLong("positionMs", 0L)
                val hostPlaying = json.optBoolean("isPlaying", false)
                val hostTimeNanos = json.optLong("hostTimeNanos", 0L)
                val hostOutputLatencyMs = json.optInt("hostOutputLatencyMs", 0)
                val isSyncResponse = json.optBoolean("isSyncResponse", false)
                val hostPhase = runCatching {
                    ProtocolPhase.valueOf(json.optString("phase", ""))
                }.getOrNull()
                val repeatMode = runCatching {
                    RepeatMode.valueOf(json.optString("repeatMode", state.repeatMode.name))
                }.getOrDefault(state.repeatMode)
                val syncedVolume = if (json.has("volumeFraction")) {
                    json.optDouble("volumeFraction", state.syncedVolumeFraction.toDouble()).toFloat().coerceIn(0f, 1f)
                } else {
                    state.syncedVolumeFraction
                }
                if (json.has("volumeFraction")) {
                    applyLocalVolumeFraction(syncedVolume)
                }

                val bridge = activePlayerBridge()
                var measuredSyncErrorMs = state.syncErrorMs
                var targetPosMs = posMs

                if (hostPlaying && hostTimeNanos > 0L) {
                    val nowLocalNanos = clock.elapsedRealtimeNanos()
                    val nowEstimatedHostNanos = nowLocalNanos + clockSyncEngine.currentOffsetNanos()
                    val elapsedSinceHostBeaconMs = (nowEstimatedHostNanos - hostTimeNanos) / 1_000_000.0
                    val clientOutputLatencyMs = state.hardwareOutputLatencyMs + state.manualLatencyOffsetMs
                    val expectedPosDouble = (posMs + elapsedSinceHostBeaconMs - hostOutputLatencyMs + clientOutputLatencyMs)
                        .coerceAtLeast(0.0)
                    targetPosMs = expectedPosDouble.roundToLong()
                    driftController.reset()
                    if (bridge != null) {
                        bridge.seekTo(targetPosMs)
                        bridge.setPlaybackSpeed(1.00f)
                        if (!bridge.isPlaying()) {
                            bridge.play()
                        }
                        val afterPos = bridge.currentPositionMs().toDouble()
                        measuredSyncErrorMs = expectedPosDouble - afterPos
                    } else {
                        measuredSyncErrorMs = 0.0
                    }
                    stateMachine.transitionTo(ProtocolPhase.PLAYING)
                } else {
                    driftController.reset()
                    if (bridge != null) {
                        bridge.pause()
                        bridge.setPlaybackSpeed(1.00f)
                        bridge.seekTo(posMs)
                        val afterPos = bridge.currentPositionMs().toDouble()
                        measuredSyncErrorMs = posMs.toDouble() - afterPos
                    } else {
                        measuredSyncErrorMs = 0.0
                    }
                    val targetPhase = if (hostPhase == ProtocolPhase.READY) ProtocolPhase.READY else ProtocolPhase.PAUSED
                    stateMachine.transitionTo(targetPhase)
                }

                val nextPhase = when {
                    hostPlaying -> ProtocolPhase.PLAYING
                    hostPhase == ProtocolPhase.READY -> ProtocolPhase.READY
                    else -> ProtocolPhase.PAUSED
                }
                _sessionState.update {
                    it.copy(
                        phase = nextPhase,
                        isPlaying = hostPlaying,
                        playbackPositionMs = targetPosMs,
                        playbackSpeed = 1.00f,
                        repeatMode = repeatMode,
                        syncedVolumeFraction = syncedVolume,
                        syncErrorMs = measuredSyncErrorMs,
                        lastSequenceNumber = msg.seq,
                        lastManualSyncErrorMs = if (isSyncResponse) measuredSyncErrorMs else it.lastManualSyncErrorMs,
                        lastManualSyncRttMs = if (isSyncResponse) clockSyncEngine.minRttMs() else it.lastManualSyncRttMs,
                        manualSyncCompletedCount = if (isSyncResponse) it.manualSyncCompletedCount + 1 else it.manualSyncCompletedCount
                    )
                }
                if (isSyncResponse) {
                    pendingPositionSyncAck?.complete(true)
                    sendClientHeartbeatNow()
                }
            }

            MessageType.KICK -> {
                if (!isTrustedHostSender(msg.senderId)) {
                    MisuLogger.logSecurity(false, "HOST_AUTH", "Rejected KICK from non-host '${msg.senderId}'")
                    return
                }
                clientApprovedForReconnect = false
                resumeStore.clearSession()
                endOrLeaveSession(finalErrorMessage = "Removed from session by Host")
            }

            MessageType.SESSION_ENDED -> {
                if (!isTrustedHostSender(msg.senderId)) {
                    MisuLogger.logSecurity(false, "HOST_AUTH", "Rejected SESSION_ENDED from non-host '${msg.senderId}'")
                    return
                }
                clientApprovedForReconnect = false
                resumeStore.clearSession()
                endOrLeaveSession(finalErrorMessage = "Host ended the session")
            }

            else -> Unit
        }
    }

    /**
     * Client handles real file download via OkHttp with Range resume, SHA-256 verification,
     * MediaCodecList check, and ExoPlayer STATE_READY preparation before emitting READY (§6).
     */
    private fun handleClientLoadCommand(json: JSONObject) {
        clientLoadJob?.cancel()
        clientLoadJob = scope.launch {
            driftController.reset()
            val fileId = json.getString("fileId")
            val title = json.getString("title")
            val artist = json.optString("artist", "")
            val durationMs = json.getLong("durationMs")
            val sizeBytes = json.getLong("sizeBytes")
            val sha256 = json.getString("sha256")
            val mimeType = json.getString("mimeType")
            val fileToken = json.getString("fileToken")
            val port = json.optInt("port", lastConnectedHostPort)

            _sessionState.update {
                it.copy(
                    phase = ProtocolPhase.LOADING,
                    clientJoinStep = ClientJoinStep.DOWNLOADING,
                    clientDownloadPercent = 0,
                    clientDownloadedBytes = 0L,
                    clientTotalBytes = sizeBytes,
                    playbackSpeed = 1.00f,
                    syncErrorMs = 0.0,
                    errorMessage = null
                )
            }

            // 1. Check MediaCodecList support before/after download
            if (!trackRepository.isAudioCodecSupported(mimeType)) {
                stateMachine.transitionTo(ProtocolPhase.ERROR)
                _sessionState.update {
                    it.copy(
                        phase = ProtocolPhase.ERROR,
                        clientJoinStep = ClientJoinStep.FAILED,
                        errorMessage = "Device MediaCodecList does not support codec: $mimeType"
                    )
                }
                return@launch
            }

            // 2. Reuse verified cached file if already downloaded during this session (e.g. REPEAT_ALL),
            // otherwise download over HTTPS with cert pinning, HTTP Range resume, and SHA-256 verification
            val destFile = File(trackRepository.sessionCacheDir, "$fileId.dl")
            val alreadyCachedValid = destFile.exists() &&
                destFile.length() == sizeBytes &&
                runCatching {
                    trackRepository.computeFileSha256(destFile).equals(sha256, ignoreCase = true)
                }.getOrDefault(false)

            if (alreadyCachedValid) {
                _sessionState.update {
                    it.copy(clientDownloadPercent = 100, clientDownloadedBytes = sizeBytes)
                }
            } else {
                val dlResult = wifiTransport.downloadFileWithOkHttpRangeResume(
                    hostIp = lastConnectedHostIp,
                    port = port,
                    pinnedCertSha256 = pendingClientCertPin.orEmpty(),
                    deviceId = _sessionState.value.localDeviceId,
                    fileId = fileId,
                    token = fileToken,
                    expectedSizeBytes = sizeBytes,
                    expectedSha256 = sha256,
                    destinationFile = destFile
                ) { pct, bytes ->
                    _sessionState.update {
                        it.copy(
                            clientDownloadPercent = pct,
                            clientDownloadedBytes = bytes
                        )
                    }
                }

                if (dlResult.isFailure) {
                    val err = dlResult.exceptionOrNull()?.message ?: "File download failed"
                    stateMachine.transitionTo(ProtocolPhase.ERROR)
                    _sessionState.update {
                        it.copy(
                            phase = ProtocolPhase.ERROR,
                            clientJoinStep = ClientJoinStep.FAILED,
                            errorMessage = err
                        )
                    }
                    return@launch
                }
            }

            val track = trackRepository.registerDownloadedClientFile(
                fileId = fileId,
                title = title,
                artist = artist,
                durationMs = durationMs,
                sizeBytes = sizeBytes,
                sha256 = sha256,
                mimeType = mimeType,
                file = destFile
            )

            // 3. Prepare file in single ExoPlayer and wait for real Player.STATE_READY
            val exoReady = prepareTrackInExoPlayerAndWait(track)
            if (!exoReady) {
                stateMachine.transitionTo(ProtocolPhase.ERROR)
                _sessionState.update {
                    it.copy(
                        phase = ProtocolPhase.ERROR,
                        clientJoinStep = ClientJoinStep.FAILED,
                        errorMessage = "ExoPlayer failed to prepare downloaded track"
                    )
                }
                return@launch
            }

            // Re-apply Host synced volume (especially if ExoPlayer.volume fallback is active)
            applyLocalVolumeFraction(_sessionState.value.syncedVolumeFraction)

            stateMachine.transitionTo(ProtocolPhase.READY)
            _sessionState.update {
                it.copy(
                    currentTrack = track,
                    trackDurationMs = durationMs,
                    phase = ProtocolPhase.READY,
                    clientJoinStep = ClientJoinStep.READY,
                    clientDownloadPercent = 100,
                    clientDownloadedBytes = sizeBytes
                )
            }

            // 4. Send AEAD-encrypted READY to Host
            val readyPayload = JSONObject().apply {
                put("fileId", fileId)
                put("sha256Verified", true)
                put("codecVerified", true)
                put("exoPlayerPrepared", true)
            }.toString()

            sendEncryptedControlMessage(
                targetPeerId = "HOST",
                type = MessageType.READY,
                plaintextPayload = readyPayload
            )
        }
    }

    /**
     * Prepares [track] in the single Media3 ExoPlayer instance (or injected test bridge) and awaits readiness.
     */
    private suspend fun prepareTrackInExoPlayerAndWait(track: TrackMetadata): Boolean {
        playerBridgeOverride?.let { return it.prepareTrackAndWait(track) }
        val player = exoPlayerProvider() ?: return false
        return prepareExoPlayerDirectlyAndWait(player, track)
    }

    private suspend fun prepareExoPlayerDirectlyAndWait(player: ExoPlayer, track: TrackMetadata): Boolean {
        exoPlayerReadyWaiter?.cancel()
        val deferred = CompletableDeferred<Boolean>()
        exoPlayerReadyWaiter = deferred

        return try {
            withContext(Dispatchers.Main) {
                player.playWhenReady = false
                player.pause()
                player.playbackParameters = PlaybackParameters(1.00f)
                val mediaItem = MediaItem.Builder()
                    .setMediaId(track.fileId)
                    .setUri(Uri.fromFile(File(track.localUriOrPath)))
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(track.title)
                            .setArtist(track.artist)
                            .build()
                    )
                    .build()
                player.setMediaItem(mediaItem)
                player.prepare()
                if (player.playbackState == Player.STATE_READY) {
                    deferred.complete(true)
                }
            }
            withTimeoutOrNull(8_000L) { deferred.await() } ?: false
        } finally {
            if (exoPlayerReadyWaiter === deferred) {
                exoPlayerReadyWaiter = null
            }
        }
    }

    /**
     * Precision Scheduled Playback (§4):
     * 1. Pre-seeks ExoPlayer to [positionMs] and pauses
     * 2. Sleeps asynchronously until ~20 ms before [targetLocalMonotonicNanos]
     * 3. Spin-waits on a high-priority background thread for the final 20 ms
     * 4. Dispatches `player.play()` at the exact target nanosecond
     */
    private fun scheduleExactLocalPlay(
        targetLocalMonotonicNanos: Long,
        positionMs: Long
    ) {
        scheduledPlayJob?.cancel()
        scheduledPlayJob = scope.launch(Dispatchers.Default) {
            val bridge = activePlayerBridge()
            bridge?.pause()
            bridge?.seekTo(positionMs)
            bridge?.setPlaybackSpeed(1.00f)

            val nowNanos = clock.elapsedRealtimeNanos()
            val remainingNanos = targetLocalMonotonicNanos - nowNanos
            if (clock === SystemMonotonicClock) {
                val sleepMs = (remainingNanos / 1_000_000L) - 20L
                if (sleepMs > 0L) {
                    delay(sleepMs)
                }

                if (remainingNanos > 0L) {
                    // High-priority thread spin-wait for the last ~20ms
                    val prevPriority = Thread.currentThread().priority
                    try {
                        Thread.currentThread().priority = Thread.MAX_PRIORITY
                        while (isActive && clock.elapsedRealtimeNanos() < targetLocalMonotonicNanos) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                Thread.onSpinWait()
                            }
                        }
                    } finally {
                        Thread.currentThread().priority = prevPriority
                    }
                }
            }

            var triggerErrorMs = 0.0
            if (bridge != null) {
                val actualTriggerNanos = clock.elapsedRealtimeNanos()
                triggerErrorMs = if (clock === SystemMonotonicClock) {
                    (actualTriggerNanos - targetLocalMonotonicNanos) / 1_000_000.0
                } else {
                    0.0
                }
                if (triggerErrorMs > 15.0) {
                    bridge.seekTo((positionMs + triggerErrorMs.toLong()).coerceAtLeast(0L))
                }
                bridge.play()
            }
            _sessionState.update {
                it.copy(
                    isPlaying = true,
                    playbackPositionMs = positionMs,
                    syncErrorMs = triggerErrorMs
                )
            }
            MisuLogger.logInfo("SCHEDULER", "Triggered play() at delta=${"%.3f".format(Locale.US, triggerErrorMs)}ms")
        }
    }

    /**
     * Runs a real 15-sample NTP clock sync ping burst over the socket to the Host (§4).
     */
    fun startClientClockSyncBurst() {
        if (_sessionState.value.role != SessionRole.CLIENT) return
        clientClockSyncJob?.cancel()
        clientClockSyncJob = scope.launch(Dispatchers.IO) {
            executeClockSyncPingBurst(resetEngineFirst = false)
        }
    }

    private fun runManualClockResyncAndAlign() {
        if (_sessionState.value.role != SessionRole.CLIENT) return
        manualSyncJob?.cancel()
        manualSyncJob = scope.launch(Dispatchers.IO) {
            _sessionState.update { it.copy(isSyncingClock = true) }
            try {
                MisuLogger.logInfo("CLOCK_SYNC", "Starting manual 15-ping ClockSyncEngine resync")
                val burstDone = CompletableDeferred<Boolean>()
                pendingManualSyncBurst = burstDone

                clientClockSyncJob?.cancel()
                clientClockSyncJob = scope.launch(Dispatchers.IO) {
                    executeClockSyncPingBurst(resetEngineFirst = true)
                }
                clientClockSyncJob?.join()
                withTimeoutOrNull(1_500L) { burstDone.await() }
                pendingManualSyncBurst = null

                val posAck = CompletableDeferred<Boolean>()
                pendingPositionSyncAck = posAck
                sendEncryptedControlMessage(
                    targetPeerId = "HOST",
                    type = MessageType.SYNC_POSITION_REQ,
                    plaintextPayload = "{}"
                )
                withTimeoutOrNull(1_500L) { posAck.await() }
                pendingPositionSyncAck = null

                val latest = _sessionState.value
                MisuLogger.logInfo(
                    "CLOCK_SYNC",
                    "Manual resync finished: offset=${"%.2f".format(Locale.US, latest.clockOffsetMs)}ms, " +
                        "minRtt=${"%.2f".format(Locale.US, latest.minRttMs)}ms, " +
                        "syncError=${"%.2f".format(Locale.US, latest.syncErrorMs)}ms (${latest.pingSampleCount}/15 samples)"
                )
            } finally {
                pendingManualSyncBurst = null
                pendingPositionSyncAck = null
                _sessionState.update { it.copy(isSyncingClock = false) }
            }
        }
    }

    private suspend fun executeClockSyncPingBurst(resetEngineFirst: Boolean) {
        if (resetEngineFirst) {
            pendingPings.clear()
            clockSyncEngine.clear()
            driftController.reset()
            _sessionState.update {
                it.copy(
                    pingSampleCount = 0,
                    clockOffsetMs = 0.0,
                    minRttMs = 0.0
                )
            }
        }
        repeat(15) {
            if (!scope.isActive || _sessionState.value.role != SessionRole.CLIENT) return
            val pingSeq = seqCounter.getAndIncrement()
            val t0 = clock.elapsedRealtimeNanos()
            pendingPings[pingSeq] = t0
            val payload = JSONObject().apply {
                put("pingSeq", pingSeq)
                put("t0", t0)
            }.toString()

            val sendRes = sendEncryptedControlMessage(
                targetPeerId = "HOST",
                type = MessageType.SYNC_PING,
                plaintextPayload = payload
            )
            if (sendRes.isFailure) return
            if (pingBurstSpacingMs > 0L) {
                delay(pingBurstSpacingMs)
            }
        }
    }

    private suspend fun sendStateSnapshotToPeer(peerId: String, isSyncResponse: Boolean = false) {
        val state = _sessionState.value
        val playerPos = activePlayerBridge()?.currentPositionMs() ?: state.playbackPositionMs
        val payload = JSONObject().apply {
            put("positionMs", playerPos)
            put("isPlaying", state.isPlaying)
            put("phase", state.phase.name)
            put("hostTimeNanos", clock.elapsedRealtimeNanos())
            put("hostOutputLatencyMs", state.hardwareOutputLatencyMs + state.manualLatencyOffsetMs)
            put("repeatMode", state.repeatMode.name)
            put("volumeFraction", state.syncedVolumeFraction.toDouble())
            put("isSyncResponse", isSyncResponse)
        }.toString()

        sendEncryptedControlMessage(
            targetPeerId = peerId,
            type = MessageType.STATE_SNAPSHOT,
            plaintextPayload = payload
        )
    }

    private fun sendMutexFor(peerId: String): Mutex =
        peerSendMutexes.getOrPut(peerId) { Mutex() }

    private suspend fun broadcastEncryptedControlMessage(
        peers: List<ConnectedPeer>,
        type: MessageType,
        plaintextPayload: String
    ) {
        if (peers.isEmpty()) return
        coroutineScope {
            for (peer in peers) {
                launch {
                    sendEncryptedControlMessage(
                        targetPeerId = peer.deviceId,
                        type = type,
                        plaintextPayload = plaintextPayload
                    )
                }
            }
        }
    }

    private suspend fun sendEncryptedControlMessage(
        targetPeerId: String,
        type: MessageType,
        plaintextPayload: String
    ): Result<Unit> {
        return sendMutexFor(targetPeerId).withLock {
            val state = _sessionState.value
            val seq = seqCounter.getAndIncrement()
            val epoch = securityManager.getActiveEpoch()
            val cipherHex = securityManager.encryptAead(
                plaintext = plaintextPayload,
                sessionId = state.sessionId,
                epoch = epoch,
                seq = seq,
                senderId = state.localDeviceId
            )
            val msg = ProtocolMessage(
                sessionId = state.sessionId,
                epoch = epoch,
                seq = seq,
                senderId = state.localDeviceId,
                type = type,
                ciphertextHex = cipherHex
            )
            wifiTransport.sendToPeer(targetPeerId, msg)
        }
    }

    private suspend fun sendPlainErrorAndClose(peerId: String, reason: String) {
        val state = _sessionState.value
        val msg = ProtocolMessage(
            sessionId = state.sessionId,
            epoch = state.sessionEpoch,
            seq = seqCounter.getAndIncrement(),
            senderId = state.localDeviceId,
            type = MessageType.ERROR,
            payloadJson = JSONObject().put("reason", reason).toString()
        )
        wifiTransport.sendToPeer(peerId, msg)
        wifiTransport.closePeer(peerId)
    }

    private suspend fun sendPlainRejectedAndClose(peerId: String, reason: String) {
        val state = _sessionState.value
        val msg = ProtocolMessage(
            sessionId = state.sessionId,
            epoch = state.sessionEpoch,
            seq = seqCounter.getAndIncrement(),
            senderId = state.localDeviceId,
            type = MessageType.PAIR_REJECTED,
            payloadJson = JSONObject().put("reason", reason).toString()
        )
        wifiTransport.sendToPeer(peerId, msg)
        wifiTransport.closePeer(peerId)
    }

    // =========================================================================
    // TIMERS, HEARTBEATS (2s / 6s TIMEOUT), RECONNECT & TEARDOWN
    // =========================================================================

    private fun startQrExpiryCountdown() {
        qrCountdownJob?.cancel()
        qrCountdownJob = scope.launch {
            while (isActive) {
                val qr = _sessionState.value.qrPayload ?: break
                val remMs = qr.expiresAtEpochMs - clockEpochMsProvider()
                val remSec = (remMs / 1000L).toInt().coerceAtLeast(0)
                _sessionState.update { it.copy(qrRemainingSeconds = remSec) }
                if (remSec <= 0) break
                delay(1_000L)
            }
        }
    }

    private fun startHostVolumeBroadcastLoop() {
        hostVolumeBroadcastJob?.cancel()
        hostVolumeBroadcastJob = scope.launch {
            for (fraction in hostVolumeBroadcastChannel) {
                val peers = _sessionState.value.connectedPeers
                if (_sessionState.value.role == SessionRole.HOST && peers.isNotEmpty()) {
                    val payload = JSONObject().put("volumeFraction", fraction.toDouble()).toString()
                    broadcastEncryptedControlMessage(peers, MessageType.VOLUME_SYNC, payload)
                }
                delay(35L)
            }
        }
    }

    private fun startHostHeartbeatAndSupervisionLoop() {
        heartbeatLoopJob?.cancel()
        heartbeatLoopJob = scope.launch {
            while (isActive && _sessionState.value.role == SessionRole.HOST) {
                delay(2_000L) // §5: 2s heartbeat interval
                val nowNanos = clock.elapsedRealtimeNanos()

                // Check 60-minute automatic HKDF session key rotation (§7.3)
                if (securityManager.checkHourlyKeyRotation()) {
                    val newEpoch = securityManager.getActiveEpoch()
                    val newKeyHex = securityManager.exportCurrentSessionKeyHex()
                    _sessionState.update { it.copy(sessionEpoch = newEpoch) }
                    val rotatePayload = JSONObject().apply {
                        put("newEpoch", newEpoch)
                        put("newSessionKeyHex", newKeyHex)
                    }.toString()
                    val currentPeers = _sessionState.value.connectedPeers
                    coroutineScope {
                        for (peer in currentPeers) {
                            launch {
                                sendMutexFor(peer.deviceId).withLock {
                                    wifiTransport.sendToPeer(
                                        peer.deviceId,
                                        ProtocolMessage(
                                            sessionId = _sessionState.value.sessionId,
                                            epoch = newEpoch,
                                            seq = seqCounter.getAndIncrement(),
                                            senderId = _sessionState.value.localDeviceId,
                                            type = MessageType.KEY_ROTATE,
                                            payloadJson = rotatePayload
                                        )
                                    )
                                }
                            }
                        }
                    }
                }

                // Prune peers whose heartbeat timed out (> 6 seconds) atomically without CAS side effects
                val timedOutPeerIds = mutableListOf<String>()
                var activePeersSnapshot: List<ConnectedPeer> = emptyList()
                var becameReadyAfterTimeout = false
                hostPeersMutex.withLock {
                    val current = _sessionState.value
                    val kept = mutableListOf<ConnectedPeer>()
                    for (peer in current.connectedPeers) {
                        val elapsedMs = (nowNanos - peer.lastHeartbeatNanos) / 1_000_000L
                        if (elapsedMs <= 6_000L) {
                            kept.add(peer)
                        } else {
                            MisuLogger.logError("HEARTBEAT", "Peer ${peer.deviceName} timed out (>6s)")
                            timedOutPeerIds.add(peer.deviceId)
                        }
                    }
                    activePeersSnapshot = kept
                    val shouldTransitionReady = timedOutPeerIds.isNotEmpty() &&
                        current.phase == ProtocolPhase.LOADING &&
                        current.currentTrack != null &&
                        areAllPeersReady(kept)
                    if (shouldTransitionReady) {
                        stateMachine.transitionTo(ProtocolPhase.READY)
                        becameReadyAfterTimeout = true
                    }
                    if (timedOutPeerIds.isNotEmpty()) {
                        _sessionState.update { latest ->
                            latest.copy(
                                connectedPeers = latest.connectedPeers.filterNot { it.deviceId in timedOutPeerIds },
                                phase = if (shouldTransitionReady) ProtocolPhase.READY else latest.phase
                            )
                        }
                    }
                }

                for (deadId in timedOutPeerIds) {
                    wifiTransport.closePeer(deadId)
                    peerInboundChannels.remove(deadId)?.close()
                }
                if (timedOutPeerIds.isNotEmpty()) {
                    broadcastPeerRosterToAllClients()
                }
                if (becameReadyAfterTimeout && pendingAutoPlayFileId == _sessionState.value.currentTrack?.fileId) {
                    pendingAutoPlayFileId = null
                    hostPlaySynchronized(forceStartAnyway = true)
                }

                broadcastEncryptedControlMessage(
                    activePeersSnapshot,
                    MessageType.HEARTBEAT,
                    JSONObject().put("t", nowNanos).toString()
                )
            }
        }
    }

    private fun startHostPositionBroadcastLoop() {
        positionBroadcastJob?.cancel()
        positionBroadcastJob = scope.launch {
            while (isActive && _sessionState.value.role == SessionRole.HOST) {
                delay(5_000L) // §4: Host broadcasts position every 5s
                val state = _sessionState.value
                if (state.isPlaying && state.connectedPeers.isNotEmpty()) {
                    val posMs = activePlayerBridge()?.currentPositionMs() ?: state.playbackPositionMs
                    val hostNanos = clock.elapsedRealtimeNanos()
                    val payload = JSONObject().apply {
                        put("positionMs", posMs)
                        put("hostTimeNanos", hostNanos)
                        put("isPlaying", true)
                        put("hostOutputLatencyMs", state.hardwareOutputLatencyMs + state.manualLatencyOffsetMs)
                    }.toString()

                    broadcastEncryptedControlMessage(state.connectedPeers, MessageType.POSITION, payload)
                }
            }
        }
    }

    private suspend fun sendClientHeartbeatNow(): Result<Unit> {
        val state = _sessionState.value
        val hbPayload = JSONObject().apply {
            put("syncErrorMs", state.syncErrorMs)
            put("clockOffsetMs", state.clockOffsetMs)
            put("minRttMs", state.minRttMs)
            put("downloadPercent", state.clientDownloadPercent)
        }.toString()
        return sendEncryptedControlMessage(
            targetPeerId = "HOST",
            type = MessageType.HEARTBEAT,
            plaintextPayload = hbPayload
        )
    }

    private fun startClientHeartbeatLoop() {
        heartbeatLoopJob?.cancel()
        heartbeatLoopJob = scope.launch {
            var tickCount = 0
            while (isActive && _sessionState.value.role == SessionRole.CLIENT) {
                delay(2_000L)
                tickCount += 2

                val elapsedSinceHostMsgMs = if (lastHostMessageReceivedNanos > 0L) {
                    (clock.elapsedRealtimeNanos() - lastHostMessageReceivedNanos) / 1_000_000L
                } else {
                    0L
                }
                if (lastHostMessageReceivedNanos > 0L && elapsedSinceHostMsgMs > 6_000L) {
                    MisuLogger.logError("HEARTBEAT", "Host heartbeat timed out (>6s), triggering reconnect")
                    wifiTransport.closeClientSocketForReconnect()
                    if (clientApprovedForReconnect && reconnectJob?.isActive != true) {
                        triggerClientAutoReconnectWithBackoff()
                    }
                    break
                }

                val sendRes = sendClientHeartbeatNow()
                if (sendRes.isFailure) {
                    MisuLogger.logError("HEARTBEAT", "Failed to send heartbeat to Host (${sendRes.exceptionOrNull()?.message})")
                    wifiTransport.closeClientSocketForReconnect()
                    if (clientApprovedForReconnect && reconnectJob?.isActive != true) {
                        triggerClientAutoReconnectWithBackoff()
                    }
                    break
                }

                // §4: Re-sync clock every 30s without cancelling any active manual/burst sync
                if (clientClockSyncJob?.isActive != true &&
                    !_sessionState.value.isSyncingClock &&
                    (tickCount % 30 == 0 || clockSyncEngine.needsPeriodicResync())
                ) {
                    startClientClockSyncBurst()
                }
            }
        }
    }

    private fun handleSocketDisconnect(peerKey: String) {
        val state = _sessionState.value
        if (state.role == SessionRole.HOST) {
            scope.launch {
                peerInboundChannels.remove(peerKey)?.close()
                var changed = false
                var becameReady = false
                hostPeersMutex.withLock {
                    val beforeSize = _sessionState.value.connectedPeers.size
                    val keptPeers = _sessionState.value.connectedPeers.filterNot { it.deviceId == peerKey }
                    changed = keptPeers.size != beforeSize
                    val shouldTransitionReady = changed &&
                        _sessionState.value.phase == ProtocolPhase.LOADING &&
                        _sessionState.value.currentTrack != null &&
                        areAllPeersReady(keptPeers)
                    if (shouldTransitionReady) {
                        stateMachine.transitionTo(ProtocolPhase.READY)
                        becameReady = true
                    }
                    _sessionState.update { current ->
                        current.copy(
                            connectedPeers = current.connectedPeers.filterNot { it.deviceId == peerKey },
                            pendingApprovals = current.pendingApprovals.filterNot { it.deviceId == peerKey },
                            phase = if (shouldTransitionReady) ProtocolPhase.READY else current.phase
                        )
                    }
                }
                if (changed) {
                    broadcastPeerRosterToAllClients()
                }
                if (becameReady && pendingAutoPlayFileId == _sessionState.value.currentTrack?.fileId) {
                    pendingAutoPlayFileId = null
                    hostPlaySynchronized(forceStartAnyway = true)
                }
            }
        } else if (
            state.role == SessionRole.CLIENT &&
            peerKey == "HOST" &&
            clientApprovedForReconnect &&
            autoReconnectOnSocketDrop
        ) {
            if (reconnectJob?.isActive != true) {
                triggerClientAutoReconnectWithBackoff()
            }
        }
    }

    /**
     * Checks encrypted resume store on startup and automatically attempts PAIR_RESUME if present.
     */
    suspend fun attemptAutoResumeSavedSessionIfPresent(): Boolean {
        if (_sessionState.value.role != SessionRole.NONE) return false
        val saved = resumeStore.loadSession() ?: return false

        securityManager.installClientSessionKey(saved.resumeKeyHex, saved.epoch)
        pendingClientCertPin = saved.certSha256
        lastConnectedHostIp = saved.hostIp
        lastConnectedHostPort = saved.hostPort
        clientApprovedForReconnect = true

        stateMachine.reset()
        stateMachine.syncEpoch(saved.epoch)
        stateMachine.transitionTo(ProtocolPhase.PAIRING)
        onSessionActiveChanged?.invoke(true)

        _sessionState.update {
            it.copy(
                role = SessionRole.CLIENT,
                localDeviceId = saved.deviceId,
                sessionId = saved.hostSessionId,
                sessionEpoch = saved.epoch,
                certSha256 = saved.certSha256,
                connectedHostDeviceId = saved.hostDeviceId,
                connectedHostDeviceName = saved.hostDeviceName,
                phase = ProtocolPhase.PAIRING,
                clientJoinStep = ClientJoinStep.CONNECTING,
                isReconnecting = true,
                reconnectingHostName = saved.hostDeviceName,
                errorMessage = null
            )
        }
        launchClientResumeLoop(saved)
        return true
    }

    private fun triggerClientAutoReconnectWithBackoff() {
        val state = _sessionState.value
        val saved = resumeStore.loadSession() ?: SavedClientSession(
            hostSessionId = state.sessionId,
            hostDeviceId = state.connectedHostDeviceId,
            hostDeviceName = state.connectedHostDeviceName.ifBlank { "Misu Host" },
            hostIp = lastConnectedHostIp,
            hostPort = lastConnectedHostPort,
            certSha256 = pendingClientCertPin.orEmpty(),
            deviceId = state.localDeviceId,
            deviceName = state.localDeviceName,
            resumeKeyHex = securityManager.exportCurrentSessionKeyHex(),
            epoch = securityManager.getActiveEpoch(),
            savedAtEpochMs = clockEpochMsProvider()
        )
        if (saved.certSha256.length != 64 || saved.hostSessionId.isBlank()) {
            MisuLogger.logSecurity(false, "RECONNECT", "Aborted reconnect: missing pinned Host TLS hash or sessionId")
            return
        }
        launchClientResumeLoop(saved)
    }

    private fun launchClientResumeLoop(saved: SavedClientSession) {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            val random = SecureRandom()
            var baseDelayMs = 600L
            val pinnedHash = saved.certSha256
            if (pinnedHash.length != 64) {
                MisuLogger.logSecurity(false, "RECONNECT", "Aborted reconnect: missing pinned Host TLS hash")
                return@launch
            }
            _sessionState.update {
                it.copy(
                    isReconnecting = true,
                    reconnectingHostName = saved.hostDeviceName.ifBlank { "Misu Host" },
                    errorMessage = null
                )
            }

            for (attempt in 1..6) {
                if (!isActive || _sessionState.value.role != SessionRole.CLIENT || !clientApprovedForReconnect) {
                    return@launch
                }
                MisuLogger.logInfo("RECONNECT", "Auto-resume attempt $attempt/6 to ${saved.hostDeviceName}")

                // 1. Try direct saved IP:port first (or updated lastConnectedHostIp:Port)
                val directIp = lastConnectedHostIp.ifBlank { saved.hostIp }
                val directPort = if (lastConnectedHostPort > 0) lastConnectedHostPort else saved.hostPort
                if (directIp.isNotBlank() && directPort > 0) {
                    val directRes = attemptSinglePairResume(saved, directIp, directPort, pinnedHash, random)
                    if (directRes == ResumeAttemptOutcome.SUCCEEDED) {
                        return@launch
                    }
                    if (directRes == ResumeAttemptOutcome.REJECTED_PERMANENTLY) {
                        return@launch
                    }
                }

                // 2. Host IP/port may have changed — discover via NSD matching sessionId tag
                val nsdCandidates = discoverCandidateHostsForResume(saved.hostSessionId)
                for (candidate in nsdCandidates) {
                    if (!isActive || _sessionState.value.role != SessionRole.CLIENT || !clientApprovedForReconnect) {
                        return@launch
                    }
                    val nsdRes = attemptSinglePairResume(saved, candidate.hostIp, candidate.port, pinnedHash, random)
                    if (nsdRes == ResumeAttemptOutcome.SUCCEEDED) {
                        return@launch
                    }
                    if (nsdRes == ResumeAttemptOutcome.REJECTED_PERMANENTLY) {
                        return@launch
                    }
                }

                val jitterMs = random.nextInt(400).toLong()
                val waitMs = baseDelayMs + jitterMs
                delay(waitMs)
                baseDelayMs = (baseDelayMs * 2L).coerceAtMost(8_000L)
            }

            stateMachine.transitionTo(ProtocolPhase.ERROR)
            _sessionState.update {
                it.copy(
                    phase = ProtocolPhase.ERROR,
                    isPlaying = false,
                    isReconnecting = false,
                    reconnectingHostName = "",
                    errorMessage = "Could not reconnect to ${saved.hostDeviceName}"
                )
            }
        }
    }

    private enum class ResumeAttemptOutcome {
        SUCCEEDED,
        RETRYABLE_FAILURE,
        REJECTED_PERMANENTLY
    }

    private suspend fun attemptSinglePairResume(
        saved: SavedClientSession,
        targetIp: String,
        targetPort: Int,
        pinnedHash: String,
        random: SecureRandom
    ): ResumeAttemptOutcome {
        val connectRes = wifiTransport.connectToHost(
            hostIp = targetIp,
            port = targetPort,
            expectedCertSha256 = pinnedHash
        )
        if (connectRes.isFailure) {
            return ResumeAttemptOutcome.RETRYABLE_FAILURE
        }

        lastConnectedHostIp = targetIp
        lastConnectedHostPort = targetPort
        val state = _sessionState.value
        val epoch = securityManager.getActiveEpoch()
        val ts = clockEpochMsProvider()
        val nonceHex = ByteArray(16).also { random.nextBytes(it) }.toHex()
        val challenge = "${saved.hostSessionId}|${saved.deviceId}|$epoch|$ts|$nonceHex"
        val sigHex = securityManager.signReconnectChallenge(challenge)
        val resumePayload = JSONObject().apply {
            put("sessionId", saved.hostSessionId)
            put("deviceName", state.localDeviceName.ifBlank { saved.deviceName })
            put("publicKeyHex", securityManager.localPublicKeyHex)
            put("timestampMs", ts)
            put("nonceHex", nonceHex)
            put("signatureHex", sigHex)
        }.toString()
        val resumeMsg = ProtocolMessage(
            sessionId = saved.hostSessionId,
            epoch = epoch,
            seq = seqCounter.getAndIncrement(),
            senderId = saved.deviceId,
            type = MessageType.PAIR_RESUME,
            payloadJson = resumePayload
        )
        val ackWaiter = CompletableDeferred<Boolean>()
        pendingResumeAckWaiter = ackWaiter
        val sent = wifiTransport.sendToPeer("HOST", resumeMsg)
        if (sent.isFailure) {
            pendingResumeAckWaiter = null
            return ResumeAttemptOutcome.RETRYABLE_FAILURE
        }

        val accepted = withTimeoutOrNull(4_000L) { ackWaiter.await() }
        if (pendingResumeAckWaiter === ackWaiter) {
            pendingResumeAckWaiter = null
        }
        return when (accepted) {
            true -> {
                wifiTransport.setClientActiveHeartbeatTimeout()
                MisuLogger.logInfo("RECONNECT", "Resumed session via PAIR_RESUME at $targetIp:$targetPort")
                ResumeAttemptOutcome.SUCCEEDED
            }
            false -> ResumeAttemptOutcome.REJECTED_PERMANENTLY
            null -> ResumeAttemptOutcome.RETRYABLE_FAILURE
        }
    }

    private suspend fun discoverCandidateHostsForResume(hostSessionId: String): List<DiscoveredHost> {
        val targetTag = WifiNetworkHelper.computeNsdSessionTag(hostSessionId)
        val overrideList = nsdDiscoveredHostsOverrideProvider?.invoke(hostSessionId)
        if (overrideList != null) {
            return sortDiscoveredCandidates(overrideList, hostSessionId, targetTag)
        }
        val discovered = ConcurrentHashMap<String, DiscoveredHost>()
        val exactMatch = CompletableDeferred<DiscoveredHost?>()
        wifiHelper.startNsdDiscovery(scope) { host ->
            discovered["${host.hostIp}:${host.port}"] = host
            if (host.reachable && (
                    (targetTag.isNotBlank() && host.sessionTag == targetTag) ||
                        host.rotatingNsdId == hostSessionId
                    )
            ) {
                exactMatch.complete(host)
            }
        }
        try {
            withTimeoutOrNull(3_000L) { exactMatch.await() }
        } finally {
            wifiHelper.stopNsdDiscovery()
        }
        return sortDiscoveredCandidates(discovered.values.toList(), hostSessionId, targetTag)
    }

    private fun sortDiscoveredCandidates(
        hosts: List<DiscoveredHost>,
        hostSessionId: String,
        targetTag: String
    ): List<DiscoveredHost> {
        return hosts
            .filter { host ->
                host.reachable && (
                    host.sessionTag.isBlank() ||
                        (targetTag.isNotBlank() && host.sessionTag == targetTag) ||
                        host.rotatingNsdId == hostSessionId
                    )
            }
            .sortedByDescending { host ->
                when {
                    targetTag.isNotBlank() && host.sessionTag == targetTag -> 2
                    host.rotatingNsdId == hostSessionId -> 2
                    else -> 1
                }
            }
    }

    private fun startPlayerPositionPoller() {
        playerPositionPollJob?.cancel()
        playerPositionPollJob = scope.launch(Dispatchers.Main) {
            while (isActive) {
                val bridge = activePlayerBridge()
                if (bridge != null && bridge.isPlaying()) {
                    val pos = bridge.currentPositionMs().coerceAtLeast(0L)
                    val dur = bridge.durationMs().takeIf { it > 0L }
                        ?: _sessionState.value.trackDurationMs
                    _sessionState.update {
                        it.copy(
                            playbackPositionMs = pos,
                            trackDurationMs = dur
                        )
                    }
                }
                delay(200L)
            }
        }
    }

    /**
     * Session Teardown (§7.7):
     * Zeroes all keys, stops servers/discovery, deletes downloaded audio cache, stops playback,
     * deletes saved client resume data, and releases locks.
     */
    fun endOrLeaveSession(finalErrorMessage: String? = null) {
        scope.launch {
            teardownSessionInternal(finalErrorMessage = finalErrorMessage)
        }
    }

    private fun cancelActiveSessionJobsAndClearSecrets() {
        hostStartJob?.cancel()
        clientJoinJob?.cancel()
        clientLoadJob?.cancel()
        clientClockSyncJob?.cancel()
        manualSyncJob?.cancel()
        qrCountdownJob?.cancel()
        heartbeatLoopJob?.cancel()
        positionBroadcastJob?.cancel()
        hostVolumeBroadcastJob?.cancel()
        readyTimeoutJob?.cancel()
        reconnectJob?.cancel()
        scheduledPlayJob?.cancel()
        exoPlayerReadyWaiter?.cancel()
        exoPlayerReadyWaiter = null
        pendingManualSyncBurst?.cancel()
        pendingManualSyncBurst = null
        pendingPositionSyncAck?.cancel()
        pendingPositionSyncAck = null
        pendingResumeAckWaiter?.cancel()
        pendingResumeAckWaiter = null
        pendingAutoPlayFileId = null

        clientApprovedForReconnect = false
        activeSrpClient = null
        pendingClientPin = ""
        pendingClientQrSecretHex = ""
        pendingClientCertPin = null
        lastConnectedHostIp = ""
        lastConnectedHostPort = 0
        pendingPings.clear()
        pendingClientNames.clear()
        pendingClientPublicKeys.clear()
        peerInboundChannels.values.forEach { it.close() }
        peerInboundChannels.clear()
        driftController.reset()
    }

    private suspend fun teardownSessionInternal(finalErrorMessage: String? = null) {
        val currentState = _sessionState.value
        if (currentState.role == SessionRole.HOST && currentState.connectedPeers.isNotEmpty()) {
            withTimeoutOrNull(800L) {
                broadcastEncryptedControlMessage(
                    currentState.connectedPeers,
                    MessageType.SESSION_ENDED,
                    JSONObject().put("reason", "Host ended the session").toString()
                )
            }
        }

        cancelActiveSessionJobsAndClearSecrets()
        resumeStore.clearSession()

        activePlayerBridge()?.stopAndClear()

        withContext(Dispatchers.IO + NonCancellable) {
            wifiHelper.stopNsdAdvertising()
            wifiHelper.stopNsdDiscovery()
            wifiTransport.stop()
            securityManager.wipeAllSessionKeys()
            trackRepository.deleteSessionAudioCache()
        }
        clockSyncEngine.clear()
        stateMachine.reset()
        onSessionActiveChanged?.invoke(false)

        _sessionState.update { state ->
            SessionState(
                localDeviceId = state.localDeviceId,
                localDeviceName = state.localDeviceName,
                wifiIpAddress = resolveWifiIp(),
                syncedVolumeFraction = volumeBridge.readStreamMusicFraction(),
                manualLatencyOffsetMs = state.manualLatencyOffsetMs,
                hardwareOutputLatencyMs = state.hardwareOutputLatencyMs,
                batteryExemptionGranted = isIgnoringBatteryOptimizations(),
                errorMessage = finalErrorMessage
            )
        }
    }

    fun releaseOnDestroy() {
        playerPositionPollJob?.cancel()
        cancelActiveSessionJobsAndClearSecrets()
        securityManager.wipeAllSessionKeys()
        clockSyncEngine.clear()
        stateMachine.reset()
        CoroutineScope(Dispatchers.IO).launch {
            wifiHelper.stopNsdAdvertising()
            wifiHelper.stopNsdDiscovery()
            wifiTransport.stop()
            trackRepository.deleteSessionAudioCache()
        }
    }
}

/**
 * Single ExoPlayer Media3 Foreground Service (§8):
 * - Extends MediaSessionService (androidx.media3.session.MediaSessionService)
 * - Holds the single ExoPlayer instance and single MediaSession
 * - Acquires WIFI_MODE_FULL_LOW_LATENCY WifiLock and PARTIAL_WAKE_LOCK while a session is active
 * - Handles AudioFocus, Headphone Unplug (setHandleAudioBecomingNoisy(true)), phone calls,
 *   and ForegroundServiceStartNotAllowedException on Android 14+.
 */
@OptIn(UnstableApi::class)
class MisuPlaybackService : MediaSessionService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var exoPlayer: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private var sessionPendingIntent: PendingIntent? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var isSessionActive: Boolean = false
    @Volatile
    private var isForegroundActive: Boolean = false

    lateinit var orchestrator: MisuSessionOrchestrator
        private set

    inner class LocalBinder : Binder() {
        fun getService(): MisuPlaybackService = this@MisuPlaybackService
    }

    private val localBinder = LocalBinder()

    override fun onBind(intent: Intent?): IBinder? {
        if (intent?.action == ACTION_LOCAL_BIND) {
            return localBinder
        }
        return super.onBind(intent)
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(audioAttrs, true) // true = automatic AudioFocus & phone call duck/pause handling
            .setHandleAudioBecomingNoisy(true) // true = automatic pause on headphone unplug
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        exoPlayer = player

        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        sessionPendingIntent = pendingIntent

        orchestrator = MisuSessionOrchestrator(
            context = applicationContext,
            scope = serviceScope,
            exoPlayerProvider = { exoPlayer }
        )
        orchestrator.attachPlayerListener(player)

        val sessionPlayer = object : ForwardingPlayer(player) {
            override fun play() {
                when (orchestrator.sessionState.value.role) {
                    SessionRole.HOST -> orchestrator.hostPlaySynchronized(forceStartAnyway = true)
                    SessionRole.CLIENT -> Unit // Clients follow Host timing
                    SessionRole.NONE -> super.play()
                }
            }

            override fun pause() {
                when (orchestrator.sessionState.value.role) {
                    SessionRole.HOST -> orchestrator.hostPauseSynchronized()
                    SessionRole.CLIENT -> Unit
                    SessionRole.NONE -> super.pause()
                }
            }

            override fun setPlayWhenReady(playWhenReady: Boolean) {
                when (orchestrator.sessionState.value.role) {
                    SessionRole.HOST -> {
                        if (playWhenReady) {
                            orchestrator.hostPlaySynchronized(forceStartAnyway = true)
                        } else {
                            orchestrator.hostPauseSynchronized()
                        }
                    }
                    SessionRole.CLIENT -> Unit
                    SessionRole.NONE -> super.setPlayWhenReady(playWhenReady)
                }
            }

            override fun seekTo(positionMs: Long) {
                when (orchestrator.sessionState.value.role) {
                    SessionRole.HOST -> orchestrator.hostSeekSynchronized(positionMs)
                    SessionRole.CLIENT -> Unit
                    SessionRole.NONE -> super.seekTo(positionMs)
                }
            }

            override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
                when (orchestrator.sessionState.value.role) {
                    SessionRole.HOST -> orchestrator.hostSeekSynchronized(positionMs)
                    SessionRole.CLIENT -> Unit
                    SessionRole.NONE -> super.seekTo(mediaItemIndex, positionMs)
                }
            }

            override fun seekToNext() {
                when (orchestrator.sessionState.value.role) {
                    SessionRole.HOST -> orchestrator.hostSkipNext()
                    SessionRole.CLIENT -> Unit
                    SessionRole.NONE -> super.seekToNext()
                }
            }

            override fun seekToPrevious() {
                when (orchestrator.sessionState.value.role) {
                    SessionRole.HOST -> orchestrator.hostSkipPreviousOrRestart()
                    SessionRole.CLIENT -> Unit
                    SessionRole.NONE -> super.seekToPrevious()
                }
            }

            override fun setRepeatMode(repeatMode: Int) {
                when (orchestrator.sessionState.value.role) {
                    SessionRole.HOST -> {
                        val mapped = when (repeatMode) {
                            Player.REPEAT_MODE_ONE -> RepeatMode.REPEAT_ONE
                            Player.REPEAT_MODE_ALL -> RepeatMode.REPEAT_ALL
                            else -> RepeatMode.OFF
                        }
                        orchestrator.hostSetRepeatMode(mapped)
                    }
                    SessionRole.CLIENT -> Unit
                    SessionRole.NONE -> {
                        val mapped = when (repeatMode) {
                            Player.REPEAT_MODE_ONE -> RepeatMode.REPEAT_ONE
                            Player.REPEAT_MODE_ALL -> RepeatMode.REPEAT_ALL
                            else -> RepeatMode.OFF
                        }
                        orchestrator.hostSetRepeatMode(mapped)
                    }
                }
            }
        }

        mediaSession = MediaSession.Builder(this, sessionPlayer)
            .setSessionActivity(pendingIntent)
            .build()

        orchestrator.onSessionActiveChanged = { active ->
            isSessionActive = active
            if (active) {
                acquireSessionLocks()
                if (!isForegroundActive) {
                    promoteToForegroundSafely()
                } else {
                    updateForegroundNotification()
                }
            } else {
                releaseSessionLocks()
                isForegroundActive = false
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            }
        }
        if (orchestrator.sessionState.value.role != SessionRole.NONE) {
            orchestrator.onSessionActiveChanged?.invoke(true)
        }

        serviceScope.launch {
            orchestrator.sessionState
                .map { state ->
                    Triple(
                        state.role,
                        state.phase,
                        "${state.currentTrack?.title.orEmpty()}|${state.connectedPeers.size}|${state.isPlaying}"
                    )
                }
                .distinctUntilChanged()
                .collect {
                    if (isSessionActive && isForegroundActive) {
                        updateForegroundNotification()
                    }
                }
        }

        sharedOrchestratorFlow.value = orchestrator
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (isSessionActive && !isForegroundActive) {
            promoteToForegroundSafely()
        }
        return START_NOT_STICKY
    }

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        if (isSessionActive) {
            if (!isForegroundActive) {
                promoteToForegroundSafely()
            } else {
                updateForegroundNotification()
            }
            return
        }
        super.onUpdateNotification(session, startInForegroundRequired)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val state = if (::orchestrator.isInitialized) orchestrator.sessionState.value else null
        val activelyPlaying = exoPlayer?.playWhenReady == true || state?.isPlaying == true
        if (!isSessionActive || !activelyPlaying) {
            if (::orchestrator.isInitialized && isSessionActive) {
                isSessionActive = false
                isForegroundActive = false
                orchestrator.releaseOnDestroy()
            }
            releaseSessionLocks()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            super.onTaskRemoved(rootIntent)
        }
    }

    fun getLockStatus(): Pair<Boolean, Boolean> {
        return (wifiLock?.isHeld == true) to (wakeLock?.isHeld == true)
    }

    @Suppress("DEPRECATION")
    private fun acquireSessionLocks() {
        runCatching {
            if (wifiLock?.isHeld != true) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "MisuPlayer:SessionWifiLock")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
        runCatching {
            if (wakeLock?.isHeld != true) {
                val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MisuPlayer:SessionWakeLock")?.apply {
                    setReferenceCounted(false)
                    acquire(4 * 60 * 60 * 1000L)
                }
            }
        }
        if (::orchestrator.isInitialized) {
            orchestrator.refreshSystemStatus(
                wifiLockHeld = wifiLock?.isHeld == true,
                wakeLockHeld = wakeLock?.isHeld == true
            )
        }
    }

    private fun releaseSessionLocks() {
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        if (::orchestrator.isInitialized) {
            orchestrator.refreshSystemStatus(wifiLockHeld = false, wakeLockHeld = false)
        }
    }

    private fun buildSessionNotification(): Notification {
        val state = if (::orchestrator.isInitialized) orchestrator.sessionState.value else SessionState()
        val trackTitle = state.currentTrack?.title
        val title = when {
            !trackTitle.isNullOrBlank() -> trackTitle
            state.role == SessionRole.HOST -> "${getString(R.string.app_name)} • ${getString(R.string.host_title)}"
            state.role == SessionRole.CLIENT -> "${getString(R.string.app_name)} • ${getString(R.string.join_title)}"
            else -> getString(R.string.app_name)
        }
        val contentText = when {
            state.role == SessionRole.HOST && state.isPlaying ->
                "Playing in sync (${state.connectedPeers.size + 1} devices)"
            state.role == SessionRole.HOST ->
                "Hosting closed session (${state.connectedPeers.size} peers)"
            state.role == SessionRole.CLIENT && state.isPlaying ->
                "Synchronized playback active"
            state.role == SessionRole.CLIENT ->
                "Connected to Host (${state.phase.name})"
            else -> getString(R.string.notification_channel_desc)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_music)
            .setContentTitle(title)
            .setContentText(contentText)
            .setContentIntent(sessionPendingIntent)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateForegroundNotification() {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.notify(NOTIFICATION_ID, buildSessionNotification())
        }.onFailure { e ->
            MisuLogger.logError("FGS", "Failed to update notification: ${e.message}")
        }
    }

    private fun promoteToForegroundSafely() {
        try {
            val serviceIntent = Intent(this, MisuPlaybackService::class.java)
            runCatching { ContextCompat.startForegroundService(this, serviceIntent) }
                .onFailure {
                    runCatching { startService(serviceIntent) }
                }

            val notification = buildSessionNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForegroundActive = true
        } catch (e: Exception) {
            isForegroundActive = false
            // Safely handles ForegroundServiceStartNotAllowedException on Android 14+ (§8)
            MisuLogger.logError("FGS", "Foreground start deferred: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        isSessionActive = false
        isForegroundActive = false
        releaseSessionLocks()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        if (::orchestrator.isInitialized) {
            orchestrator.releaseOnDestroy()
        }
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        exoPlayer = null
        sharedOrchestratorFlow.value = null
        instance = null
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_LOCAL_BIND = "com.example.misu.ACTION_LOCAL_BIND"
        const val CHANNEL_ID = "misu_playback"
        const val NOTIFICATION_ID = 4401

        @Volatile
        var instance: MisuPlaybackService? = null
            private set

        val sharedOrchestratorFlow = MutableStateFlow<MisuSessionOrchestrator?>(null)
    }
}
