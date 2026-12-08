package home.kiosk

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/*
 * The slice of ESPHome's native API a voice satellite needs: framing, a small protobuf codec and the messages
 * Home Assistant exchanges with a Voice Preview Edition. Pure JVM (no android.*) so unit tests can run it; field
 * numbers follow aioesphomeapi's api.proto and are checked against bytes that library produced (EspGolden).
 */

/** The peer sent something that isn't the plaintext ESPHome API; the connection should be closed. */
class EspProtocolException(message: String) : Exception(message)

/** Protobuf writer. Defaults (0, false, "", no bytes) are left out, as proto3 does; write fields in ascending order. */
class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun byte(b: Int) = apply { out.write(b) }
    fun raw(b: ByteArray, len: Int = b.size) = apply { out.write(b, 0, len) }

    fun varint(v: Long) = apply {
        var n = v
        while ((n and 0x7FL.inv()) != 0L) { out.write(((n and 0x7F) or 0x80).toInt()); n = n ushr 7 }
        out.write(n.toInt())
    }

    private fun tag(field: Int, wire: Int) = varint(((field shl 3) or wire).toLong())

    fun uint(field: Int, v: Long) = apply { if (v != 0L) { tag(field, 0); varint(v) } }
    fun bool(field: Int, v: Boolean) = apply { if (v) { tag(field, 0); varint(1) } }
    fun string(field: Int, s: String) = apply { if (s.isNotEmpty()) message(field, s.toByteArray()) }
    fun bytes(field: Int, b: ByteArray, len: Int = b.size) = apply { if (len > 0) message(field, b, len) }
    fun float(field: Int, f: Float) = apply {
        if (f != 0f) {
            tag(field, 5)
            val bits = java.lang.Float.floatToIntBits(f)
            for (i in 0..3) out.write((bits ushr (8 * i)) and 0xFF)
        }
    }

    /** proto3 fixed32 (wire type 5), little-endian: entity keys. */
    fun fixed32(field: Int, v: Int) = apply {
        if (v != 0) { tag(field, 5); for (i in 0..3) out.write((v ushr (8 * i)) and 0xFF) }
    }

    /** A sub-message, or an element of a repeated string: written even when empty. */
    fun message(field: Int, b: ByteArray, len: Int = b.size) = apply { tag(field, 2); varint(len.toLong()); out.write(b, 0, len) }

    fun toByteArray(): ByteArray = out.toByteArray()
}

/** Protobuf reader over [b] from [p] to [end]. Anything malformed throws [EspProtocolException]. */
class ProtoReader(private val b: ByteArray, private var p: Int = 0, private val end: Int = b.size) {
    fun hasMore() = p < end

    fun varint(): Long {
        var shift = 0
        var r = 0L
        while (true) {
            if (p >= end || shift > 63) throw EspProtocolException("Bad varint")
            val x = b[p++].toInt()
            r = r or ((x and 0x7F).toLong() shl shift)
            if ((x and 0x80) == 0) return r
            shift += 7
        }
    }

    fun bytes(): ByteArray {
        val n = varint()
        if (n < 0 || n > end - p) throw EspProtocolException("Field runs past the end")
        return b.copyOfRange(p, p + n.toInt()).also { p += n.toInt() }
    }

    fun string() = String(bytes(), Charsets.UTF_8)

    fun float(): Float {
        if (end - p < 4) throw EspProtocolException("Short float")
        var bits = 0
        for (i in 0..3) bits = bits or ((b[p + i].toInt() and 0xFF) shl (8 * i))
        p += 4
        return java.lang.Float.intBitsToFloat(bits)
    }

    fun fixed32(): Int {
        if (end - p < 4) throw EspProtocolException("Short fixed32")
        var v = 0
        for (i in 0..3) v = v or ((b[p + i].toInt() and 0xFF) shl (8 * i))
        p += 4
        return v
    }

    fun skip(wire: Int) {
        when (wire) {
            0 -> varint()
            1 -> advance(8)
            2 -> bytes()
            5 -> advance(4)
            else -> throw EspProtocolException("Unknown wire type $wire")
        }
    }

