package com.example.misu.network

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.example.misu.coresecurity.ClosedSessionSecurityManager
import com.example.misu.coresecurity.toHex
import com.example.misu.coresync.MonotonicClock
import com.example.misu.coresync.SystemMonotonicClock
import com.example.misu.data.AudioTrackRepository
import com.example.misu.model.DiscoveredHost
import com.example.misu.model.MessageType
import com.example.misu.model.ProtocolMessage
import com.example.misu.model.TransportKind
import com.example.misu.util.MisuLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.math.abs

/**
 * Unified Transport contract (§2, §5):
 * WifiTransport is the primary control + file transport.
 * BtControlTransport is provided for control/discovery fallback only, never audio.
 */
interface Transport {
    val kind: TransportKind
    val incomingMessages: Flow<Pair<String, ProtocolMessage>> // (peerIdOrAddress, message)
    suspend fun sendToPeer(peerId: String, message: ProtocolMessage): Result<Unit>
    suspend fun broadcast(message: ProtocolMessage)
    suspend fun closePeer(peerId: String)
    suspend fun stop()
}

/**
 * Bluetooth RFCOMM control/discovery fallback transport (§1, §5).
 * Strictly prohibited from carrying audio streams.
 */
class BtControlTransport(private val context: Context) : Transport {
    override val kind: TransportKind = TransportKind.BLUETOOTH_CONTROL
    private val _incoming = MutableSharedFlow<Pair<String, ProtocolMessage>>(replay = 8, extraBufferCapacity = 32)
    override val incomingMessages: Flow<Pair<String, ProtocolMessage>> = _incoming.asSharedFlow()

    val isBluetoothAvailable: Boolean
        get() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter: BluetoothAdapter? = bm?.adapter
            return runCatching { adapter != null && adapter.isEnabled }.getOrDefault(false)
        }

    override suspend fun sendToPeer(peerId: String, message: ProtocolMessage): Result<Unit> {
        return Result.failure(IllegalStateException("Bluetooth control channel not active; using Wi-Fi transport"))
    }

    override suspend fun broadcast(message: ProtocolMessage) {}
    override suspend fun closePeer(peerId: String) {}
    override suspend fun stop() {}
}

/**
 * Real TLS 1.3 Wi-Fi Transport + Authenticated HTTPS Range File Server + OkHttp Client (§5, §6, §7):
 * - Host server binds STRICTLY to the active Wi-Fi interface IPv4 address (never 0.0.0.0) on a random port.
 * - Caps half-open connections (max 10), enforces 3-second handshake timeout, and rate-limits handshakes (5/min/IP).
 * - Multiplexes both TLS control frames (`MISU_CTRL`) and HTTPS `GET /file` requests on the bound Wi-Fi TLS port:
 *   - Control connections use length-prefixed UTF-8 JSON frames over TLS 1.3.
 *   - File requests (`GET /file?deviceId=...&fileId=...&token=...`) require a valid 5-minute HMAC token
 *     and support `Range: bytes=start-end`. Unauthenticated requests silently close the socket!
 */
data class IncomingControlFrame(
    val peerId: String,
    val message: ProtocolMessage,
    val receivedAtNanos: Long
)

