package home.kiosk

import android.annotation.SuppressLint
import android.content.res.AssetManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

enum class VoicePhase { LISTENING, THINKING, SPEAKING, DONE, ERROR }

/**
 * One push-to-talk turn. [handler] is the byte HA wants in front of each audio frame (-1 until run-start).
 * [followUp]: this turn was started by HA asking something back, so the overlay shows "Listening…" again.
 * [quiet]: the turn ended with nothing to show (another tablet answered, or a follow-up got no speech).
 * The rest is bookkeeping for [voiceStep]: [streamUrl] the reply audio's address from run-start, [role] of the
 * chat message being streamed, [intentDone] once the final answer is in, [conversationId] and [continueConversation]
 * for follow-ups. [settled]: the mic is released and playback is over, the bubble is only lingering, so the wake word may
 * already take the mic back.
 */
data class VoiceState(
    val phase: VoicePhase = VoicePhase.LISTENING, val heard: String = "", val reply: String = "",
    val handler: Int = -1, val ttsUrl: String? = null,
    val followUp: Boolean = false, val quiet: Boolean = false, val streamUrl: String? = null, val role: String = "",
    val intentDone: Boolean = false, val conversationId: String? = null, val continueConversation: Boolean = false,
    val settled: Boolean = false,
)

/** A string field, or null when it's missing, empty or JSON null (org.json would give "null"). */
private fun JSONObject.text(key: String): String? = if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }

/**
 * Folds one assist_pipeline/run event into the state. [live] shows an AI agent's reply as it's written;
 * [early] starts the spoken reply when HA begins streaming it (both off = wait for the finished answer).
 */
fun voiceStep(s: VoiceState, event: JSONObject, live: Boolean = false, early: Boolean = false): VoiceState {
    val d = event.optJSONObject("data") ?: JSONObject()
    return when (event.optString("type")) {
        "run-start" -> s.copy(
            handler = d.optJSONObject("runner_data")?.optInt("stt_binary_handler_id", -1) ?: -1,
            streamUrl = d.optJSONObject("tts_output")?.text("url"),
            conversationId = d.text("conversation_id") ?: s.conversationId,
        )
        "stt-end" -> s.copy(phase = VoicePhase.THINKING, heard = d.optJSONObject("stt_output")?.optString("text").orEmpty().trim())
        "intent-progress" -> {
            val delta = d.optJSONObject("chat_log_delta")
            when {
                delta != null && live -> {
                    // The role arrives with a message's first delta; only the assistant's words are the reply.
                    val role = delta.text("role")
                    var reply = s.reply
                    // A second assistant message (after a tool call) continues the first one.
                    if (role == "assistant" && s.role != "assistant" && reply.isNotEmpty() && !reply.endsWith(" ")) reply += " "
                    val now = role ?: s.role
                    val content = delta.text("content")
                    if (content != null && now == "assistant") reply += content
                    s.copy(role = now, reply = reply)
                }
                early && d.optBoolean("tts_start_streaming") && s.streamUrl != null && s.phase < VoicePhase.SPEAKING ->
                    s.copy(phase = VoicePhase.SPEAKING, ttsUrl = s.streamUrl)
                else -> s
            }
        }
        "intent-end" -> {
            val out = d.optJSONObject("intent_output")
            s.copy(
                reply = out?.optJSONObject("response")?.optJSONObject("speech")?.optJSONObject("plain")?.optString("speech").orEmpty(),
                intentDone = true,
                conversationId = out?.text("conversation_id") ?: s.conversationId,
                continueConversation = out?.optBoolean("continue_conversation") ?: false,
            )
        }
        "tts-end" -> s.copy(phase = VoicePhase.SPEAKING, ttsUrl = d.optJSONObject("tts_output")?.text("url") ?: s.ttsUrl)
        // HA ends the run as soon as the reply audio is ready; playback (SPEAKING) finishes on our side.
        "run-end" -> if (s.phase == VoicePhase.LISTENING || s.phase == VoicePhase.THINKING) s.copy(phase = VoicePhase.DONE) else s
        "error" -> when (d.optString("code")) {
            // Another tablet answered this wake word first, or HA's verifier says it was a false trigger: nothing to say.
            "duplicate_wake_up_detected", "wake-word-rejected", "wake-word-verification-timeout" -> s.copy(phase = VoicePhase.ERROR, quiet = true)
            // HA sends run-end first, then this one.
            "timeout" -> s.copy(phase = VoicePhase.ERROR, reply = "Didn't hear anything.", quiet = s.followUp)
            "stt-no-text-recognized" -> s.copy(phase = VoicePhase.ERROR, reply = "Didn't catch that.", quiet = s.followUp)
            else -> s.copy(phase = VoicePhase.ERROR, reply = d.optString("message", "Something went wrong."))
        }
        else -> s
    }
}

/**
 * Holds the mic's audio until HA's run is ready to take it (quick start), at most [maxBytes]; when it overflows the
 * oldest chunks go, so a slow start loses the very beginning rather than the end.
 */
class PreRoll(private val maxBytes: Int) {
    private val chunks = ArrayDeque<ByteArray>()
    private var bytes = 0

    fun add(chunk: ByteArray) {
        chunks.addLast(chunk)
        bytes += chunk.size
        while (bytes > maxBytes && chunks.size > 1) bytes -= chunks.removeFirst().size
    }

    /** Everything held, oldest first; empties it. */
    fun drain(): List<ByteArray> = chunks.toList().also { chunks.clear(); bytes = 0 }
}

/** 1.5 s of 16 kHz mono 16-bit PCM: what HA's wake word check gets before the mic goes live. */
const val WAKE_PRE_ROLL_BYTES = 48_000

/**
 * The newest [capacity] bytes written, in order, overwriting the oldest: the wake word listener keeps the last 1.5 s
 * so HA can double-check the word. Not thread-safe; one thread writes and snapshots.
 */