    private fun advance(n: Int) { if (end - p < n) throw EspProtocolException("Short field"); p += n }

    /** Calls [onField] for each field; it reads the value and returns true, or returns false to have it skipped. */
    fun fields(onField: (field: Int, wire: Int) -> Boolean) {
        while (hasMore()) {
            val t = varint()
            val wire = (t and 7).toInt()
            if (!onField((t ushr 3).toInt(), wire)) skip(wire)
        }
    }
}

/** Message ids of the plaintext API (api.proto "id" options). */
object EspMsg {
    const val HELLO_REQUEST = 1
    const val HELLO_RESPONSE = 2
    const val AUTH_REQUEST = 3
    const val AUTH_RESPONSE = 4
    const val DISCONNECT_REQUEST = 5
    const val DISCONNECT_RESPONSE = 6
    const val PING_REQUEST = 7
    const val PING_RESPONSE = 8
    const val DEVICE_INFO_REQUEST = 9
    const val DEVICE_INFO_RESPONSE = 10
    const val LIST_ENTITIES_REQUEST = 11
    const val LIST_SWITCH = 17
    const val LIST_ENTITIES_DONE = 19
    const val SUBSCRIBE_STATES = 20
    const val SWITCH_STATE = 26
    const val SWITCH_COMMAND = 33
    const val LIST_PLAYER = 63
    const val PLAYER_STATE = 64
    const val PLAYER_COMMAND = 65
    const val SUBSCRIBE_VOICE = 89
    const val VOICE_REQUEST = 90
    const val VOICE_RESPONSE = 91
    const val VOICE_EVENT = 92
    const val VOICE_AUDIO = 106
    const val TIMER_EVENT = 115
    const val ANNOUNCE_REQUEST = 119
    const val ANNOUNCE_FINISHED = 120
    const val VOICE_CONFIG_REQUEST = 121
    const val VOICE_CONFIG_RESPONSE = 122
    const val VOICE_SET_CONFIG = 123
    const val NOISE_SET_KEY = 124
    const val NOISE_SET_KEY_RESPONSE = 125
    const val CAPABILITIES_REQUEST = 149
    const val CAPABILITIES_RESPONSE = 150
}

/** A voice run's progress from HA ([type] is a VoiceAssistantEvent; [ACCEPTED]/[REFUSED] are made up from its answer to our request). */
data class EspEvent(val type: Int, val data: Map<String, String> = emptyMap()) {
    companion object {
        const val ERROR = 0
        const val RUN_START = 1
        const val RUN_END = 2
        const val STT_START = 3
        const val STT_END = 4
        const val INTENT_START = 5
        const val INTENT_END = 6
        const val TTS_START = 7
        const val TTS_END = 8
        const val STT_VAD_END = 12
        /** HA's wake word verifier says the wake word was a false trigger. */
        const val WAKE_WORD_REJECTED = 13
        const val ACCEPTED = -1
        const val REFUSED = -2
    }
}

object EspFrames {
    /** Frames larger than this are refused: the API's messages are tiny and a bound keeps a bad peer from filling memory. */
    const val MAX_PAYLOAD = 64 * 1024

    /** Plaintext frame: 0x00, payload length, message type, payload. */
    fun encode(type: Int, payload: ByteArray = ByteArray(0), len: Int = payload.size): ByteArray =
        ProtoWriter().byte(0).varint(len.toLong()).varint(type.toLong()).raw(payload, len).toByteArray()
}

/** Turns the TCP byte stream into frames: one read can hold several, and a frame can arrive in pieces. */
class EspFrameDecoder {
    private var buf = ByteArray(0)
    private var pos = 0

    /** Adds [len] bytes of [data]; returns every complete (type, payload) now available. Throws on a bad frame. */
    fun feed(data: ByteArray, len: Int = data.size): List<Pair<Int, ByteArray>> {
        buf += data.copyOfRange(0, len)
        val frames = ArrayList<Pair<Int, ByteArray>>()
        var p = 0
        while (p < buf.size) {
            if (buf[p] != 0.toByte()) throw EspProtocolException("Not a plaintext ESPHome frame")
            val size = varintAt(p + 1)
            if (size < 0) break
            if (size > EspFrames.MAX_PAYLOAD) throw EspProtocolException("Frame too large")
            val type = varintAt(pos)
            if (type < 0) break
            if (buf.size - pos < size) break
            frames += type.toInt() to buf.copyOfRange(pos, pos + size.toInt())
            p = pos + size.toInt()
        }
        buf = buf.copyOfRange(p, buf.size)
        return frames
    }

