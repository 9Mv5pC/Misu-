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
import com.example.misu.coresecurity.ClosedSessionSecurityManager
import com.example.misu.coresecurity.toHex
import com.example.misu.coresync.ClockSyncEngine
import com.example.misu.coresync.DriftController
import com.example.misu.coresync.MisuProtocolStateMachine
import com.example.misu.coresync.PingSample
import com.example.misu.coresync.SystemMonotonicClock
import com.example.misu.data.AudioTrackRepository
import com.example.misu.data.SettingsRepository
import com.example.misu.model.ClientJoinStep
import com.example.misu.model.ConnectedPeer
import com.example.misu.model.MessageType
import com.example.misu.model.PairingRequest
import com.example.misu.model.ProtocolMessage
import com.example.misu.model.ProtocolPhase
import com.example.misu.model.QrPairingPayload
import com.example.misu.model.SessionRole
import com.example.misu.model.SessionState
import com.example.misu.model.TrackMetadata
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.bouncycastle.crypto.agreement.srp.SRP6Client
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Single Source of Truth Orchestrator & Single ExoPlayer Manager (§2, §3, §4, §5, §6, §7, §8).
 * Contains ZERO mock/fake/dummy timers, peers, or tracks. Every state transition and metric
 * comes from the real ExoPlayer, real TLS 1.3 sockets, real SAF files, and real monotonic clock.
 */