class PcmRing(private val capacity: Int) {
    private val buf = ByteArray(capacity)
    private var next = 0
    private var size = 0

    fun write(b: ByteArray, len: Int = b.size) {
        val from = maxOf(0, len - capacity) // an oversized write only leaves its tail
        for (i in from until len) { buf[next] = b[i]; next = (next + 1) % capacity }
        size = minOf(capacity, size + len - from)
    }

    fun clear() { next = 0; size = 0 }

    /** A copy of what's held, oldest first; null while it's empty. */
    fun snapshot(): ByteArray? = if (size == 0) null else ByteArray(size) { buf[(next - size + it + capacity) % capacity] }
}

/** Seconds of silence that end a command, as HA's VadSensitivity: 1 relaxed 1.25, -1 aggressive 0.25, else 0.7. */
fun finishedSpeakingSeconds(level: Int) = when (level) { 1 -> 1.25f; -1 -> 0.25f; else -> 0.7f }

/**
 * Decides when a spoken command is over with the timings and thresholds of HA's VoiceCommandSegmenter, so Relaxed
 * and Aggressive behave as on an ESPHome satellite. [process] takes each chunk's speech probability and returns
 * false once the command is finished.
 */
class EndOfSpeech(private val silenceSeconds: Float) {
    private var inCommand = false
    private var speechLeft = SPEECH
    private var commandLeft = COMMAND - SPEECH
    private var silenceLeft = silenceSeconds
    private var resetLeft = RESET

    fun process(chunkSeconds: Float, probability: Float): Boolean {
        if (!inCommand) {
            if (probability > 0.2f) {
                resetLeft = RESET
                speechLeft -= chunkSeconds
                if (speechLeft <= 0) { inCommand = true; commandLeft = COMMAND - SPEECH; silenceLeft = silenceSeconds }
            } else {
                resetLeft -= chunkSeconds
                if (resetLeft <= 0) { speechLeft = SPEECH; resetLeft = RESET }
            }
        } else if (probability <= 0.5f) {
            resetLeft = RESET
            silenceLeft -= chunkSeconds
            commandLeft -= chunkSeconds
            if (silenceLeft <= 0 && commandLeft <= 0) return false
        } else {
            // Only a full second of speech refills the silence count, as in HA.
            resetLeft -= chunkSeconds
            commandLeft -= chunkSeconds
            if (resetLeft <= 0) { silenceLeft = silenceSeconds; resetLeft = RESET }
        }
        return true
    }

    private companion object {
        const val SPEECH = 0.3f // speech before the command counts as started
        const val COMMAND = 1.0f // shortest command
        const val RESET = 1.0f
    }
}

/**
 * Keeps the person giving the command and mutes quieter voices further from the tablet. It follows the loudest
 * speech heard so far in the turn (whoever said the command, normally nearest) and zeroes chunks more than [dropDb]
 * below it, so neither speech-to-text nor end-of-speech detection hears them. A short hold keeps word endings.
 */
class VoiceGate(private val dropDb: Float = 12f) {
    private val recent = DoubleArray(5) // mean square of the last chunks, ~160 ms
    private var next = 0
    private var speakerDb = Float.NEGATIVE_INFINITY
    private var hold = 0

    /** Mutes the first [n] samples of [pcm] in place unless they're near the speaker's level; true if kept. */
    fun pass(pcm: ShortArray, n: Int): Boolean {
        var sum = 0.0
        for (i in 0 until n) { val v = pcm[i].toDouble(); sum += v * v }
        recent[next] = sum / maxOf(1, n)
        next = (next + 1) % recent.size
        val db = (10 * log10(maxOf(recent.average(), 1.0) / (32768.0 * 32768.0))).toFloat()
        if (db > speakerDb) speakerDb = db
        // Until someone has spoken up, nothing is muted: it's only room noise.
        if (speakerDb < FLOOR_DB || db >= speakerDb - dropDb) hold = HOLD_CHUNKS else if (hold > 0) hold--
        if (hold == 0) pcm.fill(0, 0, n)
        return hold > 0
    }

    private companion object {
        const val FLOOR_DB = -50f
        const val HOLD_CHUNKS = 8 // ~250 ms
    }
}

/**
 * Audio focus for [Settings.duckOtherAudio]: other apps' music and video pause (GAIN_TRANSIENT) while the mic is open
 * and lower (MAY_DUCK) while a reply plays. [take] again with the other gain switches; [release] gives it all back.
 */
@Suppress("DEPRECATION") // the stream-based calls below API 26
class AudioFocus(private val audio: AudioManager?) {
    private val listener = AudioManager.OnAudioFocusChangeListener { }
    private var held = 0
    private var request: AudioFocusRequest? = null

    fun take(gain: Int) {
        val am = audio ?: return
        if (held == gain) return
        if (Build.VERSION.SDK_INT >= 26) {
            // The same listener replaces the previous request, so no gap where the other audio comes back.
            val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            val r = AudioFocusRequest.Builder(gain).setAudioAttributes(attrs).setOnAudioFocusChangeListener(listener).build()
            if (am.requestAudioFocus(r) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { request = r; held = gain }
        } else if (am.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, gain) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) held = gain
    }

    /** No-op when nothing is held, so it's safe on every exit path. */
    fun release() {
        val am = audio ?: return
        if (held == 0) return
        if (Build.VERSION.SDK_INT >= 26) request?.let { am.abandonAudioFocusRequest(it) }
        else am.abandonAudioFocus(listener)
        request = null
        held = 0
    }
}

/**
 * Push-to-talk Assist: streams the mic to an HA pipeline over the existing WebSocket, shows what was heard and the
 * answer, and plays the spoken reply. HA's own voice detection decides when you've stopped talking, unless
 * finished speaking detection is Relaxed or Aggressive: then the tablet decides, with ESPHome's microVAD model.
 */