    /** The varint at [i], leaving [pos] just past it; -1 if the bytes so far end inside it. */
    private fun varintAt(i: Int): Long {
        var r = 0L
        var shift = 0
        var j = i
        while (true) {
            if (j >= buf.size) return -1
            if (shift > 28) throw EspProtocolException("Bad varint")
            val x = buf[j++].toInt()
            r = r or ((x and 0x7F).toLong() shl shift)
            if ((x and 0x80) == 0) { pos = j; return r }
            shift += 7
        }
    }
}

/** Who this tablet says it is to HA. [name] and [mac] are stable per tablet; see [espIdentity]. */
data class EspIdentity(val name: String, val mac: String, val model: String, val manufacturer: String, val friendlyName: String, val version: String)

/** The wake word offered to HA: [id] is the app's setting, [phrase] what the app shows for it. */
data class EspWakeWord(val id: String, val phrase: String)

/**
 * The same tablet gets the same name and MAC every time, so HA keeps one device for it. Derived from ANDROID_ID
 * (which survives reinstalls), or a saved random seed when there is none, like MobileApp.registrationId. The MAC is
 * locally administered (02:...), so it can't clash with a real one.
 */
fun espIdentity(androidId: String?, savedSeed: String, model: String, manufacturer: String, version: String): EspIdentity {
    val seed = androidId?.takeIf { it.isNotBlank() } ?: savedSeed.ifEmpty { java.util.UUID.randomUUID().toString() }
    val h = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray()).take(3)
    return EspIdentity(
        name = "lightha-" + h.joinToString("") { "%02x".format(it) },
        mac = "02:4C:48:" + h.joinToString(":") { "%02X".format(it) },
        model = model, manufacturer = manufacturer, friendlyName = "LightHA $model", version = version,
    )
}

/**
 * This tablet's "Assistant" select in HA's entity registry (`config/entity_registry/list`), or null until HA has
 * added the satellite. Satellite turns use that select, not the run's pipeline; HA keys it "<mac>-pipeline".
 */
fun espPipelineSelect(registry: JSONArray, mac: String): String? =
    (0 until registry.length()).map { registry.getJSONObject(it) }
        .firstOrNull { it.optString("platform") == "esphome" && it.optString("unique_id").equals("$mac-pipeline", ignoreCase = true) }
        ?.optString("entity_id")

// What the tablet sends: each returns a whole frame.

fun espHello(id: EspIdentity) = EspFrames.encode(EspMsg.HELLO_RESPONSE,
    ProtoWriter().uint(1, 1).uint(2, 14).string(3, "LightHA ${id.version}").string(4, id.name).toByteArray())

fun espAuthResponse() = EspFrames.encode(EspMsg.AUTH_RESPONSE)
fun espDisconnectOk() = EspFrames.encode(EspMsg.DISCONNECT_RESPONSE)

/** We ask HA to disconnect, as ESPHome firmware does after its key changes: HA then reconnects with the new one. */
fun espDisconnectRequest() = EspFrames.encode(EspMsg.DISCONNECT_REQUEST)

/** Answer to HA's set-key request; success = false is an empty message. */
fun espSetKeyResponse(ok: Boolean) = EspFrames.encode(EspMsg.NOISE_SET_KEY_RESPONSE, ProtoWriter().bool(1, ok).toByteArray())
fun espPong() = EspFrames.encode(EspMsg.PING_RESPONSE)
fun espListDone() = EspFrames.encode(EspMsg.LIST_ENTITIES_DONE)

/** Entity keys: HA only needs them to be unique on this device and stable. */
const val ESP_KEY_MUTE = 1001
const val ESP_KEY_PLAYER = 1002

