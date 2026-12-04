package com.example.misu.coresecurity

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.example.misu.model.QrPairingPayload
import com.example.misu.util.MisuLogger
import com.google.crypto.tink.subtle.AesGcmJce
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.crypto.agreement.srp.SRP6Client
import org.bouncycastle.crypto.agreement.srp.SRP6Server
import org.bouncycastle.crypto.agreement.srp.SRP6StandardGroups
import org.bouncycastle.crypto.agreement.srp.SRP6VerifierGenerator
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.SRP6GroupParameters
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Security
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Date
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.math.abs

/**
 * Closed-Session Security Engine (§7) using vetted libraries (Google Tink + BouncyCastle + Android Keystore):
 * 1. Self-signed TLS 1.3 X.509 certificate generated via BouncyCastle X509v3CertificateBuilder,
 *    with strict SHA-256 certificate pinning X509TrustManager on the client.
 * 2. Ephemeral QR code (3-minute expiry, single-use) authenticated via HMAC-SHA256 challenge-response
 *    bound to the TLS certificate fingerprint (128-bit secret never travels in plaintext).
 * 3. RFC 5054 SRP-6a PAKE via BouncyCastle (SRP6Server, SRP6Client, SRP6VerifierGenerator) for the
 *    6-digit PIN so the PIN never travels over the wire and offline brute-force is impossible.
 *    3 wrong attempts invalidate and lock the PIN.
 * 4. 4-digit SAS derived from both parties' public keys + TLS cert hash for Host approval.
 * 5. Android Keystore ECDSA P-256 per-device key pair + Host in-memory allowlist + signed resume tokens.
 * 6. Google Tink AesGcmJce AEAD with monotonic counters + BouncyCastle HKDF-SHA256 session keys,
 *    rotated every 60 minutes and immediately upon any Kick.
 * 7. 5-minute HMAC-SHA256 file download tokens bound to (deviceId, fileId, epoch).
 * 8. Per-IP handshake rate limiter (5/min/IP).
 */