class Voice(
    private val ha: HaClient, private val baseUrl: String, private val scope: CoroutineScope, private val settings: Settings,
    private val assets: AssetManager, private val chime: () -> Unit, private val esp: () -> EspServer? = { null },
    audio: AudioManager? = null,
) {
    private val _state = MutableStateFlow<VoiceState?>(null)
    /** null = nothing on screen. */
    val state: StateFlow<VoiceState?> = _state
    private val _level = MutableStateFlow(0f)
    /** Loudness of the mic while listening, 0..1, for the overlay's bar. */
    val level: StateFlow<Float> = _level
    private var job: Job? = null
    private val http = OkHttpClient()
    private val focus = AudioFocus(audio)
    /** Quiet other audio ([Settings.duckOtherAudio]): [gain] is AudioManager.AUDIOFOCUS_GAIN_TRANSIENT or ..._MAY_DUCK. */
    private fun duck(gain: Int) { if (settings.duckOtherAudio) focus.take(gain) }

    /** The turn's audio is over: other audio resumes and the lingering bubble no longer blocks the wake word. */
    private fun settle() { focus.release(); _state.update { it?.copy(settled = true) } }
    /** Spoken messages (HA's `TTS` push, satellite announcements) that arrived during a turn, played when it ends. */
    private val queue = ArrayDeque<Queued>()

    /** [play] starts it; [drop] runs instead if it's discarded unplayed (an announcement still owes HA an answer). */
    private class Queued(val play: () -> Unit, val drop: () -> Unit = {})

    fun stop() {
        job?.cancel()
        queue.forEach { it.drop() }
        queue.clear()
        _state.value = null
    }

    /**
     * Starts a turn. [wakePhrase] is the wake word that started it (null for the header button): HA uses it to let
     * only one of several tablets that heard the same word answer. [wake]: what HA's wake word check wants, satellite
     * turns only. [silent]: no chime, for a turn HA's own question started.
     */
    @SuppressLint("MissingPermission") // Settings only shows the mic button once RECORD_AUDIO is granted
    fun start(pipeline: String, wakePhrase: String? = null, wake: EspWakeVerify? = null, silent: Boolean = false) {
        job?.cancel()
        _state.value = VoiceState()
        if (!silent && !(settings.quickStart && wakePhrase != null)) chime() // quick start skips it; [turn] plays it if the mic won't open
        job = scope.launch {
            // Whatever goes wrong inside (a hung reply, a mic that won't start), the turn ends and the overlay goes
            // away, so the wake word gets the mic back.
            var conversation: String? = null // only follow-ups continue a conversation; a fresh turn is stateless
            var followUps = 0
            val sat = esp() // a ready ESPHome satellite connection takes this turn; otherwise the WebSocket does
            try {
            while (true) {
                val ok = runCatching { withTimeoutOrNull(TURN_MS) { if (sat != null) espTurn(sat, wakePhrase.takeIf { followUps == 0 }, wake.takeIf { followUps == 0 }, conversation) else turn(pipeline, wakePhrase.takeIf { followUps == 0 }, conversation) } }
                if (ok.exceptionOrNull() is kotlinx.coroutines.CancellationException) return@launch // stop() or a newer turn
                if (ok.isFailure || ok.getOrNull() == null) {
                    Log.w(TAG, "turn ended badly: ${ok.exceptionOrNull() ?: "timed out"}")
                    _state.update { it?.copy(phase = VoicePhase.ERROR, reply = "Something went wrong. Try again.") }
                    settle()
                    delay(3_000)
                    break
                }
                conversation = ok.getOrNull()?.takeIf { it.isNotEmpty() && followUps < MAX_FOLLOW_UPS } ?: break
                // Hand over without clearing the state, so the wake word doesn't take the mic in between.
                followUps++
                _state.value = VoiceState(followUp = true, conversationId = conversation)
                chime()
            }
            } finally { focus.release() }
            _state.value = null
            playQueued()
        }
    }

    /**
     * One turn. Returns the conversation id to continue when HA asked something back and follow-ups are on (the
     * caller then starts another turn), else "". A turn that times out never returns: the caller sees null.
     */
    @SuppressLint("MissingPermission")
    private suspend fun turn(pipeline: String, wakePhrase: String?, conversation: String?): String {
        run {
            if (settings.micBroken) { fail(MIC_BROKEN); return "" }
            duck(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            // Quick start (only after the wake word): no chime, and the mic opens now, with room to hold what's said
            // while the models load and HA starts the run. If it won't open, carry on as for the header button.
            var recordedAt = 0L
            var mic: AudioRecord? = null
            if (settings.quickStart && wakePhrase != null) {
                mic = quickMic()
                if (mic != null) recordedAt = SystemClock.elapsedRealtime() else chime()
            }
            // HA's run API has no silence setting, so for Relaxed/Aggressive the tablet ends the command itself and
            // HA's detection is switched off for this run. If the model won't load, HA decides as usual.
            // Regular (0) is HA's own detection, so only Relaxed/Aggressive run it on the tablet.
            val level = if (settings.finishedSpeakingOn) settings.finishedSpeaking else 0
            val vad = if (level == 0) null else runCatching { loadVad() }
                .onFailure { Log.w(TAG, "voice activity model: $it") }.getOrNull()
            val end = vad?.let { EndOfSpeech(finishedSpeakingSeconds(level)) }
            val sub = try { ha.subscribe("assist_pipeline/run", {
                put("start_stage", "stt")
                put("end_stage", "tts")
                put("input", JSONObject().put("sample_rate", RATE).apply {
                    if (vad != null) put("no_vad", true)
                    settings.noiseSuppression.takeIf { it in 1..4 }?.let { put("noise_suppression_level", it) }
                    // Which wake word started this: HA lets only one of the devices that heard it answer.
                    if (settings.oneTabletAnswers) wakePhrase?.let { put("wake_word_phrase", it) }
                })
                if (pipeline.isNotEmpty()) put("pipeline", pipeline)
                // Lets HA's timers ("set a 10 minute timer") ring on this tablet; see MobileApp.deviceIdFor.
                settings.mobileDeviceId.takeIf { it.isNotEmpty() }?.let { put("device_id", it) }
                // Only a follow-up continues the conversation; a fresh turn stays stateless as before.
                conversation?.let { put("conversation_id", it) }
            }, once = true) { e -> _state.update { it?.let { s -> voiceStep(s, e, settings.liveReplyText, settings.speakEarly) } } }
            } catch (e: Exception) { mic?.release(); throw e }
            try {
                var handler = -1
                if (mic == null) {
                    val first = withTimeoutOrNull(5_000) { _state.first { it == null || it.handler >= 0 || it.phase == VoicePhase.ERROR } }
                    if (first?.quiet == true) return "" // another tablet answered this wake word
                    handler = first?.handler ?: -1
                    if (handler < 0) { fail("Home Assistant didn't start listening."); return "" }
                    mic = openMic()
                    if (mic == null) { fail("Microphone unavailable."); return "" }
                }
                val rec = mic ?: return ""
                // Quick start: nothing is sent until HA's run has started (handler >= 0), so the first words wait here.
                val preRoll = PreRoll(PRE_ROLL_BYTES)
                withContext(Dispatchers.IO) {
                    if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) { recordedAt = SystemClock.elapsedRealtime(); rec.startRecording() }
                    val pcm = ShortArray(512) // 32 ms of 16 kHz mono
                    val gate = if (settings.ignoreDistantVoices) VoiceGate() else null
                    val until = recordedAt + 15_000 // from when the mic started, even if HA was slow to start the run
                    while (_state.value?.phase == VoicePhase.LISTENING && SystemClock.elapsedRealtime() < until) {
                        if (handler < 0 && SystemClock.elapsedRealtime() > recordedAt + 5_000) break // HA never started the run
                        val n = rec.read(pcm, 0, pcm.size)
                        if (n < 0) { settings.micBroken = true; break } // audio service died; see Settings.micBroken
                        if (n > 0) {
                            // Chunks heard before the run started take this same path (gate, level, end of speech) and
                            // are only held back from HA until it's ready.
                            gate?.pass(pcm, n) // before anything else hears it, so muted voices don't count as speech
                            val buf = ByteBuffer.allocate(2 * n).order(ByteOrder.LITTLE_ENDIAN).apply { asShortBuffer().put(pcm, 0, n) }.array()
                            if (handler < 0) handler = _state.value?.handler ?: -1
                            if (handler >= 0) {
                                for (old in preRoll.drain()) ha.sendBinary(byteArrayOf(handler.toByte()) + old)
                                ha.sendBinary(byteArrayOf(handler.toByte()) + buf)
                            } else preRoll.add(buf)
                            _level.value = loudness(buf, buf.size)
                            if (vad != null && end != null) {
                                vad.process(if (n == pcm.size) pcm else pcm.copyOf(n))
                                if (!end.process(n / RATE.toFloat(), vad.probability())) break
                            }
                        }
                    }
                    _level.value = 0f
                    rec.stop()
                    if (handler >= 0) {
                        for (old in preRoll.drain()) ha.sendBinary(byteArrayOf(handler.toByte()) + old) // speech ended before the run started
                        ha.sendBinary(byteArrayOf(handler.toByte())) // handler byte alone = end of audio
                    }
                }
                rec.release(); mic = null
                if (handler < 0) {
                    if (settings.micBroken) { fail(MIC_BROKEN); return "" }
                    if (_state.value?.quiet == true) return "" // another tablet answered this wake word
                    fail("Home Assistant didn't start listening."); return ""
                }

                val done = withTimeoutOrNull(30_000) { _state.first { it == null || it.phase >= VoicePhase.SPEAKING } }
                if (settings.micBroken) { fail(MIC_BROKEN); return "" }
                if (done == null) { fail("Home Assistant didn't answer."); return "" }
                if (done.quiet) return "" // another tablet answered first
                // HA sends run-end before a timeout error: give that error a moment so it shows instead of a blank bubble.
                if (done.phase == VoicePhase.DONE && done.ttsUrl == null) delay(500)
                done.ttsUrl?.let { url ->
                    if (withTimeoutOrNull(PLAY_MS) { play(if (url.startsWith("http")) url else baseUrl.trimEnd('/') + url) } == null) Log.w(TAG, "tts playback timed out")
                }
                // With speak-early the final answer may still be arriving: wait briefly for what a follow-up needs.
                if (settings.followUps) withTimeoutOrNull(3_000) { _state.first { it == null || it.intentDone || it.phase == VoicePhase.ERROR } }
                val end = _state.value
                if (settings.followUps && end != null && end.phase != VoicePhase.ERROR && end.continueConversation) {
                    end.conversationId?.takeIf { it.isNotEmpty() }?.let { return it }
                }
                _state.update { it?.takeIf { s -> s.phase == VoicePhase.ERROR } ?: it?.copy(phase = VoicePhase.DONE) }
                if (_state.value?.quiet != true) { settle(); delay(4_000) }
                return ""
            } finally {
                mic?.release()
                vad?.close()
                sub.cancel()
            }
        }
        return ""
    }

    /** A recording mic with room for ~1 s while the models load and HA starts the run (quick start), or null. */
    @SuppressLint("MissingPermission")
    private fun quickMic(): AudioRecord? {
        val m = openMic(QUICK_BUFFER_BYTES) ?: return null
        if (runCatching { m.startRecording() }.isSuccess && m.recordingState == AudioRecord.RECORDSTATE_RECORDING) return m
        m.release()
        return null
    }

    /**
     * One turn through the ESPHome satellite connection ([EspServer]): HA runs the pipeline (the assistant is chosen
     * on the device's page there), the mic goes over the same socket, and its events are shown like the WebSocket
     * path's. Returns the conversation id to continue when HA asked something back and follow-ups are on, else "";
     * a follow-up passes [conversation] and no wake word.
     */
    @SuppressLint("MissingPermission")
    private suspend fun espTurn(sat: EspServer, wakePhrase: String?, wake: EspWakeVerify?, conversation: String? = null): String {
        if (settings.micBroken) { fail(MIC_BROKEN); return "" }
        duck(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        var quick: AudioRecord? = null
        if (settings.quickStart && wakePhrase != null) { quick = quickMic(); if (quick == null) chime() }
        val mic = quick ?: openMic()
        if (mic == null) { fail("Microphone unavailable."); return "" }
        var run: EspServer.EspRun? = null
        var replied = false
        try {
            // Socket writes can't happen on the main thread.
            val r = withContext(Dispatchers.IO) { sat.startRun(wakePhrase, wake, conversation) }
            if (r == null) { mic.release(); fail("Home Assistant didn't start listening."); return "" } // the mic must be free while the error lingers
            run = r
            val accepted = CompletableDeferred<Boolean>()
            val heardEnd = AtomicBoolean(false)
            return coroutineScope {
                val events = launch {
                    for (e in r.events) {
                        when (e.type) {
                            EspEvent.ACCEPTED -> accepted.complete(true)
                            EspEvent.REFUSED -> accepted.complete(false)
                            else -> {
                                espEventToWs(e)?.let { ws -> _state.update { it?.let { s -> voiceStep(s, ws) } } }
                                if (e.type == EspEvent.STT_VAD_END || e.type == EspEvent.STT_END) heardEnd.set(true)
                            }
                        }
                        if (e.type == EspEvent.RUN_END) return@launch
                    }
                    // The channel closed without a run-end: the connection dropped.
                    accepted.complete(false)
                    _state.update { it?.takeIf { s -> s.phase < VoicePhase.SPEAKING }?.copy(phase = VoicePhase.ERROR, reply = "Lost the connection to Home Assistant.") ?: it }
                }
                try {
                    if (withTimeoutOrNull(5_000) { accepted.await() } != true) {
                        if (_state.value?.quiet == true) return@coroutineScope "" // another tablet answered this wake word
                        mic.release() // free while the error lingers
                        fail("Home Assistant didn't start listening."); return@coroutineScope ""
                    }
                    withContext(Dispatchers.IO) {
                        if (mic.recordingState != AudioRecord.RECORDSTATE_RECORDING) mic.startRecording()
                        // HA asked for the audio before the wake word (its verifier hears the word itself): first, in the usual chunks.
                        r.wakeAudio?.let { pre ->
                            for (from in pre.indices step 1024) { val n = minOf(1024, pre.size - from); r.sendAudio(pre.copyOfRange(from, from + n), n) }
                        }
                        val pcm = ShortArray(512) // 32 ms of 16 kHz mono
                        val gate = if (settings.ignoreDistantVoices) VoiceGate() else null
                        val until = SystemClock.elapsedRealtime() + 15_000
                        while (!heardEnd.get() && _state.value?.phase == VoicePhase.LISTENING && SystemClock.elapsedRealtime() < until) {
                            val n = mic.read(pcm, 0, pcm.size)
                            if (n < 0) { settings.micBroken = true; break } // audio service died; see Settings.micBroken
                            if (n > 0) {
                                gate?.pass(pcm, n)
                                val buf = ByteBuffer.allocate(2 * n).order(ByteOrder.LITTLE_ENDIAN).apply { asShortBuffer().put(pcm, 0, n) }.array()
                                r.sendAudio(buf, buf.size)
                                _level.value = loudness(buf, buf.size)
                            }
                        }
                        _level.value = 0f
                        mic.stop()
                        r.endAudio()
                    }
                    mic.release()
                    val done = withTimeoutOrNull(30_000) { _state.first { it == null || it.phase >= VoicePhase.SPEAKING } }
                    if (settings.micBroken) { fail(MIC_BROKEN); return@coroutineScope "" }
                    if (done == null) { fail("Home Assistant didn't answer."); return@coroutineScope "" }
                    if (done.quiet) return@coroutineScope ""
                    // HA sends run-end before a timeout error: give that error a moment so it shows instead of a blank bubble.
                    if (done.phase == VoicePhase.DONE && done.ttsUrl == null) delay(500)
                    done.ttsUrl?.let { url ->
                        if (withTimeoutOrNull(PLAY_MS) { play(espReplyUrl(url, baseUrl)) } == null) Log.w(TAG, "tts playback timed out")
                    }
                    withContext(Dispatchers.IO) { r.replyFinished() }
                    replied = true
                    // With speak-early the final answer may still be arriving: wait briefly for what a follow-up needs.
                    if (settings.followUps) withTimeoutOrNull(3_000) { _state.first { it == null || it.intentDone || it.phase == VoicePhase.ERROR } }
                    val end = _state.value
                    if (settings.followUps && end != null && end.phase != VoicePhase.ERROR && end.continueConversation) {
                        end.conversationId?.takeIf { it.isNotEmpty() }?.let { return@coroutineScope it }
                    }
                    _state.update { it?.takeIf { s -> s.phase == VoicePhase.ERROR } ?: it?.copy(phase = VoicePhase.DONE) }
                    if (_state.value?.quiet != true) { settle(); delay(4_000) }
                    ""
                } finally {
                    events.cancel()
                }
            }
        } finally {
            runCatching { mic.release() } // also covers stop() mid-turn; releasing twice is harmless
            // A cancelled turn still tells HA to stop; a run HA already ended, or a newer one, is left alone.
            // For one HA already ended (the user cut the reply off) HA still waits to hear the reply finished.
            withContext(NonCancellable + Dispatchers.IO) { run?.let { if (it.ended && !replied) it.replyFinished() }; run?.cancel() }
        }
    }

    /** An initialised, not yet recording mic, or null if Android won't give one. */
    @SuppressLint("MissingPermission")
    private fun openMic(buffer: Int = 0): AudioRecord? {
        val size = maxOf(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 3200, buffer)
        val mic = runCatching { AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size) }.getOrNull()
        if (mic != null && mic.state != AudioRecord.STATE_INITIALIZED) { mic.release(); return null }
        return mic
    }

    /** ESPHome's microVAD model on the wake word engine. Cutoff 1 so it never "detects"; only [MicroWakeWord.probability] is read. */
    private fun loadVad(): MicroWakeWord {
        val model = WakeModel.parse("vad", assets.open("vad/vad.json").use { it.readBytes() }.decodeToString())
        val bytes = assets.open("vad/vad.tflite").use { it.readBytes() }
        return MicroWakeWord(ByteBuffer.allocateDirect(bytes.size).put(bytes).apply { rewind() }, model.stepMs, 1f, model.window)
    }

    /**
     * Says [text] in the pipeline's voice and shows it in the bubble: HA's `TTS` notify message, as the Companion app
     * takes it. During a turn (or another message) it waits its turn, up to [MAX_QUEUED] messages; a turn started
     * meanwhile cuts a playing one off.
     */
    fun say(text: String, pipeline: String) {
        if (text.isBlank()) return
        if (_state.value != null) { if (queue.size < MAX_QUEUED) queue.addLast(Queued({ say(text, pipeline) })); return }
        val mine = VoiceState(phase = VoicePhase.SPEAKING, reply = text)
        val lingering = mine.copy(settled = true)
        _state.value = mine
        job = scope.launch {
            val url = CompletableDeferred<String?>()
            val sub = ha.subscribe("assist_pipeline/run", {
                put("start_stage", "tts")
                put("end_stage", "tts")
                put("input", JSONObject().put("text", text))
                if (pipeline.isNotEmpty()) put("pipeline", pipeline)
                settings.mobileDeviceId.takeIf { it.isNotEmpty() }?.let { put("device_id", it) }
            }, once = true) { e ->
                when (e.optString("type")) {
                    "tts-end" -> url.complete(e.optJSONObject("data")?.optJSONObject("tts_output")?.optString("url"))
                    "error", "run-end" -> url.complete(null)
                }
            }
            try {
                withTimeoutOrNull(15_000) { url.await() }?.takeIf { it.isNotEmpty() }?.let {
                    withTimeoutOrNull(PLAY_MS) { play(if (it.startsWith("http")) it else baseUrl.trimEnd('/') + it) }
                }
                focus.release(); _state.compareAndSet(mine, lingering) // playback is over: the wake word may have the mic
                delay(2_000)
            } finally {
                sub.cancel()
                focus.release()
                // A turn that cut in keeps its bubble.
                if (_state.compareAndSet(lingering, null) || _state.compareAndSet(mine, null)) playQueued()
            }
        }
    }

    /**
     * HA's announcement over the satellite connection (an announce action, or ask_question / start_conversation):
     * shows [a]'s text, plays its chime and message, and tells HA how it went through [reply], which HA waits up to
     * five minutes for, so it's always called once: false when the queue is full, playback failed or this was cut off.
     * With [EspAnnounce.startConversation] a satellite turn follows, as if Assist was tapped, without the chime.
     */
    fun announce(a: EspAnnounce, reply: (Boolean) -> Unit) {
        if (_state.value != null) {
            if (queue.size < MAX_QUEUED) queue.addLast(Queued({ announce(a, reply) }, { answer(reply, false) })) else answer(reply, false)
            return
        }
        val mine = VoiceState(phase = VoicePhase.SPEAKING, reply = a.text)
        val lingering = mine.copy(settled = true)
        _state.value = mine
        job = scope.launch {
            var ok = false
            try {
                ok = listOf(a.preannounce, a.mediaId).filter { it.isNotEmpty() }
                    .all { withTimeoutOrNull(PLAY_MS) { play(espReplyUrl(it, baseUrl)) } == true }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { reply(ok) } // socket write: not on the main thread
            }
            if (a.startConversation) { focus.release(); start(settings.voicePipeline, silent = true); return@launch }
            focus.release(); _state.compareAndSet(mine, lingering) // playback is over: the wake word may have the mic
            try { delay(2_000) } finally { if (_state.compareAndSet(lingering, null) || _state.compareAndSet(mine, null)) playQueued() }
        }
    }

    private fun answer(reply: (Boolean) -> Unit, ok: Boolean) { scope.launch(Dispatchers.IO) { reply(ok) } }

    /** Plays the next message that arrived while the screen was busy; no-op unless the voice is idle. */
    private fun playQueued() {
        if (_state.value != null) return
        queue.removeFirstOrNull()?.play?.invoke()
    }

    private suspend fun fail(message: String) {
        _state.update { it?.copy(phase = VoicePhase.ERROR, reply = message) }
        settle()
        delay(4_000)
    }

    /** Plays the reply and returns when it's done: true if something was heard, false if it failed. */
    private suspend fun play(url: String): Boolean {
        duck(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        if (settings.streamReplies) try { if (streamPlay(url)) return true } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w(TAG, "streamed tts: $e") }
        return mediaPlayerPlay(url)
    }

    /**
     * Decodes HA's MP3 stream as it arrives and plays it, so speech starts with the first frames. MediaPlayer
     * buffers seconds of an unknown-length stream first, which for a short reply means the whole clip.
     * False if nothing played, so [play] can fall back to MediaPlayer.
     */
    private suspend fun streamPlay(url: String): Boolean = withContext(Dispatchers.IO) {
        val call = http.newCall(Request.Builder().url(url).build())
        coroutineContext[Job]?.invokeOnCompletion { call.cancel() } // unblocks a read when the turn is cut off
        var codec: MediaCodec? = null
        var track: AudioTrack? = null
        var written = 0L
        try {
            call.execute().use { r ->
                if (!r.isSuccessful) return@withContext false
                val src = r.body!!.source()
                if (src.request(10)) src.skip(id3Size(src.peek().readByteArray(10)).toLong())
                val info = MediaCodec.BufferInfo()
                fun drain(c: MediaCodec, timeoutUs: Long): Boolean { // true at end of stream
                    while (true) {
                        val i = c.dequeueOutputBuffer(info, timeoutUs)
                        if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || i == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) continue
                        if (i < 0) return false
                        if (info.size > 0) {
                            val t = track ?: speechTrack(c.outputFormat).also { track = it; it.play() }
                            val pcm = c.getOutputBuffer(i)!!.apply { position(info.offset); limit(info.offset + info.size) }
                            t.write(pcm, info.size, AudioTrack.WRITE_BLOCKING)
                            written += info.size / (2 * t.channelCount)
                        }
                        c.releaseOutputBuffer(i, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                    }
                }
                var pts = 0L
                while (src.request(4)) {
                    val b = src.buffer
                    val f = mp3Frame(b[0].toInt() and 0xFF, b[1].toInt() and 0xFF, b[2].toInt() and 0xFF, b[3].toInt() and 0xFF)
                    if (f == null) { src.skip(1); continue } // resync
                    if (!src.request(f.length.toLong())) break
                    val frame = src.readByteArray(f.length.toLong())
                    val c = codec ?: MediaCodec.createDecoderByType("audio/mpeg").also {
                        it.configure(MediaFormat.createAudioFormat("audio/mpeg", f.sampleRate, f.channels), null, null, 0)
                        it.start()
                        codec = it
                    }
                    var i = c.dequeueInputBuffer(0)
                    while (i < 0) { drain(c, 10_000); i = c.dequeueInputBuffer(0) }
                    c.getInputBuffer(i)!!.apply { clear(); put(frame) }
                    c.queueInputBuffer(i, 0, frame.size, pts, 0)
                    pts += f.samples * 1_000_000L / f.sampleRate
                    drain(c, 0)
                }
                codec?.let { c ->
                    var i = c.dequeueInputBuffer(0)
                    while (i < 0) { drain(c, 10_000); i = c.dequeueInputBuffer(0) }
                    c.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    val until = SystemClock.elapsedRealtime() + 2_000
                    while (!drain(c, 10_000) && SystemClock.elapsedRealtime() < until) Unit
                }
            }
            // Return only once the reply has been heard; stop() plays out what's left in the track's buffer. The head
            // can reset to 0 once a stopped track drains, so also give up after one buffer's worth.
            track?.let { t ->
                t.stop()
                val buffered = 2L * AudioTrack.getMinBufferSize(t.sampleRate, t.channelConfiguration, AudioFormat.ENCODING_PCM_16BIT) / (2 * t.channelCount)
                val until = SystemClock.elapsedRealtime() + buffered * 1000 / t.sampleRate + 300
                while (t.playbackHeadPosition < written && SystemClock.elapsedRealtime() < until) delay(20)
            }
            written > 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "streamed tts: $e")
            written > 0
        } finally {
            runCatching { codec?.stop() }
            codec?.release()
            track?.release()
        }
    }

    private fun speechTrack(format: MediaFormat): AudioTrack {
        val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val mask = if (format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val size = 2 * AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val pcm = AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
        return AudioTrack(speechAttributes(), pcm, size, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE)
    }

    private fun speechAttributes(): AudioAttributes {
        val usage = if (Build.VERSION.SDK_INT >= 26) AudioAttributes.USAGE_ASSISTANT else AudioAttributes.USAGE_MEDIA
        return AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    }

    /** The old path: MediaPlayer, which waits for a few seconds of audio before it starts. False if it couldn't play. */
    private suspend fun mediaPlayerPlay(url: String) = suspendCancellableCoroutine<Boolean> { cont ->
        val p = MediaPlayer()
        cont.invokeOnCancellation { p.release() }
        val finish = { ok: Boolean -> if (cont.isActive) { p.release(); cont.resume(ok) } }
        runCatching {
            p.setAudioAttributes(speechAttributes())
            p.setDataSource(url)
            p.setOnPreparedListener { it.start() }
            p.setOnCompletionListener { finish(true) }
            p.setOnErrorListener { _, what, extra -> Log.w(TAG, "tts playback $what/$extra"); finish(false); true }
            p.prepareAsync()
        }.onFailure { Log.w(TAG, "tts playback: $it"); finish(false) }
    }

    companion object {
        private const val TAG = "Voice"
        private const val RATE = 16_000
        /** Whole turn, listening through reply: 15 s mic + 30 s answer + reply + 4 s on screen fits. */
        private const val TURN_MS = 90_000L
        private const val PLAY_MS = 30_000L
        private const val MAX_FOLLOW_UPS = 3
        private const val MAX_QUEUED = 3
        /** Mic buffer for quick start: holds ~1 s while the models load and HA starts the run. */
        private const val QUICK_BUFFER_BYTES = 2 * RATE
        /** Most speech held back until HA's run is ready: ~5 s of 16-bit mono. */
        private const val PRE_ROLL_BYTES = 10 * RATE
        const val MIC_BROKEN = "This tablet's microphone crashed Android's audio service, so it's switched off. Choose a wake word or the Assist button again in Settings to retry."
    }
}


