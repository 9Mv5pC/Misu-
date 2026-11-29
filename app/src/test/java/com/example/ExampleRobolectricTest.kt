package com.example

import com.example.misu.model.MessageType
import com.example.misu.model.ProtocolMessage
import com.example.misu.model.QrPairingPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExampleRobolectricTest {

    @Test
    fun `qrPairingPayload and protocolMessage serialize and deserialize deterministically`() {
        val qr = QrPairingPayload(
            ip = "192.168.1.42",
            port = 44821,
            sessionId = "ses-101",
            secretHex = "0123456789abcdef0123456789abcdef",
            certSha256 = "aabbccddeeff00112233445566778899aabbccddeeff00112233445566778899",
            expiresAtEpochMs = 2_000_000_000_000L
        )
        assertFalse(qr.isExpired(1_900_000_000_000L))
        assertTrue(qr.isExpired(2_000_000_000_001L))

        val encoded = qr.toJsonString()
        val parsed = QrPairingPayload.fromScannedString(encoded).getOrThrow()
        assertEquals(qr.ip, parsed.ip)
        assertEquals(qr.port, parsed.port)
        assertEquals(qr.sessionId, parsed.sessionId)
        assertEquals(qr.secretHex, parsed.secretHex)
        assertEquals(qr.certSha256, parsed.certSha256)

        val msg = ProtocolMessage(
            sessionId = "ses-101",
            epoch = 3,
            seq = 42L,
            senderId = "host-xyz",
            type = MessageType.PLAY,
            payloadJson = """{"startAtHostNanos":12345}""",
            ivHex = "00112233445566778899aabb",
            ciphertextHex = "deadbeefcafebabe"
        )
        val wireJson = msg.toJsonString()
        val decodedMsg = ProtocolMessage.fromJsonString(wireJson)
        assertEquals(MessageType.PLAY, decodedMsg.type)
        assertEquals(42L, decodedMsg.seq)
        assertEquals(3, decodedMsg.epoch)
        assertEquals("host-xyz", decodedMsg.senderId)
    }
}