class MisuSessionOrchestrator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val exoPlayerProvider: () -> ExoPlayer?
) {
    val securityManager = ClosedSessionSecurityManager()
    val clockSyncEngine = ClockSyncEngine(SystemMonotonicClock, maxWindowSize = 15)
    val driftController = DriftController()
    val stateMachine = MisuProtocolStateMachine()
    val trackRepository = AudioTrackRepository(context)
    val settingsRepository = SettingsRepository(context)
    val wifiHelper = WifiNetworkHelper(context)
    val wifiTransport = WifiTransport(securityManager, trackRepository, scope) {
        wifiHelper.findWifiNetwork()
    }

    private val seqCounter = AtomicLong(1L)
    private val pendingPings = ConcurrentHashMap<Long, Long>() // pingSeq -> t0ClientSendNanos
    private val pendingClientNames = ConcurrentHashMap<String, String>()
    private val pendingClientPublicKeys = ConcurrentHashMap<String, String>()

    private var activeSrpClient: SRP6Client? = null
    private var pendingClientPin: String = ""
    private var pendingClientQrSecretHex: String = ""
    private var pendingClientCertPin: String? = null
    private var lastConnectedHostIp: String = ""
    private var lastConnectedHostPort: Int = 0
    private var clientApprovedForReconnect: Boolean = false
    private var lastHostMessageReceivedNanos: Long = 0L

    private var hostStartJob: Job? = null
    private var clientJoinJob: Job? = null
    private var clientLoadJob: Job? = null
    private var clientClockSyncJob: Job? = null
    private var qrCountdownJob: Job? = null
    private var heartbeatLoopJob: Job? = null
    private var positionBroadcastJob: Job? = null
    private var playerPositionPollJob: Job? = null
    private var readyTimeoutJob: Job? = null
    private var reconnectJob: Job? = null
    private var scheduledPlayJob: Job? = null
    private var exoPlayerReadyWaiter: CompletableDeferred<Boolean>? = null

    private val _sessionState = MutableStateFlow(
        SessionState(
            localDeviceId = "dev-" + UUID.randomUUID().toString().replace("-", "").take(10),
            localDeviceName = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase(Locale.ROOT) }} ${Build.MODEL}",
            wifiIpAddress = wifiHelper.resolveWifiInterfaceIpv4(),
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
            wifiTransport.incomingMessages.collect { (peerKey, msg) ->
                try {
                    handleIncomingMessage(peerKey, msg)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    MisuLogger.logError("PROTOCOL", "Ignored malformed/error message ${msg.type}: ${e.message}")
                }
            }
        }
        scope.launch {
            wifiTransport.peerDisconnected.collect { peerKey ->
                handleSocketDisconnect(peerKey)
            }
        }
        startPlayerPositionPoller()
    }

    fun attachPlayerListener(player: ExoPlayer) {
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
                        player.pause()
                        player.seekTo(0L)
                        _sessionState.update {
                            it.copy(isPlaying = false, playbackPositionMs = 0L)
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
                wifiIpAddress = wifiHelper.resolveWifiInterfaceIpv4(),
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
            clientApprovedForReconnect = false
            pendingClientPin = ""
            pendingClientQrSecretHex = ""
            pendingClientCertPin = null
            activeSrpClient = null
            pendingPings.clear()
            driftController.reset()
            wifiHelper.stopNsdDiscovery()

            val wifiIp = wifiHelper.resolveWifiInterfaceIpv4()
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

            wifiHelper.startNsdAdvertising(rotatingNsd, boundPort)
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
                    errorMessage = null
                )
            }

            startQrExpiryCountdown()
            startHostHeartbeatAndSupervisionLoop()
            startHostPositionBroadcastLoop()
        }
    }

    /**
     * Refreshes the Host's single-use 3-minute QR code and generates a fresh 6-digit SRP-6a PIN.
     * If the Wi-Fi / Hotspot interface IP changed or the server was not yet bound, re-binds the server.
     * Otherwise keeps the active TLS certificate and connected peers' AEAD keys intact.
     */
    fun refreshHostQrAndPin() {
        val current = _sessionState.value
        val latestWifiIp = wifiHelper.resolveWifiInterfaceIpv4()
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

            val track = importResult.getOrThrow()
            val preparedOk = prepareTrackInExoPlayerAndWait(track)
            if (!preparedOk) {
                stateMachine.transitionTo(ProtocolPhase.ERROR)
                _sessionState.update {
                    it.copy(
                        phase = ProtocolPhase.ERROR,
                        errorMessage = "ExoPlayer could not prepare selected audio file"
                    )
                }
                return@launch
            }

            val queue = (_sessionState.value.trackQueue + track).distinctBy { it.fileId }
            val index = queue.indexOfFirst { it.fileId == track.fileId }.coerceAtLeast(0)
            val hasPeers = _sessionState.value.connectedPeers.isNotEmpty()

            stateMachine.transitionTo(if (hasPeers) ProtocolPhase.LOADING else ProtocolPhase.READY)
            _sessionState.update { state ->
                state.copy(
                    currentTrack = track,
                    trackQueue = queue,
                    currentQueueIndex = index,
                    trackDurationMs = track.durationMs,
                    playbackPositionMs = 0L,
                    isPlaying = false,
                    phase = if (hasPeers) ProtocolPhase.LOADING else ProtocolPhase.READY,
                    readyWaitTimedOut = false,
                    connectedPeers = state.connectedPeers.map { peer ->
                        peer.copy(
                            phase = ProtocolPhase.LOADING,
                            downloadProgressPercent = 0,
                            bytesDownloaded = 0L,
                            sha256Verified = false,
                            codecVerified = false
                        )
                    }
                )
            }

            if (hasPeers) {
                broadcastLoadToAllApprovedPeers(track)
                startReadyWaitTimeoutTimer()
            }
        }
    }

    private suspend fun broadcastLoadToAllApprovedPeers(track: TrackMetadata) {
        val state = _sessionState.value
        for (peer in state.connectedPeers) {
            sendLoadToPeer(peer.deviceId, track)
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
            val notAllReady = _sessionState.value.connectedPeers.any { it.phase != ProtocolPhase.READY }
            if (notAllReady) {
                _sessionState.update { it.copy(readyWaitTimedOut = true) }
            }
        }
    }

    /**
     * Host approves a pending join request after confirming the 4-digit SAS code.
     */
    fun approveJoinRequest(request: PairingRequest) {
        scope.launch {
            val state = _sessionState.value
            if (state.connectedPeers.size >= state.maxConnectedDevices) {
                rejectJoinRequest(request)
                return@launch
            }

            securityManager.approveDevice(request.deviceId, request.publicKeyHex)
            val peer = ConnectedPeer(
                deviceId = request.deviceId,
                deviceName = request.deviceName,
                phase = if (state.currentTrack != null) ProtocolPhase.LOADING else ProtocolPhase.PAIRING,
                sasCode = request.sasCode,
                publicKeyHex = request.publicKeyHex,
                lastHeartbeatNanos = SystemMonotonicClock.elapsedRealtimeNanos()
            )

            _sessionState.update { current ->
                current.copy(
                    pendingApprovals = current.pendingApprovals.filterNot { it.deviceId == request.deviceId },
                    connectedPeers = current.connectedPeers.filterNot { it.deviceId == request.deviceId } + peer
                )
            }

            // Send PAIR_APPROVED over the already-authenticated TLS 1.3 socket with the current AEAD session key
            val approvedJson = JSONObject().apply {
                put("sessionId", state.sessionId)
                put("epoch", securityManager.getActiveEpoch())
                put("sessionKeyHex", securityManager.exportCurrentSessionKeyHex())
                put("certSha256", securityManager.tlsCertSha256)
            }.toString()

            val msg = ProtocolMessage(
                sessionId = state.sessionId,
                epoch = securityManager.getActiveEpoch(),
                seq = seqCounter.getAndIncrement(),
                senderId = state.localDeviceId,
                type = MessageType.PAIR_APPROVED,
                payloadJson = approvedJson
            )
            wifiTransport.sendToPeer(request.deviceId, msg)
            wifiTransport.promotePeerToActiveHeartbeatTimeout(request.deviceId)

            // Late-joiner / active track handling: send LOAD now; READY handler syncs playback position once downloaded
            val track = _sessionState.value.currentTrack
            if (track != null) {
                sendLoadToPeer(request.deviceId, track)
                startReadyWaitTimeoutTimer()
            }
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

            val newEpoch = securityManager.kickDeviceAndRotateSessionKey(deviceId)
            stateMachine.rotateEpoch()
            val newKeyHex = securityManager.exportCurrentSessionKeyHex()

            _sessionState.update { current ->
                current.copy(
                    sessionEpoch = newEpoch,
                    connectedPeers = current.connectedPeers.filterNot { it.deviceId == deviceId }
                )
            }

            // Broadcast new rotated session key to remaining allowlisted peers over their TLS 1.3 sockets
            val rotatePayload = JSONObject().apply {
                put("newEpoch", newEpoch)
                put("newSessionKeyHex", newKeyHex)
            }.toString()

            for (remaining in _sessionState.value.connectedPeers) {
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

    /**
     * Checks whether the Host can start playback:
     * Enabled when a track is loaded and all approved peers are READY (or timeout elapsed and startAnyway is used).
     */
    fun canHostStartPlayback(forceStartAnyway: Boolean = false): Boolean {
        val state = _sessionState.value
        if (state.currentTrack == null) return false
        if (state.connectedPeers.isEmpty()) return true
        val allPeersReady = state.connectedPeers.all {
            it.phase == ProtocolPhase.READY || it.phase == ProtocolPhase.PLAYING || it.phase == ProtocolPhase.PAUSED
        }
        return allPeersReady || (forceStartAnyway && state.readyWaitTimedOut)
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
            val player = exoPlayerProvider() ?: return@launch
            val rawPosMs = withContext(Dispatchers.Main) {
                val atEnd = player.playbackState == Player.STATE_ENDED ||
                    (state.trackDurationMs > 0L && player.currentPosition >= state.trackDurationMs - 200L)
                if (atEnd) {
                    player.seekTo(0L)
                    0L
                } else {
                    player.currentPosition.coerceAtLeast(0L)
                }
            }
            val posMs = rawPosMs
            val localLatencyNanos = (state.hardwareOutputLatencyMs + state.manualLatencyOffsetMs)
                .coerceAtLeast(0) * 1_000_000L
            val leadNanos = if (state.connectedPeers.isEmpty()) {
                maxOf(50_000_000L, localLatencyNanos + 30_000_000L)
            } else {
                maxOf(450_000_000L, localLatencyNanos + 200_000_000L)
            }
            val startAtHostNanos = SystemMonotonicClock.elapsedRealtimeNanos() + leadNanos

            val payload = JSONObject().apply {
                put("startAtHostTimeNanos", startAtHostNanos)
                put("positionMs", posMs)
            }.toString()

            for (peer in state.connectedPeers) {
                sendEncryptedControlMessage(
                    targetPeerId = peer.deviceId,
                    type = MessageType.PLAY,
                    plaintextPayload = payload
                )
            }

            stateMachine.transitionTo(ProtocolPhase.PLAYING)
            _sessionState.update {
                it.copy(
                    phase = ProtocolPhase.PLAYING,
                    connectedPeers = it.connectedPeers.map { p -> p.copy(phase = ProtocolPhase.PLAYING) }
                )
            }

            scheduleExactLocalPlay(
                targetLocalMonotonicNanos = startAtHostNanos -
                    ((state.hardwareOutputLatencyMs + state.manualLatencyOffsetMs) * 1_000_000L),
                positionMs = posMs
            )
        }
    }

    private suspend fun hostHandleTrackEnded() {
        val state = _sessionState.value
        if (state.role != SessionRole.HOST) return
        scheduledPlayJob?.cancel()
        withContext(Dispatchers.Main) {
            exoPlayerProvider()?.let { player ->
                player.pause()
                player.seekTo(0L)
            }
        }
        val payload = JSONObject().apply {
            put("positionMs", 0L)
            put("hostTimeNanos", SystemMonotonicClock.elapsedRealtimeNanos())
        }.toString()
        for (peer in state.connectedPeers) {
            sendEncryptedControlMessage(
                targetPeerId = peer.deviceId,
                type = MessageType.PAUSE,
                plaintextPayload = payload
            )
        }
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
    }

    fun hostPauseSynchronized() {
        val state = _sessionState.value
        if (state.role == SessionRole.CLIENT) return

        scope.launch {
            scheduledPlayJob?.cancel()
            val player = exoPlayerProvider()
            player?.pause()
            val posMs = player?.currentPosition?.coerceAtLeast(0L) ?: state.playbackPositionMs

            val payload = JSONObject().apply {
                put("positionMs", posMs)
                put("hostTimeNanos", SystemMonotonicClock.elapsedRealtimeNanos())
            }.toString()

            for (peer in state.connectedPeers) {
                sendEncryptedControlMessage(
                    targetPeerId = peer.deviceId,
                    type = MessageType.PAUSE,
                    plaintextPayload = payload
                )
            }

            stateMachine.transitionTo(ProtocolPhase.PAUSED)
            _sessionState.update {
                it.copy(
                    phase = ProtocolPhase.PAUSED,
                    isPlaying = false,
                    playbackPositionMs = posMs,
                    connectedPeers = it.connectedPeers.map { p -> p.copy(phase = ProtocolPhase.PAUSED) }
                )
            }
        }
    }

    fun hostSeekSynchronized(targetPositionMs: Long) {
        val state = _sessionState.value
        if (state.role == SessionRole.CLIENT) return

        scope.launch {
            val player = exoPlayerProvider()
            val clamped = targetPositionMs.coerceIn(0L, state.trackDurationMs.coerceAtLeast(1L))
            player?.seekTo(clamped)
            _sessionState.update { it.copy(playbackPositionMs = clamped) }

            val payload = JSONObject().apply {
                put("positionMs", clamped)
                put("hostTimeNanos", SystemMonotonicClock.elapsedRealtimeNanos())
            }.toString()

            for (peer in state.connectedPeers) {
                sendEncryptedControlMessage(
                    targetPeerId = peer.deviceId,
                    type = MessageType.SEEK,
                    plaintextPayload = payload
                )
            }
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

    private fun switchQueueTrack(track: TrackMetadata, newIndex: Int) {
        scope.launch {
            scheduledPlayJob?.cancel()
            driftController.reset()
            stateMachine.transitionTo(ProtocolPhase.LOADING)
            prepareTrackInExoPlayerAndWait(track)
            val hasPeers = _sessionState.value.connectedPeers.isNotEmpty()
            stateMachine.transitionTo(if (hasPeers) ProtocolPhase.LOADING else ProtocolPhase.READY)
            _sessionState.update { state ->
                state.copy(
                    currentTrack = track,
                    currentQueueIndex = newIndex,
                    trackDurationMs = track.durationMs,
                    playbackPositionMs = 0L,
                    playbackSpeed = 1.00f,
                    syncErrorMs = 0.0,
                    isPlaying = false,
                    phase = if (hasPeers) ProtocolPhase.LOADING else ProtocolPhase.READY,
                    readyWaitTimedOut = false,
                    connectedPeers = state.connectedPeers.map { peer ->
                        peer.copy(
                            phase = ProtocolPhase.LOADING,
                            downloadProgressPercent = 0,
                            bytesDownloaded = 0L,
                            sha256Verified = false,
                            codecVerified = false
                        )
                    }
                )
            }
            if (hasPeers) {
                broadcastLoadToAllApprovedPeers(track)
                startReadyWaitTimeoutTimer()
            }
        }
    }

    // =========================================================================
    // CLIENT FLOW
    // =========================================================================

    fun startClientNsdDiscovery() {
        val localWifiIp = wifiHelper.resolveWifiInterfaceIpv4()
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
            val now = System.currentTimeMillis()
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
                    localWifiIp = wifiHelper.resolveWifiInterfaceIpv4(),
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
                    localWifiIp = wifiHelper.resolveWifiInterfaceIpv4(),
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

    private suspend fun handleIncomingMessage(peerKey: String, msg: ProtocolMessage) {
        if (msg.protocolVersion != ProtocolMessage.PROTOCOL_VERSION) {
            MisuLogger.logSecurity(false, "PROTOCOL_VER", "Unsupported version ${msg.protocolVersion}")
            return
        }

        val currentRole = _sessionState.value.role
        if (currentRole == SessionRole.HOST) {
            handleHostIncomingMessage(peerKey, msg)
        } else if (currentRole == SessionRole.CLIENT) {
            lastHostMessageReceivedNanos = SystemMonotonicClock.elapsedRealtimeNanos()
            handleClientIncomingMessage(msg)
        }
    }

    private suspend fun handleHostIncomingMessage(clientDeviceId: String, msg: ProtocolMessage) {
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
                    requestedAtEpochMs = System.currentTimeMillis()
                )
                _sessionState.update { current ->
                    current.copy(
                        qrPayload = securityManager.getActiveQrPayload(),
                        pendingApprovals = current.pendingApprovals.filterNot { it.deviceId == clientDeviceId } + request
                    )
                }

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
                    requestedAtEpochMs = System.currentTimeMillis()
                )
                _sessionState.update { current ->
                    current.copy(
                        pendingApprovals = current.pendingApprovals.filterNot { it.deviceId == clientDeviceId } + request
                    )
                }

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

            MessageType.PAIR_RESUME -> {
                if (!securityManager.isDeviceAllowlisted(clientDeviceId)) {
                    sendPlainErrorAndClose(clientDeviceId, "Device not allowlisted")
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
                val nowNanos = SystemMonotonicClock.elapsedRealtimeNanos()
                _sessionState.update { current ->
                    val existing = current.connectedPeers.find { it.deviceId == clientDeviceId }
                    val updatedPeer = existing?.copy(lastHeartbeatNanos = nowNanos) ?: ConnectedPeer(
                        deviceId = clientDeviceId,
                        deviceName = deviceName,
                        phase = if (current.currentTrack != null) current.phase else ProtocolPhase.PAIRING,
                        sasCode = sas,
                        publicKeyHex = pubKeyHex,
                        lastHeartbeatNanos = nowNanos
                    )
                    current.copy(
                        connectedPeers = current.connectedPeers.filterNot { it.deviceId == clientDeviceId } + updatedPeer
                    )
                }
                MisuLogger.logSecurity(true, "PAIR_RESUME", "Resumed authenticated session for $clientDeviceId")
                val track = _sessionState.value.currentTrack
                if (track != null) {
                    sendLoadToPeer(clientDeviceId, track)
                }
            }

            MessageType.SYNC_PING -> {
                if (!securityManager.isDeviceAllowlisted(clientDeviceId)) return
                val t1HostReceiveNanos = SystemMonotonicClock.elapsedRealtimeNanos()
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
                val t2HostSendNanos = SystemMonotonicClock.elapsedRealtimeNanos()

                val pongPayload = JSONObject().apply {
                    put("pingSeq", pingSeq)
                    put("t0", t0ClientSendNanos)
                    put("t1", t1HostReceiveNanos)
                    put("t2", t2HostSendNanos)
                }.toString()

                sendEncryptedControlMessage(
                    targetPeerId = clientDeviceId,
                    type = MessageType.SYNC_PONG,
                    plaintextPayload = pongPayload
                )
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
                if (!sha256Ok || !codecOk || !exoReady) {
                    MisuLogger.logSecurity(false, "READY_VERIFY", "Client $clientDeviceId sent READY without passing all checks")
                    return
                }

                var shouldSyncPlaying = false
                var shouldSendPausedSnapshot = false
                _sessionState.update { current ->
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
                                lastHeartbeatNanos = SystemMonotonicClock.elapsedRealtimeNanos()
                            )
                        } else peer
                    }
                    val allReady = updatedPeers.all {
                        it.phase == ProtocolPhase.READY ||
                            it.phase == ProtocolPhase.PLAYING ||
                            it.phase == ProtocolPhase.PAUSED
                    }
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
                            ProtocolPhase.READY
                        }
                        else -> current.phase
                    }
                    current.copy(
                        connectedPeers = updatedPeers,
                        phase = nextHostPhase
                    )
                }
                if (shouldSyncPlaying) {
                    val hostPosMs = withContext(Dispatchers.Main) {
                        exoPlayerProvider()?.currentPosition?.coerceAtLeast(0L) ?: _sessionState.value.playbackPositionMs
                    }
                    val currentState = _sessionState.value
                    val hostLatencyNanos = (currentState.hardwareOutputLatencyMs + currentState.manualLatencyOffsetMs)
                        .coerceAtLeast(0) * 1_000_000L
                    val leadNanos = maxOf(450_000_000L, hostLatencyNanos + 200_000_000L)
                    val startAtHostNanos = SystemMonotonicClock.elapsedRealtimeNanos() + leadNanos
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
                                    lastHeartbeatNanos = SystemMonotonicClock.elapsedRealtimeNanos()
                                )
                            } else peer
                        }
                    )
                }
            }

            else -> Unit
        }
    }

    private suspend fun handleClientIncomingMessage(msg: ProtocolMessage) {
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
                    it.copy(
                        sessionId = sessionId,
                        clientSasCode = localSas,
                        clientJoinStep = ClientJoinStep.VERIFYING
                    )
                }
            }

            MessageType.PAIR_APPROVED -> {
                val json = JSONObject(msg.payloadJson)
                val sessionId = json.getString("sessionId")
                val epoch = json.getInt("epoch")
                val sessionKeyHex = json.getString("sessionKeyHex")
                val certSha256 = json.optString("certSha256", pendingClientCertPin.orEmpty())

                securityManager.installClientSessionKey(sessionKeyHex, epoch)
                pendingClientCertPin = certSha256
                clientApprovedForReconnect = true
                wifiTransport.setClientActiveHeartbeatTimeout()

                _sessionState.update {
                    it.copy(
                        sessionId = sessionId,
                        sessionEpoch = epoch,
                        certSha256 = certSha256,
                        clientJoinStep = ClientJoinStep.APPROVED
                    )
                }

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
                stateMachine.transitionTo(ProtocolPhase.ERROR)
                _sessionState.update {
                    it.copy(
                        phase = ProtocolPhase.ERROR,
                        pakePinLocked = isPinLocked,
                        clientJoinStep = ClientJoinStep.FAILED,
                        errorMessage = reason
                    )
                }
                wifiTransport.stop()
            }

            MessageType.KEY_ROTATE -> {
                val json = JSONObject(msg.payloadJson)
                val newEpoch = json.getInt("newEpoch")
                val newKeyHex = json.getString("newSessionKeyHex")
                securityManager.installClientSessionKey(newKeyHex, newEpoch)
                stateMachine.syncEpoch(newEpoch)
                _sessionState.update { it.copy(sessionEpoch = newEpoch) }
            }

            MessageType.SYNC_PONG -> {
                val t3ClientReceiveNanos = SystemMonotonicClock.elapsedRealtimeNanos()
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
                    _sessionState.update {
                        it.copy(
                            clockOffsetMs = clockSyncEngine.currentOffsetMs(),
                            minRttMs = clockSyncEngine.minRttMs(),
                            pingSampleCount = clockSyncEngine.sampleCount()
                        )
                    }
                }
            }

            MessageType.LOAD -> {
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
                withContext(Dispatchers.Main) {
                    exoPlayerProvider()?.let { player ->
                        player.pause()
                        player.playbackParameters = PlaybackParameters(1.00f)
                        player.seekTo(positionMs)
                    }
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
                withContext(Dispatchers.Main) {
                    exoPlayerProvider()?.seekTo(positionMs)
                }
                _sessionState.update {
                    it.copy(
                        playbackPositionMs = positionMs,
                        lastSequenceNumber = msg.seq
                    )
                }
            }

            MessageType.POSITION -> {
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
                val isClientActuallyPlaying = withContext(Dispatchers.Main) {
                    exoPlayerProvider()?.isPlaying == true
                }
                if (!isClientActuallyPlaying) return
                val nowLocalNanos = SystemMonotonicClock.elapsedRealtimeNanos()
                val nowEstimatedHostNanos = nowLocalNanos + clockSyncEngine.currentOffsetNanos()
                val elapsedSinceHostBeaconMs = (nowEstimatedHostNanos - hostTimeNanos) / 1_000_000.0
                val clientOutputLatencyMs = state.hardwareOutputLatencyMs + state.manualLatencyOffsetMs
                val expectedPosMs = hostPosMs + elapsedSinceHostBeaconMs -
                    hostOutputLatencyMs + clientOutputLatencyMs

                val actualPosMs = withContext(Dispatchers.Main) {
                    exoPlayerProvider()?.currentPosition?.toDouble() ?: expectedPosMs
                }

                val driftReport = driftController.evaluateDrift(
                    expectedHostPositionMs = expectedPosMs,
                    actualClientPositionMs = actualPosMs
                )

                withContext(Dispatchers.Main) {
                    val player = exoPlayerProvider() ?: return@withContext
                    if (driftReport.triggeredHardSeek) {
                        player.seekTo(expectedPosMs.toLong().coerceAtLeast(0L))
                        player.playbackParameters = PlaybackParameters(1.00f)
                    } else {
                        player.playbackParameters = PlaybackParameters(driftReport.targetSpeed)
                    }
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
                withContext(Dispatchers.Main) {
                    exoPlayerProvider()?.let { player ->
                        if (!hostPlaying) player.pause()
                        player.seekTo(posMs)
                    }
                }
                if (!hostPlaying) {
                    stateMachine.transitionTo(ProtocolPhase.PAUSED)
                }
                _sessionState.update {
                    it.copy(
                        phase = if (!hostPlaying) ProtocolPhase.PAUSED else it.phase,
                        isPlaying = hostPlaying,
                        playbackPositionMs = posMs
                    )
                }
            }

            MessageType.KICK -> {
                clientApprovedForReconnect = false
                endOrLeaveSession(finalErrorMessage = "Removed from session by Host")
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

            // 2. Download over HTTPS with cert pinning, HTTP Range resume, and SHA-256 verification
            val destFile = File(trackRepository.sessionCacheDir, "$fileId.dl")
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
     * Prepares [track] in the single Media3 ExoPlayer instance on the main looper and awaits
     * the real `Player.STATE_READY` callback before returning true.
     */
    private suspend fun prepareTrackInExoPlayerAndWait(track: TrackMetadata): Boolean {
        exoPlayerReadyWaiter?.cancel()
        val deferred = CompletableDeferred<Boolean>()
        exoPlayerReadyWaiter = deferred

        return try {
            withContext(Dispatchers.Main) {
                val player = exoPlayerProvider()
                if (player == null) {
                    deferred.complete(false)
                    return@withContext
                }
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
            withContext(Dispatchers.Main) {
                val player = exoPlayerProvider() ?: return@withContext
                player.pause()
                player.seekTo(positionMs)
                player.playbackParameters = PlaybackParameters(1.00f)
            }

            val nowNanos = SystemMonotonicClock.elapsedRealtimeNanos()
            val remainingNanos = targetLocalMonotonicNanos - nowNanos
            val sleepMs = (remainingNanos / 1_000_000L) - 20L
            if (sleepMs > 0L) {
                delay(sleepMs)
            }

            if (remainingNanos > 0L) {
                // High-priority thread spin-wait for the last ~20ms
                val prevPriority = Thread.currentThread().priority
                try {
                    Thread.currentThread().priority = Thread.MAX_PRIORITY
                    while (isActive && SystemMonotonicClock.elapsedRealtimeNanos() < targetLocalMonotonicNanos) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            Thread.onSpinWait()
                        }
                    }
                } finally {
                    Thread.currentThread().priority = prevPriority
                }
            }

            var triggerErrorMs = 0.0
            withContext(Dispatchers.Main) {
                val player = exoPlayerProvider() ?: return@withContext
                val actualTriggerNanos = SystemMonotonicClock.elapsedRealtimeNanos()
                triggerErrorMs = (actualTriggerNanos - targetLocalMonotonicNanos) / 1_000_000.0
                if (triggerErrorMs > 15.0) {
                    player.seekTo((positionMs + triggerErrorMs.toLong()).coerceAtLeast(0L))
                }
                player.play()
            }
            _sessionState.update {
                it.copy(
                    isPlaying = true,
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
            repeat(15) {
                if (!isActive || _sessionState.value.role != SessionRole.CLIENT) return@launch
                val pingSeq = seqCounter.getAndIncrement()
                val t0 = SystemMonotonicClock.elapsedRealtimeNanos()
                pendingPings[pingSeq] = t0
                val payload = JSONObject().apply {
                    put("pingSeq", pingSeq)
                    put("t0", t0)
                }.toString()

                sendEncryptedControlMessage(
                    targetPeerId = "HOST",
                    type = MessageType.SYNC_PING,
                    plaintextPayload = payload
                )
                delay(40L) // Real spacing between the 15 UDP/TCP ping packets to sample link jitter
            }
        }
    }

    private suspend fun sendStateSnapshotToPeer(peerId: String) {
        val state = _sessionState.value
        val playerPos = withContext(Dispatchers.Main) {
            exoPlayerProvider()?.currentPosition ?: state.playbackPositionMs
        }
        val payload = JSONObject().apply {
            put("positionMs", playerPos)
            put("isPlaying", state.isPlaying)
            put("hostTimeNanos", SystemMonotonicClock.elapsedRealtimeNanos())
        }.toString()

        sendEncryptedControlMessage(
            targetPeerId = peerId,
            type = MessageType.STATE_SNAPSHOT,
            plaintextPayload = payload
        )
    }

    private suspend fun sendEncryptedControlMessage(
        targetPeerId: String,
        type: MessageType,
        plaintextPayload: String
    ) {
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

    // =========================================================================
    // TIMERS, HEARTBEATS (2s / 6s TIMEOUT), RECONNECT & TEARDOWN
    // =========================================================================

    private fun startQrExpiryCountdown() {
        qrCountdownJob?.cancel()
        qrCountdownJob = scope.launch {
            while (isActive) {
                val qr = _sessionState.value.qrPayload ?: break
                val remMs = qr.expiresAtEpochMs - System.currentTimeMillis()
                val remSec = (remMs / 1000L).toInt().coerceAtLeast(0)
                _sessionState.update { it.copy(qrRemainingSeconds = remSec) }
                if (remSec <= 0) break
                delay(1_000L)
            }
        }
    }

    private fun startHostHeartbeatAndSupervisionLoop() {
        heartbeatLoopJob?.cancel()
        heartbeatLoopJob = scope.launch {
            while (isActive && _sessionState.value.role == SessionRole.HOST) {
                delay(2_000L) // §5: 2s heartbeat interval
                val nowNanos = SystemMonotonicClock.elapsedRealtimeNanos()

                // Check 60-minute automatic HKDF session key rotation (§7.3)
                if (securityManager.checkHourlyKeyRotation()) {
                    val newEpoch = securityManager.getActiveEpoch()
                    val newKeyHex = securityManager.exportCurrentSessionKeyHex()
                    _sessionState.update { it.copy(sessionEpoch = newEpoch) }
                    val rotatePayload = JSONObject().apply {
                        put("newEpoch", newEpoch)
                        put("newSessionKeyHex", newKeyHex)
                    }.toString()
                    for (peer in _sessionState.value.connectedPeers) {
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

                // Prune peers whose heartbeat timed out (> 6 seconds) atomically
                val timedOutPeerIds = mutableListOf<String>()
                var activePeersSnapshot: List<ConnectedPeer> = emptyList()
                _sessionState.update { current ->
                    val kept = current.connectedPeers.filter { peer ->
                        val elapsedMs = (nowNanos - peer.lastHeartbeatNanos) / 1_000_000L
                        val alive = elapsedMs <= 6_000L
                        if (!alive) {
                            MisuLogger.logError("HEARTBEAT", "Peer ${peer.deviceName} timed out (>6s)")
                            timedOutPeerIds.add(peer.deviceId)
                        }
                        alive
                    }
                    activePeersSnapshot = kept
                    current.copy(connectedPeers = kept)
                }
                for (deadId in timedOutPeerIds) {
                    wifiTransport.closePeer(deadId)
                }

                for (peer in activePeersSnapshot) {
                    sendEncryptedControlMessage(
                        targetPeerId = peer.deviceId,
                        type = MessageType.HEARTBEAT,
                        plaintextPayload = JSONObject().put("t", nowNanos).toString()
                    )
                }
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
                    val posMs = withContext(Dispatchers.Main) {
                        exoPlayerProvider()?.currentPosition ?: state.playbackPositionMs
                    }
                    val hostNanos = SystemMonotonicClock.elapsedRealtimeNanos()
                    val payload = JSONObject().apply {
                        put("positionMs", posMs)
                        put("hostTimeNanos", hostNanos)
                        put("isPlaying", true)
                        put("hostOutputLatencyMs", state.hardwareOutputLatencyMs + state.manualLatencyOffsetMs)
                    }.toString()

                    for (peer in state.connectedPeers) {
                        sendEncryptedControlMessage(
                            targetPeerId = peer.deviceId,
                            type = MessageType.POSITION,
                            plaintextPayload = payload
                        )
                    }
                }
            }
        }
    }

    private fun startClientHeartbeatLoop() {
        heartbeatLoopJob?.cancel()
        heartbeatLoopJob = scope.launch {
            var tickCount = 0
            while (isActive && _sessionState.value.role == SessionRole.CLIENT) {
                delay(2_000L)
                tickCount += 2
                val state = _sessionState.value
                val hbPayload = JSONObject().apply {
                    put("syncErrorMs", state.syncErrorMs)
                    put("clockOffsetMs", state.clockOffsetMs)
                    put("minRttMs", state.minRttMs)
                    put("downloadPercent", state.clientDownloadPercent)
                }.toString()

                sendEncryptedControlMessage(
                    targetPeerId = "HOST",
                    type = MessageType.HEARTBEAT,
                    plaintextPayload = hbPayload
                )

                // §4: Re-sync clock every 30s
                if (tickCount % 30 == 0 || clockSyncEngine.needsPeriodicResync()) {
                    startClientClockSyncBurst()
                }
            }
        }
    }

    private fun handleSocketDisconnect(peerKey: String) {
        val state = _sessionState.value
        if (state.role == SessionRole.HOST) {
            _sessionState.update { current ->
                current.copy(
                    connectedPeers = current.connectedPeers.filterNot { it.deviceId == peerKey },
                    pendingApprovals = current.pendingApprovals.filterNot { it.deviceId == peerKey }
                )
            }
        } else if (state.role == SessionRole.CLIENT && peerKey == "HOST" && clientApprovedForReconnect) {
            // §5: Client auto-reconnect with exponential backoff + jitter
            triggerClientAutoReconnectWithBackoff()
        }
    }

    private fun triggerClientAutoReconnectWithBackoff() {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            val random = SecureRandom()
            var baseDelayMs = 1_000L
            val pinnedHash = pendingClientCertPin.orEmpty()
            if (pinnedHash.isBlank()) {
                MisuLogger.logSecurity(false, "RECONNECT", "Aborted reconnect: missing pinned Host TLS hash")
                return@launch
            }
            for (attempt in 1..5) {
                if (!isActive || _sessionState.value.role != SessionRole.CLIENT) return@launch
                val jitterMs = random.nextInt(450).toLong()
                val waitMs = baseDelayMs + jitterMs
                MisuLogger.logInfo("RECONNECT", "Auto-reconnect attempt $attempt/5 in ${waitMs}ms")
                delay(waitMs)

                val res = wifiTransport.connectToHost(
                    hostIp = lastConnectedHostIp,
                    port = lastConnectedHostPort,
                    expectedCertSha256 = pinnedHash
                )
                if (res.isSuccess) {
                    val state = _sessionState.value
                    val epoch = securityManager.getActiveEpoch()
                    val ts = System.currentTimeMillis()
                    val nonceHex = ByteArray(16).also { random.nextBytes(it) }.toHex()
                    val challenge = "${state.sessionId}|${state.localDeviceId}|$epoch|$ts|$nonceHex"
                    val sigHex = securityManager.signReconnectChallenge(challenge)
                    val resumePayload = JSONObject().apply {
                        put("sessionId", state.sessionId)
                        put("deviceName", state.localDeviceName)
                        put("publicKeyHex", securityManager.localPublicKeyHex)
                        put("timestampMs", ts)
                        put("nonceHex", nonceHex)
                        put("signatureHex", sigHex)
                    }.toString()
                    val resumeMsg = ProtocolMessage(
                        sessionId = state.sessionId,
                        epoch = epoch,
                        seq = seqCounter.getAndIncrement(),
                        senderId = state.localDeviceId,
                        type = MessageType.PAIR_RESUME,
                        payloadJson = resumePayload
                    )
                    val sent = wifiTransport.sendToPeer("HOST", resumeMsg)
                    if (sent.isSuccess) {
                        wifiTransport.setClientActiveHeartbeatTimeout()
                        MisuLogger.logInfo("RECONNECT", "Reconnected & resumed session on attempt $attempt")
                        startClientClockSyncBurst()
                        return@launch
                    }
                }
                baseDelayMs = (baseDelayMs * 2L).coerceAtMost(12_000L)
            }
            stateMachine.transitionTo(ProtocolPhase.ERROR)
            _sessionState.update {
                it.copy(
                    phase = ProtocolPhase.ERROR,
                    isPlaying = false,
                    errorMessage = "Lost connection to Host after 5 reconnect attempts"
                )
            }
        }
    }

    private fun startPlayerPositionPoller() {
        playerPositionPollJob?.cancel()
        playerPositionPollJob = scope.launch(Dispatchers.Main) {
            while (isActive) {
                val player = exoPlayerProvider()
                if (player != null && player.isPlaying) {
                    val pos = player.currentPosition.coerceAtLeast(0L)
                    val dur = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }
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
     * and releases locks.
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
        qrCountdownJob?.cancel()
        heartbeatLoopJob?.cancel()
        positionBroadcastJob?.cancel()
        readyTimeoutJob?.cancel()
        reconnectJob?.cancel()
        scheduledPlayJob?.cancel()
        exoPlayerReadyWaiter?.cancel()
        exoPlayerReadyWaiter = null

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
        driftController.reset()
    }

    private suspend fun teardownSessionInternal(finalErrorMessage: String? = null) {
        cancelActiveSessionJobsAndClearSecrets()

        withContext(Dispatchers.Main) {
            exoPlayerProvider()?.let { player ->
                player.playbackParameters = PlaybackParameters(1.00f)
                player.stop()
                player.clearMediaItems()
            }
        }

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
                wifiIpAddress = wifiHelper.resolveWifiInterfaceIpv4(),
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