/** The Mute switch (entity category CONFIG, like the Voice Preview Edition's). */
fun espListMute() = EspFrames.encode(EspMsg.LIST_SWITCH,
    ProtoWriter().string(1, "mute").fixed32(2, ESP_KEY_MUTE).string(3, "Mute").string(5, "mdi:microphone-off").uint(8, 1).toByteArray())

fun espMuteState(on: Boolean) = EspFrames.encode(EspMsg.SWITCH_STATE, ProtoWriter().fixed32(1, ESP_KEY_MUTE).bool(2, on).toByteArray())

/** MediaPlayerEntityFeature: pause 1, volume set 4, volume mute 8, volume step 1024, play media 512, stop 4096, play 16384, announce 1048576. */
private const val PLAYER_FEATURES = 1070605L

/**
 * The media player. No supported_formats: HA then hands over the media URL as it is (no ffmpeg proxy), and
 * the tablet's MediaPlayer plays what it can.
 */
fun espListPlayer() = EspFrames.encode(EspMsg.LIST_PLAYER,
    ProtoWriter().string(1, "media_player").fixed32(2, ESP_KEY_PLAYER).string(3, "Media player").bool(8, true).uint(11, PLAYER_FEATURES).toByteArray())

/** What the player is doing ([state] is one of [EspPlayer]'s), at [volume] 0..1 and [muted]. */
data class EspPlayerStatus(val state: Int, val volume: Float, val muted: Boolean)

fun espPlayerState(s: EspPlayerStatus) = EspFrames.encode(EspMsg.PLAYER_STATE,
    ProtoWriter().fixed32(1, ESP_KEY_PLAYER).uint(2, s.state.toLong()).float(3, s.volume).bool(4, s.muted).toByteArray())

/** VOICE_ASSISTANT (1) | API_AUDIO (4): audio travels over this connection, not UDP. */
private const val VOICE_FLAGS = 5L

/**
 * What the tablet offers HA: VOICE_ASSISTANT 1 | API_AUDIO 4 | TIMERS 8 | ANNOUNCE 16 | START_CONVERSATION 32, plus
 * WAKE_WORD_AUDIO 128 when HA may double-check the wake word. Read from settings on every request, as the last one
 * can change while connected.
 */
fun espVoiceFlags(wakeVerify: Boolean) = 61L or (if (wakeVerify) 128L else 0L)

fun espDeviceInfo(id: EspIdentity, flags: Long = VOICE_FLAGS) = EspFrames.encode(EspMsg.DEVICE_INFO_RESPONSE,
    ProtoWriter().string(2, id.name).string(3, id.mac).string(4, "2026.12.0").string(6, id.model)
        .string(8, "TheDevRo.LightHA").string(9, id.version).string(12, id.manufacturer).string(13, id.friendlyName)
        .uint(17, flags).bool(19, true).bool(26, true).toByteArray()) // 19/26: encryption supported, and HA may set the key itself

fun espCapabilities(flags: Long = VOICE_FLAGS) = EspFrames.encode(EspMsg.CAPABILITIES_RESPONSE,
    ProtoWriter().message(2, ProtoWriter().uint(1, flags).toByteArray()).toByteArray())

/** The wake words HA's picker offers ([available]) and which one listens ([active], or null when the wake word is Off). */
data class EspVoiceConfig(val available: List<EspWakeWord>, val active: String?)

/** What the picker offers: the bundled words plus the downloaded one if it's selected ([current]/[currentLabel]); active is [current] if offered. */
fun espOfferedWords(bundled: List<Pair<String, String>>, current: String, currentLabel: String): EspVoiceConfig {
    val available = bundled.map { EspWakeWord(it.first, it.second) } +
        listOfNotNull(EspWakeWord(current, currentLabel).takeIf { current.isNotEmpty() && currentLabel.isNotEmpty() && bundled.none { b -> b.first == current } })
    return EspVoiceConfig(available, current.takeIf { id -> available.any { it.id == id } })
}

/** What HA's SET_CONFIG means for the tablet: the id to listen for, "" for Off, or null to ignore it (none of the ids is offered). */
fun espWakeChoice(ids: List<String>, offered: List<EspWakeWord>): String? =
    if (ids.isEmpty()) "" else ids.firstOrNull { id -> offered.any { it.id == id } }