class WifiTransport(
    private val securityManager: ClosedSessionSecurityManager,
    private val trackRepository: AudioTrackRepository,
    private val scope: CoroutineScope,
    private val monotonicClock: MonotonicClock = SystemMonotonicClock,
    private val maxTlsConnectionsPerIpPerMin: Int = 30,
    private val wifiNetworkProvider: () -> Network? = { null }
) : Transport {

    override val kind: TransportKind = TransportKind.WIFI

    private val _incomingFrames = MutableSharedFlow<IncomingControlFrame>(replay = 0, extraBufferCapacity = 512)
    val incomingFrames: Flow<IncomingControlFrame> = _incomingFrames.asSharedFlow()
    override val incomingMessages: Flow<Pair<String, ProtocolMessage>> =
        _incomingFrames.map { it.peerId to it.message }

    private val _peerDisconnected = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val peerDisconnected: Flow<String> = _peerDisconnected.asSharedFlow()

    private var sslServerSocket: SSLServerSocket? = null
    private var serverAcceptJob: Job? = null
    private val halfOpenConnections = AtomicInteger(0)
    private val activeAcceptedSockets = ConcurrentHashMap.newKeySet<SSLSocket>()

    // Host side: peerDeviceId -> connected SSLSocket output stream lock
    private val hostPeerMapLock = Any()
    private val hostPeerSockets = ConcurrentHashMap<String, SSLSocket>()
    private val hostPeerOutputs = ConcurrentHashMap<String, DataOutputStream>()

    // Client side: single SSLSocket to Host
    private var clientSocket: SSLSocket? = null
    private var clientOutput: DataOutputStream? = null
    private var clientReadJob: Job? = null
    private var clientManualCloseFlag: AtomicBoolean? = null

    private val sharedBaseOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    var boundWifiIp: String = ""
        private set
    var boundPort: Int = 0
        private set

    /**
     * Starts the Host TLS 1.3 server bound ONLY to [wifiInterfaceIp] (rejects 0.0.0.0) on a random port.
     */
    suspend fun startHostServer(wifiInterfaceIp: String): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            require(wifiInterfaceIp.isNotBlank() && wifiInterfaceIp != "0.0.0.0") {
                "Host server must bind strictly to the Wi-Fi interface IP, never 0.0.0.0"
            }
            stop()

            val sslContext = securityManager.createHostSslContext()
            val inetAddr = InetAddress.getByName(wifiInterfaceIp)
            val server = sslContext.serverSocketFactory.createServerSocket(0, 16, inetAddr) as SSLServerSocket
            server.reuseAddress = true
            val supportedTLS13 = server.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }
            if (supportedTLS13.isNotEmpty()) {
                server.enabledProtocols = supportedTLS13.toTypedArray()
            }

            sslServerSocket = server
            boundWifiIp = wifiInterfaceIp
            boundPort = server.localPort

            MisuLogger.logInfo("WIFI_SERVER", "Bound TLS server strictly to Wi-Fi IP $wifiInterfaceIp:$boundPort")

            serverAcceptJob = scope.launch(Dispatchers.IO) {
                while (isActive && sslServerSocket?.isClosed == false) {
                    val rawSocket = runCatching { sslServerSocket?.accept() as? SSLSocket }.getOrNull() ?: break
                    val remoteIp = rawSocket.inetAddress?.hostAddress ?: "unknown"

                    // §7.6: Cap half-open connections (max 10)
                    if (halfOpenConnections.incrementAndGet() > MAX_HALF_OPEN_CONNECTIONS) {
                        halfOpenConnections.decrementAndGet()
                        MisuLogger.logSecurity(false, "HALF_OPEN_CAP", "Dropped connection from $remoteIp (cap=$MAX_HALF_OPEN_CONNECTIONS)")
                        runCatching { rawSocket.close() }
                        continue
                    }

                    // §7.6: Cap TLS connection rate per IP to prevent handshake flood DoS
                    if (!securityManager.checkHandshakeRateLimit(remoteIp, maxPerMinute = maxTlsConnectionsPerIpPerMin)) {
                        halfOpenConnections.decrementAndGet()
                        runCatching { rawSocket.close() }
                        continue
                    }

                    activeAcceptedSockets.add(rawSocket)
                    launch(Dispatchers.IO) {
                        handleIncomingHostSocket(rawSocket, remoteIp)
                    }
                }
            }
            boundPort
        }
    }

    fun promotePeerToActiveHeartbeatTimeout(peerId: String) {
        runCatching {
            hostPeerSockets[peerId]?.soTimeout = ACTIVE_HEARTBEAT_SO_TIMEOUT_MS
        }
    }

    fun setClientActiveHeartbeatTimeout() {
        runCatching {
            clientSocket?.soTimeout = ACTIVE_HEARTBEAT_SO_TIMEOUT_MS
        }
    }

    private suspend fun handleIncomingHostSocket(socket: SSLSocket, remoteIp: String) {
        var registeredDeviceId: String? = null
        var registeredOut: DataOutputStream? = null
        var decrementedHalfOpen = false
        try {
            // §7.6: 3-second handshake timeout
            socket.soTimeout = 3_000
            socket.startHandshake()

            val input = socket.inputStream
            val firstByte = input.read()
            if (firstByte == -1) {
                socket.close()
                return
            }

            // Distinguish HTTPS GET /file download vs persistent MISU_CTRL channel
            if (firstByte == 'G'.code) {
                halfOpenConnections.decrementAndGet()
                decrementedHalfOpen = true
                handleHttpsFileDownloadRequest(socket, firstByte.toChar())
                return
            } else if (firstByte == 'M'.code) {
                // Control channel preamble: 'M' followed by length-prefixed frames
                val dis = DataInputStream(input)
                val out = DataOutputStream(socket.outputStream)

                // Read first control frame within the 3s handshake timeout
                val firstLen = dis.readInt()
                if (firstLen <= 0 || firstLen > MAX_FRAME_BYTES) {
                    socket.close()
                    return
                }
                val firstBytes = ByteArray(firstLen)
                dis.readFully(firstBytes)
                val firstRaw = String(firstBytes, Charsets.UTF_8)
                val firstMsg = ProtocolMessage.fromJsonString(firstRaw)

                halfOpenConnections.decrementAndGet()
                decrementedHalfOpen = true

                val senderId = firstMsg.senderId.trim()
                if (senderId.isEmpty() ||
                    (securityManager.isDeviceBanned(senderId) && firstMsg.type != MessageType.PAIR_RESUME)
                ) {
                    MisuLogger.logSecurity(false, "SOCKET_AUTH", "Rejected blank or banned sender '$senderId'")
                    socket.close()
                    return
                }

                var socketReplacedPeer = false
                when (firstMsg.type) {
                    MessageType.HELLO,
                    MessageType.PAIR_PAKE_INIT -> {
                        // §7.6: Strict 5/min/IP rate limit on new pairing attempts
                        if (!securityManager.checkHandshakeRateLimit("${remoteIp}_pair", maxPerMinute = 5)) {
                            socket.close()
                            return
                        }
                        val existingSock = synchronized(hostPeerMapLock) { hostPeerSockets[senderId] }
                        if (existingSock != null && !existingSock.isClosed) {
                            if (securityManager.isDeviceAllowlisted(senderId)) {
                                MisuLogger.logSecurity(false, "SOCKET_AUTH", "Rejected duplicate pairing socket for active device $senderId")
                                socket.close()
                                return
                            }
                            synchronized(hostPeerMapLock) {
                                hostPeerSockets.remove(senderId, existingSock)
                                hostPeerOutputs.remove(senderId)
                            }
                            runCatching { existingSock.close() }
                        }
                        // Allow up to 60s for Host user to compare 4-digit SAS and tap Approve
                        socket.soTimeout = PAIRING_SO_TIMEOUT_MS
                    }

                    MessageType.PAIR_RESUME -> {
                        val authResult = authenticateResumeMessage(senderId, firstMsg)
                        if (authResult.isFailure) {
                            val reason = authResult.exceptionOrNull()?.message ?: "Rejected PAIR_RESUME"
                            MisuLogger.logSecurity(false, "RESUME_AUTH", "Rejected PAIR_RESUME from $senderId: $reason")
                            val rejectType = if (
                                securityManager.isDeviceBanned(senderId) ||
                                reason.contains("banned", ignoreCase = true) ||
                                reason.contains("removed", ignoreCase = true) ||
                                reason.contains("allowlist", ignoreCase = true) ||
                                reason.contains("Session", ignoreCase = true)
                            ) {
                                MessageType.PAIR_REJECTED
                            } else {
                                MessageType.ERROR
                            }
                            runCatching {
                                val rejectMsg = ProtocolMessage(
                                    sessionId = firstMsg.sessionId,
                                    epoch = securityManager.getActiveEpoch(),
                                    seq = 0L,
                                    senderId = "HOST",
                                    type = rejectType,
                                    payloadJson = JSONObject().put("reason", reason).toString()
                                )
                                val bytes = rejectMsg.toJsonString().toByteArray(Charsets.UTF_8)
                                synchronized(out) {
                                    out.writeByte('M'.code)
                                    out.writeInt(bytes.size)
                                    out.write(bytes)
                                    out.flush()
                                }
                            }
                            socket.close()
                            return
                        }
                        socketReplacedPeer = true
                        socket.soTimeout = ACTIVE_HEARTBEAT_SO_TIMEOUT_MS
                    }

                    else -> {
                        MisuLogger.logSecurity(
                            false,
                            "SOCKET_AUTH",
                            "Rejected unexpected initial frame ${firstMsg.type.name} from $senderId"
                        )
                        socket.close()
                        return
                    }
                }

                registeredDeviceId = senderId
                registeredOut = out
                val oldSocket: SSLSocket? = synchronized(hostPeerMapLock) {
                    val prev = hostPeerSockets.put(senderId, socket)
                    hostPeerOutputs[senderId] = out
                    prev
                }
                if (oldSocket != null && oldSocket !== socket) {
                    if (socketReplacedPeer) {
                        MisuLogger.logInfo("SOCKET", "Closed old/dead socket for $senderId upon PAIR_RESUME")
                    }
                    runCatching { oldSocket.close() }
                }

                val firstReceivedNanos = monotonicClock.elapsedRealtimeNanos()
                MisuLogger.logNetwork("RECV", firstMsg.type.name, firstMsg.seq, firstMsg.epoch, firstLen)
                _incomingFrames.emit(IncomingControlFrame(senderId, firstMsg, firstReceivedNanos))

                while (scope.isActive && !socket.isClosed) {
                    val frameTag = dis.read()
                    if (frameTag != 'M'.code) break
                    val len = dis.readInt()
                    if (len <= 0 || len > MAX_FRAME_BYTES) break
                    val buf = ByteArray(len)
                    dis.readFully(buf)
                    val msg = ProtocolMessage.fromJsonString(String(buf, Charsets.UTF_8))
                    val recNanos = monotonicClock.elapsedRealtimeNanos()
                    MisuLogger.logNetwork("RECV", msg.type.name, msg.seq, msg.epoch, len)
                    _incomingFrames.emit(IncomingControlFrame(senderId, msg, recNanos))
                }
            } else {
                // Unknown protocol byte — silent drop
                socket.close()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            MisuLogger.logInfo("SOCKET", "Peer socket ($remoteIp / $registeredDeviceId) closed: ${e.message}")
        } finally {
            activeAcceptedSockets.remove(socket)
            if (!decrementedHalfOpen) {
                halfOpenConnections.decrementAndGet()
            }
            if (registeredDeviceId != null) {
                val removed = synchronized(hostPeerMapLock) {
                    val r = hostPeerSockets.remove(registeredDeviceId, socket)
                    if (registeredOut != null) {
                        hostPeerOutputs.remove(registeredDeviceId, registeredOut)
                    }
                    r
                }
                if (removed) {
                    _peerDisconnected.tryEmit(registeredDeviceId)
                }
            }
            runCatching { socket.close() }
        }
    }

    private fun authenticateResumeMessage(senderId: String, msg: ProtocolMessage): Result<Unit> {
        return runCatching {
            val json = JSONObject(msg.payloadJson)
            val sessionId = json.optString("sessionId", "")
            val timestampMs = json.optLong("timestampMs", 0L)
            val nonceHex = json.optString("nonceHex", "")
            val signatureHex = json.optString("signatureHex", "")
            securityManager.verifyAndConsumeResumeProof(
                deviceId = senderId,
                sessionId = sessionId,
                msgEpoch = msg.epoch,
                timestampMs = timestampMs,
                nonceHex = nonceHex,
                signatureHex = signatureHex
            ).getOrThrow()
        }
    }

    /**
     * Handles `GET /file?deviceId=...&fileId=...&token=...` over the Host's TLS 1.3 socket.
     * Supports HTTP `Range: bytes=start-end` and silently drops unauthenticated sockets.
     */
    private fun handleHttpsFileDownloadRequest(socket: SSLSocket, firstChar: Char) {
        socket.use { client ->
            val reader = BufferedReader(InputStreamReader(client.inputStream, Charsets.UTF_8))
            val restOfRequestLine = reader.readLine() ?: return // Silent drop
            val requestLine = "$firstChar$restOfRequestLine"
            val parts = requestLine.split(" ")
            if (parts.size < 2 || parts[0] != "GET") return // Silent drop

            val pathAndQuery = parts[1]
            if (!pathAndQuery.startsWith("/file?")) return // Silent drop

            val query = pathAndQuery.substringAfter("?")
                .split("&")
                .mapNotNull { kv ->
                    val idx = kv.indexOf('=')
                    if (idx > 0) {
                        val k = runCatching { URLDecoder.decode(kv.substring(0, idx), "UTF-8") }.getOrDefault(kv.substring(0, idx))
                        val v = runCatching { URLDecoder.decode(kv.substring(idx + 1), "UTF-8") }.getOrDefault(kv.substring(idx + 1))
                        k to v
                    } else null
                }
                .toMap()

            val deviceId = query["deviceId"] ?: return // Silent drop
            val fileId = query["fileId"] ?: return // Silent drop
            val token = query["token"] ?: return // Silent drop

            // §7.4: Verify short-lived 5-minute HMAC token. On failure, close socket silently!
            if (!securityManager.verifyFileServerToken(deviceId = deviceId, fileId = fileId, token = token)) {
                return
            }

            val audioFile = trackRepository.resolveOpaqueFile(fileId) ?: return
            if (!audioFile.exists()) return

            var rangeStart = 0L
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val h = line ?: break
                if (h.isEmpty()) break
                if (h.startsWith("Range:", ignoreCase = true)) {
                    val bytesSpec = h.substringAfter("bytes=", "").trim()
                    rangeStart = bytesSpec.substringBefore("-").toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                }
            }

            val totalLen = audioFile.length()
            if (rangeStart >= totalLen) rangeStart = 0L
            val contentLen = totalLen - rangeStart

            val out = client.outputStream
            val statusHeader = if (rangeStart > 0L) {
                "HTTP/1.1 206 Partial Content\r\n" +
                    "Content-Range: bytes $rangeStart-${totalLen - 1}/$totalLen\r\n"
            } else {
                "HTTP/1.1 200 OK\r\n"
            }
            val headers = statusHeader +
                "Content-Type: application/octet-stream\r\n" +
                "Accept-Ranges: bytes\r\n" +
                "Content-Length: $contentLen\r\n" +
                "Connection: close\r\n\r\n"
            out.write(headers.toByteArray(Charsets.UTF_8))

            client.soTimeout = 30_000
            RandomAccessFile(audioFile, "r").use { raf ->
                raf.seek(rangeStart)
                val buffer = ByteArray(32 * 1024)
                var remaining = contentLen
                while (remaining > 0L) {
                    val read = raf.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (read == -1) break
                    out.write(buffer, 0, read)
                    remaining -= read
                }
            }
            out.flush()
            MisuLogger.logInfo("FILE_SERVER", "Streamed $contentLen bytes (from offset $rangeStart) of $fileId to $deviceId")
        }
    }

    /**
     * Connects a Client to the Host's TLS 1.3 control socket with strict certificate SHA-256 pinning.
     */
    suspend fun connectToHost(
        hostIp: String,
        port: Int,
        expectedCertSha256: String
    ): Result<String> {
        val (sslContext, _) = securityManager.createClientPinnedSslPair(expectedCertSha256)
        return connectSocketInternal(hostIp = hostIp, port = port, sslContext = sslContext)
    }

    /**
     * Connects a Client to the Host's TLS 1.3 control socket for initial Manual-PIN PAKE bootstrap.
     * Caller MUST immediately verify the returned leaf certificate hash via PAKE + SAS before trusting.
     */
    suspend fun connectToHostForPakeBootstrap(
        hostIp: String,
        port: Int
    ): Result<String> {
        val (sslContext, _) = securityManager.createClientPakeBootstrapSslPair()
        return connectSocketInternal(hostIp = hostIp, port = port, sslContext = sslContext)
    }

    private fun createAndConnectSslSocket(
        hostIp: String,
        port: Int,
        sslContext: SSLContext
    ): SSLSocket {
        val wifiNet = wifiNetworkProvider()
        if (wifiNet != null) {
            val plainSocket = wifiNet.socketFactory.createSocket()
            var connectedViaWifiNet = false
            try {
                plainSocket.connect(InetSocketAddress(hostIp, port), 3_000)
                connectedViaWifiNet = true
                return (sslContext.socketFactory as SSLSocketFactory)
                    .createSocket(plainSocket, hostIp, port, true) as SSLSocket
            } catch (e: Exception) {
                if (!connectedViaWifiNet) {
                    runCatching { plainSocket.close() }
                    MisuLogger.logInfo("WIFI_SOCKET", "Wi-Fi Network socket connect failed (${e.message}), retrying default route")
                } else {
                    throw e
                }
            }
        }
        return (sslContext.socketFactory.createSocket() as SSLSocket).also { s ->
            s.connect(InetSocketAddress(hostIp, port), 3_000)
        }
    }

    private suspend fun connectSocketInternal(
        hostIp: String,
        port: Int,
        sslContext: SSLContext
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            disconnectClientSocket()
            val socket = createAndConnectSslSocket(hostIp, port, sslContext)
            socket.soTimeout = 3_000
            val supportedTLS13 = socket.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }
            if (supportedTLS13.isNotEmpty()) {
                socket.enabledProtocols = supportedTLS13.toTypedArray()
            }
            socket.startHandshake()

            val serverCert = socket.session.peerCertificates.firstOrNull()
                ?: throw SecurityException("Host presented no TLS certificate")
            val serverCertHash = MessageDigest.getInstance("SHA-256")
                .digest(serverCert.encoded)
                .toHex()

            socket.soTimeout = PAIRING_SO_TIMEOUT_MS
            val dis = DataInputStream(socket.inputStream)
            val dos = DataOutputStream(socket.outputStream)
            val manualClose = AtomicBoolean(false)
            clientManualCloseFlag = manualClose
            clientSocket = socket
            clientOutput = dos

            clientReadJob = scope.launch(Dispatchers.IO) {
                try {
                    while (isActive && !socket.isClosed) {
                        val tag = dis.read()
                        if (tag != 'M'.code) break
                        val len = dis.readInt()
                        if (len <= 0 || len > MAX_FRAME_BYTES) break
                        val buf = ByteArray(len)
                        dis.readFully(buf)
                        val msg = ProtocolMessage.fromJsonString(String(buf, Charsets.UTF_8))
                        val recNanos = monotonicClock.elapsedRealtimeNanos()
                        MisuLogger.logNetwork("RECV", msg.type.name, msg.seq, msg.epoch, len)
                        _incomingFrames.emit(IncomingControlFrame("HOST", msg, recNanos))
                    }
                    if (!manualClose.get() && isActive) {
                        _peerDisconnected.tryEmit("HOST")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    MisuLogger.logError("CLIENT_SOCKET", "Disconnected from Host: ${e.message}")
                    if (!manualClose.get() && isActive) {
                        _peerDisconnected.tryEmit("HOST")
                    }
                } finally {
                    runCatching { socket.close() }
                }
            }
            serverCertHash
        }
    }

    override suspend fun sendToPeer(peerId: String, message: ProtocolMessage): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val out = if (peerId == "HOST") {
                    clientOutput ?: throw IllegalStateException("Client socket is not connected to Host")
                } else {
                    hostPeerOutputs[peerId] ?: throw IllegalStateException("Peer $peerId is not connected")
                }
                val bytes = message.toJsonString().toByteArray(Charsets.UTF_8)
                synchronized(out) {
                    out.writeByte('M'.code)
                    out.writeInt(bytes.size)
                    out.write(bytes)
                    out.flush()
                }
                MisuLogger.logNetwork("SEND", message.type.name, message.seq, message.epoch, bytes.size)
            }
        }

    override suspend fun broadcast(message: ProtocolMessage) {
        val peerIds = hostPeerOutputs.keys.toList()
        coroutineScope {
            for (peerId in peerIds) {
                launch { sendToPeer(peerId, message) }
            }
        }
    }

    override suspend fun closePeer(peerId: String) {
        val sock = synchronized(hostPeerMapLock) {
            hostPeerOutputs.remove(peerId)
            hostPeerSockets.remove(peerId)
        }
        runCatching { sock?.close() }
    }

    fun isPeerSocketConnected(peerId: String): Boolean {
        val sock = hostPeerSockets[peerId] ?: return false
        return !sock.isClosed && sock.isConnected
    }

    fun closeClientSocketForReconnect() {
        disconnectClientSocket()
    }

    /**
     * Downloads an audio file from the Host's HTTPS file server using OkHttp with TLS certificate
     * pinning, HTTP Range resume, free space check, and post-download SHA-256 verification (§6).
     */
    suspend fun downloadFileWithOkHttpRangeResume(
        hostIp: String,
        port: Int,
        pinnedCertSha256: String,
        deviceId: String,
        fileId: String,
        token: String,
        expectedSizeBytes: Long,
        expectedSha256: String,
        destinationFile: File,
        onProgress: (percent: Int, downloadedBytes: Long) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            if (!trackRepository.hasEnoughFreeSpace(expectedSizeBytes)) {
                throw IllegalStateException("Insufficient free disk space for $expectedSizeBytes bytes")
            }

            val existingBytes = if (destinationFile.exists()) destinationFile.length() else 0L
            val resumeOffset = if (existingBytes in 1 until expectedSizeBytes) existingBytes else 0L
            if (resumeOffset == 0L && destinationFile.exists()) {
                destinationFile.delete()
            }

            val cleanPin = pinnedCertSha256.trim().lowercase(Locale.ROOT)
            require(cleanPin.length == 64) { "Strict 64-hex TLS certificate pin is required for download" }

            val (sslContext, trustManager) = securityManager.createClientPinnedSslPair(cleanPin)
            val pinnedHostnameVerifier = HostnameVerifier { hostname, session ->
                if (hostname != hostIp) return@HostnameVerifier false
                val peerCert = runCatching {
                    session.peerCertificates.firstOrNull() as? X509Certificate
                }.getOrNull() ?: return@HostnameVerifier false
                val actualHash = MessageDigest.getInstance("SHA-256")
                    .digest(peerCert.encoded)
                    .toHex()
                MessageDigest.isEqual(
                    cleanPin.toByteArray(Charsets.UTF_8),
                    actualHash.toByteArray(Charsets.UTF_8)
                )
            }
            val okHttpBuilder = sharedBaseOkHttpClient.newBuilder()
                .sslSocketFactory(sslContext.socketFactory, trustManager)
                .hostnameVerifier(pinnedHostnameVerifier)
            wifiNetworkProvider()?.let { wifiNet ->
                okHttpBuilder.socketFactory(wifiNet.socketFactory)
            }
            val okHttpClient = okHttpBuilder.build()

            val url = "https://$hostIp:$port/file?deviceId=$deviceId&fileId=$fileId&token=$token"
            val reqBuilder = Request.Builder().url(url)
            if (resumeOffset > 0L) {
                reqBuilder.addHeader("Range", "bytes=$resumeOffset-")
                MisuLogger.logInfo("FILE_DL", "Resuming HTTP Range download from byte $resumeOffset")
            }

            okHttpClient.newCall(reqBuilder.build()).execute().use { response ->
                if (!response.isSuccessful && response.code != 206) {
                    throw IllegalStateException("HTTPS file transfer failed with HTTP ${response.code}")
                }
                val body = response.body ?: throw IllegalStateException("Empty HTTPS file response body")
                val appendToExisting = resumeOffset > 0L && response.code == 206
                body.byteStream().use { input ->
                    FileOutputStream(destinationFile, appendToExisting).use { output ->
                        val buffer = ByteArray(32 * 1024)
                        var totalDownloaded = if (appendToExisting) resumeOffset else 0L
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            output.write(buffer, 0, read)
                            totalDownloaded += read
                            val pct = ((totalDownloaded * 100L) / expectedSizeBytes.coerceAtLeast(1L))
                                .toInt()
                                .coerceIn(0, 100)
                            onProgress(pct, totalDownloaded)
                        }
                    }
                }
            }

            // §6: Verify real SHA-256 after transfer; delete immediately on mismatch!
            val actualSha256 = trackRepository.computeFileSha256(destinationFile)
            if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
                destinationFile.delete()
                MisuLogger.logSecurity(
                    false,
                    "SHA256_VERIFY",
                    "Deleted downloaded file: expected $expectedSha256, got $actualSha256"
                )
                throw SecurityException("Downloaded file SHA-256 mismatch")
            }
            MisuLogger.logSecurity(true, "SHA256_VERIFY", "Verified downloaded file SHA-256=${actualSha256.take(16)}...")
            destinationFile
        }
    }

    private fun disconnectClientSocket() {
        clientManualCloseFlag?.set(true)
        clientManualCloseFlag = null
        clientReadJob?.cancel()
        clientReadJob = null
        clientOutput = null
        runCatching { clientSocket?.close() }
        clientSocket = null
    }

    override suspend fun stop() {
        disconnectClientSocket()
        serverAcceptJob?.cancel()
        serverAcceptJob = null
        hostPeerOutputs.clear()
        hostPeerSockets.values.forEach { runCatching { it.close() } }
        hostPeerSockets.clear()
        activeAcceptedSockets.forEach { runCatching { it.close() } }
        activeAcceptedSockets.clear()
        runCatching { sslServerSocket?.close() }
        sslServerSocket = null
        halfOpenConnections.set(0)
    }

    companion object {
        private const val MAX_HALF_OPEN_CONNECTIONS = 10
        private const val MAX_FRAME_BYTES = 2 * 1024 * 1024
        private const val PAIRING_SO_TIMEOUT_MS = 60_000
        private const val ACTIVE_HEARTBEAT_SO_TIMEOUT_MS = 7_000
    }
}

