package home.kiosk

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket

class EspServerTest {
    private val identity = EspIdentity("lightha-a1b2c3", "02:4C:48:A1:B2:C3", "KFTRWI", "Amazon", "LightHA KFTRWI", "0.9.0")
    private lateinit var server: EspServer
    private val sockets = ArrayList<Socket>()

    @Before fun setUp() {
        server = EspServer(0, { identity }, { EspWakeWord("okay_nabu", "Okay Nabu") })
        server.start()
    }

    @After fun tearDown() {
        sockets.forEach { runCatching { it.close() } }
        server.stop()
    }

    private fun connect(): Socket = Socket("127.0.0.1", server.localPort).also { it.soTimeout = 5_000; sockets += it }

    private fun Socket.send(vararg hex: String) = getOutputStream().apply { write(EspGolden.bytes(hex.joinToString(""))); flush() }

    /** Reads exactly as many bytes as [hex] has and compares, so a missing or extra reply fails instead of hanging. */
    private fun Socket.expect(vararg hex: String) {
        val want = EspGolden.bytes(hex.joinToString(""))
        val got = ByteArray(want.size)
        DataInputStream(getInputStream()).readFully(got)
        assertArrayEquals(hex.joinToString(""), want, got)
    }

    private fun waitFor(what: String, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!cond()) {
            if (System.currentTimeMillis() > until) throw AssertionError("Timed out waiting for $what")
            Thread.sleep(10)
        }
    }

    private fun EspServer.EspRun.next(): EspEvent = runBlocking { withTimeout(5_000) { events.receive() } }

    /** Everything Home Assistant does when it adds the device, ending with it ready for voice runs. */
    private fun setup(s: Socket) {
        s.send(EspGolden.HA_HELLO)
        s.send(EspGolden.HA_DEVICE_INFO + EspGolden.HA_LIST_ENTITIES) // one write, two frames
        s.send(EspGolden.HA_CAPABILITIES)
        s.send(EspGolden.HA_PING)
        s.send(EspGolden.HA_SUBSCRIBE_STATES) // no reply
        s.send(EspGolden.HA_VOICE_CONFIG)
        s.send(EspGolden.HA_SUBSCRIBE_VOICE) // no reply
        s.expect(
            EspGolden.TABLET_HELLO, EspGolden.TABLET_DEVICE_INFO, EspGolden.TABLET_LIST_DONE, EspGolden.TABLET_CAPABILITIES,
            EspGolden.TABLET_PONG, EspGolden.TABLET_VOICE_CONFIG,
        )
        waitFor("ready") { server.ready }
    }

    @Test fun setupRepliesMatchTheLibraryInOrder() {
        assertEquals(EspStatus.Waiting, server.status.value)
        assertFalse(server.ready)
        assertNull(server.startRun(null))
        val s = connect()
        setup(s)
        assertTrue(server.ready)
        assertEquals(EspStatus.Connected("Home Assistant 2026.12.0"), server.status.value)
    }

    @Test fun aVoiceRunStreamsBothWays() {
        val s = connect()
        setup(s)
        val run = server.startRun("Okay Nabu")!!
        s.expect(EspGolden.TABLET_START)
        s.send(EspGolden.HA_VOICE_RESPONSE)
        assertEquals(EspEvent.ACCEPTED, run.next().type)
        run.sendAudio(ByteArray(8) { it.toByte() }, 8)
        s.expect(EspGolden.TABLET_AUDIO)
        s.send(EspGolden.HA_PING) // pings can arrive mid-run
        s.expect(EspGolden.TABLET_PONG)
        run.endAudio()
        s.expect(EspGolden.TABLET_AUDIO_END)
        s.send(EspGolden.HA_EVENT_RUN_START + EspGolden.HA_EVENT_STT_VAD_END, EspGolden.HA_EVENT_STT_END)
        assertEquals(EspEvent.RUN_START, run.next().type)
        assertEquals(EspEvent.STT_VAD_END, run.next().type)
        assertEquals(EspEvent(EspEvent.STT_END, mapOf("text" to "turn on the lights")), run.next())
        run.cancel()
        s.expect(EspGolden.TABLET_STOP)
    }

    @Test fun refusedRunAndNoStopAfterRunEnd() {
        val s = connect()
        setup(s)
        val refused = server.startRun(null)!!
        s.expect(EspGolden.TABLET_START_TAP)
        s.send("00025b1001") // VoiceAssistantResponse(error = true)
        assertEquals(EspEvent.REFUSED, refused.next().type)
        val run = server.startRun(null)!! // replaces the first: HA is told to stop that one first
        s.expect(EspGolden.TABLET_STOP, EspGolden.TABLET_START_TAP)
        s.send(EspGolden.HA_EVENT_RUN_END)
        assertEquals(EspEvent.RUN_END, run.next().type)
        run.cancel() // already over: nothing to cancel
        refused.cancel() // replaced long ago: must not stop the new run
        assertNotNull(server.startRun("Okay Nabu"))
        s.expect(EspGolden.TABLET_START)
    }

    @Test fun aSecondConnectionIsClosedAtOnce() {
        val first = connect()
        setup(first)
        val second = connect()
        assertEquals(-1, second.getInputStream().read())
        first.send(EspGolden.HA_PING) // the first is unaffected
        first.expect(EspGolden.TABLET_PONG)
    }

    @Test fun disconnectIsAnsweredAndTheServerWaitsAgain() {
        val s = connect()
        setup(s)
        s.send(EspGolden.HA_DISCONNECT)
        s.expect(EspGolden.TABLET_DISCONNECT_OK)
        waitFor("waiting") { server.status.value == EspStatus.Waiting }
        assertFalse(server.ready)
        val again = connect() // HA can come back
        again.send(EspGolden.HA_HELLO)
        again.expect(EspGolden.TABLET_HELLO)
    }

    @Test fun aDroppedConnectionEndsTheRun() {
        val s = connect()
        setup(s)
        val run = server.startRun(null)!!
        s.close()
        waitFor("waiting") { server.status.value == EspStatus.Waiting }
        assertTrue(runBlocking { withTimeout(5_000) { run.events.receiveCatching().isClosed } })
    }

    @Test fun anUnreadableStreamClosesTheConnection() {
        val s = connect()
        s.send("010000")
        assertEquals(-1, s.getInputStream().read())
        waitFor("waiting") { server.status.value == EspStatus.Waiting }
    }

    @Test fun aPortInUseIsReported() {
        ServerSocket(0).use { taken ->
            val other = EspServer(taken.localPort, { identity }, { null })
            other.start()
            assertEquals(EspStatus.Failed("Port ${taken.localPort} is in use"), other.status.value)
            other.stop()
        }
    }

    @Test fun stopClosesEverything() {
        val s = connect()
        setup(s)
        val port = server.localPort
        server.stop()
        assertEquals(EspStatus.Off, server.status.value)
        assertEquals(-1, s.getInputStream().read())
        assertEquals(0, server.localPort)
        assertTrue(port > 0)
    }
}
