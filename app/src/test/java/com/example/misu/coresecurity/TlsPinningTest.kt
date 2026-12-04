package com.example.misu.coresecurity

import com.example.misu.model.QrPairingPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class TlsPinningTest {

    @Test
    fun `createClientPinnedSslPair rejects null, blank, malformed, and mismatched pins`() {
        val security = ClosedSessionSecurityManager()
        val (qr, _) = security.initializeNewHostSession(
            hostWifiIp = "127.0.0.1",
            port = 45000,
            sessionId = "ses-pin-tm"
        )
        val hostSsl = security.createHostSslContext()
        val hostCert = retrieveServerCertificate(hostSsl)

        // Null pin must throw CertificateException
        val (_, nullTm) = security.createClientPinnedSslPair(null)
        assertThrowsCertException {
            nullTm.checkServerTrusted(arrayOf(hostCert), "ECDHE_ECDSA")
        }

        // Empty and whitespace pins must throw CertificateException
        val (_, emptyTm) = security.createClientPinnedSslPair("")
        assertThrowsCertException {
            emptyTm.checkServerTrusted(arrayOf(hostCert), "ECDHE_ECDSA")
        }

        val (_, blankTm) = security.createClientPinnedSslPair("   ")
        assertThrowsCertException {
            blankTm.checkServerTrusted(arrayOf(hostCert), "ECDHE_ECDSA")
        }

        // Malformed non-64-hex pin must throw CertificateException
        val (_, shortTm) = security.createClientPinnedSslPair("deadbeef")
        assertThrowsCertException {
            shortTm.checkServerTrusted(arrayOf(hostCert), "ECDHE_ECDSA")
        }

        // Mismatched 64-hex pin must throw CertificateException
        val wrongHash = "0".repeat(64)
        val (_, wrongTm) = security.createClientPinnedSslPair(wrongHash)
        assertThrowsCertException {
            wrongTm.checkServerTrusted(arrayOf(hostCert), "ECDHE_ECDSA")
        }

        // Exact matching pin (including uppercase / colon formatting) must succeed
        val (_, okTm) = security.createClientPinnedSslPair(qr.certSha256.uppercase())
        okTm.checkServerTrusted(arrayOf(hostCert), "ECDHE_ECDSA")

        val colonPin = qr.certSha256.chunked(2).joinToString(":")
        val (_, colonOkTm) = security.createClientPinnedSslPair(colonPin)
        colonOkTm.checkServerTrusted(arrayOf(hostCert), "ECDHE_ECDSA")
    }

    @Test
    fun `real TLS socket handshake fails on empty or wrong pin and succeeds on valid pin`() {
        val hostSec = ClosedSessionSecurityManager()
        val (qr, _) = hostSec.initializeNewHostSession(
            hostWifiIp = "127.0.0.1",
            port = 0,
            sessionId = "ses-tls-socket"
        )
        val hostSsl = hostSec.createHostSslContext()
        val server = hostSsl.serverSocketFactory.createServerSocket(
            0,
            8,
            InetAddress.getByName("127.0.0.1")
        ) as SSLServerSocket
        val executor = Executors.newSingleThreadExecutor()

        try {
            val serverLoop = executor.submit {
                repeat(3) {
                    runCatching {
                        (server.accept() as SSLSocket).use { s ->
                            s.startHandshake()
                            s.outputStream.write("OK".toByteArray())
                            s.outputStream.flush()
                        }
                    }
                }
            }

            // 1. Empty pin fails TLS handshake
            val clientSec = ClosedSessionSecurityManager()
            val (emptyCtx, _) = clientSec.createClientPinnedSslPair("")
            val emptyFailed = runCatching {
                (emptyCtx.socketFactory.createSocket("127.0.0.1", server.localPort) as SSLSocket).use { sock ->
                    sock.soTimeout = 3_000
                    sock.startHandshake()
                }
            }.exceptionOrNull()
            assertTrue(
                "Expected SSLHandshakeException for empty pin, got $emptyFailed",
                emptyFailed is SSLHandshakeException || emptyFailed?.cause is CertificateException
            )

            // 2. Wrong pin fails TLS handshake
            val wrongHash = "f".repeat(64)
            val (wrongCtx, _) = clientSec.createClientPinnedSslPair(wrongHash)
            val wrongFailed = runCatching {
                (wrongCtx.socketFactory.createSocket("127.0.0.1", server.localPort) as SSLSocket).use { sock ->
                    sock.soTimeout = 3_000
                    sock.startHandshake()
                }
            }.exceptionOrNull()
            assertTrue(
                "Expected SSLHandshakeException for wrong pin, got $wrongFailed",
                wrongFailed is SSLHandshakeException || wrongFailed?.cause is CertificateException
            )

            // 3. Valid pin succeeds TLS handshake and reads payload
            val (validCtx, _) = clientSec.createClientPinnedSslPair(qr.certSha256)
            (validCtx.socketFactory.createSocket("127.0.0.1", server.localPort) as SSLSocket).use { sock ->
                sock.soTimeout = 3_000
                sock.startHandshake()
                val body = sock.inputStream.readBytes().toString(Charsets.UTF_8)
                assertEquals("OK", body)
            }

            serverLoop.get(5, TimeUnit.SECONDS)
        } finally {
            runCatching { server.close() }
            executor.shutdownNow()
        }
    }

    @Test
    fun `expired self-signed certificate is rejected even when SHA-256 pin matches`() {
        val expiredTimeMs = System.currentTimeMillis() - (48L * 3600L * 1000L)
        val oldSec = ClosedSessionSecurityManager(clockEpochMsProvider = { expiredTimeMs })
        val (qr, _) = oldSec.initializeNewHostSession(
            hostWifiIp = "127.0.0.1",
            port = 45001,
            sessionId = "ses-expired-cert"
        )
        val expiredCert = retrieveServerCertificate(oldSec.createHostSslContext())
        val (_, tm) = ClosedSessionSecurityManager().createClientPinnedSslPair(qr.certSha256)

        val err = runCatching {
            tm.checkServerTrusted(arrayOf(expiredCert), "ECDHE_ECDSA")
        }.exceptionOrNull()
        assertTrue(
            "Expected CertificateExpiredException, got $err",
            err is CertificateExpiredException
        )
    }

    @Test
    fun `verifyPinnedCertificateHash and QrPairingPayload reject empty or malformed pins`() {
        val security = ClosedSessionSecurityManager()
        assertTrue(security.verifyPinnedCertificateHash("", "").isFailure)
        assertTrue(security.verifyPinnedCertificateHash("abc", "abc").isFailure)

        val validHash = "a1b2c3d4".repeat(8)
        assertTrue(security.verifyPinnedCertificateHash(validHash, validHash.uppercase()).isSuccess)

        val emptyPinQr = """{"ip":"192.168.1.5","port":4444,"sessionId":"s1","secret":"${"01".repeat(16)}","certSha256":"","expiry":9999999999999}"""
        assertTrue(QrPairingPayload.fromScannedString(emptyPinQr).isFailure)
    }

    @Test
    fun `refreshQrAndPinOnly preserves active TLS cert and AEAD session key while rotating QR and PIN`() {
        val hostSec = ClosedSessionSecurityManager()
        val (qr1, pin1) = hostSec.initializeNewHostSession(
            hostWifiIp = "192.168.1.10",
            port = 45123,
            sessionId = "ses-refresh"
        )
        val clientSec = ClosedSessionSecurityManager()
        clientSec.installClientSessionKey(hostSec.exportCurrentSessionKeyHex(), hostSec.getActiveEpoch())

        val (qr2, pin2) = hostSec.refreshQrAndPinOnly(
            hostWifiIp = "192.168.1.10",
            port = 45123,
            sessionId = "ses-refresh"
        )

        // TLS certificate fingerprint & active AEAD key/epoch stay identical for connected peers
        assertEquals(qr1.certSha256, qr2.certSha256)
        assertEquals(1, hostSec.getActiveEpoch())
        assertNotEquals(qr1.secretHex, qr2.secretHex)

        // Connected client can still decrypt AEAD messages after Host refreshes QR/PIN
        val cipher = hostSec.encryptAead(
            plaintext = """{"cmd":"PING"}""",
            sessionId = "ses-refresh",
            epoch = 1,
            seq = 1L,
            senderId = "host-1"
        )
        val decrypted = clientSec.decryptAndVerifyAead(
            ciphertextHex = cipher,
            sessionId = "ses-refresh",
            epoch = 1,
            seq = 1L,
            senderId = "host-1"
        )
        assertTrue(decrypted.isSuccess)
        assertEquals("""{"cmd":"PING"}""", decrypted.getOrThrow())

        // Mutual SRP-6a M2 verification succeeds with the refreshed PIN
        val (saltHex, serverBHex) = hostSec.startSrp6ServerHandshake("dev-1").getOrThrow()
        val srpClient = clientSec.createSrp6Client()
        val (clientAHex, clientM1Hex) = clientSec.computeSrp6ClientProof(
            srpClient = srpClient,
            sessionId = "ses-refresh",
            pinCode = pin2,
            saltHex = saltHex,
            serverBHex = serverBHex
        ).getOrThrow()
        val m2Hex = hostSec.verifySrp6ClientProof("dev-1", clientAHex, clientM1Hex).getOrThrow()
        assertTrue(clientSec.verifySrp6ServerEvidence(srpClient, m2Hex))
        assertFalse(clientSec.verifySrp6ServerEvidence(srpClient, "deadbeef"))
        // Old PIN reference kept used cleanly in test assertion when different
        assertTrue(pin2.length == 6 && pin1.length == 6)

        // Allowlisted ECDSA reconnect signature verification
        hostSec.approveDevice("dev-1", clientSec.localPublicKeyHex)
        val challenge = "ses-refresh|dev-1|1|1750000000000|abcd"
        val sig = clientSec.signReconnectChallenge(challenge)
        assertTrue(hostSec.verifyAllowlistedPeerSignature("dev-1", challenge, sig))
        assertFalse(hostSec.verifyAllowlistedPeerSignature("dev-1", "$challenge|tampered", sig))
        assertFalse(hostSec.verifyAllowlistedPeerSignature("dev-unknown", challenge, sig))
    }

    @Test
    fun `prepareHostTlsCertificate keeps tlsCertSha256 identical across createHostSslContext and initializeNewHostSession`() {
        val security = ClosedSessionSecurityManager()
        security.prepareHostTlsCertificate("192.168.1.50")
        val preparedSha256 = security.tlsCertSha256
        assertEquals(64, preparedSha256.length)

        val hostSsl = security.createHostSslContext()
        assertEquals(preparedSha256, security.tlsCertSha256)

        val (qr, _) = security.initializeNewHostSession(
            hostWifiIp = "192.168.1.50",
            port = 45124,
            sessionId = "ses-prepared-cert"
        )
        assertEquals(preparedSha256, security.tlsCertSha256)
        assertEquals(preparedSha256, qr.certSha256)

        // Verify the certificate presented by the server SSLContext matches the QR pin
        val servedCert = retrieveServerCertificate(hostSsl)
        val (_, pinnedTm) = ClosedSessionSecurityManager().createClientPinnedSslPair(qr.certSha256)
        pinnedTm.checkServerTrusted(arrayOf(servedCert), "ECDHE_ECDSA")
    }

    private fun retrieveServerCertificate(sslContext: SSLContext): X509Certificate {
        val server = sslContext.serverSocketFactory.createServerSocket(
            0,
            4,
            InetAddress.getByName("127.0.0.1")
        ) as SSLServerSocket
        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverFuture = executor.submit {
                runCatching {
                    (server.accept() as SSLSocket).use { it.startHandshake() }
                }
            }
            var captured: X509Certificate? = null
            // Test-only observer TrustManager strictly to extract the generated test X509Certificate object
            val observerTm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    captured = chain?.firstOrNull()
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val captureCtx = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<TrustManager>(observerTm), null)
            }
            (captureCtx.socketFactory.createSocket("127.0.0.1", server.localPort) as SSLSocket).use { sock ->
                sock.soTimeout = 3_000
                sock.startHandshake()
            }
            serverFuture.get(5, TimeUnit.SECONDS)
            return requireNotNull(captured)
        } finally {
            runCatching { server.close() }
            executor.shutdownNow()
        }
    }

    private fun assertThrowsCertException(block: () -> Unit) {
        val err = runCatching { block() }.exceptionOrNull()
        assertTrue("Expected CertificateException, got $err", err is CertificateException)
    }
}