fun espVoiceConfig(config: EspVoiceConfig): ByteArray {
    val w = ProtoWriter()
    for (a in config.available) w.message(1, ProtoWriter().string(1, a.id).string(2, a.phrase).message(3, "en".toByteArray()).toByteArray())
    config.active?.let { w.message(2, it.toByteArray()) }
    return EspFrames.encode(EspMsg.VOICE_CONFIG_RESPONSE, w.uint(3, 1).toByteArray())
}

/**
 * Asks HA to run a voice pipeline on audio we'll send. The audio_settings volume must be present: HA reads a
 * missing one as 0.0 and multiplies the mic audio by it. [conversationId] continues a conversation (a follow-up).
 */
fun espVoiceStart(wakePhrase: String?, verify: EspWakeVerify? = null, conversationId: String? = null) = EspFrames.encode(EspMsg.VOICE_REQUEST,
    ProtoWriter().bool(1, true).also { if (conversationId != null) it.string(2, conversationId) }.uint(3, 1) // USE_VAD
        .message(4, ProtoWriter().float(3, 1f).toByteArray())
        .also { if (wakePhrase != null) it.string(5, wakePhrase) }
        .also { if (verify != null) it.string(6, verify.id).uint(7, verify.audio.size.toLong()).float(8, verify.probability).float(9, verify.cutoff) }
        .toByteArray())

/** What HA's verifier needs to confirm a wake word: [audio] (the second or so before and during it, streamed first), and how sure the tablet was. */
class EspWakeVerify(val id: String, val audio: ByteArray, val probability: Float, val cutoff: Float)

/** start = false: cancels the run. */
fun espVoiceStop() = EspFrames.encode(EspMsg.VOICE_REQUEST)

fun espAudio(pcm: ByteArray, len: Int) = EspFrames.encode(EspMsg.VOICE_AUDIO, ProtoWriter().bytes(1, pcm, len).toByteArray())
fun espAudioEnd() = EspFrames.encode(EspMsg.VOICE_AUDIO, ProtoWriter().bool(2, true).toByteArray())

/** Tells HA the reply finished playing (HA uses the announce message for TTS too); it's what moves the satellite back to idle. */
fun espAnnounceFinished(success: Boolean = true) = EspFrames.encode(EspMsg.ANNOUNCE_FINISHED, ProtoWriter().bool(1, success).toByteArray())

/**
 * HA sends the reply's URL using its own internal address, which a tablet on another network (or HTTPS-only setups)
 * may not reach. Keep HA's path and query but use the address LightHA already talks to HA on.
 */
fun espReplyUrl(url: String, baseUrl: String): String {
    if (!url.startsWith("http")) return baseUrl.trimEnd('/') + url
    val path = url.indexOf('/', url.indexOf("://") + 3)
    return if (path < 0 || baseUrl.isBlank()) url else baseUrl.trimEnd('/') + url.substring(path)
}

// What HA sends.

data class EspHello(val clientInfo: String, val major: Int, val minor: Int)
data class EspSubscribe(val subscribe: Boolean, val flags: Int)
data class EspVoiceResponse(val port: Int, val error: Boolean)

/** HA asks the tablet to play [mediaId] (after [preannounce], a chime, if not empty) and show [text]; [startConversation] = listen for an answer after. URLs may be relative. */
data class EspAnnounce(val mediaId: String, val text: String, val preannounce: String, val startConversation: Boolean)

/** A timer HA keeps for this device: [type] is one of [EspTimer]'s; [active] false = paused. */
data class EspTimerEvent(val type: Int, val id: String, val name: String, val totalSeconds: Int, val secondsLeft: Int, val active: Boolean)

object EspTimer {
    const val STARTED = 0
    const val UPDATED = 1
    const val CANCELLED = 2
    const val FINISHED = 3
}

