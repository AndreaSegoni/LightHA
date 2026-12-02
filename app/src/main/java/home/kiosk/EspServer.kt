package home.kiosk

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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

/**
 * The tablet as an ESPHome device: listens for Home Assistant's ESPHome integration, answers its setup requests and
 * relays a voice run's audio and events. One HA connection at a time (a second is closed at once); everything runs
 * on its own threads, so no caller blocks on the network except [EspRun]'s writes. Pure JVM: no android.* here,
 * the caller passes logging in.
 */
class EspServer(
    private val port: Int = 6053,
    private val identity: () -> EspIdentity,
    private val wakeWord: () -> EspWakeWord?,
    private val log: (String) -> Unit = {},
) {
    private val _status = MutableStateFlow<EspStatus>(EspStatus.Off)
    val status: StateFlow<EspStatus> = _status

    private val lock = Any()
    private var server: ServerSocket? = null
    @Volatile private var conn: Conn? = null
    @Volatile private var run: EspRun? = null

    /** The port actually bound (differs from the constructor's when that was 0); 0 while stopped. */
    val localPort: Int get() = synchronized(lock) { server?.localPort ?: 0 }

    /** HA is connected and has said it's ready for voice runs. */
    val ready: Boolean get() = conn?.subscribed == true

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
        val c = synchronized(lock) {
            server?.let { runCatching { it.close() } }
            server = null
            _status.value = EspStatus.Off
            conn
        }
        c?.close()
    }

    private fun accept(ss: ServerSocket) {
        while (!ss.isClosed) {
            val s = try { ss.accept() } catch (e: IOException) { return }
            synchronized(lock) {
                if (conn != null || server !== ss) { runCatching { s.close() }; log("Refused a second connection"); return@synchronized }
                val c = Conn(s)
                conn = c
                Thread({ c.serve() }, "esp-conn").apply { isDaemon = true }.start()
            }
        }
    }

    /**
     * Asks HA to start a voice run; null unless it's [ready]. A run still going is cancelled first. [wakePhrase] is
     * the wake word that started it, or null for a button press.
     */
    fun startRun(wakePhrase: String?): EspRun? = synchronized(lock) {
        val c = conn?.takeIf { it.subscribed } ?: return@synchronized null
        run?.cancel()
        val r = EspRun(c::write)
        run = r
        if (c.write(espVoiceStart(wakePhrase))) r else { run = null; null }
    }

    /** One voice run: HA's [events] and the audio we send it. */
    inner class EspRun internal constructor(private val send: (ByteArray) -> Boolean) {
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
            val current = synchronized(lock) { (run === this).also { if (it) run = null } }
            if (current && !ended) send(espVoiceStop())
            events.close()
        }
    }

    private inner class Conn(private val socket: Socket) {
        @Volatile var subscribed = false
        private val writeLock = Any()
        private val decoder = EspFrameDecoder()

        /** One frame at a time, so audio and ping replies never interleave. False if the socket is gone. */
        fun write(frame: ByteArray): Boolean = synchronized(writeLock) {
            try {
                val out = socket.getOutputStream()
                out.write(frame)
                out.flush()
                true
            } catch (e: IOException) { close(); false }
        }

        fun close() { runCatching { socket.close() } }

        fun serve() {
            try {
                // HA pings every ~20 s; silence for longer than this means the tablet's side is dead.
                socket.soTimeout = 45_000
                socket.keepAlive = true
                val input = socket.getInputStream()
                val buf = ByteArray(4096)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    for ((type, payload) in decoder.feed(buf, n)) if (!handle(type, payload)) return
                }
            } catch (e: IOException) {
                log("Connection ended: ${e.message}")
            } catch (e: EspProtocolException) {
                log("Closing: ${e.message}")
            } finally {
                close()
                synchronized(lock) {
                    if (conn === this) {
                        conn = null
                        run?.let { it.events.close(); run = null }
                        if (server != null) _status.value = EspStatus.Waiting
                    }
                }
            }
        }

        /** False once the connection should end. */
        private fun handle(type: Int, payload: ByteArray): Boolean {
            when (type) {
                EspMsg.HELLO_REQUEST -> {
                    val hello = decodeEspHello(payload)
                    log("HA connected: ${hello.clientInfo}")
                    _status.value = EspStatus.Connected(hello.clientInfo)
                    write(espHello(identity()))
                }
                EspMsg.AUTH_REQUEST -> write(espAuthResponse())
                EspMsg.DISCONNECT_REQUEST -> { write(espDisconnectOk()); return false }
                EspMsg.PING_REQUEST -> write(espPong())
                EspMsg.DEVICE_INFO_REQUEST -> write(espDeviceInfo(identity()))
                EspMsg.LIST_ENTITIES_REQUEST -> write(espListDone())
                EspMsg.CAPABILITIES_REQUEST -> write(espCapabilities())
                EspMsg.VOICE_CONFIG_REQUEST -> write(espVoiceConfig(wakeWord()))
                EspMsg.SUBSCRIBE_VOICE -> subscribed = decodeEspSubscribe(payload).subscribe
                EspMsg.VOICE_RESPONSE -> {
                    val r = decodeEspVoiceResponse(payload)
                    run?.events?.trySend(EspEvent(if (r.error) EspEvent.REFUSED else EspEvent.ACCEPTED))
                }
                EspMsg.VOICE_EVENT -> {
                    val e = decodeEspEvent(payload)
                    run?.let { r ->
                        if (e.type == EspEvent.RUN_END) r.ended = true
                        r.events.trySend(e)
                    }
                }
                EspMsg.VOICE_SET_CONFIG -> log("Ignoring wake word configuration from HA")
                else -> Unit // states, logs, services...: nothing here to answer, and never a reason to disconnect
            }
            return true
        }
    }
}
