package home.kiosk

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.DataInputStream
import java.io.IOException
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/** What the satellite connection is doing, for Settings. */
sealed interface EspStatus {
    object Off : EspStatus
    object Waiting : EspStatus
    data class Connected(val clientInfo: String) : EspStatus
    data class Failed(val reason: String) : EspStatus
}

/** HA opens a second connection while its main one is still up when it provisions encryption, so one is not enough. */
private const val MAX_CONNECTIONS = 4

/**
 * The tablet as an ESPHome device: listens for Home Assistant's ESPHome integration, answers its setup requests and
 * relays a voice run's audio and events. Up to [MAX_CONNECTIONS] HA connections at once, each on its own thread, so no
 * caller blocks on the network except [EspRun]'s writes. A connection is plaintext or Noise-encrypted, picked by its
 * first byte; while a key is stored ([noiseKey]) only encrypted ones are served, and HA can store one itself over an
 * encrypted connection ([saveNoiseKey]). Pure JVM: no android.* here, the caller passes logging in.
 */
class EspServer(
    private val port: Int = 6053,
    val identity: () -> EspIdentity,
    private val wakeWords: () -> EspVoiceConfig,
    private val log: (String) -> Unit = {},
    /** The stored 32-byte key, or null while there is none. */
    private val noiseKey: () -> ByteArray? = { null },
    /** Stores the key HA sent, or forgets it (null). */
    private val saveNoiseKey: (ByteArray?) -> Unit = {},
    /** Called after the key changed, e.g. to re-announce over mDNS (its TXT record says whether we're encrypted). */
    private val keyChanged: () -> Unit = {},
    /** The voice feature flags to offer HA, read on each request; see [espVoiceFlags]. */
    private val voiceFlags: () -> Long = { 5L },
    /** HA wants [EspAnnounce] played; call the second argument with whether it was, exactly once (HA waits for it). */
    private val onAnnounce: (EspAnnounce, (Boolean) -> Unit) -> Unit = { _, reply -> reply(false) },
    /** HA's timer list for this device changed. */
    private val onTimer: (EspTimerEvent) -> Unit = {},
    /** HA's wake word picker chose these ids (none = Off); the caller decides what to accept and applies it on the main thread. */
    private val onWakeWords: (List<String>) -> Unit = {},
    /** Whether to list the Mute switch, read on each request. */
    private val muteSwitch: () -> Boolean = { false },
    /** The Mute switch's state: whether the wake word is paused. */
    private val muted: () -> Boolean = { false },
    /** HA turned the Mute switch on or off; the caller applies it on the main thread. */
    private val onMute: (Boolean) -> Unit = {},
    /** Whether to list the media player, read on each request. */
    private val mediaPlayer: () -> Boolean = { false },
    /** The media player's state right now. */
    private val playerState: () -> EspPlayerStatus = { EspPlayerStatus(EspPlayer.IDLE, 0f, false) },
    /** HA sent the media player a command; the caller carries it out on the main thread. */
    private val onPlayerCommand: (EspPlayerCommand) -> Unit = {},
) {
    private val _status = MutableStateFlow<EspStatus>(EspStatus.Off)
    val status: StateFlow<EspStatus> = _status

    private val lock = Any()
    private var server: ServerSocket? = null
    private val conns = ArrayList<Conn>()
    /** Connections that asked for voice runs, oldest first: the last one gets them. */
    private val subscribers = ArrayList<Conn>()
    @Volatile private var run: EspRun? = null
    @Volatile private var runConn: Conn? = null

    /** The port actually bound (differs from the constructor's when that was 0); 0 while stopped. */
    val localPort: Int get() = synchronized(lock) { server?.localPort ?: 0 }

    /** HA is connected and has said it's ready for voice runs. */
    val ready: Boolean get() = synchronized(lock) { subscribers.isNotEmpty() }

    fun start() {
        synchronized(lock) {
            if (server != null) return
            val ss = try {
                ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(port)) }
            } catch (e: BindException) {
                _status.value = EspStatus.Failed("Port $port is in use"); return
            } catch (e: IOException) {
                _status.value = EspStatus.Failed(e.message ?: "Couldn't listen"); return
            }
            server = ss
            _status.value = EspStatus.Waiting
            Thread({ accept(ss) }, "esp-accept").apply { isDaemon = true }.start()
        }
    }

    fun stop() {
        val all = synchronized(lock) {
            server?.let { runCatching { it.close() } }
            server = null
            _status.value = EspStatus.Off
            conns.toList().also { conns.clear(); subscribers.clear() }
        }
        all.forEach { it.close() }
    }

    /** Asks every connected HA to disconnect (it then reconnects, with whatever key is stored by then) and closes them. */
    fun disconnectAll() {
        val all = synchronized(lock) { conns.toList() }
        for (c in all) { c.write(espDisconnectRequest()); c.close() }
    }

    /**
     * Sends the Mute switch's state to every connection that subscribed to states (a no-op while the switch is off).
     * Writes to sockets: call it off the main thread.
     */
    fun pushMute(on: Boolean = muted()) {
        if (muteSwitch()) push(espMuteState(on))
    }

    /** Sends the media player's state the same way (a no-op while it is off). */
    fun pushPlayer() {
        if (mediaPlayer()) push(espPlayerState(playerState()))
    }

    private fun push(frame: ByteArray) = synchronized(lock) { conns.filter { it.wantsStates } }.forEach { it.write(frame) }

    private fun accept(ss: ServerSocket) {
        while (!ss.isClosed) {
            val s = try { ss.accept() } catch (e: IOException) { return }
            synchronized(lock) {
                if (server !== ss) { runCatching { s.close() }; return@synchronized }
                if (conns.size >= MAX_CONNECTIONS) { runCatching { s.close() }; log("Refused a connection: $MAX_CONNECTIONS are open"); return@synchronized }
                val c = Conn(s)
                conns += c
                Thread({ c.serve() }, "esp-conn").apply { isDaemon = true }.start()
            }
        }
    }

    /** Connected as soon as any connection has said hello. */
    private fun refreshStatus() {
        synchronized(lock) {
            if (server == null) return
            val info = conns.lastOrNull { it.clientInfo != null }?.clientInfo
            _status.value = if (info != null) EspStatus.Connected(info) else EspStatus.Waiting
        }
    }

    /**
     * Asks HA to start a voice run, on the connection that subscribed most recently; null unless it's [ready]. A run
     * still going is cancelled first. [wakePhrase] is the wake word that started it, or null for a button press.
     * [verify] goes along only if HA subscribed asking for wake word audio ([EspRun.wakeAudio] says if it did).
     * [conversationId] makes it a follow-up of that conversation.
     */
    fun startRun(wakePhrase: String?, verify: EspWakeVerify? = null, conversationId: String? = null): EspRun? = synchronized(lock) {
        val c = subscribers.lastOrNull() ?: return@synchronized null
        run?.cancel()
        val v = verify?.takeIf { c.wantsWakeAudio }
        val r = EspRun(c::write, v?.audio)
        run = r
        runConn = c
        if (c.write(espVoiceStart(wakePhrase, v, conversationId))) r else { run = null; runConn = null; null }
    }

    /** One voice run: HA's [events] and the audio we send it. [wakeAudio] is the pre-roll HA asked for, to stream before the mic. */
    inner class EspRun internal constructor(private val send: (ByteArray) -> Boolean, val wakeAudio: ByteArray? = null) {
        /** Closed when the run is over or the connection is lost. */
        val events = Channel<EspEvent>(Channel.UNLIMITED)
        @Volatile internal var ended = false

        fun sendAudio(bytes: ByteArray, len: Int) { if (!ended) send(espAudio(bytes, len)) }
        fun endAudio() { if (!ended) send(espAudioEnd()) }

        /** The reply finished (or there was none): HA keeps the satellite "responding" until it hears this. */
        fun replyFinished() { send(espAnnounceFinished()) }

        /**
         * Stops the run (start = false), unless HA already ended it or a newer run has replaced it: a late cancel
         * must not stop that one.
         */
        fun cancel() {
            val current = synchronized(lock) { (run === this).also { if (it) { run = null; runConn = null } } }
            if (current && !ended) send(espVoiceStop())
            events.close()
        }
    }

    /** How a connection's bytes become messages: plaintext frames, or Noise frames around the same messages. */
    private interface FrameLayer {
        /** A plaintext frame (what the esp* encoders return) as the bytes to put on the wire. */
        fun encode(frame: ByteArray): ByteArray

        /** The next complete messages (possibly none yet), or null at the end of the stream. */
        fun read(input: DataInputStream): List<Pair<Int, ByteArray>>?
    }

    private class PlainLayer : FrameLayer {
        // The 0x00 that chose this layer was already read.
        private val decoder = EspFrameDecoder().also { it.feed(byteArrayOf(0)) }
        private val buf = ByteArray(4096)

        override fun encode(frame: ByteArray) = frame

        override fun read(input: DataInputStream): List<Pair<Int, ByteArray>>? {
            val n = input.read(buf)
            return if (n < 0) null else decoder.feed(buf, n)
        }
    }

    private class NoiseLayer(private val noise: EspNoiseResponder) : FrameLayer {
        /** Inside the encryption each message is type (2 bytes), length (2 bytes), protobuf, all big-endian. */
        override fun encode(frame: ByteArray): ByteArray {
            val (type, payload) = EspFrameDecoder().feed(frame).single()
            val inner = byteArrayOf((type ushr 8).toByte(), type.toByte(), (payload.size ushr 8).toByte(), payload.size.toByte()) + payload
            val cipher = noise.encrypt(inner)
            if (cipher.size > 0xFFFF) throw EspProtocolException("Message too large to encrypt")
            return espNoiseFrame(cipher)
        }

        override fun read(input: DataInputStream): List<Pair<Int, ByteArray>>? {
            val indicator = input.read()
            if (indicator < 0) return null
            if (indicator != 1) throw EspProtocolException("Not an encrypted ESPHome frame")
            val plain = noise.decrypt(ByteArray(input.readUnsignedShort()).also { input.readFully(it) })
            if (plain.size < 4) throw EspProtocolException("Encrypted frame too short")
            // The inner length is ignored: the decrypted size is the truth.
            return listOf((((plain[0].toInt() and 0xFF) shl 8) or (plain[1].toInt() and 0xFF)) to plain.copyOfRange(4, plain.size))
        }
    }

    private inner class Conn(private val socket: Socket) {
        /** What HA called itself in its hello; null until then. */
        @Volatile var clientInfo: String? = null
        /** HA subscribed with WAKE_WORD_AUDIO (bit 8): it will verify wake words, so send it the pre-roll. */
        @Volatile var wantsWakeAudio = false
        /** HA asked for entity states: it gets every change from now on. */
        @Volatile var wantsStates = false
        /** This connection is encrypted: the only kind HA may set a key over. */
        @Volatile private var secure = false
        @Volatile private var layer: FrameLayer? = null
        private val writeLock = Any()

        /** One frame at a time, so audio and ping replies never interleave (and Noise counters stay in wire order). False if the socket is gone. */
        fun write(frame: ByteArray): Boolean = synchronized(writeLock) {
            val l = layer ?: return false // still shaking hands
            try {
                val out = socket.getOutputStream()
                out.write(l.encode(frame))
                out.flush()
                true
            } catch (e: IOException) { close(); false } catch (e: EspProtocolException) { close(); false }
        }

        private fun rawWrite(bytes: ByteArray) = synchronized(writeLock) {
            val out = socket.getOutputStream()
            out.write(bytes)
            out.flush()
        }

        fun close() { runCatching { socket.close() } }

        /**
         * Sends [bytes] as a refusal and closes. The rest of what the client sent is read first: closing with unread
         * data makes TCP reset the connection, which can destroy the refusal before the client reads it.
         */
        private fun reject(input: DataInputStream, bytes: ByteArray) {
            rawWrite(bytes)
            runCatching {
                socket.shutdownOutput()
                socket.soTimeout = 1_000
                val sink = ByteArray(1024)
                repeat(16) { if (input.read(sink) < 0) return@runCatching }
            }
        }

        fun serve() {
            try {
                // HA pings every ~20 s; silence for longer than this means the tablet's side is dead.
                socket.soTimeout = 45_000
                socket.keepAlive = true
                val input = DataInputStream(socket.getInputStream())
                val l = open(input) ?: return
                layer = l
                while (true) {
                    val frames = l.read(input) ?: break
                    for ((type, payload) in frames) if (!handle(type, payload)) return
                }
            } catch (e: IOException) {
                log("Connection ended: ${e.message}")
            } catch (e: EspProtocolException) {
                log("Closing: ${e.message}")
            } finally {
                close()
                synchronized(lock) {
                    conns.remove(this)
                    subscribers.remove(this)
                    if (runConn === this) {
                        run?.events?.close()
                        run = null; runConn = null
                    }
                }
                refreshStatus()
            }
        }

        /** The first byte picks the mode: 0x00 plaintext, 0x01 Noise. Null if the connection ended or was refused. */
        private fun open(input: DataInputStream): FrameLayer? = when (input.read()) {
            -1 -> null
            0 -> if (noiseKey() != null) { // encryption is required now: tell HA, which then asks for or repairs the key
                reject(input, espNoiseReject("Bad indicator byte")); null
            } else PlainLayer()
            1 -> noiseHandshake(input)
            else -> throw EspProtocolException("Not an ESPHome connection")
        }

        private fun noiseFrame(input: DataInputStream) = ByteArray(input.readUnsignedShort()).also { input.readFully(it) }

        /**
         * HA's hello, our ServerHello, then the Noise handshake. With no key stored the pre-shared key is 32 zero
         * bytes: that's the connection HA opens to hand us a key.
         */
        private fun noiseHandshake(input: DataInputStream): FrameLayer? {
            noiseFrame(input) // HA's hello: empty
            rawWrite(espNoiseServerHello(identity()))
            if (input.read() != 1) throw EspProtocolException("Bad handshake")
            val hs = noiseFrame(input)
            if (hs.isEmpty() || hs[0] != 0.toByte()) throw EspProtocolException("Bad handshake")
            val noise = EspNoiseResponder(noiseKey() ?: ByteArray(32))
            if (!noise.readMsg1(hs.copyOfRange(1, hs.size))) {
                log("Refused a connection with the wrong key")
                reject(input, espNoiseReject("Handshake MAC failure")); return null
            }
            rawWrite(espNoiseFrame(byteArrayOf(0) + noise.writeMsg2()))
            secure = true
            return NoiseLayer(noise)
        }

        /**
         * HA's key (base64 text, or empty to forget it). Only over encryption, so nobody on the LAN can push one in
         * the clear. A change ends every connection shortly after, as ESPHome firmware does, so HA comes back with it.
         */
        private fun setKey(payload: ByteArray) {
            if (!secure) { log("Refused a key over a plaintext connection"); write(espSetKeyResponse(false)); return }
            val text = decodeEspSetKey(payload)
            val key = if (text.isEmpty()) null else espKeyFromText(String(text, Charsets.US_ASCII))
            if (text.isNotEmpty() && key == null) { write(espSetKeyResponse(false)); return }
            saveNoiseKey(key)
            write(espSetKeyResponse(true))
            log(if (key == null) "Encryption key cleared by HA" else "Encryption key set by HA")
            keyChanged()
            Thread({ Thread.sleep(100); disconnectAll() }, "esp-rekey").apply { isDaemon = true }.start()
        }

        /** False once the connection should end. */
        private fun handle(type: Int, payload: ByteArray): Boolean {
            when (type) {
                EspMsg.HELLO_REQUEST -> {
                    val hello = decodeEspHello(payload)
                    log("HA connected: ${hello.clientInfo}")
                    clientInfo = hello.clientInfo
                    refreshStatus()
                    write(espHello(identity()))
                }
                EspMsg.AUTH_REQUEST -> write(espAuthResponse())
                EspMsg.DISCONNECT_REQUEST -> { write(espDisconnectOk()); return false }
                EspMsg.PING_REQUEST -> write(espPong())
                EspMsg.DEVICE_INFO_REQUEST -> write(espDeviceInfo(identity(), voiceFlags()))
                EspMsg.LIST_ENTITIES_REQUEST -> {
                    if (muteSwitch()) write(espListMute())
                    if (mediaPlayer()) write(espListPlayer())
                    write(espListDone())
                }
                EspMsg.SUBSCRIBE_STATES -> {
                    wantsStates = true
                    if (muteSwitch()) write(espMuteState(muted()))
                    if (mediaPlayer()) write(espPlayerState(playerState()))
                }
                EspMsg.PLAYER_COMMAND -> {
                    val c = decodeEspPlayerCommand(payload)
                    if (c.key == ESP_KEY_PLAYER && mediaPlayer()) onPlayerCommand(c)
                }
                EspMsg.SWITCH_COMMAND -> {
                    val c = decodeEspSwitchCommand(payload)
                    if (c.key == ESP_KEY_MUTE && muteSwitch()) { onMute(c.state); pushMute(c.state) }
                }
                EspMsg.CAPABILITIES_REQUEST -> write(espCapabilities(voiceFlags()))
                EspMsg.VOICE_CONFIG_REQUEST -> write(espVoiceConfig(wakeWords()))
                EspMsg.SUBSCRIBE_VOICE -> {
                    val sub = decodeEspSubscribe(payload)
                    wantsWakeAudio = sub.subscribe && (sub.flags and 8) != 0
                    synchronized(lock) { subscribers.remove(this); if (sub.subscribe) subscribers.add(this) }
                }
                EspMsg.ANNOUNCE_REQUEST -> onAnnounce(decodeEspAnnounce(payload)) { ok -> write(espAnnounceFinished(ok)) }
                EspMsg.TIMER_EVENT -> onTimer(decodeEspTimerEvent(payload))
                EspMsg.NOISE_SET_KEY -> setKey(payload)
                EspMsg.VOICE_RESPONSE -> {
                    val r = decodeEspVoiceResponse(payload)
                    if (runConn === this) run?.events?.trySend(EspEvent(if (r.error) EspEvent.REFUSED else EspEvent.ACCEPTED))
                }
                EspMsg.VOICE_EVENT -> {
                    val e = decodeEspEvent(payload)
                    run?.takeIf { runConn === this }?.let { r ->
                        if (e.type == EspEvent.RUN_END) r.ended = true
                        r.events.trySend(e)
                    }
                }
                EspMsg.VOICE_SET_CONFIG -> onWakeWords(decodeEspSetConfig(payload))
                else -> Unit // states, logs, services...: nothing here to answer, and never a reason to disconnect
            }
            return true
        }
    }
}
