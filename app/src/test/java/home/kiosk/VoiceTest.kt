package home.kiosk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTest {
    private fun ev(json: String) = JSONObject(json)

    @Test fun fullTurn() {
        var s = VoiceState()
        s = voiceStep(s, ev("""{"type":"run-start","data":{"pipeline":"x","runner_data":{"stt_binary_handler_id":1,"timeout":300}}}"""))
        assertEquals(1, s.handler)
        s = voiceStep(s, ev("""{"type":"stt-vad-end","data":{}}"""))
        assertEquals(VoicePhase.LISTENING, s.phase)
        s = voiceStep(s, ev("""{"type":"stt-end","data":{"stt_output":{"text":" Turn on the office lights"}}}"""))
        assertEquals(VoicePhase.THINKING, s.phase)
        assertEquals("Turn on the office lights", s.heard)
        s = voiceStep(s, ev("""{"type":"intent-end","data":{"intent_output":{"response":{"speech":{"plain":{"speech":"Turned on the lights"}}}}}}"""))
        assertEquals("Turned on the lights", s.reply)
        s = voiceStep(s, ev("""{"type":"tts-end","data":{"tts_output":{"url":"/api/tts_proxy/abc.mp3","mime_type":"audio/mpeg"}}}"""))
        s = voiceStep(s, ev("""{"type":"run-end","data":null}"""))
        assertEquals(VoicePhase.SPEAKING, s.phase) // playback still to come
        assertEquals("/api/tts_proxy/abc.mp3", s.ttsUrl)
    }

    @Test fun nothingHeard() {
        val s = voiceStep(VoiceState(handler = 1), ev("""{"type":"error","data":{"code":"stt-no-text-recognized","message":"No text recognized"}}"""))
        assertEquals(VoicePhase.ERROR, s.phase)
        assertEquals("Didn't catch that.", s.reply)
        assertEquals(VoicePhase.ERROR, voiceStep(s, ev("""{"type":"run-end"}""")).phase)
    }

    private fun delta(json: String) = ev("""{"type":"intent-progress","data":{"chat_log_delta":$json}}""")

    @Test fun liveReplyAppendsAssistantWordsOnly() {
        var s = VoiceState(phase = VoicePhase.THINKING)
        for (e in listOf(
            delta("""{"role":"assistant"}"""), delta("""{"content":"Hel"}"""), delta("""{"content":"lo"}"""),
            delta("""{"tool_calls":[{"tool_name":"x"}]}"""), delta("""{"role":"tool_result"}"""), delta("""{"content":"ignored"}"""),
            delta("""{"role":"assistant"}"""), delta("""{"content":"Done."}"""),
        )) s = voiceStep(s, e, live = true)
        assertEquals("Hello Done.", s.reply)
        assertEquals(VoicePhase.THINKING, s.phase)
        // The finished answer is authoritative.
        s = voiceStep(s, ev("""{"type":"intent-end","data":{"intent_output":{"response":{"speech":{"plain":{"speech":"Hello. Done."}}}}}}"""), live = true)
        assertEquals("Hello. Done.", s.reply)
    }

    @Test fun liveReplyOffIgnoresDeltas() {
        val s = voiceStep(VoiceState(phase = VoicePhase.THINKING), delta("""{"role":"assistant","content":"Hi"}"""))
        assertEquals("", s.reply)
    }

    @Test fun unknownProgressIsIgnored() {
        val s = VoiceState(phase = VoicePhase.THINKING, reply = "x")
        assertEquals(s, voiceStep(s, ev("""{"type":"intent-progress","data":{"something_new":1}}"""), live = true, early = true))
        assertEquals(s, voiceStep(s, ev("""{"type":"brand-new-event","data":{}}"""), live = true, early = true))
    }

    private val runStart = """{"type":"run-start","data":{"conversation_id":"c1","runner_data":{"stt_binary_handler_id":1},"tts_output":{"url":"/api/tts_proxy/s.mp3","token":"s.mp3","mime_type":"audio/mpeg","stream_response":true}}}"""
    private val startStreaming = """{"type":"intent-progress","data":{"tts_start_streaming":true}}"""

    @Test fun speakEarlyUsesTheRunStartUrl() {
        var s = voiceStep(VoiceState(), ev(runStart), early = true)
        assertEquals("/api/tts_proxy/s.mp3", s.streamUrl)
        assertEquals("c1", s.conversationId)
        s = voiceStep(s, ev("""{"type":"stt-end","data":{"stt_output":{"text":"tell me a story"}}}"""), early = true)
        s = voiceStep(s, ev(startStreaming), early = true)
        assertEquals(VoicePhase.SPEAKING, s.phase)
        assertEquals("/api/tts_proxy/s.mp3", s.ttsUrl)
        // tts-end later carries the same url: still the one playback.
        s = voiceStep(s, ev("""{"type":"tts-end","data":{"tts_output":{"url":"/api/tts_proxy/s.mp3"}}}"""), early = true)
        assertEquals("/api/tts_proxy/s.mp3", s.ttsUrl)
    }

    @Test fun speakEarlyOffWaitsForTtsEnd() {
        var s = voiceStep(VoiceState(), ev(runStart))
        s = voiceStep(s, ev("""{"type":"stt-end","data":{"stt_output":{"text":"hi"}}}"""))
        s = voiceStep(s, ev(startStreaming))
        assertEquals(VoicePhase.THINKING, s.phase)
        assertEquals(null, s.ttsUrl)
    }

    @Test fun intentEndCarriesTheConversation() {
        var s = voiceStep(VoiceState(), ev(runStart))
        s = voiceStep(s, ev("""{"type":"intent-end","data":{"intent_output":{"conversation_id":"c2","continue_conversation":true,"response":{"speech":{"plain":{"speech":"Which room?"}}}}}}"""))
        assertEquals("c2", s.conversationId)
        assertTrue(s.continueConversation)
        assertTrue(s.intentDone)
        s = voiceStep(VoiceState(), ev("""{"type":"intent-end","data":{"intent_output":{"conversation_id":null,"response":{"speech":{"plain":{"speech":"Ok"}}}}}}"""))
        assertEquals(null, s.conversationId)
        assertEquals(false, s.continueConversation)
    }

    @Test fun anotherTabletAnsweredEndsQuietly() {
        val s = voiceStep(VoiceState(handler = 1), ev("""{"type":"error","data":{"code":"duplicate_wake_up_detected","message":"Duplicate wake up detected"}}"""))
        assertTrue(s.quiet)
        assertEquals("", s.reply)
    }

    @Test fun timeoutAfterRunEndIsFriendly() {
        var s = voiceStep(VoiceState(handler = 1), ev("""{"type":"run-end","data":null}"""))
        s = voiceStep(s, ev("""{"type":"error","data":{"code":"timeout","message":"Timeout running pipeline"}}"""))
        assertEquals(VoicePhase.ERROR, s.phase)
        assertEquals("Didn't hear anything.", s.reply)
    }

    @Test fun followUpWithNoSpeechEndsQuietly() {
        val s = voiceStep(VoiceState(handler = 1, followUp = true), ev("""{"type":"error","data":{"code":"stt-no-text-recognized","message":"x"}}"""))
        assertTrue(s.quiet)
        assertEquals(false, voiceStep(VoiceState(handler = 1), ev("""{"type":"error","data":{"code":"stt-no-text-recognized"}}""")).quiet)
    }

    @Test fun runStartWithoutAudioAddressIsFine() {
        val s = voiceStep(VoiceState(), ev("""{"type":"run-start","data":{"runner_data":{"stt_binary_handler_id":2}}}"""), early = true)
        assertEquals(2, s.handler)
        assertEquals(null, s.streamUrl)
        assertEquals(null, s.conversationId)
        // Without an address there's nothing to start early.
        assertEquals(VoicePhase.LISTENING, voiceStep(s, ev(startStreaming), early = true).phase)
    }

    @Test fun preRollKeepsTheNewestAudioWithinItsCap() {
        val p = PreRoll(10)
        for (i in 1..4) p.add(ByteArray(4) { i.toByte() }) // 16 bytes in, cap 10: the oldest chunks go
        assertEquals(listOf(3, 4), p.drain().map { it[0].toInt() })
        assertEquals(emptyList<ByteArray>(), p.drain())
        p.add(ByteArray(20)) // a lone chunk bigger than the cap is kept, never dropped to nothing
        assertEquals(1, p.drain().size)
    }

    @Test fun pcmRingKeepsTheNewest48000BytesInOrderAcrossWrapAround() {
        val ring = PcmRing(WAKE_PRE_ROLL_BYTES)
        assertEquals(48_000, WAKE_PRE_ROLL_BYTES) // 1.5 s of 16 kHz 16-bit mono
        assertNull(ring.snapshot())
        var n = 0
        repeat(100) { ring.write(ByteArray(640) { (n++ % 251).toByte() }) } // 64000 bytes in: it has wrapped
        val s = ring.snapshot()!!
        assertEquals(48_000, s.size)
        assertEquals(List(48_000) { ((64_000 - 48_000 + it) % 251).toByte() }, s.toList())
        ring.write(ByteArray(60_000) { 7 }, 50_000) // one write bigger than the whole ring leaves just its tail
        assertEquals(48_000, ring.snapshot()!!.size)
        assertTrue(ring.snapshot()!!.all { it == 7.toByte() })
    }

    @Test fun pcmRingSnapshotIsShortUntilFullAndEmptiesOnClear() {
        val ring = PcmRing(10)
        ring.write(byteArrayOf(1, 2, 3))
        assertEquals(listOf<Byte>(1, 2, 3), ring.snapshot()!!.toList())
        ring.write(byteArrayOf(4, 5, 6, 7, 8, 9, 10, 11), 6) // only the first 6 bytes count
        assertEquals((1..9).map { it.toByte() }, ring.snapshot()!!.toList())
        ring.write(byteArrayOf(10, 11, 12)) // wraps: the oldest two go
        assertEquals((3..12).map { it.toByte() }, ring.snapshot()!!.toList())
        ring.clear()
        assertNull(ring.snapshot())
    }

    @Test fun mp3FrameHeaders() {
        assertEquals(Mp3Frame(192, 24000, 1, 576), mp3Frame(0xFF, 0xF3, 0x84, 0xC4)) // MPEG-2, 64 kbps, mono
        assertEquals(Mp3Frame(384, 24000, 1, 576), mp3Frame(0xFF, 0xF3, 0xC4, 0xC4)) // what Pocket TTS via HA sends
        assertEquals(Mp3Frame(417, 44100, 2, 1152), mp3Frame(0xFF, 0xFB, 0x90, 0x64)) // MPEG-1, 128 kbps, joint stereo
        assertEquals(418, mp3Frame(0xFF, 0xFB, 0x92, 0x64)?.length) // padding bit
        assertEquals(null, mp3Frame(0x49, 0x44, 0x33, 0x04)) // "ID3", not a frame
        assertEquals(null, mp3Frame(0xFF, 0xEB, 0x90, 0x64)) // reserved version
        assertEquals(null, mp3Frame(0xFF, 0xFD, 0x90, 0x64)) // Layer II
        assertEquals(null, mp3Frame(0xFF, 0xFF, 0x90, 0x64)) // Layer I
        assertEquals(null, mp3Frame(0xFF, 0xFB, 0x00, 0x64)) // free bitrate
        assertEquals(null, mp3Frame(0xFF, 0xFB, 0xF0, 0x64)) // bad bitrate
        assertEquals(null, mp3Frame(0xFF, 0xFB, 0x9C, 0x64)) // reserved sample rate
    }

    @Test fun finishedSpeakingMatchesHa() {
        assertEquals(0.7f, finishedSpeakingSeconds(0))
        assertEquals(1.25f, finishedSpeakingSeconds(1))
        assertEquals(0.25f, finishedSpeakingSeconds(-1))
    }

    /** Chunks of 32 ms until [process] says the command is over; null if it never does within [max]. */
    private fun chunksUntilDone(end: EndOfSpeech, probs: Sequence<Float>, max: Int = 1000): Int? {
        probs.take(max).forEachIndexed { i, p -> if (!end.process(0.032f, p)) return i + 1 }
        return null
    }

    private fun speechThenSilence(speechChunks: Int) = generateSequence(0) { it + 1 }.map { if (it < speechChunks) 0.9f else 0f }

    @Test fun silenceAloneNeverEnds() {
        // HA's segmenter times out after 15 s here; Voice's own 15 s mic limit covers that.
        assertEquals(null, chunksUntilDone(EndOfSpeech(0.7f), generateSequence { 0f }))
    }

    @Test fun silenceLengthSetsTheCutOff() {
        // 1.5 s of speech, then silence: aggressive ends after ~0.25 s of it, default ~0.7 s, relaxed ~1.25 s.
        val speech = 47
        assertEquals(speech + 8, chunksUntilDone(EndOfSpeech(0.25f), speechThenSilence(speech)))
        assertEquals(speech + 22, chunksUntilDone(EndOfSpeech(0.7f), speechThenSilence(speech)))
        assertEquals(speech + 40, chunksUntilDone(EndOfSpeech(1.25f), speechThenSilence(speech)))
    }

    @Test fun shortCommandsLastAtLeastASecond() {
        // 0.4 s of speech: the command still runs a second before silence can end it.
        assertEquals(32, chunksUntilDone(EndOfSpeech(0.25f), speechThenSilence(13)))
    }

    @Test fun pauseShorterThanTheSilenceKeepsListening() {
        // Speech, a 0.5 s pause, then more speech: relaxed keeps listening, aggressive stops in the pause.
        val probs = (List(40) { 0.9f } + List(16) { 0f } + List(40) { 0.9f } + List(200) { 0f }).asSequence()
        assertEquals(40 + 8, chunksUntilDone(EndOfSpeech(0.25f), probs))
        assertEquals(40 + 16 + 40 + 40, chunksUntilDone(EndOfSpeech(1.25f), probs))
    }

    private fun gateRun(gate: VoiceGate, vararg parts: Pair<Int, Int>): List<Boolean> = parts.flatMap { (amp, chunks) ->
        List(chunks) { val pcm = ShortArray(512) { amp.toShort() }; gate.pass(pcm, 512).also { kept -> if (!kept) assertTrue(pcm.all { it == 0.toShort() }) } }
    }

    @Test fun gateLeavesAQuietRoomAlone() {
        assertTrue(gateRun(VoiceGate(), 30 to 20).all { it })
    }

    @Test fun gateMutesAQuieterVoiceAfterTheSpeaker() {
        // You at 8000, then someone 18 dB quieter: kept ~350 ms (smoothing + hold), then muted for good.
        val kept = gateRun(VoiceGate(), 8000 to 30, 1000 to 30)
        assertTrue(kept.take(30).all { it })
        assertEquals(11, kept.drop(30).count { it })
        assertEquals(41, kept.indexOf(false))
        assertTrue(kept.drop(41).none { it })
    }

    @Test fun gateKeepsVoicesNearTheSpeakersLevel() {
        assertTrue(gateRun(VoiceGate(), 8000 to 30, 4000 to 30).all { it }) // 6 dB quieter: about twice as far
    }

    @Test fun gateOpensAgainAsSoonAsTheSpeakerResumes() {
        val kept = gateRun(VoiceGate(), 8000 to 30, 30 to 20, 8000 to 3)
        assertEquals(false, kept[49])
        assertEquals(true, kept[50])
    }

    @Test fun id3TagSize() {
        fun head(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
        assertEquals(10 + 35, id3Size(head(0x49, 0x44, 0x33, 4, 0, 0, 0, 0, 0, 0x23)))
        assertEquals(10 + 0x81, id3Size(head(0x49, 0x44, 0x33, 4, 0, 0, 0, 0, 1, 1))) // 7 bits per byte
        assertEquals(10 + 1 + 10, id3Size(head(0x49, 0x44, 0x33, 4, 0, 0x10, 0, 0, 0, 1))) // footer
        assertEquals(0, id3Size(head(0xFF, 0xF3, 0xC4, 0xC4, 0, 0, 0, 0, 0, 0)))
        assertEquals(0, id3Size(head(0x49, 0x44, 0x33)))
    }
}