/** One MPEG audio Layer III frame header: [length] in bytes including the header, [samples] per channel. */
data class Mp3Frame(val length: Int, val sampleRate: Int, val channels: Int, val samples: Int)

private val KBPS_V1 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
private val KBPS_V2 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)

/** Parses a Layer III frame header (MPEG-1, 2 or 2.5); null if these four bytes aren't one. */
fun mp3Frame(b0: Int, b1: Int, b2: Int, b3: Int): Mp3Frame? {
    if (b0 != 0xFF || b1 and 0xE0 != 0xE0) return null
    val version = (b1 shr 3) and 3 // 3 = MPEG-1, 2 = MPEG-2, 0 = MPEG-2.5
    val bitrate = (b2 shr 4) and 0xF
    val rate = (b2 shr 2) and 3
    if (version == 1 || (b1 shr 1) and 3 != 1 || bitrate == 0 || bitrate == 15 || rate == 3) return null
    val v1 = version == 3
    val sampleRate = intArrayOf(44100, 48000, 32000)[rate] shr (if (v1) 0 else if (version == 2) 1 else 2)
    val length = (if (v1) 144 else 72) * (if (v1) KBPS_V1 else KBPS_V2)[bitrate] * 1000 / sampleRate + ((b2 shr 1) and 1)
    return Mp3Frame(length, sampleRate, if ((b3 shr 6) and 3 == 3) 1 else 2, if (v1) 1152 else 576)
}