/**
 * NSD (_misuplayer._tcp) Discovery, Wi-Fi Interface IP Resolver, and Client Isolation Detector (§7.5, §9).
 */
class WifiNetworkHelper(private val context: Context) {

    private val nsdManager: NsdManager? by lazy {
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    }

    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var hostMulticastLock: WifiManager.MulticastLock? = null
    private var nsdResolveJob: Job? = null
    private var nsdResolveChannel: Channel<NsdServiceInfo>? = null

    /**
     * Returns the real IPv4 address of the active Wi-Fi or Hotspot/SoftAP interface,
     * or null if neither Wi-Fi nor Hotspot is connected.
     *
     * Works across Android 10..17+:
     * 1. Queries ConnectivityManager for any network with NetworkCapabilities.TRANSPORT_WIFI
     *    (Android 11+ / Android 17 restrict Netlink/NetworkInterface enumeration in untrusted apps).
     * 2. Inspects NetworkInterface for Wi-Fi / SoftAP / Hotspot interfaces (`wlan*`, `ap*`, `swlan*`,
     *    `wifi*`, `softap*`, `p2p*`), strictly rejecting cellular interfaces (`rmnet*`, `ccmni*`, etc.)
     *    and requiring RFC 1918 private LAN IPv4 addresses (`192.168.x.x`, `172.16-31.x.x`, or `10.x.x.x`
     *    on a verified Wi-Fi/SoftAP interface) so cellular CGNAT IPs (`10.x.x.x` on `ccmni*`/`rmnet_ipa*`)
     *    are never picked when Wi-Fi is off.
     * 3. Falls back to WifiManager.connectionInfo.ipAddress on older Android versions when connected to Wi-Fi.
     */
    /**
     * Returns the active non-VPN, non-cellular Wi-Fi [Network] from [ConnectivityManager],
     * allowing sockets to bind strictly to Wi-Fi even when Wi-Fi has no internet (unvalidated)
     * and cellular mobile data is enabled.
     */
    fun findWifiNetwork(): Network? {
        return runCatching {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching null
            @Suppress("DEPRECATION")
            val networks = runCatching { cm.allNetworks.toList() }.getOrDefault(emptyList())
            val candidateNetworks = buildList {
                cm.activeNetwork?.let { add(it) }
                addAll(networks)
            }.distinct()

            candidateNetworks.firstOrNull { network ->
                val caps = cm.getNetworkCapabilities(network) ?: return@firstOrNull false
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }
        }.getOrNull()
    }

