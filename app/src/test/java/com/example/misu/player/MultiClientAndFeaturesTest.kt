package com.example.misu.player

import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.misu.coresecurity.ClientSessionResumeStore
import com.example.misu.coresecurity.InMemoryAesGcmResumeCipher
import com.example.misu.coresync.FakeMonotonicClock
import com.example.misu.coresync.MonotonicClock
import com.example.misu.model.ClientJoinStep
import com.example.misu.model.DiscoveredHost
import com.example.misu.model.MessageType
import com.example.misu.model.ProtocolMessage
import com.example.misu.model.ProtocolPhase
import com.example.misu.model.RepeatMode
import com.example.misu.model.SessionRole
import com.example.misu.model.TrackMetadata
import com.example.misu.network.WifiNetworkHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CopyOnWriteArrayList

private class FakeMisuMediaPlayerBridge(
    private val trackDurationDefaultMs: Long = 180_000L
) : MisuMediaPlayerBridge {
    @Volatile var playing: Boolean = false
    @Volatile var positionMs: Long = 0L
    @Volatile var durationMsValue: Long = trackDurationDefaultMs
    @Volatile var ended: Boolean = false
    @Volatile var speed: Float = 1.00f
    @Volatile var volumeValue: Float = 1.00f
    @Volatile var lastPreparedTrack: TrackMetadata? = null
    val seekHistory = CopyOnWriteArrayList<Long>()

    override suspend fun isPlaying(): Boolean = playing
    override suspend fun currentPositionMs(): Long = positionMs
    override suspend fun durationMs(): Long = durationMsValue
    override suspend fun isEnded(): Boolean = ended

    override suspend fun play() {
        ended = false
        playing = true
    }

    override suspend fun pause() {
        playing = false
    }

    override suspend fun seekTo(positionMs: Long) {
        this.positionMs = positionMs.coerceAtLeast(0L)
        ended = false
        seekHistory.add(this.positionMs)
    }

    override suspend fun setPlaybackSpeed(speed: Float) {
        this.speed = speed
    }

    override suspend fun setVolume(volume: Float) {
        this.volumeValue = volume.coerceIn(0f, 1f)
    }

    override suspend fun prepareTrackAndWait(track: TrackMetadata): Boolean {
        lastPreparedTrack = track
        durationMsValue = track.durationMs
        positionMs = 0L
        playing = false
        ended = false
        return true
    }

    override suspend fun stopAndClear() {
        playing = false
        positionMs = 0L
        lastPreparedTrack = null
        speed = 1.00f
    }
}

