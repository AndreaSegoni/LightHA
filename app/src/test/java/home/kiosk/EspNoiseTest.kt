package home.kiosk

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EspNoiseTest {
    private val id = EspIdentity("lightha-a1b2c3", "02:4C:48:A1:B2:C3", "KFTRWI", "Amazon", "LightHA KFTRWI", "0.9.0")
    private val psk = EspGolden.bytes(EspGolden.NOISE_PSK)
    private val serverEph = EspGolden.bytes(EspGolden.NOISE_SERVER_EPH_PRIV)
    private val clientEph = ByteArray(32) { 0x11 } // the key the golden handshake's client used

    /** The payload of a golden Noise frame (01 + 2-byte length + payload). */
    private fun payload(hex: String, from: Int = 0) = EspGolden.bytes(hex).copyOfRange(3 + from, EspGolden.bytes(hex).size)

    /** The handshake message inside NOISE_CLIENT_FIRST: after the empty hello frame (3 bytes), the frame header (3) and the 0x00 indicator. */
    private val msg1 = EspGolden.bytes(EspGolden.NOISE_CLIENT_FIRST).let { it.copyOfRange(7, it.size) }

    private fun responder() = EspNoiseResponder(psk, serverEph).also { assertTrue(it.readMsg1(msg1)) }

    @Test fun handshakeReplyMatchesTheLibraryByteForByte() {
        assertArrayEquals(payload(EspGolden.NOISE_SERVER_HANDSHAKE, 1), responder().writeMsg2())
    }

    @Test fun decryptsTheClientsHelloRequest() {
        val r = responder().also { it.writeMsg2() }
        val inner = r.decrypt(payload(EspGolden.NOISE_CLIENT_HELLO_REQ))
        assertEquals(EspMsg.HELLO_REQUEST, ((inner[0].toInt() and 0xFF) shl 8) or (inner[1].toInt() and 0xFF))
        assertEquals("aioesphomeapi", decodeEspHello(inner.copyOfRange(4, inner.size)).clientInfo)
    }

    @Test fun encryptsTheHelloResponseByteForByte() {
        val r = responder().also { it.writeMsg2() }
        val (type, body) = EspFrameDecoder().feed(espHello(id)).single()
        val inner = byteArrayOf(0, type.toByte(), (body.size ushr 8).toByte(), body.size.toByte()) + body
        assertArrayEquals(payload(EspGolden.NOISE_SERVER_HELLO_RESP), r.encrypt(inner))
    }

    @Test fun aWrongKeyFailsTheFirstMessage() {
        assertFalse(EspNoiseResponder(ByteArray(32), serverEph).readMsg1(msg1))
        assertFalse(EspNoiseResponder(psk, serverEph).readMsg1(msg1.copyOf(10))) // too short
    }

    @Test fun aTamperedTransportMessageIsRefused() {
        val r = responder().also { it.writeMsg2() }
        val bad = payload(EspGolden.NOISE_CLIENT_HELLO_REQ).also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertThrows(EspProtocolException::class.java) { r.decrypt(bad) }
    }

    @Test fun ourInitiatorProducesTheLibrariesFirstMessage() {
        assertArrayEquals(msg1, EspNoiseInitiator(psk, clientEph).writeMsg1())
    }

    @Test fun bothEndsTalkInBothDirectionsWithTheirOwnCounters() {
        val key = espRandom32()
        val client = EspNoiseInitiator(key)
        val server = EspNoiseResponder(key)
        assertTrue(server.readMsg1(client.writeMsg1()))
        assertTrue(client.readMsg2(server.writeMsg2()))
        repeat(3) { i ->
            val up = ByteArray(5) { (it + i).toByte() }
            assertArrayEquals(up, server.decrypt(client.encrypt(up)))
            val down = ByteArray(7) { (it * 3 + i).toByte() }
            assertArrayEquals(down, client.decrypt(server.encrypt(down)))
        }
    }

    @Test fun keysAreBase64TextOf32Bytes() {
        assertArrayEquals(psk, espKeyFromText(String(EspGolden.bytes(EspGolden.HA_SET_KEY_PAYLOAD).copyOfRange(2, 46))))
        assertEquals("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=", espKeyToText(psk))
        assertNull(espKeyFromText("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")) // no padding
        assertNull(espKeyFromText("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")) // 44 characters, but that's 33 bytes
        assertNull(espKeyFromText(""))
    }

    @Test fun frameHelpersMatchTheGoldens() {
        assertArrayEquals(EspGolden.bytes(EspGolden.NOISE_SERVER_HELLO), espNoiseServerHello(id))
        assertArrayEquals(EspGolden.bytes(EspGolden.NOISE_REJECT_MAC), espNoiseReject("Handshake MAC failure"))
        assertArrayEquals(EspGolden.bytes(EspGolden.PLAIN_REJECT), espNoiseReject("Bad indicator byte"))
    }
}