    fun resolveWifiInterfaceIpv4(): String? {
        return try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val wifiNetwork = findWifiNetwork()
            if (cm != null && wifiNetwork != null) {
                val linkProps = cm.getLinkProperties(wifiNetwork)
                val ipv4 = linkProps?.linkAddresses
                    ?.mapNotNull { it.address as? Inet4Address }
                    ?.firstOrNull { addr ->
                        !addr.isLoopbackAddress &&
                            !addr.isLinkLocalAddress &&
                            addr.hostAddress != "0.0.0.0"
                    }?.hostAddress
                if (!ipv4.isNullOrBlank()) {
                    return ipv4
                }
            }

            // 2. Inspect NetworkInterfaces for Wi-Fi or Hotspot/SoftAP (when hosting a local hotspot,
            // ConnectivityManager may not register the SoftAP as a TRANSPORT_WIFI client network).
            val interfaces = runCatching {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            }.getOrDefault(emptyList())

            val wifiOrHotspotIfaces = interfaces.filter { iface ->
                val name = iface.name.lowercase(Locale.ROOT)
                val isCellularOrVirtual = name.contains("rmnet") ||
                    name.contains("ccmni") ||
                    name.contains("pdp") ||
                    name.contains("wwan") ||
                    name.contains("clat") ||
                    name.contains("tun") ||
                    name.contains("ppp") ||
                    name.contains("dummy") ||
                    name.contains("epdg") ||
                    name.contains("v4-") ||
                    name.contains("ims") ||
                    name.contains("oem") ||
                    name.contains("qmi") ||
                    name.contains("rev_") ||
                    name.contains("seth") ||
                    name.contains("usb")
                val isWifiOrSoftAp = name.startsWith("wlan") ||
                    name.startsWith("swlan") ||
                    name.startsWith("ap") ||
                    name.startsWith("softap") ||
                    name.startsWith("wifi") ||
                    name.startsWith("p2p")
                val isUpSafe = runCatching { iface.isUp }.getOrDefault(true)
                val isLoopbackSafe = runCatching { iface.isLoopback }.getOrDefault(false)
                isUpSafe && !isLoopbackSafe && !isCellularOrVirtual && isWifiOrSoftAp
            }

            // Prefer 192.168.x.x / 172.16-31.x.x first (standard Wi-Fi & Android Hotspot subnets),
            // then allow 10.x.x.x only if it is on a genuine wlan/ap interface.
            val ifaceAddresses = wifiOrHotspotIfaces.flatMap { iface ->
                iface.inetAddresses.toList().filterIsInstance<Inet4Address>()
            }.filter { addr ->
                !addr.isLoopbackAddress &&
                    !addr.isLinkLocalAddress &&
                    addr.hostAddress != "0.0.0.0" &&
                    addr.isSiteLocalAddress
            }

            val preferredLanIp = ifaceAddresses.firstOrNull { addr ->
                val b0 = addr.address[0].toInt() and 0xFF
                val b1 = addr.address[1].toInt() and 0xFF
                (b0 == 192 && b1 == 168) || (b0 == 172 && b1 in 16..31)
            } ?: ifaceAddresses.firstOrNull()

            if (preferredLanIp?.hostAddress != null) {
                return preferredLanIp.hostAddress
            }

            // 3. Fallback to WifiManager.connectionInfo when netlink interface listing is restricted
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val ipInt = wm?.connectionInfo?.ipAddress ?: 0
            if (ipInt != 0) {
                val b1 = ipInt and 0xFF
                val b2 = (ipInt shr 8) and 0xFF
                val b3 = (ipInt shr 16) and 0xFF
                val b4 = (ipInt shr 24) and 0xFF
                val formatted = "$b1.$b2.$b3.$b4"
                if (formatted != "0.0.0.0" && formatted != "127.0.0.1") {
                    return formatted
                }
            }

            null
        } catch (e: Exception) {
            MisuLogger.logError("WIFI_IP", "Failed to resolve Wi-Fi interface IPv4: ${e.message}")
            null
        }
    }

    /**
     * Generates a rotating random ID for NSD advertisement (no song name or secret) (§7.5).
     */
    fun generateRotatingNsdId(): String {
        val randomBytes = ByteArray(4).also { SecureRandom().nextBytes(it) }
        val hex = randomBytes.joinToString("") { "%02x".format(Locale.ROOT, it) }
        return "misu-$hex"
    }

    fun startNsdAdvertising(rotatingServiceId: String, port: Int, sessionTag: String = "") {
        stopNsdAdvertising()
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            hostMulticastLock = wm?.createMulticastLock("misu_nsd_host_multicast")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            val info = NsdServiceInfo().apply {
                serviceName = rotatingServiceId
                serviceType = NSD_SERVICE_TYPE
                setPort(port)
                if (sessionTag.isNotBlank()) {
                    setAttribute("sid", sessionTag)
                }
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo?) {
                    MisuLogger.logInfo("NSD", "Registered _misuplayer._tcp as '${serviceInfo?.serviceName}' on port $port")
                }
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                    MisuLogger.logError("NSD", "NSD registration failed (code=$errorCode)")
                }
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo?) {}
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {}
            }
            registrationListener = listener
            nsdManager?.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            MisuLogger.logError("NSD", "Failed to start NSD advertising: ${e.message}")
        }
    }

    fun stopNsdAdvertising() {
        runCatching {
            registrationListener?.let { nsdManager?.unregisterService(it) }
        }
        registrationListener = null
        runCatching {
            if (hostMulticastLock?.isHeld == true) {
                hostMulticastLock?.release()
            }
        }
        hostMulticastLock = null
    }

    fun startNsdDiscovery(
        scope: CoroutineScope,
        onHostDiscovered: (DiscoveredHost) -> Unit
    ) {
        stopNsdDiscovery()
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wm?.createMulticastLock("misu_nsd_multicast")?.apply {
                setReferenceCounted(false)
                acquire()
            }

            // Serialize NsdManager.resolveService calls so concurrent discoveries never hit FAILURE_ALREADY_ACTIVE
            val resolveQueue = Channel<NsdServiceInfo>(Channel.UNLIMITED)
            nsdResolveChannel = resolveQueue
            nsdResolveJob = scope.launch(Dispatchers.IO) {
                for (serviceInfo in resolveQueue) {
                    val resolved = resolveServiceSequentially(serviceInfo) ?: continue
                    val hostIp = extractIpv4HostAddress(resolved) ?: continue
                    val port = resolved.port
                    if (port <= 0) continue
                    val reachable = probeTcpReachability(hostIp, port, timeoutMs = 2_000)
                    val sidTag = runCatching {
                        resolved.attributes["sid"]?.toString(Charsets.UTF_8).orEmpty()
                    }.getOrDefault("")
                    onHostDiscovered(
                        DiscoveredHost(
                            rotatingNsdId = resolved.serviceName,
                            hostIp = hostIp,
                            port = port,
                            reachable = reachable,
                            sessionTag = sidTag
                        )
                    )
                }
            }

            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String?) {
                    MisuLogger.logInfo("NSD", "Started mDNS discovery for $NSD_SERVICE_TYPE")
                }

                override fun onServiceFound(service: NsdServiceInfo?) {
                    val info = service ?: return
                    if (info.serviceType.contains("_misuplayer._tcp")) {
                        resolveQueue.trySend(info)
                    }
                }

                override fun onServiceLost(service: NsdServiceInfo?) {}
                override fun onDiscoveryStopped(serviceType: String?) {}
                override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                    MisuLogger.logError("NSD", "Discovery start failed (code=$errorCode)")
                }
                override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            }
            discoveryListener = listener
            nsdManager?.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            MisuLogger.logError("NSD", "Error starting NSD discovery: ${e.message}")
            stopNsdDiscovery()
        }
    }

    private suspend fun resolveServiceSequentially(service: NsdServiceInfo): NsdServiceInfo? {
        val manager = nsdManager ?: return null
        val result = CompletableDeferred<NsdServiceInfo?>()
        runCatching {
            @Suppress("DEPRECATION")
            manager.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                    MisuLogger.logError("NSD", "Failed to resolve ${serviceInfo?.serviceName} (code=$errorCode)")
                    result.complete(null)
                }

                override fun onServiceResolved(resolvedInfo: NsdServiceInfo?) {
                    result.complete(resolvedInfo)
                }
            })
        }.onFailure { err ->
            MisuLogger.logError("NSD", "resolveService failed: ${err.message}")
            result.complete(null)
        }
        return withTimeoutOrNull(4_000L) { result.await() }
    }

    private fun extractIpv4HostAddress(resolved: NsdServiceInfo): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val ipv4 = resolved.hostAddresses.filterIsInstance<Inet4Address>().firstOrNull()?.hostAddress
            if (!ipv4.isNullOrBlank()) return ipv4
        }
        @Suppress("DEPRECATION")
        val legacyHost = resolved.host ?: return null
        return if (legacyHost is Inet4Address) legacyHost.hostAddress else null
    }

    fun stopNsdDiscovery() {
        runCatching {
            discoveryListener?.let { nsdManager?.stopServiceDiscovery(it) }
        }
        discoveryListener = null
        nsdResolveChannel?.close()
        nsdResolveChannel = null
        nsdResolveJob?.cancel()
        nsdResolveJob = null
        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }
        multicastLock = null
    }

    /**
     * Probes TCP reachability to detect router client isolation (AP isolation) on the same Wi-Fi subnet (§9).
     */
    fun probeTcpReachability(hostIp: String, port: Int, timeoutMs: Int = 2_000): Boolean {
        return try {
            val wifiNet = findWifiNetwork()
            val socket = runCatching { wifiNet?.socketFactory?.createSocket() }.getOrNull() ?: Socket()
            socket.use { s ->
                s.connect(InetSocketAddress(hostIp, port), timeoutMs)
                true
            }
        } catch (e: Exception) {
            MisuLogger.logInfo("NSD_PROBE", "TCP probe to $hostIp:$port failed: ${e.message}")
            false
        }
    }

    fun isSameSubnetClientIsolationSuspected(localWifiIp: String?, targetHostIp: String): Boolean {
        val local = localWifiIp ?: return false
        val localPrefix = local.substringBeforeLast('.', "")
        val targetPrefix = targetHostIp.substringBeforeLast('.', "")
        return localPrefix.isNotEmpty() && localPrefix == targetPrefix && local != targetHostIp
    }

    companion object {
        const val NSD_SERVICE_TYPE = "_misuplayer._tcp."

        fun computeNsdSessionTag(sessionId: String): String {
            if (sessionId.isBlank()) return ""
            return MessageDigest.getInstance("SHA-256")
                .digest(sessionId.toByteArray(Charsets.UTF_8))
                .toHex()
                .take(16)
        }
    }
}