private class FakeSystemVolumeBridge(
    initialFraction: Float = 0.7f,
    private val streamBlocked: Boolean = false
) : SystemVolumeBridge {
    @Volatile var currentStreamFraction: Float = initialFraction
    val appliedStreamFractions = CopyOnWriteArrayList<Float>()

    override fun readStreamMusicFraction(): Float = currentStreamFraction

    override fun applyStreamMusicFraction(fraction: Float): Boolean {
        if (streamBlocked) return false
        currentStreamFraction = fraction.coerceIn(0f, 1f)
        appliedStreamFractions.add(currentStreamFraction)
        return true
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MultiClientAndFeaturesTest {

    private val jvmNanoClock = object : MonotonicClock {
        override fun elapsedRealtimeNanos(): Long = System.nanoTime()
    }

    private fun generateEcKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        return kpg.generateKeyPair()
    }

    private fun createRealTestWavFile(dir: File, name: String, sizeBytes: Int = 8192): File {
        dir.mkdirs()
        val file = File(dir, name)
        val dataSize = (sizeBytes - 44).coerceAtLeast(1024)
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + dataSize)
            put("WAVE".toByteArray())
            put("fmt ".toByteArray())
            putInt(16)
            putShort(1) // PCM
            putShort(1) // mono
            putInt(44100)
            putInt(44100 * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray())
            putInt(dataSize)
        }.array()
        FileOutputStream(file).use { out ->
            out.write(header)
            out.write(ByteArray(dataSize) { (it % 127).toByte() })
        }
        return file
    }

    private suspend fun waitUntil(
        timeoutMs: Long = 15_000L,
        debugLabel: String = "condition",
        onTimeoutDump: (() -> String)? = null,
        predicate: () -> Boolean
    ) {
        try {
            withTimeout(timeoutMs) {
                while (!predicate()) {
                    runCatching { Shadows.shadowOf(Looper.getMainLooper()).idle() }
                    delay(25L)
                }
            }
        } catch (e: Throwable) {
            runCatching { Shadows.shadowOf(Looper.getMainLooper()).idle() }
            val logs = com.example.misu.util.MisuLogger.logs.value
                .filterNot { it.message.contains("HEARTBEAT") }
                .take(40)
                .joinToString("\n") { "  [${it.tag}] ${it.message}" }
            val extra = onTimeoutDump?.invoke().orEmpty()
            throw AssertionError("Timed out waiting for $debugLabel (${e.message})\n$extra\nRecent logs:\n$logs", e)
        }
    }

    private class TestNode(
        val orchestrator: MisuSessionOrchestrator,
        val scope: CoroutineScope,
        val player: FakeMisuMediaPlayerBridge,
        val volumeBridge: FakeSystemVolumeBridge,
        val resumeStore: ClientSessionResumeStore
    ) {
        fun close() {
            orchestrator.releaseOnDestroy()
            scope.cancel()
            runCatching { Shadows.shadowOf(Looper.getMainLooper()).idle() }
        }
    }

    private fun createOrchestratorNode(
        context: Context,
        deviceId: String,
        streamBlocked: Boolean = false,
        keyPair: KeyPair = generateEcKeyPair(),
        resumeStore: ClientSessionResumeStore = ClientSessionResumeStore(
            context = context,
            cipher = InMemoryAesGcmResumeCipher(),
            storageFile = File(context.filesDir, "resume_${deviceId}_${System.nanoTime()}.enc")
        ),
        clock: MonotonicClock = jvmNanoClock,
        clockEpochProvider: () -> Long = { System.currentTimeMillis() },
        nsdOverride: (suspend (String) -> List<DiscoveredHost>)? = null,
        autoRestore: Boolean = false,
        autoReconnectOnSocketDrop: Boolean = true
    ): TestNode {
        val nodeRoot = File(context.cacheDir, "node_${deviceId}_${System.nanoTime()}").apply { mkdirs() }
        val nodeCache = File(nodeRoot, "cache").apply { mkdirs() }
        val nodeFiles = File(nodeRoot, "files").apply { mkdirs() }
        val nodeContext = object : ContextWrapper(context) {
            override fun getCacheDir(): File = nodeCache
            override fun getFilesDir(): File = nodeFiles
        }
        ShadowStatFs.registerStats(nodeCache.absolutePath, 1_000_000, 1_000_000, 1_000_000)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val player = FakeMisuMediaPlayerBridge()
        val volume = FakeSystemVolumeBridge(initialFraction = 0.7f, streamBlocked = streamBlocked)
        val orch = MisuSessionOrchestrator(
            context = nodeContext,
            scope = scope,
            exoPlayerProvider = { null },
            clock = clock,
            clockEpochMsProvider = clockEpochProvider,
            resumeStore = resumeStore,
            volumeBridge = volume,
            playerBridgeOverride = player,
            deviceKeyPairOverride = keyPair,
            deviceIdOverride = deviceId,
            wifiIpOverrideProvider = { "127.0.0.1" },
            nsdDiscoveredHostsOverrideProvider = nsdOverride,
            autoRestoreSavedSessionOnInit = autoRestore,
            pingBurstSpacingMs = 5L,
            autoReconnectOnSocketDrop = autoReconnectOnSocketDrop
        )
        return TestNode(orch, scope, player, volume, resumeStore)
    }

    private suspend fun pairAndApproveClientViaPin(
        host: TestNode,
        client: TestNode
    ) {
        val hostState = host.orchestrator.sessionState.value
        val clientId = client.orchestrator.sessionState.value.localDeviceId
        client.orchestrator.joinSessionWithManualPin("127.0.0.1", hostState.boundPort, hostState.pakePinCode)
        waitUntil(
            debugLabel = "pendingApproval for $clientId",
            onTimeoutDump = {
                "hostState=${host.orchestrator.sessionState.value.phase}, pending=${host.orchestrator.sessionState.value.pendingApprovals.map { it.deviceId }}, " +
                    "clientState=${client.orchestrator.sessionState.value.phase}/${client.orchestrator.sessionState.value.clientJoinStep}, err=${client.orchestrator.sessionState.value.errorMessage}"
            }
        ) {
            host.orchestrator.sessionState.value.pendingApprovals.any { it.deviceId == clientId }
        }
        val req = host.orchestrator.sessionState.value.pendingApprovals.first { it.deviceId == clientId }
        host.orchestrator.approveJoinRequest(req)
        waitUntil(debugLabel = "client $clientId approved") {
            client.orchestrator.sessionState.value.clientJoinStep.ordinal >= ClientJoinStep.APPROVED.ordinal &&
                host.orchestrator.sessionState.value.connectedPeers.any { it.deviceId == clientId }
        }
    }

    @Test
    fun `four clients connect, sync peer roster, pass ready gating, play together, and handle kick`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val host = createOrchestratorNode(context, "dev-host")
        val clients = (1..4).map { idx -> createOrchestratorNode(context, "dev-c$idx") }

        try {
            host.orchestrator.startHostSession()
            waitUntil { host.orchestrator.sessionState.value.boundPort > 0 }

            // Pair 4 clients concurrently-sequentially and verify roster synchronization across all 5 devices
            for (client in clients) {
                pairAndApproveClientViaPin(host, client)
            }

            waitUntil {
                host.orchestrator.sessionState.value.connectedPeers.size == 4 &&
                    clients.all { it.orchestrator.sessionState.value.connectedPeers.size == 4 }
            }
            // All 5 devices see 5 total devices (4 peers + self) and correct peer IDs
            assertEquals(4, host.orchestrator.sessionState.value.connectedPeers.size)
            for (c in clients) {
                val cId = c.orchestrator.sessionState.value.localDeviceId
                val peers = c.orchestrator.sessionState.value.connectedPeers
                assertEquals(4, peers.size) // Host + 3 other clients
                assertTrue(peers.any { it.deviceId == "dev-host" })
                assertFalse(peers.any { it.deviceId == cId })
            }

            // Wait for all 4 clients' 15-sample clock sync bursts to finish without seq drops
            waitUntil {
                clients.all { it.orchestrator.sessionState.value.pingSampleCount == 15 }
            }

            // Load a real WAV track on Host and verify all 4 clients download, verify SHA-256, and report READY
            val wavFile = createRealTestWavFile(File(context.cacheDir, "test_wavs"), "track_4clients.wav", 16384)
            val sha = host.orchestrator.trackRepository.computeFileSha256(wavFile)
            val track = host.orchestrator.trackRepository.registerDownloadedClientFile(
                fileId = "file-multi-4",
                title = "Multi Four Track",
                artist = "Misu Studio",
                durationMs = 120_000L,
                sizeBytes = wavFile.length(),
                sha256 = sha,
                mimeType = "audio/wav",
                file = wavFile
            )
            host.orchestrator.prepareAndBroadcastHostTrack(track)

            waitUntil(
                debugLabel = "4 clients READY",
                onTimeoutDump = {
                    val hostPeers = host.orchestrator.sessionState.value.connectedPeers.map { "${it.deviceId}:${it.phase}" }
                    val cStates = clients.map {
                        val s = it.orchestrator.sessionState.value
                        "${s.localDeviceId}:${s.phase}/step=${s.clientJoinStep}/dl=${s.clientDownloadPercent}%/err=${s.errorMessage}"
                    }
                    "hostPhase=${host.orchestrator.sessionState.value.phase}, hostPeers=$hostPeers, clients=$cStates"
                }
            ) {
                host.orchestrator.sessionState.value.phase == ProtocolPhase.READY &&
                    host.orchestrator.canHostStartPlayback() &&
                    clients.all { it.orchestrator.sessionState.value.phase == ProtocolPhase.READY }
            }

            // Host starts synchronized playback -> all 5 devices start playing
            host.orchestrator.hostPlaySynchronized()
            waitUntil {
                host.player.playing && clients.all { it.player.playing }
            }

            // Verify peer list reflects PLAYING phase on clients
            waitUntil {
                clients.all { c ->
                    c.orchestrator.sessionState.value.connectedPeers.any {
                        it.deviceId != "dev-host" && it.phase == ProtocolPhase.PLAYING
                    }
                }
            }

            // Kick client 4 -> remaining 3 clients see 4 total devices (connectedPeers.size == 3)
            host.orchestrator.kickPeer("dev-c4")
            waitUntil {
                host.orchestrator.sessionState.value.connectedPeers.size == 3 &&
                    clients.take(3).all { it.orchestrator.sessionState.value.connectedPeers.size == 3 } &&
                    clients[3].orchestrator.sessionState.value.role == SessionRole.NONE
            }
        } finally {
            clients.forEach { it.close() }
            host.close()
        }
    }

    @Test
    fun `repeat OFF, REPEAT_ONE, and REPEAT_ALL broadcast mode and schedule synchronized restart`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val host = createOrchestratorNode(context, "dev-host-rep")
        val c1 = createOrchestratorNode(context, "dev-c1-rep")
        val c2 = createOrchestratorNode(context, "dev-c2-rep")

        try {
            host.orchestrator.startHostSession()
            waitUntil { host.orchestrator.sessionState.value.boundPort > 0 }
            pairAndApproveClientViaPin(host, c1)
            pairAndApproveClientViaPin(host, c2)

            val wavDir = File(context.cacheDir, "test_wavs_rep")
            val wav1 = createRealTestWavFile(wavDir, "rep1.wav", 8192)
            val track1 = host.orchestrator.trackRepository.registerDownloadedClientFile(
                fileId = "file-rep-1",
                title = "Track One",
                artist = "Artist",
                durationMs = 60_000L,
                sizeBytes = wav1.length(),
                sha256 = host.orchestrator.trackRepository.computeFileSha256(wav1),
                mimeType = "audio/wav",
                file = wav1
            )
            val wav2 = createRealTestWavFile(wavDir, "rep2.wav", 8192)
            val track2 = host.orchestrator.trackRepository.registerDownloadedClientFile(
                fileId = "file-rep-2",
                title = "Track Two",
                artist = "Artist",
                durationMs = 90_000L,
                sizeBytes = wav2.length(),
                sha256 = host.orchestrator.trackRepository.computeFileSha256(wav2),
                mimeType = "audio/wav",
                file = wav2
            )

            // Load Track 1 then Track 2 into queue so queue has 2 tracks, currently on index 0 (track1)
            host.orchestrator.prepareAndBroadcastHostTrack(track2)
            waitUntil(
                debugLabel = "repeat track2 READY",
                onTimeoutDump = {
                    val hostPeers = host.orchestrator.sessionState.value.connectedPeers.map { "${it.deviceId}:${it.phase}" }
                    val c1s = c1.orchestrator.sessionState.value
                    val c2s = c2.orchestrator.sessionState.value
                    "hostPhase=${host.orchestrator.sessionState.value.phase}, hostPeers=$hostPeers, " +
                        "c1=${c1s.phase}/${c1s.clientDownloadPercent}%/${c1s.errorMessage}, " +
                        "c2=${c2s.phase}/${c2s.clientDownloadPercent}%/${c2s.errorMessage}"
                }
            ) { host.orchestrator.sessionState.value.phase == ProtocolPhase.READY }
            host.orchestrator.prepareAndBroadcastHostTrack(track1)
            waitUntil { host.orchestrator.sessionState.value.phase == ProtocolPhase.READY }

            // 1. Cycle OFF -> REPEAT_ONE
            host.orchestrator.hostCycleRepeatMode()
            waitUntil {
                c1.orchestrator.sessionState.value.repeatMode == RepeatMode.REPEAT_ONE &&
                    c2.orchestrator.sessionState.value.repeatMode == RepeatMode.REPEAT_ONE
            }

            // Start playback, advance position, simulate track ending -> REPEAT_ONE restarts track1 at 0ms for everyone
            host.orchestrator.hostPlaySynchronized()
            waitUntil { host.player.playing && c1.player.playing && c2.player.playing }
            host.player.positionMs = 60_000L
            c1.player.positionMs = 60_000L
            c2.player.positionMs = 60_000L

            host.orchestrator.hostHandleTrackEnded()
            waitUntil {
                host.player.playing && host.player.positionMs == 0L &&
                    c1.player.playing && c1.player.positionMs == 0L &&
                    c2.player.playing && c2.player.positionMs == 0L
            }

            // 2. Cycle REPEAT_ONE -> REPEAT_ALL -> simulate track1 ending -> advances to track2 and auto-starts!
            host.orchestrator.hostCycleRepeatMode()
            waitUntil { c1.orchestrator.sessionState.value.repeatMode == RepeatMode.REPEAT_ALL }
            assertEquals(1, host.orchestrator.sessionState.value.currentQueueIndex) // track1 is at index 1

            host.orchestrator.hostHandleTrackEnded()
            waitUntil {
                host.orchestrator.sessionState.value.currentTrack?.fileId == track2.fileId &&
                    host.player.playing && c1.player.playing && c2.player.playing
            }

            // 3. Cycle REPEAT_ALL -> OFF -> track ending pauses everyone
            host.orchestrator.hostCycleRepeatMode()
            assertEquals(RepeatMode.OFF, host.orchestrator.sessionState.value.repeatMode)
            waitUntil { c1.orchestrator.sessionState.value.repeatMode == RepeatMode.OFF }
            host.orchestrator.hostHandleTrackEnded()
            waitUntil { !host.player.playing && !c1.player.playing && !c2.player.playing }
        } finally {
            c1.close()
            c2.close()
            host.close()
        }
    }

    @Test
    fun `manual Sync button resyncs ClockSyncEngine and aligns client position with Host`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val host = createOrchestratorNode(context, "dev-host-sync")
        val client = createOrchestratorNode(context, "dev-c1-sync")

        try {
            host.orchestrator.startHostSession()
            waitUntil { host.orchestrator.sessionState.value.boundPort > 0 }
            pairAndApproveClientViaPin(host, client)
            waitUntil { client.orchestrator.sessionState.value.pingSampleCount == 15 }

            val wav = createRealTestWavFile(File(context.cacheDir, "test_wavs_sync"), "sync.wav", 8192)
            val track = host.orchestrator.trackRepository.registerDownloadedClientFile(
                fileId = "file-sync-1",
                title = "Sync Track",
                artist = "Misu",
                durationMs = 120_000L,
                sizeBytes = wav.length(),
                sha256 = host.orchestrator.trackRepository.computeFileSha256(wav),
                mimeType = "audio/wav",
                file = wav
            )
            host.orchestrator.prepareAndBroadcastHostTrack(track)
            waitUntil(
                debugLabel = "sync track READY",
                onTimeoutDump = {
                    val hostPeers = host.orchestrator.sessionState.value.connectedPeers.map { "${it.deviceId}:${it.phase}" }
                    val cs = client.orchestrator.sessionState.value
                    "hostPhase=${host.orchestrator.sessionState.value.phase}, hostPeers=$hostPeers, client=${cs.phase}/${cs.clientDownloadPercent}%/${cs.errorMessage}"
                }
            ) { host.orchestrator.sessionState.value.phase == ProtocolPhase.READY }

            host.orchestrator.hostPlaySynchronized()
            waitUntil { host.player.playing && client.player.playing }

            // Simulate large drift on client (Host at 25_000ms, Client stuck at 10_000ms)
            host.player.positionMs = 25_000L
            client.player.positionMs = 10_000L

            // Client presses Sync button
            client.orchestrator.triggerManualSync()
            waitUntil {
                client.orchestrator.sessionState.value.manualSyncCompletedCount >= 1 &&
                    !client.orchestrator.sessionState.value.isSyncingClock
            }
            assertEquals(15, client.orchestrator.sessionState.value.pingSampleCount)
            assertTrue(
                "Expected client position aligned near 25000ms, got ${client.player.positionMs}",
                client.player.positionMs >= 24_500L
            )
            assertNotNull(client.orchestrator.sessionState.value.lastManualSyncErrorMs)

            // Host presses Sync button -> broadcasts SYNC_TRIGGER -> client aligns again
            host.player.positionMs = 42_000L
            client.player.positionMs = 30_000L
            host.orchestrator.triggerManualSync()
            waitUntil {
                host.orchestrator.sessionState.value.manualSyncCompletedCount >= 1 &&
                    !host.orchestrator.sessionState.value.isSyncingClock &&
                    client.player.positionMs >= 41_500L
            }
        } finally {
            client.close()
            host.close()
        }
    }

    @Test
    fun `volume sync updates STREAM_MUSIC, supports ExoPlayer fallback when blocked, syncs late joiners and during transfer`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val host = createOrchestratorNode(context, "dev-host-vol")
        val c1Normal = createOrchestratorNode(context, "dev-c1-vol", streamBlocked = false)
        val c2Blocked = createOrchestratorNode(context, "dev-c2-vol", streamBlocked = true)
        val c3Late = createOrchestratorNode(context, "dev-c3-vol", streamBlocked = false)

        try {
            host.orchestrator.startHostSession()
            waitUntil { host.orchestrator.sessionState.value.boundPort > 0 }
            pairAndApproveClientViaPin(host, c1Normal)
            pairAndApproveClientViaPin(host, c2Blocked)

            // Host moves volume slider to 0.35f -> Client 1 applies to STREAM_MUSIC, Client 2 falls back to player.volume
            host.orchestrator.setDeviceOrHostVolumeFraction(0.35f)
            waitUntil {
                c1Normal.volumeBridge.currentStreamFraction in 0.34f..0.36f &&
                    c2Blocked.player.volumeValue in 0.34f..0.36f &&
                    c1Normal.orchestrator.sessionState.value.syncedVolumeFraction in 0.34f..0.36f &&
                    c2Blocked.orchestrator.sessionState.value.syncedVolumeFraction in 0.34f..0.36f
            }
            // Normal client keeps player volume at 1.0f while STREAM_MUSIC handles attenuation
            assertEquals(1.0f, c1Normal.player.volumeValue, 0.01f)

            // Client tries to change volume locally -> ignored because Host controls volume
            c1Normal.orchestrator.setDeviceOrHostVolumeFraction(0.95f)
            assertEquals(0.35f, c1Normal.orchestrator.sessionState.value.syncedVolumeFraction, 0.01f)

            // Client 3 joins AFTER volume was set to 0.35f -> inherits Host's current volume immediately
            pairAndApproveClientViaPin(host, c3Late)
            waitUntil { c3Late.volumeBridge.currentStreamFraction in 0.34f..0.36f }

            // Start large WAV transfer & simultaneously change Host volume to 0.82f -> volume sync succeeds without breaking
            val largeWav = createRealTestWavFile(File(context.cacheDir, "test_wavs_vol"), "large_vol.wav", 512 * 1024)
            val track = host.orchestrator.trackRepository.registerDownloadedClientFile(
                fileId = "file-vol-dl",
                title = "Volume Transfer Track",
                artist = "Misu",
                durationMs = 150_000L,
                sizeBytes = largeWav.length(),
                sha256 = host.orchestrator.trackRepository.computeFileSha256(largeWav),
                mimeType = "audio/wav",
                file = largeWav
            )
            host.orchestrator.prepareAndBroadcastHostTrack(track)
            host.orchestrator.setDeviceOrHostVolumeFraction(0.82f)

            waitUntil(
                debugLabel = "volume transfer + apply",
                onTimeoutDump = {
                    val c3s = c3Late.orchestrator.sessionState.value
                    "c1Vol=${c1Normal.volumeBridge.currentStreamFraction}, c2Exo=${c2Blocked.player.volumeValue}, c3=${c3s.phase}/${c3s.clientDownloadPercent}%/${c3s.errorMessage}/vol=${c3Late.volumeBridge.currentStreamFraction}"
                }
            ) {
                c3Late.orchestrator.sessionState.value.phase == ProtocolPhase.READY &&
                    c1Normal.volumeBridge.currentStreamFraction in 0.81f..0.83f &&
                    c2Blocked.player.volumeValue in 0.81f..0.83f &&
                    c3Late.volumeBridge.currentStreamFraction in 0.81f..0.83f
            }
        } finally {
            c3Late.close()
            c2Blocked.close()
            c1Normal.close()
            host.close()
        }
    }

    @Test
    fun `client rejects spoofed volume, repeat, and peer list commands from non-host sender`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val host = createOrchestratorNode(context, "dev-host-sec")
        val client = createOrchestratorNode(context, "dev-c1-sec")

        try {
            host.orchestrator.startHostSession()
            waitUntil { host.orchestrator.sessionState.value.boundPort > 0 }
            pairAndApproveClientViaPin(host, client)
            waitUntil { client.orchestrator.sessionState.value.connectedHostDeviceId == "dev-host-sec" }

            val initialVol = client.orchestrator.sessionState.value.syncedVolumeFraction
            val initialRepeat = client.orchestrator.sessionState.value.repeatMode
            val initialPeers = client.orchestrator.sessionState.value.connectedPeers

            val sessionId = client.orchestrator.sessionState.value.sessionId
            val epoch = client.orchestrator.sessionState.value.sessionEpoch

            // Inject encrypted frames claiming senderId = "dev-other-client" instead of Host
            val spoofSender = "dev-other-client"
            val volMsg = ProtocolMessage(
                sessionId = sessionId,
                epoch = epoch,
                seq = 1L,
                senderId = spoofSender,
                type = MessageType.VOLUME_SYNC,
                ciphertextHex = client.orchestrator.securityManager.encryptAead(
                    plaintext = """{"volumeFraction":0.05}""",
                    sessionId = sessionId,
                    epoch = epoch,
                    seq = 1L,
                    senderId = spoofSender
                )
            )
            val repMsg = ProtocolMessage(
                sessionId = sessionId,
                epoch = epoch,
                seq = 2L,
                senderId = spoofSender,
                type = MessageType.REPEAT_MODE,
                ciphertextHex = client.orchestrator.securityManager.encryptAead(
                    plaintext = """{"repeatMode":"REPEAT_ALL"}""",
                    sessionId = sessionId,
                    epoch = epoch,
                    seq = 2L,
                    senderId = spoofSender
                )
            )
            val peerListMsg = ProtocolMessage(
                sessionId = sessionId,
                epoch = epoch,
                seq = 3L,
                senderId = spoofSender,
                type = MessageType.PEER_LIST,
                ciphertextHex = client.orchestrator.securityManager.encryptAead(
                    plaintext = """{"hostDeviceId":"dev-other-client","hostDeviceName":"Fake","peers":[]}""",
                    sessionId = sessionId,
                    epoch = epoch,
                    seq = 3L,
                    senderId = spoofSender
                )
            )

            // Send directly via Host's transport (simulating a spoofed senderId envelope)
            host.orchestrator.wifiTransport.sendToPeer("dev-c1-sec", volMsg)
            host.orchestrator.wifiTransport.sendToPeer("dev-c1-sec", repMsg)
            host.orchestrator.wifiTransport.sendToPeer("dev-c1-sec", peerListMsg)
            delay(300L)

            assertEquals(initialVol, client.orchestrator.sessionState.value.syncedVolumeFraction, 0.001f)
            assertEquals(initialRepeat, client.orchestrator.sessionState.value.repeatMode)
            assertEquals(initialPeers.size, client.orchestrator.sessionState.value.connectedPeers.size)
        } finally {
            client.close()
            host.close()
        }
    }

    @Test
    fun `disconnect auto-rejoin via PAIR_RESUME replaces dead socket, survives expired QR, finds changed port via NSD, rejects kicked, and deletes saved session`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var fakeEpochMs = System.currentTimeMillis()
        val clientKeyPair = generateEcKeyPair()
        val sharedResumeFile = File(context.filesDir, "resume_rejoin_e2e_${System.nanoTime()}.enc")
        val sharedCipher = InMemoryAesGcmResumeCipher()

        val host = createOrchestratorNode(
            context = context,
            deviceId = "dev-host-rej",
            clockEpochProvider = { fakeEpochMs }
        )
        val client1 = createOrchestratorNode(
            context = context,
            deviceId = "dev-client-rej",
            keyPair = clientKeyPair,
            resumeStore = ClientSessionResumeStore(context, sharedCipher, sharedResumeFile),
            clockEpochProvider = { fakeEpochMs },
            autoReconnectOnSocketDrop = false
        )

        var clientRestarted: TestNode? = null
        var clientRestarted2: TestNode? = null

        try {
            host.orchestrator.startHostSession()
            waitUntil { host.orchestrator.sessionState.value.boundPort > 0 }
            val hostPort = host.orchestrator.sessionState.value.boundPort
            pairAndApproveClientViaPin(host, client1)

            // Verify saved session exists and is encrypted on disk
            waitUntil { sharedResumeFile.exists() }
            val saved1 = client1.orchestrator.sessionState.value
            assertEquals("dev-host-rej", saved1.connectedHostDeviceId)

            // Simulate QR 3-minute window expiring AND Join Window closed on Host
            fakeEpochMs += 240_000L
            host.orchestrator.setJoinWindowOpen(false)

            // Simulate app killed without calling Leave (leave old socket lingering on Host to test dead socket replacement!)
            // Intentionally do NOT close client1's socket before clientRestarted connects with same deviceId!
            assertTrue(host.orchestrator.wifiTransport.isPeerSocketConnected("dev-client-rej"))

            clientRestarted = createOrchestratorNode(
                context = context,
                deviceId = "dev-client-rej",
                keyPair = clientKeyPair,
                resumeStore = ClientSessionResumeStore(context, sharedCipher, sharedResumeFile),
                clockEpochProvider = { fakeEpochMs },
                autoRestore = false
            )

            assertTrue(clientRestarted.orchestrator.attemptAutoResumeSavedSessionIfPresent())
            waitUntil {
                clientRestarted.orchestrator.sessionState.value.resumeNavigateToPlayerTick >= 1L &&
                    !clientRestarted.orchestrator.sessionState.value.isReconnecting &&
                    host.orchestrator.wifiTransport.isPeerSocketConnected("dev-client-rej")
            }

            // Close old lingering client1 after replacement verified
            client1.close()

            // Test Host IP/port change fallback via NSD matching sessionTag:
            // Tamper saved port to a dead port (1), provide NSD discovery pointing to actual hostPort
            val loadedSaved = ClientSessionResumeStore(context, sharedCipher, sharedResumeFile).loadSession()!!
            val sessionId = loadedSaved.hostSessionId
            ClientSessionResumeStore(context, sharedCipher, sharedResumeFile).saveSession(
                loadedSaved.copy(hostPort = 1)
            )
            clientRestarted.close()

            val expectedTag = WifiNetworkHelper.computeNsdSessionTag(sessionId)
            clientRestarted2 = createOrchestratorNode(
                context = context,
                deviceId = "dev-client-rej",
                keyPair = clientKeyPair,
                resumeStore = ClientSessionResumeStore(context, sharedCipher, sharedResumeFile),
                clockEpochProvider = { fakeEpochMs },
                nsdOverride = { _ ->
                    listOf(
                        DiscoveredHost(
                            rotatingNsdId = "misu-other",
                            hostIp = "127.0.0.1",
                            port = 2,
                            reachable = true,
                            sessionTag = "deadbeef00000000"
                        ),
                        DiscoveredHost(
                            rotatingNsdId = "misu-target",
                            hostIp = "127.0.0.1",
                            port = hostPort,
                            reachable = true,
                            sessionTag = expectedTag
                        )
                    )
                },
                autoRestore = false
            )
            assertTrue(clientRestarted2.orchestrator.attemptAutoResumeSavedSessionIfPresent())
            waitUntil {
                clientRestarted2.orchestrator.sessionState.value.resumeNavigateToPlayerTick >= 1L &&
                    !clientRestarted2.orchestrator.sessionState.value.isReconnecting
            }

            // Test Refresh QR lets a brand new device join without breaking clientRestarted2
            host.orchestrator.setJoinWindowOpen(true)
            host.orchestrator.refreshHostQrAndPin()
            delay(150L)
            assertTrue(host.orchestrator.wifiTransport.isPeerSocketConnected("dev-client-rej"))

            // Test Kick deletes saved session & prevents kicked device from returning via PAIR_RESUME
            host.orchestrator.kickPeer("dev-client-rej")
            waitUntil {
                clientRestarted2.orchestrator.sessionState.value.role == SessionRole.NONE &&
                    !sharedResumeFile.exists()
            }

            // Even if an attacker keeps a stale copy of SavedClientSession and tries PAIR_RESUME, Host rejects it!
            ClientSessionResumeStore(context, sharedCipher, sharedResumeFile).saveSession(loadedSaved)
            val rejectedRejoin = createOrchestratorNode(
                context = context,
                deviceId = "dev-client-rej",
                keyPair = clientKeyPair,
                resumeStore = ClientSessionResumeStore(context, sharedCipher, sharedResumeFile),
                clockEpochProvider = { fakeEpochMs },
                autoRestore = false
            )
            try {
                rejectedRejoin.orchestrator.attemptAutoResumeSavedSessionIfPresent()
                waitUntil { !sharedResumeFile.exists() }
                assertFalse(host.orchestrator.wifiTransport.isPeerSocketConnected("dev-client-rej"))
            } finally {
                rejectedRejoin.close()
            }
        } finally {
            clientRestarted2?.close()
            clientRestarted?.close()
            client1.close()
            host.close()
        }
    }

    @Test
    fun `leave session and host ending session both delete saved resume file`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val host = createOrchestratorNode(context, "dev-host-del")
        val resumeFile1 = File(context.filesDir, "resume_del_1_${System.nanoTime()}.enc")
        val resumeFile2 = File(context.filesDir, "resume_del_2_${System.nanoTime()}.enc")
        val c1 = createOrchestratorNode(
            context = context,
            deviceId = "dev-c1-del",
            resumeStore = ClientSessionResumeStore(context, InMemoryAesGcmResumeCipher(), resumeFile1)
        )
        val c2 = createOrchestratorNode(
            context = context,
            deviceId = "dev-c2-del",
            resumeStore = ClientSessionResumeStore(context, InMemoryAesGcmResumeCipher(), resumeFile2)
        )

        try {
            host.orchestrator.startHostSession()
            waitUntil { host.orchestrator.sessionState.value.boundPort > 0 }
            pairAndApproveClientViaPin(host, c1)
            pairAndApproveClientViaPin(host, c2)
            waitUntil { resumeFile1.exists() && resumeFile2.exists() }

            // 1. Client 1 taps Leave -> saved resume file deleted
            c1.orchestrator.endOrLeaveSession()
            waitUntil { c1.orchestrator.sessionState.value.role == SessionRole.NONE && !resumeFile1.exists() }
            assertNull(c1.resumeStore.loadSession())

            // 2. Host taps End Session -> Client 2 receives SESSION_ENDED and deletes saved resume file
            host.orchestrator.endOrLeaveSession()
            waitUntil {
                host.orchestrator.sessionState.value.role == SessionRole.NONE &&
                    c2.orchestrator.sessionState.value.role == SessionRole.NONE &&
                    !resumeFile2.exists()
            }
            assertNull(c2.resumeStore.loadSession())
        } finally {
            c2.close()
            c1.close()
            host.close()
        }
    }

    @Test
    fun `heartbeat timeout prunes silent dead peer within 6s and updates remaining clients peer list`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val hostClock = FakeMonotonicClock(initialNanos = 10_000_000_000L)
        val host = createOrchestratorNode(context, "dev-host-hb", clock = hostClock)
        val c1 = createOrchestratorNode(context, "dev-c1-hb")
        val c2Silent = createOrchestratorNode(context, "dev-c2-hb")

        try {
            host.orchestrator.startHostSession()
            waitUntil { host.orchestrator.sessionState.value.boundPort > 0 }
            pairAndApproveClientViaPin(host, c1)
            pairAndApproveClientViaPin(host, c2Silent)
            waitUntil {
                host.orchestrator.sessionState.value.connectedPeers.size == 2 &&
                    c1.orchestrator.sessionState.value.connectedPeers.size == 2
            }

            // Simulate c2Silent freezing without sending FIN (cancel its scope/heartbeats without clean close)
            c2Silent.scope.cancel()
            // Advance Host monotonic clock by 7 seconds while c1 stays alive (or keep c1 alive by resetting only c2?
            // Notice advancing hostClock by 6.5s affects c1 too unless c1 pings; c1 sends real heartbeat every 2s which updates c1.lastHeartbeatNanos to hostClock.elapsedRealtimeNanos()!)
            delay(2_200L)
            hostClock.advanceByMs(4_000L)
            delay(2_200L) // c1 heartbeat arrives and refreshes c1.lastHeartbeatNanos to 14s!
            hostClock.advanceByMs(3_000L) // Now hostClock = 17s: c2Silent last seen at 10s (7s > 6s!), c1 last seen at 14s (3s <= 6s!)

            waitUntil(timeoutMs = 8_000L) {
                host.orchestrator.sessionState.value.connectedPeers.map { it.deviceId } == listOf("dev-c1-hb") &&
                    c1.orchestrator.sessionState.value.connectedPeers.size == 1
            }
            assertFalse(host.orchestrator.wifiTransport.isPeerSocketConnected("dev-c2-hb"))
            assertTrue(host.orchestrator.wifiTransport.isPeerSocketConnected("dev-c1-hb"))
        } finally {
            c2Silent.close()
            c1.close()
            host.close()
        }
    }
}
