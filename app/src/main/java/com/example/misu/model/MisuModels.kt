package com.example.misu.model

import androidx.compose.runtime.Immutable

/**
 * Pure Kotlin RFC 8259 JSON object encoder/decoder for flat protocol envelopes and QR payloads.
 * Works identically on Android runtime and pure JVM unit tests without Android org.json stub exceptions.
 */
object MisuJsonCodec {
    fun encodeStringMap(entries: List<Pair<String, Any>>): String {
        val sb = StringBuilder("{")
        entries.forEachIndexed { index, (k, v) ->
            if (index > 0) sb.append(',')
            sb.append('"').append(escapeJson(k)).append("\":")
            when (v) {
                is Number, is Boolean -> sb.append(v.toString())
                else -> sb.append('"').append(escapeJson(v.toString())).append('"')
            }
        }
        sb.append('}')
        return sb.toString()
    }

    fun decodeFlatObject(raw: String): Map<String, String> {
        val s = raw.trim()
        require(s.startsWith("{") && s.endsWith("}")) { "Invalid JSON object" }
        val result = LinkedHashMap<String, String>()
        var i = 1
        val end = s.length - 1

        fun skipWs() {
            while (i < end && s[i].isWhitespace()) i++
        }

        fun readQuotedString(): String {
            require(s[i] == '"') { "Expected '\"' at $i" }
            i++
            val sb = StringBuilder()
            while (i < end) {
                val c = s[i++]
                if (c == '"') return sb.toString()
                if (c == '\\' && i < end) {
                    when (val esc = s[i++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            require(i + 4 <= end) { "Truncated unicode escape at $i" }
                            val hex = s.substring(i, i + 4)
                            sb.append(hex.toInt(16).toChar())
                            i += 4
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        fun readLiteralValue(): String {
            val start = i
            while (i < end && s[i] != ',' && !s[i].isWhitespace()) i++
            return s.substring(start, i)
        }

        skipWs()
        while (i < end) {
            skipWs()
            if (i >= end) break
            val key = readQuotedString()
            skipWs()
            require(i < end && s[i] == ':') { "Expected ':' after key $key" }
            i++
            skipWs()
            val value = if (i < end && s[i] == '"') {
                readQuotedString()
            } else {
                readLiteralValue()
            }
            result[key] = value
            skipWs()
            if (i < end && s[i] == ',') {
                i++
            }
        }
        return result
    }

    private fun escapeJson(str: String): String {
        val sb = StringBuilder(str.length + 8)
        for (c in str) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }
}

/**
 * Explicit State Machine phases (§5):
 * Idle -> Pairing -> Loading -> Ready -> Playing/Paused -> Error
 */
enum class ProtocolPhase {
    IDLE,
    PAIRING,
    LOADING,
    READY,
    PLAYING,
    PAUSED,
    ERROR
}

enum class SessionRole {
    NONE,
    HOST,
    CLIENT
}

enum class RepeatMode {
    OFF,
    REPEAT_ONE,
    REPEAT_ALL
}

/**
 * Protocol Message Types:
 * HELLO, PAIR_*, LOAD, READY, PLAY, PAUSE, SEEK, SYNC_PING, SYNC_PONG,
 * POSITION, STATE_SNAPSHOT, HEARTBEAT, KICK, KEY_ROTATE, REPEAT_MODE,
 * PEER_LIST, VOLUME_SYNC, SYNC_TRIGGER, SYNC_POSITION_REQ, SESSION_ENDED, ERROR
 */
enum class MessageType {
    HELLO,
    PAIR_QR_CHALLENGE,
    PAIR_QR_RESPONSE,
    PAIR_PAKE_INIT,
    PAIR_PAKE_SERVER_B,
    PAIR_PAKE_CLIENT_M1,
    PAIR_APPROVAL_WAIT,
    PAIR_APPROVED,
    PAIR_REJECTED,
    PAIR_RESUME,
    LOAD,
    READY,
    PLAY,
    PAUSE,
    SEEK,
    SYNC_PING,
    SYNC_PONG,
    SYNC_TRIGGER,
    SYNC_POSITION_REQ,
    POSITION,
    STATE_SNAPSHOT,
    REPEAT_MODE,
    PEER_LIST,
    VOLUME_SYNC,
    HEARTBEAT,
    KICK,
    KEY_ROTATE,
    SESSION_ENDED,
    ERROR
}

enum class TransportKind {
    WIFI,
    BLUETOOTH_CONTROL
}

enum class ClientJoinStep {
    IDLE,
    CONNECTING,
    VERIFYING,
    APPROVED,
    DOWNLOADING,
    READY,
    FAILED
}

enum class AppLanguage(val code: String) {
    EN("en"),
    BN("bn")
}

enum class ThemePreference {
    SYSTEM,
    LIGHT,
    DARK
}

@Immutable
data class DriftActionReport(
    val driftMs: Double = 0.0,
    val actionTaken: String = "SYNCED (<20ms)",
    val targetSpeed: Float = 1.00f,
    val triggeredHardSeek: Boolean = false
)

/**
 * Wire protocol message envelope:
 * {protocolVersion, sessionId, epoch, seq, senderId, type, payload, ivHex, ciphertextHex}
 */
@Immutable
data class ProtocolMessage(
    val protocolVersion: Int = PROTOCOL_VERSION,
    val sessionId: String,
    val epoch: Int,
    val seq: Long,
    val senderId: String,
    val type: MessageType,
    val payloadJson: String = "{}",
    val ivHex: String = "",
    val ciphertextHex: String = ""
) {
    fun toJsonString(): String {
        return MisuJsonCodec.encodeStringMap(
            listOf(
                "protocolVersion" to protocolVersion,
                "sessionId" to sessionId,
                "epoch" to epoch,
                "seq" to seq,
                "senderId" to senderId,
                "type" to type.name,
                "payload" to payloadJson,
                "ivHex" to ivHex,
                "ciphertextHex" to ciphertextHex
            )
        )
    }

    companion object {
        const val PROTOCOL_VERSION = 1

        fun fromJsonString(raw: String): ProtocolMessage {
            val map = MisuJsonCodec.decodeFlatObject(raw)
            return ProtocolMessage(
                protocolVersion = map["protocolVersion"]?.toIntOrNull() ?: PROTOCOL_VERSION,
                sessionId = map["sessionId"] ?: "",
                epoch = map["epoch"]?.toIntOrNull() ?: 1,
                seq = map["seq"]?.toLongOrNull() ?: 0L,
                senderId = map["senderId"] ?: "",
                type = MessageType.valueOf(map.getValue("type")),
                payloadJson = map["payload"] ?: "{}",
                ivHex = map["ivHex"] ?: "",
                ciphertextHex = map["ciphertextHex"] ?: ""
            )
        }
    }
}

/**
 * Real local audio track metadata.
 * Raw file paths are never sent over the network; only [fileId] is transmitted.
 */
@Immutable
data class TrackMetadata(
    val fileId: String,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val sha256: String,
    val mimeType: String,
    val localUriOrPath: String,
    val embeddedArtworkBytes: ByteArray? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TrackMetadata) return false
        return fileId == other.fileId && sha256 == other.sha256 && localUriOrPath == other.localUriOrPath
    }

    override fun hashCode(): Int {
        var result = fileId.hashCode()
        result = 31 * result + sha256.hashCode()
        result = 31 * result + localUriOrPath.hashCode()
        return result
    }
}

/**
 * Closed-session QR payload (§7.1):
 * {ip, port, sessionId, secret (128-bit random), certSha256, expiry}
 * Expires in 3 minutes, single-use.
 */
@Immutable
data class QrPairingPayload(
    val ip: String,
    val port: Int,
    val sessionId: String,
    val secretHex: String,
    val certSha256: String,
    val expiresAtEpochMs: Long,
    val consumed: Boolean = false
) {
    fun isExpired(nowEpochMs: Long): Boolean = nowEpochMs >= expiresAtEpochMs

    fun isUsable(nowEpochMs: Long): Boolean = !consumed && !isExpired(nowEpochMs)

    fun toJsonString(): String {
        return MisuJsonCodec.encodeStringMap(
            listOf(
                "ip" to ip,
                "port" to port,
                "sessionId" to sessionId,
                "secret" to secretHex,
                "certSha256" to certSha256,
                "expiry" to expiresAtEpochMs
            )
        )
    }

    companion object {
        private val HEX_32 = Regex("^[0-9a-fA-F]{32}$")
        private val HEX_64 = Regex("^[0-9a-fA-F]{64}$")

        fun fromScannedString(raw: String): Result<QrPairingPayload> = runCatching {
            val map = MisuJsonCodec.decodeFlatObject(raw)
            val ip = map.getValue("ip").trim()
            require(ip.isNotEmpty()) { "Missing host IP in QR" }
            val port = map.getValue("port").toInt()
            require(port in 1..65535) { "Invalid port in QR: $port" }
            val sessionId = map.getValue("sessionId").trim()
            require(sessionId.isNotEmpty()) { "Missing sessionId in QR" }
            val secretHex = map.getValue("secret").trim()
            require(HEX_32.matches(secretHex)) { "Invalid 128-bit secret in QR" }
            val certSha256 = map.getValue("certSha256").trim()
            require(HEX_64.matches(certSha256)) { "Invalid TLS SHA-256 pin in QR" }
            QrPairingPayload(
                ip = ip,
                port = port,
                sessionId = sessionId,
                secretHex = secretHex,
                certSha256 = certSha256,
                expiresAtEpochMs = map.getValue("expiry").toLong(),
                consumed = false
            )
        }
    }
}

/**
 * Real incoming device join request waiting for Host approval and 4-digit SAS verification.
 */
@Immutable
data class PairingRequest(
    val deviceId: String,
    val deviceName: String,
    val sasCode: String,
    val publicKeyHex: String,
    val requestedAtEpochMs: Long
)

/**
 * Real connected client device on the Host's allowlist.
 */
@Immutable
data class ConnectedPeer(
    val deviceId: String,
    val deviceName: String,
    val phase: ProtocolPhase,
    val downloadProgressPercent: Int = 0,
    val bytesDownloaded: Long = 0L,
    val sha256Verified: Boolean = false,
    val codecVerified: Boolean = false,
    val clockOffsetMs: Double = 0.0,
    val minRttMs: Double = 0.0,
    val syncErrorMs: Double = 0.0,
    val playbackSpeed: Float = 1.0f,
    val sasCode: String = "",
    val publicKeyHex: String = "",
    val lastHeartbeatNanos: Long = 0L
)

@Immutable
data class DiscoveredHost(
    val rotatingNsdId: String,
    val hostIp: String,
    val port: Int,
    val reachable: Boolean = true,
    val sessionTag: String = ""
)

/**
 * Persisted client resume metadata encrypted at rest via Android Keystore AES-256-GCM.
 */
@Immutable
data class SavedClientSession(
    val hostSessionId: String,
    val hostDeviceId: String,
    val hostDeviceName: String,
    val hostIp: String,
    val hostPort: Int,
    val certSha256: String,
    val deviceId: String,
    val deviceName: String,
    val resumeKeyHex: String,
    val epoch: Int,
    val savedAtEpochMs: Long
) {
    fun toJsonString(): String {
        return MisuJsonCodec.encodeStringMap(
            listOf(
                "hostSessionId" to hostSessionId,
                "hostDeviceId" to hostDeviceId,
                "hostDeviceName" to hostDeviceName,
                "hostIp" to hostIp,
                "hostPort" to hostPort,
                "certSha256" to certSha256,
                "deviceId" to deviceId,
                "deviceName" to deviceName,
                "resumeKeyHex" to resumeKeyHex,
                "epoch" to epoch,
                "savedAtEpochMs" to savedAtEpochMs
            )
        )
    }

    companion object {
        fun fromJsonString(raw: String): Result<SavedClientSession> = runCatching {
            val map = MisuJsonCodec.decodeFlatObject(raw)
            val hostSessionId = map.getValue("hostSessionId").trim()
            val hostIp = map.getValue("hostIp").trim()
            val hostPort = map.getValue("hostPort").toInt()
            val certSha256 = map.getValue("certSha256").trim()
            val deviceId = map.getValue("deviceId").trim()
            val resumeKeyHex = map.getValue("resumeKeyHex").trim()
            require(hostSessionId.isNotEmpty() && hostIp.isNotEmpty() && hostPort in 1..65535)
            require(certSha256.length == 64 && deviceId.isNotEmpty() && resumeKeyHex.isNotEmpty())
            SavedClientSession(
                hostSessionId = hostSessionId,
                hostDeviceId = map["hostDeviceId"].orEmpty().trim(),
                hostDeviceName = map["hostDeviceName"].orEmpty().ifBlank { "Misu Host" },
                hostIp = hostIp,
                hostPort = hostPort,
                certSha256 = certSha256,
                deviceId = deviceId,
                deviceName = map["deviceName"].orEmpty(),
                resumeKeyHex = resumeKeyHex,
                epoch = map["epoch"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
                savedAtEpochMs = map["savedAtEpochMs"]?.toLongOrNull() ?: 0L
            )
        }
    }
}

/**
 * Single Source of Truth held inside MisuPlaybackService.
 * Contains zero fake or pre-populated tracks/peers.
 */
@Immutable
data class SessionState(
    val phase: ProtocolPhase = ProtocolPhase.IDLE,
    val role: SessionRole = SessionRole.NONE,
    val localDeviceId: String = "",
    val localDeviceName: String = "",
    val connectedHostDeviceId: String = "",
    val connectedHostDeviceName: String = "",
    val wifiIpAddress: String? = null,
    val boundPort: Int = 0,
    val rotatingNsdId: String = "",
    val sessionId: String = "",
    val sessionEpoch: Int = 1,
    val lastSequenceNumber: Long = 0L,
    val joinWindowOpen: Boolean = true,
    val maxConnectedDevices: Int = 8,
    val qrPayload: QrPairingPayload? = null,
    val qrRemainingSeconds: Int = 0,
    val pakePinCode: String = "",
    val pakeFailedAttempts: Int = 0,
    val pakePinLocked: Boolean = false,
    val certSha256: String = "",
    val currentTrack: TrackMetadata? = null,
    val trackQueue: List<TrackMetadata> = emptyList(),
    val currentQueueIndex: Int = 0,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val isPlaying: Boolean = false,
    val playbackPositionMs: Long = 0L,
    val trackDurationMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val syncedVolumeFraction: Float = 0.7f,
    val manualLatencyOffsetMs: Int = 0,
    val hardwareOutputLatencyMs: Int = 0,
    val clockOffsetMs: Double = 0.0,
    val minRttMs: Double = 0.0,
    val pingSampleCount: Int = 0,
    val syncErrorMs: Double = 0.0,
    val isSyncingClock: Boolean = false,
    val manualSyncCompletedCount: Int = 0,
    val lastManualSyncErrorMs: Double? = null,
    val lastManualSyncRttMs: Double? = null,
    val pendingApprovals: List<PairingRequest> = emptyList(),
    val connectedPeers: List<ConnectedPeer> = emptyList(),
    val discoveredHosts: List<DiscoveredHost> = emptyList(),
    val clientIsolationSuspected: Boolean = false,
    val clientJoinStep: ClientJoinStep = ClientJoinStep.IDLE,
    val clientSasCode: String = "",
    val clientDownloadPercent: Int = 0,
    val clientDownloadedBytes: Long = 0L,
    val clientTotalBytes: Long = 0L,
    val readyWaitTimedOut: Boolean = false,
    val isReconnecting: Boolean = false,
    val reconnectingHostName: String = "",
    val resumeNavigateToPlayerTick: Long = 0L,
    val wifiLockHeld: Boolean = false,
    val wakeLockHeld: Boolean = false,
    val batteryExemptionGranted: Boolean = false,
    val errorMessage: String? = null
)
