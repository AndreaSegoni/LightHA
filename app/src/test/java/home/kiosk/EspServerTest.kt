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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class EspServerTest {
    private val identity = EspIdentity("lightha-a1b2c3", "02:4C:48:A1:B2:C3", "KFTRWI", "Amazon", "LightHA KFTRWI", "0.9.0")
    private lateinit var server: EspServer
    private val sockets = ArrayList<Socket>()
    /** What the server's key store holds; tests set it to play a tablet that's already provisioned. */
    @Volatile private var stored: ByteArray? = null
    @Volatile private var keyChanges = 0
    /** The voice flags the server offers; tests change it like the settings lambda would. */
    @Volatile private var flags = 5L
    private val announces = LinkedBlockingQueue<Pair<EspAnnounce, (Boolean) -> Unit>>()
    private val timers = LinkedBlockingQueue<EspTimerEvent>()
    @Volatile private var voiceConfig = EspVoiceConfig(listOf(EspWakeWord("okay_nabu", "Okay Nabu")), "okay_nabu")
    private val wakeSets = LinkedBlockingQueue<List<String>>()
    @Volatile private var muteSwitch = false
    @Volatile private var paused = false
    @Volatile private var playerOn = false
    @Volatile private var playerStatus = EspPlayerStatus(EspPlayer.IDLE, 0.5f, false)
    private val playerCommands = LinkedBlockingQueue<EspPlayerCommand>()
    private val psk = EspGolden.bytes(EspGolden.NOISE_PSK)

    @Before fun setUp() {
        server = EspServer(0, { identity }, { voiceConfig },
            noiseKey = { stored }, saveNoiseKey = { stored = it }, keyChanged = { keyChanges++ },
            voiceFlags = { flags }, onAnnounce = { a, reply -> announces.put(a to reply) }, onTimer = { timers.put(it) },
            onWakeWords = { wakeSets.put(it) },
            muteSwitch = { muteSwitch }, muted = { paused }, onMute = { paused = it },
            mediaPlayer = { playerOn }, playerState = { playerStatus }, onPlayerCommand = { playerCommands.put(it) })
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
        // A ping after the subscribe: its pong proves the subscribe was handled, since one connection's
        // messages are handled in order. `ready` alone can't, when an earlier connection already subscribed.
        s.send(EspGolden.HA_PING)
        s.expect(
            EspGolden.TABLET_HELLO, EspGolden.TABLET_DEVICE_INFO_NOISE, EspGolden.TABLET_LIST_DONE, EspGolden.TABLET_CAPABILITIES,
            EspGolden.TABLET_PONG, EspGolden.TABLET_VOICE_CONFIG, EspGolden.TABLET_PONG,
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

    @Test fun aFollowUpRunSendsTheConversationId() {
        val s = connect()
        setup(s)
        server.startRun(null, null, "01JCONV")!!
        s.expect(EspGolden.TABLET_VOICE_START_FOLLOW_UP)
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

    @Test fun aFifthConnectionIsRefusedButFourAreServed() {
        val open = List(4) { connect().also { s -> s.send(EspGolden.HA_HELLO); s.expect(EspGolden.TABLET_HELLO) } }
        val fifth = connect()
        assertEquals(-1, fifth.getInputStream().read())
        open.first().send(EspGolden.HA_PING) // the others are unaffected
        open.first().expect(EspGolden.TABLET_PONG)
    }

    @Test fun twoConnectionsAreServedAndVoiceGoesToTheLatestSubscriber() {
        val a = connect()
        setup(a)
        val b = connect()
        setup(b)
        val run = server.startRun("Okay Nabu")!!
        b.expect(EspGolden.TABLET_START) // b subscribed last
        a.send(EspGolden.HA_PING) // a is still served
        a.expect(EspGolden.TABLET_PONG)
        a.send(EspGolden.HA_VOICE_RESPONSE) // not the run's connection: ignored
        b.send(EspGolden.HA_VOICE_RESPONSE)
        assertEquals(EspEvent.ACCEPTED, run.next().type)
        b.close()
        assertTrue(runBlocking { withTimeout(5_000) { run.events.receiveCatching().isClosed } }) // its run ends with it
        assertTrue(server.ready) // a still can take runs
        assertNotNull(server.startRun(null))
        a.expect(EspGolden.TABLET_START_TAP)
    }

    @Test fun anAnnouncementIsHandedOverAndAnsweredOnItsConnection() {
        val s = connect()
        setup(s)
        val other = connect()
        setup(other)
        s.send(EspGolden.HA_ANNOUNCE)
        val (a, reply) = announces.poll(5, TimeUnit.SECONDS)!!
        assertEquals("Dinner is ready", a.text)
        assertFalse(a.startConversation)
        reply(true)
        s.expect(EspGolden.TABLET_REPLY_FINISHED) // on the connection it came from, not the latest subscriber's
        s.send(EspGolden.HA_START_CONVERSATION)
        val (q, replyQ) = announces.poll(5, TimeUnit.SECONDS)!!
        assertTrue(q.startConversation)
        replyQ(false)
        s.expect(EspGolden.TABLET_ANNOUNCE_FAILED)
        other.send(EspGolden.HA_PING) // nothing was sent to the other one
        other.expect(EspGolden.TABLET_PONG)
    }

    @Test fun timerEventsReachTheCallback() {
        val s = connect()
        setup(s)
        s.send(EspGolden.HA_TIMER_STARTED, EspGolden.HA_TIMER_FINISHED)
        assertEquals(EspTimerEvent(EspTimer.STARTED, "t1", "pizza", 600, 600, true), timers.poll(5, TimeUnit.SECONDS))
        assertEquals(EspTimer.FINISHED, timers.poll(5, TimeUnit.SECONDS)!!.type)
    }

    @Test fun theOfferedFlagsFollowTheSettingAtRequestTime() {
        val s = connect()
        s.send(EspGolden.HA_HELLO)
        s.expect(EspGolden.TABLET_HELLO)
        flags = espVoiceFlags(false)
        s.send(EspGolden.HA_DEVICE_INFO, EspGolden.HA_CAPABILITIES)
        s.expect(EspGolden.TABLET_DEVICE_INFO_STEP3, EspGolden.TABLET_CAPABILITIES_STEP3)
        flags = espVoiceFlags(true) // toggled while connected: the next ask sees it
        s.send(EspGolden.HA_DEVICE_INFO, EspGolden.HA_CAPABILITIES)
        s.expect(EspGolden.TABLET_DEVICE_INFO_STEP3_VERIFY, EspGolden.TABLET_CAPABILITIES_STEP3_VERIFY)
    }

    @Test fun wakeWordAudioIsOnlySentToAConnectionThatSubscribedForIt() {
        val verify = EspWakeVerify("okay_nabu", ByteArray(48000), 0.97f, 0.5f)
        val a = connect()
        a.send(EspGolden.HA_HELLO, EspGolden.HA_SUBSCRIBE_VOICE_VERIFY)
        a.expect(EspGolden.TABLET_HELLO)
        waitFor("ready") { server.ready }
        val run = server.startRun("Okay Nabu", verify)!!
        a.expect(EspGolden.TABLET_START_VERIFY)
        assertEquals(48000, run.wakeAudio!!.size)
        // A newer connection that subscribed the plain way gets the runs now, and so no pre-roll.
        val b = connect()
        setup(b)
        val plain = server.startRun("Okay Nabu", verify)!!
        a.expect(EspGolden.TABLET_STOP) // the first run is replaced
        b.expect(EspGolden.TABLET_START)
        assertNull(plain.wakeAudio)
    }

    @Test fun theWakeWordPickerIsAnsweredAndItsChoiceHandedOver() {
        voiceConfig = EspVoiceConfig(listOf(EspWakeWord("okay_nabu", "Okay Nabu"), EspWakeWord("hey_jarvis", "Hey Jarvis")), "hey_jarvis")
        val s = connect()
        s.send(EspGolden.HA_HELLO)
        s.expect(EspGolden.TABLET_HELLO)
        s.send(EspGolden.HA_VOICE_CONFIG)
        s.expect(EspGolden.TABLET_VOICE_CONFIG_TWO)
        s.send(EspGolden.HA_SET_CONFIG, EspGolden.HA_SET_CONFIG_JARVIS, EspGolden.HA_SET_CONFIG_NONE) // no reply
        assertEquals(listOf("okay_nabu"), wakeSets.poll(5, TimeUnit.SECONDS))
        assertEquals(listOf("hey_jarvis"), wakeSets.poll(5, TimeUnit.SECONDS))
        assertEquals(emptyList<String>(), wakeSets.poll(5, TimeUnit.SECONDS))
        s.send(EspGolden.HA_PING) // barrier: the connection carries on
        s.expect(EspGolden.TABLET_PONG)
    }

    @Test fun theMuteSwitchIsListedOnlyWhenItsSettingIsOn() {
        val s = connect()
        s.send(EspGolden.HA_HELLO, EspGolden.HA_LIST_ENTITIES)
        s.expect(EspGolden.TABLET_HELLO, EspGolden.TABLET_LIST_DONE)
        muteSwitch = true
        s.send(EspGolden.HA_LIST_ENTITIES)
        s.expect(EspGolden.TABLET_LIST_MUTE, EspGolden.TABLET_LIST_DONE)
    }

    @Test fun subscribingToStatesReturnsTheMuteState() {
        muteSwitch = true
        paused = true
        val s = connect()
        s.send(EspGolden.HA_HELLO, EspGolden.HA_SUBSCRIBE_STATES)
        s.expect(EspGolden.TABLET_HELLO, EspGolden.TABLET_MUTE_ON)
        paused = false
        s.send(EspGolden.HA_SUBSCRIBE_STATES)
        s.expect(EspGolden.TABLET_MUTE_OFF)
    }

    @Test fun aSwitchCommandMutesAndTheNewStateIsPushed() {
        muteSwitch = true
        val s = connect()
        s.send(EspGolden.HA_HELLO, EspGolden.HA_SUBSCRIBE_STATES)
        s.expect(EspGolden.TABLET_HELLO, EspGolden.TABLET_MUTE_OFF)
        s.send(EspGolden.HA_SWITCH_MUTE_ON)
        s.expect(EspGolden.TABLET_MUTE_ON)
        assertTrue(paused)
        val other = connect() // never subscribed to states: gets no push
        other.send(EspGolden.HA_HELLO)
        other.expect(EspGolden.TABLET_HELLO)
        server.pushMute(false) // a change made on the tablet
        s.expect(EspGolden.TABLET_MUTE_OFF)
        s.send(EspGolden.HA_SWITCH_MUTE_OFF)
        s.expect(EspGolden.TABLET_MUTE_OFF)
        other.send(EspGolden.HA_PING) // barrier: nothing was queued for it
        other.expect(EspGolden.TABLET_PONG)
    }

    @Test fun withTheSwitchOffNoStateIsSentAndCommandsAreIgnored() {
        val s = connect()
        s.send(EspGolden.HA_HELLO, EspGolden.HA_SUBSCRIBE_STATES, EspGolden.HA_SWITCH_MUTE_ON)
        server.pushMute(true)
        s.send(EspGolden.HA_PING) // barrier
        s.expect(EspGolden.TABLET_HELLO, EspGolden.TABLET_PONG)
        assertFalse(paused)
    }

    @Test fun theMediaPlayerIsListedAfterTheMuteSwitchAndOnlyWhenOn() {
        val s = connect()
        s.send(EspGolden.HA_HELLO, EspGolden.HA_LIST_ENTITIES)
        s.expect(EspGolden.TABLET_HELLO, EspGolden.TABLET_LIST_DONE)
        playerOn = true
        s.send(EspGolden.HA_LIST_ENTITIES)
        s.expect(EspGolden.TABLET_LIST_PLAYER, EspGolden.TABLET_LIST_DONE)
        muteSwitch = true
        s.send(EspGolden.HA_LIST_ENTITIES)
        s.expect(EspGolden.TABLET_LIST_MUTE, EspGolden.TABLET_LIST_PLAYER, EspGolden.TABLET_LIST_DONE)
    }

    @Test fun subscribingToStatesReturnsEveryListedEntitysState() {
        playerOn = true
        muteSwitch = true
        playerStatus = EspPlayerStatus(EspPlayer.PAUSED, 0.5f, true)
        val s = connect()
        s.send(EspGolden.HA_HELLO, EspGolden.HA_SUBSCRIBE_STATES)
        s.expect(EspGolden.TABLET_HELLO, EspGolden.TABLET_MUTE_OFF, EspGolden.TABLET_PLAYER_PAUSED_MUTED)
    }

    @Test fun playerStatesArePushedOnlyToThoseWhoSubscribed() {
        playerOn = true
        val s = connect()
        s.send(EspGolden.HA_HELLO, EspGolden.HA_SUBSCRIBE_STATES)
        s.expect(EspGolden.TABLET_HELLO, EspGolden.TABLET_PLAYER_IDLE)
        val other = connect()
        other.send(EspGolden.HA_HELLO)
        other.expect(EspGolden.TABLET_HELLO)
        playerStatus = EspPlayerStatus(EspPlayer.PLAYING, 0.5f, false)
        server.pushPlayer()
        s.expect(EspGolden.TABLET_PLAYER_PLAYING)
        playerStatus = EspPlayerStatus(EspPlayer.ANNOUNCING, 0.5f, false)
        server.pushPlayer()
        s.expect(EspGolden.TABLET_PLAYER_ANNOUNCING)
        other.send(EspGolden.HA_PING) // barrier: nothing was queued for it
        other.expect(EspGolden.TABLET_PONG)
    }

    @Test fun playerCommandsAreHandedOverOnlyWhileThePlayerIsOn() {
        val s = connect()
        s.send(EspGolden.HA_HELLO, EspGolden.HA_PLAYER_PAUSE)
        s.send(EspGolden.HA_PING) // barrier
        s.expect(EspGolden.TABLET_HELLO, EspGolden.TABLET_PONG)
        assertNull(playerCommands.poll())
        playerOn = true
        s.send(EspGolden.HA_PLAYER_ENQUEUE_URL, EspGolden.HA_PLAYER_VOLUME_30)
        val enqueue = playerCommands.poll(5, TimeUnit.SECONDS)!!
        assertEquals(EspPlayer.ENQUEUE, enqueue.command)
        assertEquals("http://192.168.1.10:8123/local/song.mp3", enqueue.mediaUrl)
        assertEquals(0.3f, playerCommands.poll(5, TimeUnit.SECONDS)!!.volume)
    }

    /** Home Assistant's side of an encrypted connection, built from the same Noise code. */
    private inner class NoiseClient(private val s: Socket, key: ByteArray) {
        private val noise = EspNoiseInitiator(key)
        private val input = DataInputStream(s.getInputStream())

        /** The client hello, the ServerHello check and the first handshake message. */
        fun begin() {
            s.send("010000")
            s.expect(EspGolden.NOISE_SERVER_HELLO)
            s.getOutputStream().apply { write(espNoiseFrame(byteArrayOf(0) + noise.writeMsg1())); flush() }
        }

        fun finish() {
            assertEquals(1, input.read())
            val msg = ByteArray(input.readUnsignedShort()).also { input.readFully(it) }
            assertEquals(0, msg[0].toInt())
            assertTrue(noise.readMsg2(msg.copyOfRange(1, msg.size)))
        }

        fun handshake() { begin(); finish() }

        fun send(frame: ByteArray) {
            val (type, payload) = EspFrameDecoder().feed(frame).single()
            val inner = byteArrayOf((type ushr 8).toByte(), type.toByte(), (payload.size ushr 8).toByte(), payload.size.toByte()) + payload
            s.getOutputStream().apply { write(espNoiseFrame(noise.encrypt(inner))); flush() }
        }

        fun receive(): Pair<Int, ByteArray> {
            assertEquals(1, input.read())
            val plain = noise.decrypt(ByteArray(input.readUnsignedShort()).also { input.readFully(it) })
            return (((plain[0].toInt() and 0xFF) shl 8) or (plain[1].toInt() and 0xFF)) to plain.copyOfRange(4, plain.size)
        }

        /** Hello and its answer: the connection is usable. */
        fun hello() {
            send(EspGolden.bytes(EspGolden.HA_HELLO))
            assertEquals(EspMsg.HELLO_RESPONSE, receive().first)
        }
    }

    @Test fun haProvisionsAKeyOverTheZeroKeyConnection() {
        val s = connect()
        val c = NoiseClient(s, ByteArray(32))
        c.handshake()
        c.hello()
        c.send(EspFrames.encode(EspMsg.NOISE_SET_KEY, EspGolden.bytes(EspGolden.HA_SET_KEY_PAYLOAD)))
        val (type, payload) = c.receive()
        assertEquals(EspMsg.NOISE_SET_KEY_RESPONSE, type)
        assertArrayEquals(EspGolden.bytes(EspGolden.TABLET_SET_KEY_OK_PAYLOAD), payload)
        assertArrayEquals(psk, stored)
        waitFor("the key change to be announced") { keyChanges == 1 }
        // About 100 ms later the tablet asks HA to reconnect, then hangs up.
        assertArrayEquals(EspGolden.bytes(EspGolden.TABLET_DISCONNECT_REQ), EspFrames.encode(c.receive().first))
        assertEquals(-1, s.getInputStream().read())
    }

    @Test fun anEmptyKeyOverEncryptionClearsTheStoredKey() {
        stored = psk
        val c = NoiseClient(connect(), psk)
        c.handshake()
        c.hello()
        c.send(EspFrames.encode(EspMsg.NOISE_SET_KEY))
        assertArrayEquals(EspGolden.bytes(EspGolden.TABLET_SET_KEY_OK_PAYLOAD), c.receive().second)
        assertNull(stored)
        assertEquals(EspMsg.DISCONNECT_REQUEST, c.receive().first)
    }

    @Test fun aKeyThatIsNotBase64Of32BytesIsRefused() {
        val c = NoiseClient(connect(), ByteArray(32))
        c.handshake()
        c.send(EspFrames.encode(EspMsg.NOISE_SET_KEY, ProtoWriter().message(1, "not a key".toByteArray()).toByteArray()))
        assertEquals(0, c.receive().second.size) // success = false
        assertNull(stored)
    }

    @Test fun theStoredKeyIsServedAndPlaintextIsRefused() {
        stored = psk
        val c = NoiseClient(connect(), psk)
        c.handshake()
        c.hello()
        val plain = connect()
        plain.send(EspGolden.HA_HELLO)
        plain.expect(EspGolden.PLAIN_REJECT)
        assertEquals(-1, plain.getInputStream().read())
    }

    @Test fun aWrongKeyGetsTheMacFailureReply() {
        stored = psk
        val s = connect()
        NoiseClient(s, ByteArray(32)).begin()
        s.expect(EspGolden.NOISE_REJECT_MAC)
        assertEquals(-1, s.getInputStream().read())
    }

    @Test fun plaintextCannotSetAKey() {
        val s = connect()
        setup(s)
        s.getOutputStream().apply { write(EspFrames.encode(EspMsg.NOISE_SET_KEY, EspGolden.bytes(EspGolden.HA_SET_KEY_PAYLOAD))); flush() }
        s.expect("00007d") // NoiseEncryptionSetKeyResponse(success = false)
        assertNull(stored)
        assertEquals(0, keyChanges)
        s.send(EspGolden.HA_PING) // and the connection carries on
        s.expect(EspGolden.TABLET_PONG)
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
        s.send("0200")
        assertEquals(-1, s.getInputStream().read())
        waitFor("waiting") { server.status.value == EspStatus.Waiting }
    }

    @Test fun aPortInUseIsReported() {
        ServerSocket(0).use { taken ->
            val other = EspServer(taken.localPort, { identity }, { EspVoiceConfig(emptyList(), null) })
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