fun decodeEspAnnounce(payload: ByteArray): EspAnnounce {
    var media = ""; var text = ""; var pre = ""; var ask = false
    val r = ProtoReader(payload)
    r.fields { f, w -> when {
        f == 1 && w == 2 -> { media = r.string(); true }
        f == 2 && w == 2 -> { text = r.string(); true }
        f == 3 && w == 2 -> { pre = r.string(); true }
        f == 4 && w == 0 -> { ask = r.varint() != 0L; true }
        else -> false
    } }
    return EspAnnounce(media, text, pre, ask)
}

fun decodeEspTimerEvent(payload: ByteArray): EspTimerEvent {
    var type = 0; var id = ""; var name = ""; var total = 0; var left = 0; var active = false
    val r = ProtoReader(payload)
    r.fields { f, w -> when {
        f == 1 && w == 0 -> { type = r.varint().toInt(); true }
        f == 2 && w == 2 -> { id = r.string(); true }
        f == 3 && w == 2 -> { name = r.string(); true }
        f == 4 && w == 0 -> { total = r.varint().toInt(); true }
        f == 5 && w == 0 -> { left = r.varint().toInt(); true }
        f == 6 && w == 0 -> { active = r.varint() != 0L; true }
        else -> false
    } }
    return EspTimerEvent(type, id, name, total, left, active)
}

/** MediaPlayerState and MediaPlayerCommand values the tablet uses. */
object EspPlayer {
    const val IDLE = 1
    const val PLAYING = 2
    const val PAUSED = 3
    const val ANNOUNCING = 4

    const val PLAY = 0
    const val PAUSE = 1
    const val STOP = 2
    const val MUTE = 3
    const val UNMUTE = 4
    const val VOLUME_UP = 6
    const val VOLUME_DOWN = 7
    const val ENQUEUE = 8
}

/**
 * MediaPlayerCommandRequest: each part is null when HA left it out. HA sends the play command (0) as has_command with
 * no value, so [command] is 0 then; [mediaUrl] with [EspPlayer.ENQUEUE] adds to the queue.
 */
data class EspPlayerCommand(val key: Int, val command: Int?, val volume: Float?, val mediaUrl: String?, val announcement: Boolean)

fun decodeEspPlayerCommand(payload: ByteArray): EspPlayerCommand {
    var key = 0; var hasCommand = false; var command = 0; var hasVolume = false; var volume = 0f
    var hasUrl = false; var url = ""; var announcement = false
    val r = ProtoReader(payload)
    r.fields { f, w -> when {
        f == 1 && w == 5 -> { key = r.fixed32(); true }
        f == 2 && w == 0 -> { hasCommand = r.varint() != 0L; true }
        f == 3 && w == 0 -> { command = r.varint().toInt(); true }
        f == 4 && w == 0 -> { hasVolume = r.varint() != 0L; true }
        f == 5 && w == 5 -> { volume = r.float(); true }
        f == 6 && w == 0 -> { hasUrl = r.varint() != 0L; true }
        f == 7 && w == 2 -> { url = r.string(); true }
        f == 9 && w == 0 -> { announcement = r.varint() != 0L; true }
        else -> false
    } }
    return EspPlayerCommand(key, command.takeIf { hasCommand }, volume.takeIf { hasVolume }, url.takeIf { hasUrl }, announcement)
}

/** SwitchCommandRequest: HA turns the entity with [key] on or off. */
data class EspSwitchCommand(val key: Int, val state: Boolean)

fun decodeEspSwitchCommand(payload: ByteArray): EspSwitchCommand {
    var key = 0; var on = false
    val r = ProtoReader(payload)
    r.fields { f, w -> when {
        f == 1 && w == 5 -> { key = r.fixed32(); true }
        f == 2 && w == 0 -> { on = r.varint() != 0L; true }
        else -> false
    } }
    return EspSwitchCommand(key, on)
}

/** SET_CONFIG (123): the wake word ids HA's picker chose; none means Off. */
fun decodeEspSetConfig(payload: ByteArray): List<String> {
    val ids = ArrayList<String>()
    val r = ProtoReader(payload)
    r.fields { f, w -> if (f == 1 && w == 2) { ids += r.string(); true } else false }
    return ids
}