class ClosedSessionSecurityManager(
    private val clockEpochMsProvider: () -> Long = { System.currentTimeMillis() },
    private val deviceIdentityKeyPairOverride: KeyPair? = null
) {
    private val secureRandom = SecureRandom()
    private val srpGroup: SRP6GroupParameters = SRP6StandardGroups.rfc5054_2048

    private var sessionSecret128 = ByteArray(16)
    private var currentSessionKey256 = ByteArray(32)
    private var hkdfSalt = ByteArray(16)
    private var currentEpoch: Int = 1
    private var activeSessionId: String = ""
    private var lastKeyRotationMs: Long = clockEpochMsProvider()

    private var activeQrPayload: QrPairingPayload? = null
    private val pendingQrChallenges = HashMap<String, String>() // clientDeviceId -> challengeHex

    // SRP-6a PAKE server state
    private var activePakePin: String = ""
    private var srpSalt = ByteArray(16)
    private var srpVerifier: BigInteger? = null
    private val activeSrpServers = HashMap<String, SRP6Server>()
    private val activeSrpServerPublicB = HashMap<String, BigInteger>()
    private var failedPinAttempts: Int = 0
    private var isPinVoided: Boolean = false

    // Host Allowlist: deviceId -> publicKeyHex
    private val allowlistedPublicKeys = LinkedHashMap<String, String>()
    private val bannedDeviceIds = LinkedHashSet<String>()

    // Anti-replay counter tracking per sender in current epoch
    private val peerSequenceCounters = HashMap<String, Long>()
    // Anti-replay tracking for PAIR_RESUME proofs (deviceId -> (nonceHex -> timestampMs))
    private val usedResumeNonces = HashMap<String, HashMap<String, Long>>()
    private val lastResumeEpochByDevice = HashMap<String, Int>()

    // Rate limiting: max 5 handshakes / min / IP
    private val ipHandshakeHistory = HashMap<String, MutableList<Long>>()

    // Ephemeral self-signed TLS 1.3 KeyPair + X509Certificate (generated off Main Thread when hosting)
    private var tlsKeyPair: KeyPair? = null
    private var tlsCertificate: X509Certificate? = null
    var tlsCertSha256: String = ""
        private set

    // Device identity key pair (Android Keystore hardware-backed when available)
    private val deviceIdentityKeyPair: KeyPair by lazy {
        deviceIdentityKeyPairOverride ?: loadOrCreateDeviceIdentityKeyPair()
    }
    val localPublicKeyHex: String by lazy { deviceIdentityKeyPair.public.encoded.toHex() }

    init {
        deriveInitialSessionKeys()
    }

    @Synchronized
    private fun ensureBouncyCastleProvider() {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(BouncyCastleProvider())
        }
    }

    @Synchronized
    private fun generateEphemeralSelfSignedTlsCertificate(hostIp: String? = null) {
        ensureBouncyCastleProvider()
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        val kp = kpg.generateKeyPair()
        tlsKeyPair = kp

        val now = clockEpochMsProvider()
        val notBefore = Date(now - 60_000L)
        val notAfter = Date(now + 24L * 3600L * 1000L)
        val subject = X500Name("CN=MisuClosedSessionHost, O=MisuPlayer")
        val serial = BigInteger(128, secureRandom).abs()

        val certBuilder = JcaX509v3CertificateBuilder(
            subject,
            serial,
            notBefore,
            notAfter,
            subject,
            kp.public
        )
        if (!hostIp.isNullOrBlank()) {
            runCatching {
                InetAddress.getByName(hostIp)
                val san = GeneralNames(GeneralName(GeneralName.iPAddress, hostIp.trim()))
                certBuilder.addExtension(Extension.subjectAlternativeName, false, san)
            }
        }
        val signer = JcaContentSignerBuilder("SHA256withECDSA").build(kp.private)
        val certHolder = certBuilder.build(signer)
        val cert = JcaX509CertificateConverter().getCertificate(certHolder)
        tlsCertificate = cert
        tlsCertSha256 = sha256Hex(cert.encoded)
    }

    @Synchronized
    private fun ensureTlsCertificateInitialized() {
        if (tlsKeyPair == null || tlsCertificate == null) {
            generateEphemeralSelfSignedTlsCertificate()
        }
    }

    /**
     * Generates a fresh ephemeral self-signed TLS certificate for [hostIp] before starting the Host server.
     */
    @Synchronized
    fun prepareHostTlsCertificate(hostIp: String) {
        generateEphemeralSelfSignedTlsCertificate(hostIp = hostIp)
    }

    /**
     * Builds the Host's SSLContext using the ephemeral self-signed X.509 certificate.
     */
    @Synchronized
    fun createHostSslContext(): SSLContext {
        ensureTlsCertificateInitialized()
        val kp = checkNotNull(tlsKeyPair)
        val cert = checkNotNull(tlsCertificate)
        val ks = KeyStore.getInstance(KeyStore.getDefaultType())
        ks.load(null, null)
        val password = "misu".toCharArray()
        ks.setKeyEntry("host_tls", kp.private, password, arrayOf(cert))

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, password)

        val sslContext = runCatching { SSLContext.getInstance("TLSv1.3") }
            .getOrElse { SSLContext.getInstance("TLS") }
        sslContext.init(kmf.keyManagers, null, secureRandom)
        return sslContext
    }

    /**
     * Builds the Client's SSLContext + X509TrustManager that strictly pins [expectedCertSha256].
     * Fails closed: if [expectedCertSha256] is null, blank, malformed, or does not match the
     * server's leaf certificate SHA-256, the TLS handshake immediately throws CertificateException.
     */
    fun createClientPinnedSslPair(expectedCertSha256: String?): Pair<SSLContext, X509TrustManager> {
        val normalizedExpected = normalizeSha256Hex(expectedCertSha256)
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client certificates not supported")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    MisuLogger.logSecurity(false, "TLS_PIN", "Empty server certificate chain")
                    throw CertificateException("Empty server certificate chain")
                }
                if (normalizedExpected == null) {
                    MisuLogger.logSecurity(false, "TLS_PIN", "Rejected server certificate: missing or invalid TLS pin")
                    throw CertificateException("TLS certificate pin is required")
                }
                val serverCert = chain[0]
                serverCert.checkValidity()
                val actualSha256 = sha256Hex(serverCert.encoded)
                if (!constantTimeEquals(normalizedExpected, actualSha256)) {
                    MisuLogger.logSecurity(
                        false,
                        "TLS_PIN",
                        "Certificate SHA-256 pin mismatch! Expected $normalizedExpected, got $actualSha256"
                    )
                    throw CertificateException("Certificate pin mismatch")
                }
                MisuLogger.logSecurity(true, "TLS_PIN", "Verified server TLS certificate SHA-256=${actualSha256.take(16)}...")
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val sslContext = runCatching { SSLContext.getInstance("TLSv1.3") }
            .getOrElse { SSLContext.getInstance("TLS") }
        sslContext.init(null, arrayOf<TrustManager>(trustManager), secureRandom)
        return sslContext to trustManager
    }

    /**
     * Builds an explicit Trust-On-First-Use SSLContext + X509TrustManager used ONLY for the
     * initial Manual-PIN SRP-6a PAKE bootstrap connection before the client knows the Host's
     * certificate hash. Callers MUST immediately verify the observed leaf certificate hash
     * against the PAKE handshake + SRP-6a M2 + locally-derived 4-digit SAS, and pin that hash
     * via [createClientPinnedSslPair] for file downloads and reconnects.
     */
    fun createClientPakeBootstrapSslPair(): Pair<SSLContext, X509TrustManager> {
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client certificates not supported")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    MisuLogger.logSecurity(false, "TLS_PAKE_BOOTSTRAP", "Empty server certificate chain")
                    throw CertificateException("Empty server certificate chain")
                }
                val serverCert = chain[0]
                serverCert.checkValidity()
                val actualSha256 = sha256Hex(serverCert.encoded)
                MisuLogger.logSecurity(
                    true,
                    "TLS_PAKE_BOOTSTRAP",
                    "Observed Host TLS certificate for PAKE bootstrap SHA-256=${actualSha256.take(16)}..."
                )
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val sslContext = runCatching { SSLContext.getInstance("TLSv1.3") }
            .getOrElse { SSLContext.getInstance("TLS") }
        sslContext.init(null, arrayOf<TrustManager>(trustManager), secureRandom)
        return sslContext to trustManager
    }

    /**
     * Verifies a peer's TLS certificate SHA-256 directly (used by unit tests and QR handshake).
     */
    fun verifyPinnedCertificateHash(expectedCertSha256: String, actualCertSha256: String): Result<Unit> {
        val normalizedExpected = normalizeSha256Hex(expectedCertSha256)
            ?: return Result.failure(SecurityException("Missing or invalid expected TLS certificate pin"))
        val normalizedActual = normalizeSha256Hex(actualCertSha256)
            ?: return Result.failure(SecurityException("Missing or invalid actual TLS certificate hash"))
        return if (constantTimeEquals(normalizedExpected, normalizedActual)) {
            MisuLogger.logSecurity(true, "CERT_PIN", "Certificate fingerprint matched")
            Result.success(Unit)
        } else {
            MisuLogger.logSecurity(false, "CERT_PIN", "Certificate fingerprint mismatch")
            Result.failure(SecurityException("TLS certificate fingerprint pin mismatch"))
        }
    }

    private fun loadOrCreateDeviceIdentityKeyPair(): KeyPair {
        return try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val alias = "misu_device_ec_p256"
            if (!ks.containsAlias(alias)) {
                val kpg = KeyPairGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_EC,
                    "AndroidKeyStore"
                )
                val spec = KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
                )
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build()
                kpg.initialize(spec)
                kpg.generateKeyPair()
            } else {
                val entry = ks.getEntry(alias, null) as KeyStore.PrivateKeyEntry
                KeyPair(entry.certificate.publicKey, entry.privateKey)
            }
        } catch (_: Throwable) {
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
            kpg.generateKeyPair()
        }
    }

    /**
     * Initializes a new closed Host session with a fresh 128-bit random secret,
     * single-use 3-minute expiring QR, and RFC 5054 SRP-6a PAKE verifier for a 6-digit PIN.
     */
    @Synchronized
    fun initializeNewHostSession(
        hostWifiIp: String,
        port: Int,
        sessionId: String,
        qrTtlMs: Long = 3 * 60 * 1000L
    ): Pair<QrPairingPayload, String> {
        ensureTlsCertificateInitialized()
        secureRandom.nextBytes(sessionSecret128)
        secureRandom.nextBytes(hkdfSalt)
        secureRandom.nextBytes(srpSalt)
        currentEpoch = 1
        activeSessionId = sessionId
        failedPinAttempts = 0
        isPinVoided = false
        allowlistedPublicKeys.clear()
        bannedDeviceIds.clear()
        peerSequenceCounters.clear()
        usedResumeNonces.clear()
        lastResumeEpochByDevice.clear()
        pendingQrChallenges.clear()
        activeSrpServers.clear()
        activeSrpServerPublicB.clear()

        currentSessionKey256 = deriveHkdfKey(
            ikm = sessionSecret128,
            salt = hkdfSalt,
            info = "misu-session-aead-epoch-$currentEpoch".toByteArray(StandardCharsets.UTF_8),
            length = 32
        )
        lastKeyRotationMs = clockEpochMsProvider()

        return issueFreshQrAndPakeCredentialsLocked(
            hostWifiIp = hostWifiIp,
            port = port,
            sessionId = sessionId,
            qrTtlMs = qrTtlMs,
            logTag = "SESSION_INIT",
            logDetail = "Created closed session $sessionId (QR TTL=180s, SRP-6a 2048-bit active)"
        )
    }

    /**
     * Rotates the single-use QR secret and 6-digit SRP-6a PIN without regenerating the running
     * TLS server certificate or disrupting AEAD keys of already-connected clients.
     */
    @Synchronized
    fun refreshQrAndPinOnly(
        hostWifiIp: String,
        port: Int,
        sessionId: String,
        qrTtlMs: Long = 3 * 60 * 1000L
    ): Pair<QrPairingPayload, String> {
        if (tlsKeyPair == null || tlsCertificate == null) {
            generateEphemeralSelfSignedTlsCertificate(hostIp = hostWifiIp)
        }
        secureRandom.nextBytes(sessionSecret128)
        secureRandom.nextBytes(srpSalt)
        failedPinAttempts = 0
        isPinVoided = false
        pendingQrChallenges.clear()
        activeSrpServers.clear()
        activeSrpServerPublicB.clear()

        return issueFreshQrAndPakeCredentialsLocked(
            hostWifiIp = hostWifiIp,
            port = port,
            sessionId = sessionId,
            qrTtlMs = qrTtlMs,
            logTag = "QR_PIN_REFRESH",
            logDetail = "Refreshed QR & SRP-6a PIN for session $sessionId without breaking active peers"
        )
    }

    private fun issueFreshQrAndPakeCredentialsLocked(
        hostWifiIp: String,
        port: Int,
        sessionId: String,
        qrTtlMs: Long,
        logTag: String,
        logDetail: String
    ): Pair<QrPairingPayload, String> {
        val pinNumber = secureRandom.nextInt(900_000) + 100_000
        activePakePin = pinNumber.toString()

        // Generate BouncyCastle SRP-6a verifier v = g^x mod N where x = H(s | H(I | ":" | P))
        val verifierGen = SRP6VerifierGenerator()
        verifierGen.init(srpGroup, SHA256Digest())
        srpVerifier = verifierGen.generateVerifier(
            srpSalt,
            sessionId.toByteArray(StandardCharsets.UTF_8),
            activePakePin.toByteArray(StandardCharsets.UTF_8)
        )

        val qr = QrPairingPayload(
            ip = hostWifiIp,
            port = port,
            sessionId = sessionId,
            secretHex = sessionSecret128.toHex(),
            certSha256 = tlsCertSha256,
            expiresAtEpochMs = clockEpochMsProvider() + qrTtlMs,
            consumed = false
        )
        activeQrPayload = qr
        MisuLogger.logSecurity(true, logTag, logDetail)
        return qr to activePakePin
    }

    /**
     * Enforces per-IP handshake rate limiting: max 5 handshakes per 60 seconds per IP (§7.6).
     */
    @Synchronized
    fun checkHandshakeRateLimit(clientIp: String, maxPerMinute: Int = 5): Boolean {
        val now = clockEpochMsProvider()
        val timestamps = ipHandshakeHistory.getOrPut(clientIp) { mutableListOf() }
        timestamps.removeAll { now - it > 60_000L }
        if (timestamps.size >= maxPerMinute) {
            MisuLogger.logSecurity(false, "RATE_LIMIT", "IP $clientIp exceeded $maxPerMinute handshakes/min")
            return false
        }
        timestamps.add(now)
        return true
    }

    /**
     * Step 1 of QR HMAC Challenge-Response:
     * Host checks that QR is not expired and not already consumed, then issues a 256-bit challenge nonce.
     */
    @Synchronized
    fun issueQrChallenge(clientDeviceId: String): Result<String> {
        if (clientDeviceId in bannedDeviceIds) {
            MisuLogger.logSecurity(false, "QR_CHALLENGE", "Device $clientDeviceId is banned")
            return Result.failure(SecurityException("Device is banned"))
        }
        val qr = activeQrPayload ?: return Result.failure(SecurityException("No active QR session"))
        val now = clockEpochMsProvider()
        if (qr.consumed) {
            MisuLogger.logSecurity(false, "QR_CHALLENGE", "QR already used (single-use policy)")
            return Result.failure(SecurityException("QR code has already been used"))
        }
        if (qr.isExpired(now)) {
            MisuLogger.logSecurity(false, "QR_CHALLENGE", "QR expired at ${qr.expiresAtEpochMs}")
            return Result.failure(SecurityException("QR code has expired"))
        }
        val nonce = ByteArray(32).also { secureRandom.nextBytes(it) }.toHex()
        pendingQrChallenges[clientDeviceId] = nonce
        return Result.success(nonce)
    }

    /**
     * Client computes HMAC-SHA256 challenge response bound to the TLS certificate SHA-256
     * so the 128-bit QR secret is never sent over the wire.
     */
    fun computeClientQrChallengeResponse(
        qrSecretHex: String,
        challengeNonceHex: String,
        clientDeviceId: String,
        clientPublicKeyHex: String,
        pinnedCertSha256: String
    ): String {
        val secretBytes = qrSecretHex.hexToBytes()
        val data = "$challengeNonceHex|$clientDeviceId|$clientPublicKeyHex|${pinnedCertSha256.lowercase(Locale.ROOT)}"
            .toByteArray(StandardCharsets.UTF_8)
        return hmacSha256Hex(secretBytes, data)
    }

    /**
     * Step 2 of QR HMAC Challenge-Response:
     * Host verifies the client's HMAC proof and marks the QR as single-use consumed.
     */
    @Synchronized
    fun verifyQrChallengeResponse(
        clientDeviceId: String,
        clientPublicKeyHex: String,
        clientHmacHex: String,
        clientPinnedCertSha256: String
    ): Result<Unit> {
        val qr = activeQrPayload ?: return Result.failure(SecurityException("No active QR"))
        val now = clockEpochMsProvider()
        if (qr.consumed) {
            MisuLogger.logSecurity(false, "QR_VERIFY", "Rejected reused single-use QR")
            return Result.failure(SecurityException("QR code already consumed"))
        }
        if (qr.isExpired(now)) {
            MisuLogger.logSecurity(false, "QR_VERIFY", "Rejected expired QR")
            return Result.failure(SecurityException("QR code expired"))
        }
        if (!constantTimeEquals(
                qr.certSha256.lowercase(Locale.ROOT),
                clientPinnedCertSha256.lowercase(Locale.ROOT)
            )
        ) {
            MisuLogger.logSecurity(false, "QR_VERIFY", "TLS certificate pin mismatch")
            return Result.failure(SecurityException("TLS certificate pin mismatch"))
        }
        val challengeNonce = pendingQrChallenges.remove(clientDeviceId)
            ?: return Result.failure(SecurityException("Missing QR challenge nonce"))

        val expectedHmac = computeClientQrChallengeResponse(
            qrSecretHex = qr.secretHex,
            challengeNonceHex = challengeNonce,
            clientDeviceId = clientDeviceId,
            clientPublicKeyHex = clientPublicKeyHex,
            pinnedCertSha256 = qr.certSha256
        )

        return if (constantTimeEquals(expectedHmac, clientHmacHex)) {
            activeQrPayload = qr.copy(consumed = true)
            MisuLogger.logSecurity(true, "QR_VERIFY", "Verified QR challenge-response for $clientDeviceId (QR marked consumed)")
            Result.success(Unit)
        } else {
            MisuLogger.logSecurity(false, "QR_VERIFY", "Invalid QR HMAC challenge proof from $clientDeviceId")
            Result.failure(SecurityException("Invalid QR HMAC response"))
        }
    }

    /**
     * Real RFC 5054 SRP-6a PAKE Flow via BouncyCastle:
     * Step 1 (Client): generates client ephemeral credentials A = g^a mod N.
     */
    fun createSrp6Client(): SRP6Client {
        return SRP6Client().apply {
            init(srpGroup, SHA256Digest(), secureRandom)
        }
    }

    fun getSrpSaltHex(): String = srpSalt.toHex()

    /**
     * Step 2 (Host): receives client's request, checks 3-strike lockout, initializes SRP6Server
     * with verifier v, and returns (saltHex, serverPublicBHex).
     */
    @Synchronized
    fun startSrp6ServerHandshake(clientDeviceId: String): Result<Pair<String, String>> {
        if (clientDeviceId in bannedDeviceIds) {
            MisuLogger.logSecurity(false, "PAKE_INIT", "Banned device $clientDeviceId")
            return Result.failure(SecurityException("Device is banned"))
        }
        if (isPinVoided || srpVerifier == null) {
            MisuLogger.logSecurity(false, "PAKE_INIT", "PIN is locked after 3 failed attempts")
            return Result.failure(SecurityException("PIN locked after 3 wrong attempts"))
        }
        val server = SRP6Server()
        server.init(srpGroup, srpVerifier, SHA256Digest(), secureRandom)
        val bPub = server.generateServerCredentials()
        activeSrpServers[clientDeviceId] = server
        activeSrpServerPublicB[clientDeviceId] = bPub
        return Result.success(srpSalt.toHex() to bPub.toString(16))
    }

    /**
     * Step 3 (Client): processes server (saltHex, BHex) with user-entered 6-digit PIN,
     * computes shared secret S and client evidence message M1 (never sending the PIN!).
     */
    fun computeSrp6ClientProof(
        srpClient: SRP6Client,
        sessionId: String,
        pinCode: String,
        saltHex: String,
        serverBHex: String
    ): Result<Pair<String, String>> = runCatching {
        val saltBytes = saltHex.hexToBytes()
        val serverB = BigInteger(serverBHex, 16)
        val clientA = srpClient.generateClientCredentials(
            saltBytes,
            sessionId.toByteArray(StandardCharsets.UTF_8),
            pinCode.toByteArray(StandardCharsets.UTF_8)
        )
        srpClient.calculateSecret(serverB)
        val m1 = srpClient.calculateClientEvidenceMessage()
        clientA.toString(16) to m1.toString(16)
    }

    /**
     * Step 4 (Host): verifies Client's SRP-6a public value A and evidence M1.
     * On failure, increments failedPinAttempts; on the 3rd failure, permanently voids the PIN.
     */
    @Synchronized
    fun verifySrp6ClientProof(
        clientDeviceId: String,
        clientAHex: String,
        clientM1Hex: String
    ): Result<String> {
        if (isPinVoided) {
            MisuLogger.logSecurity(false, "PAKE_VERIFY", "PIN is voided after 3 failed attempts")
            return Result.failure(SecurityException("PIN locked after 3 failed attempts"))
        }
        val server = activeSrpServers.remove(clientDeviceId)
            ?: return Result.failure(SecurityException("No active SRP-6a handshake for $clientDeviceId"))
        activeSrpServerPublicB.remove(clientDeviceId)

        return try {
            val clientA = BigInteger(clientAHex, 16)
            val clientM1 = BigInteger(clientM1Hex, 16)
            server.calculateSecret(clientA)
            val verified = server.verifyClientEvidenceMessage(clientM1)
            if (verified) {
                failedPinAttempts = 0
                val m2 = server.calculateServerEvidenceMessage()
                MisuLogger.logSecurity(true, "PAKE_VERIFY", "SRP-6a zero-knowledge PIN proof verified for $clientDeviceId")
                Result.success(m2.toString(16))
            } else {
                recordFailedPinAttempt(clientDeviceId)
            }
        } catch (_: Exception) {
            recordFailedPinAttempt(clientDeviceId)
        }
    }

    /**
     * Step 5 (Client): verifies the Host's SRP-6a server evidence message M2 to confirm
     * mutual knowledge of the 6-digit PIN without exposing it over the wire.
     */
    fun verifySrp6ServerEvidence(srpClient: SRP6Client, serverM2Hex: String): Boolean {
        if (serverM2Hex.isBlank()) return false
        return try {
            val m2 = BigInteger(serverM2Hex.trim(), 16)
            srpClient.verifyServerEvidenceMessage(m2)
        } catch (_: Exception) {
            false
        }
    }

    private fun recordFailedPinAttempt(clientDeviceId: String): Result<String> {
        failedPinAttempts += 1
        if (failedPinAttempts >= 3) {
            isPinVoided = true
            activePakePin = ""
            srpVerifier = null
            activeSrpServers.clear()
            MisuLogger.logSecurity(false, "PAKE_LOCKOUT", "3 wrong PIN attempts by $clientDeviceId — PIN voided!")
        } else {
            MisuLogger.logSecurity(false, "PAKE_VERIFY", "Wrong PIN proof from $clientDeviceId ($failedPinAttempts/3)")
        }
        return Result.failure(SecurityException("Wrong PIN ($failedPinAttempts/3 attempts)"))
    }

    /**
     * Computes deterministic 4-digit SAS (Short Authentication String) shown on both phones
     * during Host approval (§7.2).
     */
    fun deriveFourDigitSas(
        sessionId: String,
        clientDeviceId: String,
        clientPublicKeyHex: String,
        hostCertSha256: String = tlsCertSha256
    ): String {
        val input = "$sessionId|$clientDeviceId|${clientPublicKeyHex.lowercase(Locale.ROOT)}|${hostCertSha256.lowercase(Locale.ROOT)}"
            .toByteArray(StandardCharsets.UTF_8)
        val digest = sha256Bytes(input)
        val code = (((digest[0].toInt() and 0xFF) shl 8) or (digest[1].toInt() and 0xFF)) % 10_000
        return String.format(Locale.US, "%04d", code)
    }

    @Synchronized
    fun approveDevice(deviceId: String, publicKeyHex: String) {
        if (deviceId !in bannedDeviceIds) {
            allowlistedPublicKeys[deviceId] = publicKeyHex
            MisuLogger.logSecurity(true, "ALLOWLIST", "Added device $deviceId public key to Host allowlist")
        }
    }

    @Synchronized
    fun isDeviceBanned(deviceId: String): Boolean = deviceId in bannedDeviceIds

    @Synchronized
    fun isDeviceAllowlisted(deviceId: String, publicKeyHex: String? = null): Boolean {
        if (deviceId in bannedDeviceIds) return false
        val savedKey = allowlistedPublicKeys[deviceId] ?: return false
        return publicKeyHex == null || constantTimeEquals(
            savedKey.lowercase(Locale.ROOT),
            publicKeyHex.lowercase(Locale.ROOT)
        )
    }

    /**
     * Signs a reconnect resume challenge with the device's hardware-backed Android Keystore EC key.
     */
    fun signReconnectChallenge(challengeText: String): String {
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initSign(deviceIdentityKeyPair.private)
        signature.update(challengeText.toByteArray(StandardCharsets.UTF_8))
        return signature.sign().toHex()
    }

    /**
     * Verifies a peer's ECDSA P-256 reconnect resume signature against its allowlisted public key.
     */
    @Synchronized
    fun verifyAllowlistedPeerSignature(
        deviceId: String,
        challengeText: String,
        signatureHex: String
    ): Boolean {
        if (deviceId in bannedDeviceIds) return false
        val pubHex = allowlistedPublicKeys[deviceId]?.takeIf { it.isNotBlank() } ?: return false
        return try {
            val pubKey = KeyFactory.getInstance("EC")
                .generatePublic(X509EncodedKeySpec(pubHex.hexToBytes()))
            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initVerify(pubKey)
            sig.update(challengeText.toByteArray(StandardCharsets.UTF_8))
            sig.verify(signatureHex.hexToBytes())
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Verifies and consumes a signed PAIR_RESUME proof from an allowlisted device.
     * Enforces: non-banned, allowlisted, exact active sessionId, ±60s timestamp window,
     * valid monotonic epoch (1..currentEpoch and >= previous resume epoch for this device),
     * single-use nonce anti-replay, and ECDSA P-256 signature verification.
     * On success, resets the peer's AEAD sequence counter so a restarted client app can resume cleanly.
     */
    @Synchronized
    fun verifyAndConsumeResumeProof(
        deviceId: String,
        sessionId: String,
        msgEpoch: Int,
        timestampMs: Long,
        nonceHex: String,
        signatureHex: String
    ): Result<Unit> {
        if (deviceId in bannedDeviceIds) {
            MisuLogger.logSecurity(false, "PAIR_RESUME", "Rejected kicked/banned device $deviceId")
            return Result.failure(SecurityException("Device was removed from session by Host"))
        }
        if (activeSessionId.isBlank() || sessionId != activeSessionId) {
            MisuLogger.logSecurity(false, "PAIR_RESUME", "Rejected resume for inactive/mismatched session '$sessionId'")
            return Result.failure(SecurityException("Session ended or mismatched"))
        }
        if (!isDeviceAllowlisted(deviceId)) {
            MisuLogger.logSecurity(false, "PAIR_RESUME", "Rejected non-allowlisted device $deviceId")
            return Result.failure(SecurityException("Device is not allowlisted"))
        }
        val cleanNonce = nonceHex.trim().lowercase(Locale.ROOT)
        if (cleanNonce.length < 16 || signatureHex.isBlank()) {
            MisuLogger.logSecurity(false, "PAIR_RESUME", "Missing or malformed resume proof from $deviceId")
            return Result.failure(SecurityException("Missing resume nonce or signature"))
        }
        val nowMs = clockEpochMsProvider()
        if (abs(nowMs - timestampMs) > 60_000L) {
            MisuLogger.logSecurity(false, "PAIR_RESUME", "Expired PAIR_RESUME timestamp from $deviceId")
            return Result.failure(SecurityException("Resume timestamp expired"))
        }
        if (msgEpoch < 1 || msgEpoch > currentEpoch) {
            MisuLogger.logSecurity(false, "PAIR_RESUME", "Invalid PAIR_RESUME epoch $msgEpoch (active=$currentEpoch)")
            return Result.failure(SecurityException("Invalid resume epoch"))
        }
        val minEpoch = lastResumeEpochByDevice[deviceId] ?: 1
        if (msgEpoch < minEpoch) {
            MisuLogger.logSecurity(false, "PAIR_RESUME", "Rejected stale PAIR_RESUME epoch $msgEpoch < $minEpoch from $deviceId")
            return Result.failure(SecurityException("Stale resume epoch"))
        }

        val deviceNonces = usedResumeNonces.getOrPut(deviceId) { HashMap() }
        deviceNonces.entries.removeIf { abs(nowMs - it.value) > 120_000L }
        if (cleanNonce in deviceNonces) {
            MisuLogger.logSecurity(false, "PAIR_RESUME_REPLAY", "Blocked replayed PAIR_RESUME nonce from $deviceId")
            return Result.failure(SecurityException("Replayed PAIR_RESUME nonce"))
        }

        val challengeText = "$sessionId|$deviceId|$msgEpoch|$timestampMs|$nonceHex"
        if (!verifyAllowlistedPeerSignature(deviceId, challengeText, signatureHex)) {
            MisuLogger.logSecurity(false, "PAIR_RESUME", "Invalid ECDSA signature in PAIR_RESUME from $deviceId")
            return Result.failure(SecurityException("Invalid PAIR_RESUME signature"))
        }

        deviceNonces[cleanNonce] = timestampMs
        lastResumeEpochByDevice[deviceId] = msgEpoch
        peerSequenceCounters.remove(deviceId)
        MisuLogger.logSecurity(true, "PAIR_RESUME", "Verified signed PAIR_RESUME for $deviceId (epoch=$msgEpoch)")
        return Result.success(Unit)
    }

    /**
     * Kicks a device, revokes its public key from the allowlist, adds it to bannedDeviceIds,
     * and immediately rotates the HKDF session key and epoch (§7.6).
     */
    @Synchronized
    fun kickDeviceAndRotateSessionKey(deviceId: String): Int {
        allowlistedPublicKeys.remove(deviceId)
        bannedDeviceIds.add(deviceId)
        peerSequenceCounters.remove(deviceId)
        usedResumeNonces.remove(deviceId)
        lastResumeEpochByDevice.remove(deviceId)
        val newEpoch = rotateSessionKeyNow()
        MisuLogger.logSecurity(true, "KICK_ROTATE", "Kicked $deviceId and rotated HKDF session key to epoch $newEpoch")
        return newEpoch
    }

    /**
     * Rotates the 256-bit AEAD session key via BouncyCastle HKDF-SHA256 (§7.3).
     */
    @Synchronized
    fun rotateSessionKeyNow(): Int {
        currentEpoch += 1
        currentSessionKey256 = deriveHkdfKey(
            ikm = currentSessionKey256,
            salt = hkdfSalt,
            info = "misu-session-rotate-epoch-$currentEpoch".toByteArray(StandardCharsets.UTF_8),
            length = 32
        )
        peerSequenceCounters.clear()
        lastKeyRotationMs = clockEpochMsProvider()
        MisuLogger.logSecurity(true, "KEY_ROTATE", "Rotated session key via HKDF-SHA256 to epoch $currentEpoch")
        return currentEpoch
    }

    @Synchronized
    fun checkHourlyKeyRotation(): Boolean {
        val now = clockEpochMsProvider()
        return if (now - lastKeyRotationMs >= 60L * 60L * 1000L) {
            rotateSessionKeyNow()
            true
        } else {
            false
        }
    }

    @Synchronized
    fun installClientSessionKey(sessionKeyHex: String, epoch: Int) {
        currentSessionKey256 = sessionKeyHex.hexToBytes()
        currentEpoch = epoch
        peerSequenceCounters.clear()
        lastKeyRotationMs = clockEpochMsProvider()
    }

    @Synchronized
    fun exportCurrentSessionKeyHex(): String = currentSessionKey256.toHex()

    /**
     * Encrypts a control message using Google Tink [AesGcmJce] AEAD with associated data
     * binding `(protocolVersion, sessionId, epoch, seq, senderId)` (§7.3).
     */
    @Synchronized
    fun encryptAead(
        plaintext: String,
        sessionId: String,
        epoch: Int,
        seq: Long,
        senderId: String
    ): String {
        val aead = AesGcmJce(currentSessionKey256)
        val aad = "v1|$sessionId|$epoch|$seq|$senderId".toByteArray(StandardCharsets.UTF_8)
        val ciphertextWithIvAndTag = aead.encrypt(plaintext.toByteArray(StandardCharsets.UTF_8), aad)
        return ciphertextWithIvAndTag.toHex()
    }

    /**
     * Decrypts and authenticates a Google Tink [AesGcmJce] AEAD control message, enforcing
     * monotonic sequence counters and epoch matching to block replay and tampering (§7.3).
     */
    @Synchronized
    fun decryptAndVerifyAead(
        ciphertextHex: String,
        sessionId: String,
        epoch: Int,
        seq: Long,
        senderId: String
    ): Result<String> {
        if (senderId in bannedDeviceIds) {
            MisuLogger.logSecurity(false, "AEAD_DECRYPT", "Rejected message from banned device $senderId")
            return Result.failure(SecurityException("Sender device is banned"))
        }
        if (epoch != currentEpoch) {
            MisuLogger.logSecurity(false, "AEAD_DECRYPT", "Rejected epoch mismatch ($epoch != $currentEpoch)")
            return Result.failure(SecurityException("Epoch mismatch: $epoch != $currentEpoch"))
        }
        val lastSeq = peerSequenceCounters[senderId] ?: 0L
        if (seq <= lastSeq) {
            MisuLogger.logSecurity(false, "AEAD_REPLAY", "Blocked replay message from $senderId: seq $seq <= $lastSeq")
            return Result.failure(SecurityException("Replay attack blocked: seq $seq <= $lastSeq"))
        }

        return try {
            val aead = AesGcmJce(currentSessionKey256)
            val aad = "v1|$sessionId|$epoch|$seq|$senderId".toByteArray(StandardCharsets.UTF_8)
            val plaintextBytes = aead.decrypt(ciphertextHex.hexToBytes(), aad)
            peerSequenceCounters[senderId] = seq
            Result.success(String(plaintextBytes, StandardCharsets.UTF_8))
        } catch (e: Exception) {
            MisuLogger.logSecurity(false, "AEAD_TAMPER", "AEAD authentication tag verification failed from $senderId")
            Result.failure(SecurityException("AEAD authentication tag verification failed", e))
        }
    }

    /**
     * Issues a short-lived (5-minute) HMAC-SHA256 file download token bound to (deviceId, fileId, epoch) (§7.4).
     */
    @Synchronized
    fun issueShortLivedFileToken(
        deviceId: String,
        fileId: String,
        ttlMs: Long = 5 * 60 * 1000L
    ): String {
        val expiresAt = clockEpochMsProvider() + ttlMs
        val data = "$deviceId|$fileId|$currentEpoch|$expiresAt".toByteArray(StandardCharsets.UTF_8)
        val macHex = hmacSha256Hex(currentSessionKey256, data)
        return "$expiresAt.$macHex"
    }

    /**
     * Verifies a 5-minute HMAC file download token. Any failure returns false so the file server
     * silently closes the socket (§7.4).
     */
    @Synchronized
    fun verifyFileServerToken(
        deviceId: String,
        fileId: String,
        token: String
    ): Boolean {
        if (!isDeviceAllowlisted(deviceId)) {
            MisuLogger.logSecurity(false, "FILE_TOKEN", "Device $deviceId is not in allowlist — dropping socket")
            return false
        }
        val parts = token.split(".")
        if (parts.size != 2) {
            MisuLogger.logSecurity(false, "FILE_TOKEN", "Malformed file token — dropping socket")
            return false
        }
        val expiresAt = parts[0].toLongOrNull() ?: return false
        if (clockEpochMsProvider() > expiresAt) {
            MisuLogger.logSecurity(false, "FILE_TOKEN", "Expired file token for $deviceId — dropping socket")
            return false
        }
        val expectedData = "$deviceId|$fileId|$currentEpoch|$expiresAt".toByteArray(StandardCharsets.UTF_8)
        val expectedMac = hmacSha256Hex(currentSessionKey256, expectedData)
        val valid = constantTimeEquals(expectedMac, parts[1])
        MisuLogger.logSecurity(valid, "FILE_TOKEN", "File token check for device=$deviceId fileId=$fileId")
        return valid
    }

    /**
     * Zeroes all session keys, secrets, verifiers, allowlists, and replay counters on session end (§7.7).
     */
    @Synchronized
    fun wipeAllSessionKeys() {
        sessionSecret128.fill(0)
        currentSessionKey256.fill(0)
        hkdfSalt.fill(0)
        srpSalt.fill(0)
        srpVerifier = null
        activeSessionId = ""
        activeQrPayload = null
        activePakePin = ""
        failedPinAttempts = 0
        isPinVoided = false
        pendingQrChallenges.clear()
        activeSrpServers.clear()
        activeSrpServerPublicB.clear()
        allowlistedPublicKeys.clear()
        bannedDeviceIds.clear()
        peerSequenceCounters.clear()
        usedResumeNonces.clear()
        lastResumeEpochByDevice.clear()
        ipHandshakeHistory.clear()
        MisuLogger.logSecurity(true, "KEY_WIPE", "Zeroed all session keys, SRP verifiers, and allowlists")
    }

    @Synchronized
    fun getFailedPinAttempts(): Int = failedPinAttempts

    @Synchronized
    fun isPinCurrentlyVoided(): Boolean = isPinVoided

    @Synchronized
    fun getActiveEpoch(): Int = currentEpoch

    @Synchronized
    fun getActiveQrPayload(): QrPairingPayload? = activeQrPayload

    private fun deriveInitialSessionKeys() {
        secureRandom.nextBytes(sessionSecret128)
        secureRandom.nextBytes(hkdfSalt)
        secureRandom.nextBytes(srpSalt)
        currentSessionKey256 = deriveHkdfKey(
            ikm = sessionSecret128,
            salt = hkdfSalt,
            info = "misu-init".toByteArray(StandardCharsets.UTF_8),
            length = 32
        )
    }

    /**
     * BouncyCastle RFC 5869 HKDF-SHA256 key derivation.
     */
    private fun deriveHkdfKey(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val hkdf = HKDFBytesGenerator(SHA256Digest())
        hkdf.init(HKDFParameters(ikm, salt, info))
        val out = ByteArray(length)
        hkdf.generateBytes(out, 0, length)
        return out
    }

    private fun hmacSha256Hex(key: ByteArray, data: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data).toHex()
    }

    private fun sha256Bytes(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    private fun sha256Hex(data: ByteArray): String =
        sha256Bytes(data).toHex()

    private fun normalizeSha256Hex(raw: String?): String? {
        val cleaned = raw?.trim()?.replace(":", "")?.lowercase(Locale.ROOT) ?: return null
        if (cleaned.length != 64) return null
        return if (cleaned.all { it in '0'..'9' || it in 'a'..'f' }) cleaned else null
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(
            a.toByteArray(StandardCharsets.UTF_8),
            b.toByteArray(StandardCharsets.UTF_8)
        )
    }
}

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(Locale.ROOT, it) }

fun String.hexToBytes(): ByteArray {
    val trimmed = trim()
    if (trimmed.isEmpty()) return ByteArray(0)
    val clean = if (trimmed.length % 2 == 0) trimmed else "0$trimmed"
    return ByteArray(clean.length / 2) { i ->
        clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
}