/** Bytes taken by the ID3v2 tag that [head] (the stream's first 10 bytes) starts; 0 if there's none. */
fun id3Size(head: ByteArray): Int {
    if (head.size < 10 || head[0] != 'I'.code.toByte() || head[1] != 'D'.code.toByte() || head[2] != '3'.code.toByte()) return 0
    val size = (6..9).fold(0) { n, i -> (n shl 7) or (head[i].toInt() and 0x7F) }
    return 10 + size + if (head[5].toInt() and 0x10 != 0) 10 else 0 // footer flag
}

/** RMS of little-endian PCM16, scaled so normal speech fills most of 0..1. */
fun loudness(pcm: ByteArray, n: Int): Float {
    var sum = 0.0
    var i = 0
    while (i + 1 < n) {
        val v = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toDouble()
        sum += v * v
        i += 2
    }
    val rms = sqrt(sum / maxOf(1, n / 2)) / 32768.0
    return (rms * 8).toFloat().coerceIn(0f, 1f)
}

private val BarColors get() = listOf(Amber, Color(0xFFFF7A45), Color(0xFFE85D9E), Color(0xFF4FC3F7), Amber)

/**
 * Docked voice bubble: sits at the bottom over the dashboard (which stays usable) with a glowing gradient bar
 * along its foot. The bar slides slowly while listening, fast while thinking and steadily while speaking, and
 * swells with your voice. Tapping the bubble cancels the turn.
 */
