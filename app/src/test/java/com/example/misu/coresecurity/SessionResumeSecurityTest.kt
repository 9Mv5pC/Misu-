package com.example.misu.coresecurity

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.misu.model.SavedClientSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class InMemoryAesGcmResumeCipher : ResumeBlobCipher {
    private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val random = SecureRandom()

    override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        val ct = cipher.doFinal(plaintext)
        return ByteArray(1 + iv.size + ct.size).apply {
            this[0] = iv.size.toByte()
            System.arraycopy(iv, 0, this, 1, iv.size)
            System.arraycopy(ct, 0, this, 1 + iv.size, ct.size)
        }
    }

    override fun decrypt(blob: ByteArray, aad: ByteArray): ByteArray {
        val ivLen = blob[0].toInt() and 0xFF
        val iv = blob.copyOfRange(1, 1 + ivLen)
        val ct = blob.copyOfRange(1 + ivLen, blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ct)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionResumeSecurityTest {

    @Test
    fun `resume store encrypts metadata at rest, never writes plaintext, and deletes cleanly`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.filesDir, "test_resume_store_${System.nanoTime()}.enc")
        val store = ClientSessionResumeStore(
            context = context,
            cipher = InMemoryAesGcmResumeCipher(),
            storageFile = file
        )

        val secretKeyHex = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
        val certPin = "0123456789abcdef".repeat(4)
        val saved = SavedClientSession(
            hostSessionId = "misu-session-999",
            hostDeviceId = "dev-host-001",
            hostDeviceName = "Pixel Host",
            hostIp = "192.168.43.1",
            hostPort = 45678,
            certSha256 = certPin,
            deviceId = "dev-client-abc",
            deviceName = "Xiaomi Client",
            resumeKeyHex = secretKeyHex,
            epoch = 2,
            savedAtEpochMs = 1_750_000_000_000L
        )

        assertTrue(store.saveSession(saved))
        assertTrue(file.exists())

        // Verify disk bytes are encrypted and do not contain plaintext sensitive values
        val rawDiskText = String(file.readBytes(), StandardCharsets.ISO_8859_1)
        assertFalse(rawDiskText.contains(saved.hostSessionId))
        assertFalse(rawDiskText.contains(saved.hostIp))
        assertFalse(rawDiskText.contains(certPin))
        assertFalse(rawDiskText.contains(secretKeyHex))
        assertFalse(rawDiskText.contains(saved.deviceId))

        // Verify round-trip decryption
        val loaded = store.loadSession()
        assertNotNull(loaded)
        assertEquals(saved, loaded)

        // Verify tampered file fails closed
        val bytes = file.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0xFF).toByte()
        file.writeBytes(bytes)
        assertNull(store.loadSession())

        // Save again and clear
        assertTrue(store.saveSession(saved))
        assertNotNull(store.loadSession())
        store.clearSession()
        assertFalse(file.exists())
        assertNull(store.loadSession())
    }

    @Test
    fun `resume store fails closed without writing plaintext if Keystore cipher fails`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.filesDir, "test_resume_fail_closed_${System.nanoTime()}.enc")
        val failingCipher = object : ResumeBlobCipher {
            override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray {
                throw IllegalStateException("Simulated Keystore unavailable")
            }

            override fun decrypt(blob: ByteArray, aad: ByteArray): ByteArray {
                throw IllegalStateException("Simulated Keystore unavailable")
            }
        }
        val store = ClientSessionResumeStore(context = context, cipher = failingCipher, storageFile = file)
        val saved = SavedClientSession(
            hostSessionId = "misu-ses",
            hostDeviceId = "dev-h",
            hostDeviceName = "Host",
            hostIp = "192.168.1.2",
            hostPort = 44000,
            certSha256 = "a".repeat(64),
            deviceId = "dev-c",
            deviceName = "Client",
            resumeKeyHex = "b".repeat(64),
            epoch = 1,
            savedAtEpochMs = 1000L
        )

        assertFalse(store.saveSession(saved))
        assertFalse(file.exists())
    }

    @Test
    fun `verifyAndConsumeResumeProof enforces ECDSA signature, single-use nonce replay, epoch, sessionId, and ban check`() {
        var nowMs = 1_750_000_000_000L
        val hostSec = ClosedSessionSecurityManager(clockEpochMsProvider = { nowMs })
        val clientSec = ClosedSessionSecurityManager(clockEpochMsProvider = { nowMs })

        val (_, _) = hostSec.initializeNewHostSession(
            hostWifiIp = "127.0.0.1",
            port = 45001,
            sessionId = "ses-resume-sec",
            qrTtlMs = 180_000L
        )
        hostSec.approveDevice("dev-c1", clientSec.localPublicKeyHex)

        // Advance clock past 3-minute QR expiry — previously approved device MUST still be able to resume!
        nowMs += 300_000L

        val nonce1 = "00112233445566778899aabbccddeeff"
        val challenge1 = "ses-resume-sec|dev-c1|1|$nowMs|$nonce1"
        val sig1 = clientSec.signReconnectChallenge(challenge1)

        // First PAIR_RESUME succeeds
        assertTrue(
            hostSec.verifyAndConsumeResumeProof(
                deviceId = "dev-c1",
                sessionId = "ses-resume-sec",
                msgEpoch = 1,
                timestampMs = nowMs,
                nonceHex = nonce1,
                signatureHex = sig1
            ).isSuccess
        )

        // Replay with identical nonceHex MUST be rejected
        assertTrue(
            hostSec.verifyAndConsumeResumeProof(
                deviceId = "dev-c1",
                sessionId = "ses-resume-sec",
                msgEpoch = 1,
                timestampMs = nowMs,
                nonceHex = nonce1,
                signatureHex = sig1
            ).isFailure
        )

        // Mismatched sessionId MUST be rejected
        val nonce2 = "11112233445566778899aabbccddeeff"
        val badSesSig = clientSec.signReconnectChallenge("wrong-ses|dev-c1|1|$nowMs|$nonce2")
        assertTrue(
            hostSec.verifyAndConsumeResumeProof(
                deviceId = "dev-c1",
                sessionId = "wrong-ses",
                msgEpoch = 1,
                timestampMs = nowMs,
                nonceHex = nonce2,
                signatureHex = badSesSig
            ).isFailure
        )

        // Rotate epoch on Host to 2, resume at epoch 2, then stale epoch 1 replay MUST be rejected
        val newEpoch = hostSec.rotateSessionKeyNow()
        assertEquals(2, newEpoch)
        val nonce3 = "22112233445566778899aabbccddeeff"
        val sigEpoch2 = clientSec.signReconnectChallenge("ses-resume-sec|dev-c1|2|$nowMs|$nonce3")
        assertTrue(
            hostSec.verifyAndConsumeResumeProof(
                deviceId = "dev-c1",
                sessionId = "ses-resume-sec",
                msgEpoch = 2,
                timestampMs = nowMs,
                nonceHex = nonce3,
                signatureHex = sigEpoch2
            ).isSuccess
        )

        val nonce4 = "33112233445566778899aabbccddeeff"
        val sigStaleEpoch1 = clientSec.signReconnectChallenge("ses-resume-sec|dev-c1|1|$nowMs|$nonce4")
        assertTrue(
            hostSec.verifyAndConsumeResumeProof(
                deviceId = "dev-c1",
                sessionId = "ses-resume-sec",
                msgEpoch = 1,
                timestampMs = nowMs,
                nonceHex = nonce4,
                signatureHex = sigStaleEpoch1
            ).isFailure
        )

        // Kick device -> subsequent PAIR_RESUME with fresh valid signature MUST be rejected
        hostSec.kickDeviceAndRotateSessionKey("dev-c1")
        val nonce5 = "44112233445566778899aabbccddeeff"
        val sigAfterKick = clientSec.signReconnectChallenge("ses-resume-sec|dev-c1|3|$nowMs|$nonce5")
        assertTrue(
            hostSec.verifyAndConsumeResumeProof(
                deviceId = "dev-c1",
                sessionId = "ses-resume-sec",
                msgEpoch = 3,
                timestampMs = nowMs,
                nonceHex = nonce5,
                signatureHex = sigAfterKick
            ).isFailure
        )
    }
}
