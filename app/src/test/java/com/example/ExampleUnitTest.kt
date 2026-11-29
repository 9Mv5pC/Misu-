package com.example

import com.example.misu.coresecurity.ClosedSessionSecurityManager
import com.example.misu.coresync.ClockSyncEngine
import com.example.misu.coresync.DriftController
import com.example.misu.coresync.FakeMonotonicClock
import com.example.misu.coresync.MisuProtocolStateMachine
import com.example.misu.coresync.PingSample
import com.example.misu.model.MessageType
import com.example.misu.model.ProtocolPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExampleUnitTest {

    @Test
    fun `clockSync collects 15 ping samples, selects lowest RTT sample, and triggers 30s resync with FakeMonotonicClock`() {
        val fakeClock = FakeMonotonicClock(initialNanos = 10_000_000_000L)
        val engine = ClockSyncEngine(clock = fakeClock, maxWindowSize = 15)

        // Record 15 ping samples with true offset = +5_000_000 ns (+5.0 ms)
        // Sample index 7 has the lowest RTT (2.0 ms), others have higher RTT (20 ms)
        for (i in 0 until 15) {
            val baseT0 = (i + 1) * 100_000_000L
            if (i == 7) {
                engine.recordSample(
                    PingSample(
                        t0ClientSendNanos = baseT0,
                        t1HostReceiveNanos = baseT0 + 6_000_000L,
                        t2HostSendNanos = baseT0 + 6_500_000L,
                        t3ClientReceiveNanos = baseT0 + 2_500_000L
                    )
                )
            } else {
                engine.recordSample(
                    PingSample(
                        t0ClientSendNanos = baseT0,
                        t1HostReceiveNanos = baseT0 + 18_000_000L,
                        t2HostSendNanos = baseT0 + 19_000_000L,
                        t3ClientReceiveNanos = baseT0 + 21_000_000L
                    )
                )
            }
        }

        assertEquals(15, engine.sampleCount())
        assertEquals(2.0, engine.minRttMs(), 0.001)
        assertEquals(5.0, engine.currentOffsetMs(), 0.001)
        assertEquals(5_000_000L, engine.currentOffsetNanos())
        assertFalse(engine.needsPeriodicResync(fakeClock.elapsedRealtimeNanos()))

        // Advance fake monotonic clock by 31 seconds -> must trigger 30s periodic resync
        fakeClock.advanceByMs(31_000L)
        assertTrue(engine.needsPeriodicResync(fakeClock.elapsedRealtimeNanos()))
    }

    @Test
    fun `driftController ignores sub-20ms, nudges speed 0_99 to 1_01 with hysteresis for 20-200ms, and seeks above 200ms`() {
        val controller = DriftController()

        // 1. < 20ms error is ignored (1.00f)
        val r1 = controller.evaluateDrift(expectedHostPositionMs = 10_015.0, actualClientPositionMs = 10_000.0)
        assertEquals(1.00f, r1.targetSpeed, 0.0001f)
        assertFalse(r1.triggeredHardSeek)

        // 2. 20..200ms error (+65ms behind host) nudges speed to 1.01f
        val r2 = controller.evaluateDrift(expectedHostPositionMs = 10_065.0, actualClientPositionMs = 10_000.0)
        assertEquals(1.01f, r2.targetSpeed, 0.0001f)
        assertFalse(r2.triggeredHardSeek)

        // 3. Hysteresis keeps nudging at +15ms until error drops below 10ms exit band
        val r3 = controller.evaluateDrift(expectedHostPositionMs = 10_015.0, actualClientPositionMs = 10_000.0)
        assertEquals(1.01f, r3.targetSpeed, 0.0001f)

        // 4. Error drops to +8ms (<10ms exit band) -> returns to 1.00f
        val r4 = controller.evaluateDrift(expectedHostPositionMs = 10_008.0, actualClientPositionMs = 10_000.0)
        assertEquals(1.00f, r4.targetSpeed, 0.0001f)

        // 5. Client ahead by 55ms (-55ms error) nudges speed to 0.99f
        val r5 = controller.evaluateDrift(expectedHostPositionMs = 10_000.0, actualClientPositionMs = 10_055.0)
        assertEquals(0.99f, r5.targetSpeed, 0.0001f)

        // 6. > 200ms error triggers hard seek
        val r6 = controller.evaluateDrift(expectedHostPositionMs = 10_260.0, actualClientPositionMs = 10_000.0)
        assertTrue(r6.triggeredHardSeek)
        assertEquals(1.00f, r6.targetSpeed, 0.0001f)
    }

    @Test
    fun `stateMachine rejects illegal transitions and duplicate or old seq and epoch`() {
        val sm = MisuProtocolStateMachine()
        assertEquals(ProtocolPhase.IDLE, sm.currentPhase)

        // Illegal transition from IDLE directly to PLAYING must be rejected
        assertFalse(sm.transitionTo(ProtocolPhase.PLAYING))
        assertEquals(ProtocolPhase.IDLE, sm.currentPhase)

        // Legal transitions: IDLE -> PAIRING -> LOADING -> READY -> PLAYING
        assertTrue(sm.transitionTo(ProtocolPhase.PAIRING))
        assertTrue(sm.acceptMessage(sequenceNumber = 1L, sessionEpoch = 1, type = MessageType.LOAD))
        assertEquals(ProtocolPhase.LOADING, sm.currentPhase)

        // Duplicate seq (1L) must be rejected
        assertFalse(sm.acceptMessage(sequenceNumber = 1L, sessionEpoch = 1, type = MessageType.READY))
        // Stale epoch (0) must be rejected
        assertFalse(sm.acceptMessage(sequenceNumber = 2L, sessionEpoch = 0, type = MessageType.READY))

        assertTrue(sm.acceptMessage(sequenceNumber = 2L, sessionEpoch = 1, type = MessageType.READY))
        assertEquals(ProtocolPhase.READY, sm.currentPhase)
        assertTrue(sm.acceptMessage(sequenceNumber = 3L, sessionEpoch = 1, type = MessageType.PLAY))
        assertEquals(ProtocolPhase.PLAYING, sm.currentPhase)
    }

    @Test
    fun `securityManager rejects expired QR, reused single-use QR, wrong PIN x3 SRP-6a, replayed message, tampered ciphertext, and wrong cert pin`() {
        var nowMs = 1_750_000_000_000L
        val security = ClosedSessionSecurityManager(clockEpochMsProvider = { nowMs })

        val (qr, _) = security.initializeNewHostSession(
            hostWifiIp = "192.168.1.10",
            port = 45120,
            sessionId = "ses-sec-test",
            qrTtlMs = 180_000L
        )

        // 1. Wrong TLS certificate pin hash is rejected
        val wrongPinCheck = security.verifyPinnedCertificateHash(
            expectedCertSha256 = "0000000000000000000000000000000000000000000000000000000000000000",
            actualCertSha256 = qr.certSha256
        )
        assertTrue(wrongPinCheck.isFailure)

        // Valid TLS certificate pin hash is accepted
        val validPinCheck = security.verifyPinnedCertificateHash(
            expectedCertSha256 = qr.certSha256,
            actualCertSha256 = qr.certSha256
        )
        assertTrue(validPinCheck.isSuccess)

        // 2. First single-use QR challenge-response succeeds, second reuse of the same QR fails
        val challengeNonce = security.issueQrChallenge("client-A").getOrThrow()
        val clientProof = security.computeClientQrChallengeResponse(
            qrSecretHex = qr.secretHex,
            challengeNonceHex = challengeNonce,
            clientDeviceId = "client-A",
            clientPublicKeyHex = "pubA",
            pinnedCertSha256 = qr.certSha256
        )
        val firstQrResult = security.verifyQrChallengeResponse(
            clientDeviceId = "client-A",
            clientPublicKeyHex = "pubA",
            clientHmacHex = clientProof,
            clientPinnedCertSha256 = qr.certSha256
        )
        assertTrue(firstQrResult.isSuccess)

        // Reusing the single-use QR secret for a second join attempt must fail
        val reusedIssueResult = security.issueQrChallenge("client-B")
        assertTrue(reusedIssueResult.isFailure)
        val reusedVerifyResult = security.verifyQrChallengeResponse(
            clientDeviceId = "client-B",
            clientPublicKeyHex = "pubB",
            clientHmacHex = clientProof,
            clientPinnedCertSha256 = qr.certSha256
        )
        assertTrue(reusedVerifyResult.isFailure)

        // 3. Expired QR is rejected
        val (qrForExpiry, _) = security.initializeNewHostSession(
            hostWifiIp = "192.168.1.10",
            port = 45120,
            sessionId = "ses-sec-test-2",
            qrTtlMs = 180_000L
        )
        val nonceBeforeExpiry = security.issueQrChallenge("client-C").getOrThrow()
        nowMs += 181_000L
        assertTrue(security.issueQrChallenge("client-C2").isFailure)
        val expiredProof = security.computeClientQrChallengeResponse(
            qrSecretHex = qrForExpiry.secretHex,
            challengeNonceHex = nonceBeforeExpiry,
            clientDeviceId = "client-C",
            clientPublicKeyHex = "pubC",
            pinnedCertSha256 = qrForExpiry.certSha256
        )
        val expiredQrResult = security.verifyQrChallengeResponse(
            clientDeviceId = "client-C",
            clientPublicKeyHex = "pubC",
            clientHmacHex = expiredProof,
            clientPinnedCertSha256 = qrForExpiry.certSha256
        )
        assertTrue(expiredQrResult.isFailure)

        // 4. Real RFC 5054 SRP-6a PAKE: 3 wrong PIN attempts void the PIN
        val (_, freshPin) = security.initializeNewHostSession(
            hostWifiIp = "192.168.1.10",
            port = 45120,
            sessionId = "ses-pake",
            qrTtlMs = 180_000L
        )
        val wrongPin = if (freshPin == "000000") "999999" else "000000"
        repeat(3) { attempt ->
            val (saltHex, serverBHex) = security.startSrp6ServerHandshake("client-pake-$attempt").getOrThrow()
            val srpClient = security.createSrp6Client()
            val (clientAHex, clientM1Hex) = security.computeSrp6ClientProof(
                srpClient = srpClient,
                sessionId = "ses-pake",
                pinCode = wrongPin,
                saltHex = saltHex,
                serverBHex = serverBHex
            ).getOrThrow()
            val verifyRes = security.verifySrp6ClientProof(
                clientDeviceId = "client-pake-$attempt",
                clientAHex = clientAHex,
                clientM1Hex = clientM1Hex
            )
            assertTrue(verifyRes.isFailure)
        }
        assertTrue(security.isPinCurrentlyVoided())
        // 4th attempt even before proof is rejected because PIN is locked
        assertTrue(security.startSrp6ServerHandshake("client-pake-after-lock").isFailure)

        // 5. Tink AES-256-GCM AEAD rejects replayed message and tampered ciphertext
        val epoch = security.getActiveEpoch()
        val cipher10 = security.encryptAead(
            plaintext = """{"targetTimeNs":123456789}""",
            sessionId = "ses-pake",
            epoch = epoch,
            seq = 10L,
            senderId = "host-1"
        )
        val firstOpen = security.decryptAndVerifyAead(
            ciphertextHex = cipher10,
            sessionId = "ses-pake",
            epoch = epoch,
            seq = 10L,
            senderId = "host-1"
        )
        assertTrue(firstOpen.isSuccess)

        // Replay of seq=10L must be rejected
        val replayOpen = security.decryptAndVerifyAead(
            ciphertextHex = cipher10,
            sessionId = "ses-pake",
            epoch = epoch,
            seq = 10L,
            senderId = "host-1"
        )
        assertTrue(replayOpen.isFailure)

        // Tampered ciphertext with new seq=11L must fail Tink GCM authentication tag verification
        val cipher11 = security.encryptAead(
            plaintext = """{"targetTimeNs":999999999}""",
            sessionId = "ses-pake",
            epoch = epoch,
            seq = 11L,
            senderId = "host-1"
        )
        val flippedByteHex = (cipher11.substring(0, 2).toInt(16) xor 0xFF)
            .toString(16)
            .padStart(2, '0') + cipher11.substring(2)
        val tamperedOpen = security.decryptAndVerifyAead(
            ciphertextHex = flippedByteHex,
            sessionId = "ses-pake",
            epoch = epoch,
            seq = 11L,
            senderId = "host-1"
        )
        assertTrue(tamperedOpen.isFailure)
    }
}