fun decodeEspHello(payload: ByteArray): EspHello {
    var info = ""; var major = 0; var minor = 0
    val r = ProtoReader(payload)
    r.fields { f, w -> when {
        f == 1 && w == 2 -> { info = r.string(); true }
        f == 2 && w == 0 -> { major = r.varint().toInt(); true }
        f == 3 && w == 0 -> { minor = r.varint().toInt(); true }
        else -> false
    } }
    return EspHello(info, major, minor)
}

fun decodeEspSubscribe(payload: ByteArray): EspSubscribe {
    var on = false; var flags = 0
    val r = ProtoReader(payload)
    r.fields { f, w -> when {
        f == 1 && w == 0 -> { on = r.varint() != 0L; true }
        f == 2 && w == 0 -> { flags = r.varint().toInt(); true }
        else -> false
    } }
    return EspSubscribe(on, flags)
}

/** NoiseEncryptionSetKeyRequest: HA puts the base64 text of the 32-byte key in `key`; empty means "forget the key". */
fun decodeEspSetKey(payload: ByteArray): ByteArray {
    var key = ByteArray(0)
    val r = ProtoReader(payload)
    r.fields { f, w -> if (f == 1 && w == 2) { key = r.bytes(); true } else false }
    return key
}

fun decodeEspVoiceResponse(payload: ByteArray): EspVoiceResponse {
    var port = 0; var error = false
    val r = ProtoReader(payload)
    r.fields { f, w -> when {
        f == 1 && w == 0 -> { port = r.varint().toInt(); true }
        f == 2 && w == 0 -> { error = r.varint() != 0L; true }
        else -> false
    } }
    return EspVoiceResponse(port, error)
}

fun decodeEspEvent(payload: ByteArray): EspEvent {
    var type = 0
    val data = LinkedHashMap<String, String>()
    val r = ProtoReader(payload)
    r.fields { f, w -> when {
        f == 1 && w == 0 -> { type = r.varint().toInt(); true }
        f == 2 && w == 2 -> {
            var name = ""; var value = ""
            val d = ProtoReader(r.bytes())
            d.fields { f2, w2 -> when {
                f2 == 1 && w2 == 2 -> { name = d.string(); true }
                f2 == 2 && w2 == 2 -> { value = d.string(); true }
                else -> false
            } }
            data[name] = value
            true
        }
        else -> false
    } }
    return EspEvent(type, data)
}

/**
 * The same moment as the assist_pipeline WebSocket event [voiceStep] folds into the bubble, so a satellite run
 * shows what was heard and said exactly as a push-to-talk one does. Null for events with nothing to show.
 */
fun espEventToWs(e: EspEvent): JSONObject? {
    fun ev(type: String, data: JSONObject = JSONObject()) = JSONObject().put("type", type).put("data", data)
    val d = e.data
    return when (e.type) {
        EspEvent.STT_START -> ev("stt-start")
        EspEvent.INTENT_START -> ev("intent-start")
        EspEvent.STT_END -> ev("stt-end", JSONObject().put("stt_output", JSONObject().put("text", d["text"].orEmpty())))
        EspEvent.INTENT_END -> ev("intent-end", JSONObject().put("intent_output", JSONObject().apply {
            d["conversation_id"]?.let { put("conversation_id", it) }
            put("continue_conversation", d["continue_conversation"] == "1")
            put("response", JSONObject().put("speech", JSONObject().put("plain", JSONObject().put("speech", d["speech"].orEmpty()))))
        }))
        EspEvent.TTS_START -> ev("tts-start", JSONObject().put("tts_input", d["text"].orEmpty()))
        EspEvent.TTS_END -> ev("tts-end", JSONObject().put("tts_output", JSONObject().put("url", d["url"].orEmpty())))
        EspEvent.RUN_END -> JSONObject().put("type", "run-end")
        // A false trigger is not an error to show; voiceStep ends the turn quietly on this code.
        EspEvent.WAKE_WORD_REJECTED -> ev("error", JSONObject().put("code", "wake-word-rejected"))
        EspEvent.ERROR -> ev("error", JSONObject().put("code", d["code"].orEmpty()).put("message", d["message"].orEmpty()))
        else -> null
    }
}