@Composable
fun VoiceOverlay(s: VoiceState, level: Float, onClose: () -> Unit, foot: (@Composable () -> Unit)? = null) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Column(
            Modifier.padding(24.dp).widthIn(max = 560.dp).fillMaxWidth().shadow(24.dp, RoundedCornerShape(28.dp))
                .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(28.dp)).clip(RoundedCornerShape(28.dp))
                .background(CardBg).clickable(onClick = onClose).padding(start = 24.dp, end = 24.dp, top = 18.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            when {
                s.phase == VoicePhase.LISTENING -> Text("Listening…", color = Color.White, fontSize = 18.sp)
                s.heard.isNotEmpty() -> Text("“${s.heard}”", color = TextDim, fontSize = 15.sp)
            }
            when {
                s.phase == VoicePhase.ERROR -> Text(s.reply, color = Color(0xFFE57373), fontSize = 17.sp)
                s.reply.isNotEmpty() -> Text(s.reply, color = Color.White, fontSize = 17.sp)
                s.phase == VoicePhase.THINKING -> Text("…", color = Color.White, fontSize = 17.sp)
            }
            if (foot != null) foot() else VoiceBar(s.phase, level, Modifier.fillMaxWidth().height(30.dp))
        }
    }
}

@Composable
private fun VoiceBar(phase: VoicePhase, level: Float, modifier: Modifier) {
    val period = when (phase) { VoicePhase.THINKING -> 0.5f; VoicePhase.SPEAKING -> 2f; else -> 3f }
    var shift by remember { mutableFloatStateOf(0f) }
    var clock by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(period) {
        var last = 0L
        while (true) withFrameNanos { now ->
            if (last != 0L) shift = (shift + (now - last) / 1e9f / period) % 1f
            last = now
            clock = now / 1e9f
        }
    }
    val heard by animateFloatAsState(level, tween(90), label = "level")
    Canvas(modifier) {
        // The reply's audio isn't measured, so speaking gets a gentle pulse instead.
        val l = when (phase) {
            VoicePhase.LISTENING -> heard
            VoicePhase.SPEAKING -> 0.3f + 0.2f * sin(clock * 7f)
            VoicePhase.THINKING -> 0.15f
            else -> 0f
        }
        val h = 6.dp.toPx() * (1 + 2 * l)
        val bottom = size.height - 8.dp.toPx()
        val x = -size.width * shift
        val brush = if (phase == VoicePhase.ERROR) SolidColor(Color(0xFFE57373))
        else Brush.linearGradient(BarColors, Offset(x, 0f), Offset(x + size.width, 0f), TileMode.Repeated)
        // Glow: a few wider, fainter copies under the bar, brighter as the voice gets louder.
        for (i in 3 downTo 1) {
            val g = i * (2.dp.toPx() + 3.dp.toPx() * l)
            drawRoundRect(brush, Offset(-g, bottom - h - g), Size(size.width + 2 * g, h + 2 * g), CornerRadius(h / 2 + g), alpha = (0.1f + 0.25f * l) / i)
        }
        drawRoundRect(brush, Offset(0f, bottom - h), Size(size.width, h), CornerRadius(h / 2))
    }
}
