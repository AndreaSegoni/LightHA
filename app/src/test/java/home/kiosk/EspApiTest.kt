package home.kiosk

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EspApiTest {
    private val id = EspIdentity("lightha-a1b2c3", "02:4C:48:A1:B2:C3", "KFTRWI", "Amazon", "LightHA KFTRWI", "0.9.0")
    private val wake = EspWakeWord("okay_nabu", "Okay Nabu")

    private fun same(hex: String, actual: ByteArray) = assertArrayEquals(hex, EspGolden.bytes(hex), actual)

    @Test fun findsThisTabletsAssistantSelect() {
        val registry = org.json.JSONArray("""[
            {"entity_id":"select.other_assistant","platform":"esphome","unique_id":"02:4C:48:00:00:01-pipeline"},
            {"entity_id":"select.lightha_assist","platform":"mobile_app","unique_id":"02:4C:48:A1:B2:C3-pipeline"},
            {"entity_id":"select.lightha_vad","platform":"esphome","unique_id":"02:4C:48:A1:B2:C3-vad_sensitivity"},
            {"entity_id":"select.lightha_assistant","platform":"esphome","unique_id":"02:4c:48:a1:b2:c3-pipeline"}
        ]""")
        assertEquals("select.lightha_assistant", espPipelineSelect(registry, id.mac))
        assertNull(espPipelineSelect(org.json.JSONArray(), id.mac))
    }

    /** The one frame in a golden string: (message type, payload). */
    private fun frame(hex: String) = EspFrameDecoder().feed(EspGolden.bytes(hex)).single()

    @Test fun tabletMessagesMatchTheLibraryByteForByte() {
        same(EspGolden.TABLET_HELLO, espHello(id))
        same(EspGolden.TABLET_DEVICE_INFO_NOISE, espDeviceInfo(id))
        same(EspGolden.TABLET_LIST_DONE, espListDone())
        same(EspGolden.TABLET_PONG, espPong())
        same(EspGolden.TABLET_DISCONNECT_OK, espDisconnectOk())
        same(EspGolden.TABLET_CAPABILITIES, espCapabilities())
        same(EspGolden.TABLET_VOICE_CONFIG, espVoiceConfig(EspVoiceConfig(listOf(wake), "okay_nabu")))
        same(EspGolden.TABLET_START, espVoiceStart("Okay Nabu"))
        same(EspGolden.TABLET_START_TAP, espVoiceStart(null))
        same(EspGolden.TABLET_AUDIO, espAudio(ByteArray(8) { it.toByte() }, 8))
        same(EspGolden.TABLET_AUDIO_END, espAudioEnd())
        same(EspGolden.TABLET_STOP, espVoiceStop())
        same(EspGolden.TABLET_REPLY_FINISHED, espAnnounceFinished())
    }

    @Test fun aFollowUpStartCarriesTheConversationId() {
        same(EspGolden.TABLET_VOICE_START_FOLLOW_UP, espVoiceStart(null, null, "01JCONV"))
        same(EspGolden.TABLET_START_TAP, espVoiceStart(null, null, null)) // fresh turns are unchanged
    }

    @Test fun keyProvisioningMessagesMatchTheLibrary() {
        assertEquals(EspMsg.NOISE_SET_KEY, 124)
        same(EspGolden.TABLET_DISCONNECT_REQ, espDisconnectRequest())
        assertArrayEquals(EspGolden.bytes(EspGolden.TABLET_SET_KEY_OK_PAYLOAD), frame(bytesHex(espSetKeyResponse(true))).second)
        assertEquals(EspMsg.NOISE_SET_KEY_RESPONSE, frame(bytesHex(espSetKeyResponse(false))).first)
        assertEquals(0, frame(bytesHex(espSetKeyResponse(false))).second.size)
        val key = decodeEspSetKey(EspGolden.bytes(EspGolden.HA_SET_KEY_PAYLOAD))
        assertEquals(44, key.size)
        assertEquals(0, decodeEspSetKey(ByteArray(0)).size)
    }

    private fun bytesHex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun replyUrlUsesTheAddressLightHAKnows() {
        val base = "https://ha.example.com/"
        assertEquals("https://ha.example.com/api/tts_proxy/abc.mp3?x=1", espReplyUrl("http://192.168.1.10:8123/api/tts_proxy/abc.mp3?x=1", base))
        assertEquals("https://ha.example.com/api/tts_proxy/abc.mp3", espReplyUrl("/api/tts_proxy/abc.mp3", base))
        assertEquals("http://192.168.1.10:8123/api/x", espReplyUrl("http://192.168.1.10:8123/api/x", ""))
    }

    @Test fun audioSendsOnlyTheBytesRead() {
        same(EspGolden.TABLET_AUDIO, espAudio(ByteArray(32) { it.toByte() }, 8))
    }

    @Test fun noWakeWordMeansEmptyListsAndMaxOne() {
        val (type, payload) = EspFrameDecoder().feed(espVoiceConfig(EspVoiceConfig(emptyList(), null))).single()
        assertEquals(EspMsg.VOICE_CONFIG_RESPONSE, type)
        assertArrayEquals(byteArrayOf(0x18, 1), payload)
    }

    private val jarvis = EspWakeWord("hey_jarvis", "Hey Jarvis")

    @Test fun theWakeWordPickerListMatchesTheLibrary() {
        same(EspGolden.TABLET_VOICE_CONFIG_TWO, espVoiceConfig(EspVoiceConfig(listOf(wake, jarvis), "hey_jarvis")))
        same(EspGolden.TABLET_VOICE_CONFIG_MUTED, espVoiceConfig(EspVoiceConfig(listOf(wake, jarvis), null)))
    }

    @Test fun theMuteSwitchMatchesTheLibrary() {
        same(EspGolden.TABLET_LIST_MUTE, espListMute())
        same(EspGolden.TABLET_MUTE_ON, espMuteState(true))
        same(EspGolden.TABLET_MUTE_OFF, espMuteState(false))
    }

    @Test fun theMediaPlayerMatchesTheLibrary() {
        same(EspGolden.TABLET_LIST_PLAYER, espListPlayer())
        same(EspGolden.TABLET_PLAYER_IDLE, espPlayerState(EspPlayerStatus(EspPlayer.IDLE, 0.5f, false)))
        same(EspGolden.TABLET_PLAYER_PLAYING, espPlayerState(EspPlayerStatus(EspPlayer.PLAYING, 0.5f, false)))
        same(EspGolden.TABLET_PLAYER_PAUSED_MUTED, espPlayerState(EspPlayerStatus(EspPlayer.PAUSED, 0.5f, true)))
        same(EspGolden.TABLET_PLAYER_ANNOUNCING, espPlayerState(EspPlayerStatus(EspPlayer.ANNOUNCING, 0.5f, false)))
    }

    private fun player(hex: String) = frame(hex).also { assertEquals(EspMsg.PLAYER_COMMAND, it.first) }.let { decodeEspPlayerCommand(it.second) }

    @Test fun mediaPlayerCommandsDecode() {
        val url = "http://192.168.1.10:8123/api/tts_proxy/abc123.mp3"
        assertEquals(EspPlayerCommand(1002, null, null, url, false), player(EspGolden.HA_PLAYER_PLAY_URL))
        assertEquals(EspPlayerCommand(1002, EspPlayer.ENQUEUE, null, "http://192.168.1.10:8123/local/song.mp3", false), player(EspGolden.HA_PLAYER_ENQUEUE_URL))
        assertEquals(EspPlayerCommand(1002, null, null, url, true), player(EspGolden.HA_PLAYER_ANNOUNCE_URL))
        // PLAY (0) is has_command with no value.
        assertEquals(EspPlayerCommand(1002, EspPlayer.PLAY, null, null, false), player(EspGolden.HA_PLAYER_PLAY))
        assertEquals(EspPlayer.PAUSE, player(EspGolden.HA_PLAYER_PAUSE).command)
        assertEquals(EspPlayer.STOP, player(EspGolden.HA_PLAYER_STOP).command)
        assertEquals(EspPlayer.MUTE, player(EspGolden.HA_PLAYER_MUTE).command)
        assertEquals(EspPlayer.UNMUTE, player(EspGolden.HA_PLAYER_UNMUTE).command)
        assertEquals(EspPlayer.VOLUME_UP, player(EspGolden.HA_PLAYER_VOLUME_UP).command)
        assertEquals(EspPlayer.VOLUME_DOWN, player(EspGolden.HA_PLAYER_VOLUME_DOWN).command)
        assertEquals(EspPlayerCommand(1002, null, 0.3f, null, false), player(EspGolden.HA_PLAYER_VOLUME_30))
    }

    @Test fun switchCommandsDecode() {
        assertEquals(EspMsg.SWITCH_COMMAND, frame(EspGolden.HA_SWITCH_MUTE_ON).first)
        assertEquals(EspSwitchCommand(1001, true), decodeEspSwitchCommand(frame(EspGolden.HA_SWITCH_MUTE_ON).second))
        assertEquals(EspSwitchCommand(1001, false), decodeEspSwitchCommand(frame(EspGolden.HA_SWITCH_MUTE_OFF).second))
        assertThrows(EspProtocolException::class.java) { decodeEspSwitchCommand(byteArrayOf(0x0d, 1, 2)) } // key cut short
    }

    @Test fun setConfigurationDecodes() {
        assertEquals(EspMsg.VOICE_SET_CONFIG, frame(EspGolden.HA_SET_CONFIG_JARVIS).first)
        assertEquals(listOf("okay_nabu"), decodeEspSetConfig(frame(EspGolden.HA_SET_CONFIG).second))
        assertEquals(listOf("hey_jarvis"), decodeEspSetConfig(frame(EspGolden.HA_SET_CONFIG_JARVIS).second))
        assertEquals(emptyList<String>(), decodeEspSetConfig(frame(EspGolden.HA_SET_CONFIG_NONE).second))
    }

    @Test fun offeredWordsAreTheBundledOnesPlusTheChosenDownloadedOne() {
        val bundled = listOf("okay_nabu" to "Okay Nabu", "hey_jarvis" to "Hey Jarvis")
        assertEquals(EspVoiceConfig(listOf(wake, jarvis), "hey_jarvis"), espOfferedWords(bundled, "hey_jarvis", ""))
        assertEquals(EspVoiceConfig(listOf(wake, jarvis), null), espOfferedWords(bundled, "", ""))
        val extra = EspWakeWord("catalog:computer", "Computer")
        assertEquals(EspVoiceConfig(listOf(wake, jarvis, extra), "catalog:computer"), espOfferedWords(bundled, "catalog:computer", "Computer"))
    }

    @Test fun aSetConfigurationPicksTheFirstWordTheTabletHas() {
        val offered = listOf(wake, jarvis)
        assertEquals("hey_jarvis", espWakeChoice(listOf("nope", "hey_jarvis", "okay_nabu"), offered))
        assertEquals("", espWakeChoice(emptyList(), offered)) // Off
        assertNull(espWakeChoice(listOf("nope"), offered))
    }

    @Test fun haRequestsDecode() {
        assertEquals(EspMsg.HELLO_REQUEST, frame(EspGolden.HA_HELLO).first)
        assertEquals(EspHello("Home Assistant 2026.12.0", 1, 19), decodeEspHello(frame(EspGolden.HA_HELLO).second))
        assertEquals(EspMsg.DEVICE_INFO_REQUEST, frame(EspGolden.HA_DEVICE_INFO).first)
        assertEquals(EspMsg.LIST_ENTITIES_REQUEST, frame(EspGolden.HA_LIST_ENTITIES).first)
        assertEquals(EspMsg.PING_REQUEST, frame(EspGolden.HA_PING).first)
        assertEquals(EspMsg.DISCONNECT_REQUEST, frame(EspGolden.HA_DISCONNECT).first)
        assertEquals(EspMsg.CAPABILITIES_REQUEST, frame(EspGolden.HA_CAPABILITIES).first)
        assertEquals(20, frame(EspGolden.HA_SUBSCRIBE_STATES).first)
        assertEquals(EspMsg.VOICE_CONFIG_REQUEST, frame(EspGolden.HA_VOICE_CONFIG).first)
        assertEquals(EspMsg.VOICE_SET_CONFIG, frame(EspGolden.HA_SET_CONFIG).first)
        assertEquals(EspSubscribe(true, 1), decodeEspSubscribe(frame(EspGolden.HA_SUBSCRIBE_VOICE).second))
        assertEquals(EspMsg.SUBSCRIBE_VOICE, frame(EspGolden.HA_SUBSCRIBE_VOICE).first)
        assertEquals(EspMsg.VOICE_RESPONSE, frame(EspGolden.HA_VOICE_RESPONSE).first)
        assertEquals(EspVoiceResponse(0, false), decodeEspVoiceResponse(frame(EspGolden.HA_VOICE_RESPONSE).second))
    }

    private fun event(hex: String): EspEvent {
        val (type, payload) = frame(hex)
        assertEquals(EspMsg.VOICE_EVENT, type)
        return decodeEspEvent(payload)
    }

    @Test fun haEventsDecode() {
        assertEquals(EspEvent(EspEvent.RUN_START), event(EspGolden.HA_EVENT_RUN_START))
        assertEquals(EspEvent(EspEvent.STT_VAD_END), event(EspGolden.HA_EVENT_STT_VAD_END))
        assertEquals(EspEvent(EspEvent.RUN_END), event(EspGolden.HA_EVENT_RUN_END))
        assertEquals(EspEvent(EspEvent.STT_END, mapOf("text" to "turn on the lights")), event(EspGolden.HA_EVENT_STT_END))
        assertEquals(
            EspEvent(EspEvent.INTENT_END, mapOf("conversation_id" to "01JCONV", "continue_conversation" to "0", "speech" to "Turned on the lights")),
            event(EspGolden.HA_EVENT_INTENT_END),
        )
        assertEquals(EspEvent(EspEvent.TTS_START, mapOf("text" to "Turned on the lights")), event(EspGolden.HA_EVENT_TTS_START))
        assertEquals(
            EspEvent(EspEvent.TTS_END, mapOf("url" to "http://192.168.1.10:8123/api/tts_proxy/abc123.mp3")),
            event(EspGolden.HA_EVENT_TTS_END),
        )
        assertEquals(
            EspEvent(EspEvent.ERROR, mapOf("code" to "stt-no-text-recognized", "message" to "No text recognized")),
            event(EspGolden.HA_EVENT_ERROR),
        )
    }

    private val sequence = listOf(EspGolden.HA_HELLO, EspGolden.HA_DEVICE_INFO, EspGolden.HA_PING, EspGolden.HA_SUBSCRIBE_VOICE, EspGolden.HA_EVENT_TTS_END)
    private val sequenceTypes = listOf(1, 9, 7, 89, 92)

    @Test fun severalFramesInOneChunk() {
        val frames = EspFrameDecoder().feed(EspGolden.bytes(sequence.joinToString("")))
        assertEquals(sequenceTypes, frames.map { it.first })
    }

    @Test fun aFrameSplitAcrossReadsComesOutWhenComplete() {
        val d = EspFrameDecoder()
        val all = EspGolden.bytes(sequence.joinToString(""))
        val types = ArrayList<Int>()
        for (b in all) types += d.feed(byteArrayOf(b)).map { it.first } // one byte per read
        assertEquals(sequenceTypes, types)
        // And split in the middle of a payload, with the rest of the next frame arriving along with it.
        val e = EspFrameDecoder()
        val hello = EspGolden.bytes(EspGolden.HA_HELLO)
        assertEquals(0, e.feed(hello, 10).size)
        assertEquals(listOf(1, 7), e.feed(hello.copyOfRange(10, hello.size) + EspGolden.bytes(EspGolden.HA_PING)).map { it.first })
    }

    @Test fun badFramesAreRejected() {
        assertThrows(EspProtocolException::class.java) { EspFrameDecoder().feed(byteArrayOf(1, 0, 7)) } // encrypted/other protocol
        assertThrows(EspProtocolException::class.java) { EspFrameDecoder().feed(byteArrayOf(0, 0x81.toByte(), 0x80.toByte(), 0x04, 7)) } // 65537 bytes
        assertEquals(1, EspFrameDecoder().feed(EspFrames.encode(7, ByteArray(EspFrames.MAX_PAYLOAD))).size) // the limit itself is fine
    }

    @Test fun unknownFieldsAreSkipped() {
        val extra = byteArrayOf(
            0x48, 5, // field 9, varint
            0x52, 2, 0x61, 0x62, // field 10, length-delimited
            0x5d, 1, 2, 3, 4, // field 11, fixed32
            0x61, 1, 2, 3, 4, 5, 6, 7, 8, // field 12, fixed64
        )
        val payload = extra + ProtoWriter().string(1, "HA").uint(2, 1).uint(3, 14).toByteArray() + extra
        assertEquals(EspHello("HA", 1, 14), decodeEspHello(payload))
        assertThrows(EspProtocolException::class.java) { decodeEspHello(byteArrayOf(0x0a, 9, 0x41)) } // runs past the end
    }

    @Test fun identityIsStableAndWellFormed() {
        val a = espIdentity("8f2c1d3e4b5a6978", "", "KFTRWI", "Amazon", "0.9.0")
        assertEquals(a, espIdentity("8f2c1d3e4b5a6978", "ignored", "KFTRWI", "Amazon", "0.9.0"))
        assertTrue(a.name, Regex("lightha-[0-9a-f]{6}").matches(a.name))
        assertTrue(a.mac, Regex("02:4C:48(:[0-9A-F]{2}){3}").matches(a.mac))
        assertEquals(a.name.removePrefix("lightha-"), a.mac.removePrefix("02:4C:48:").replace(":", "").lowercase())
        assertEquals("LightHA KFTRWI", a.friendlyName)
        assertNotEquals(a.name, espIdentity("other", "", "KFTRWI", "Amazon", "0.9.0").name)
        // No ANDROID_ID: the saved seed decides.
        val s = espIdentity(" ", "seed-1", "m", "x", "1")
        assertEquals(s, espIdentity(null, "seed-1", "m", "x", "1"))
        assertNotEquals(s.name, espIdentity(null, "seed-2", "m", "x", "1").name)
    }

    @Test fun eventsTurnIntoWhatVoiceStepKnows() {
        var s = VoiceState()
        for (hex in listOf(EspGolden.HA_EVENT_RUN_START, EspGolden.HA_EVENT_STT_VAD_END, EspGolden.HA_EVENT_STT_END, EspGolden.HA_EVENT_INTENT_END,
            EspGolden.HA_EVENT_TTS_START, EspGolden.HA_EVENT_TTS_END, EspGolden.HA_EVENT_RUN_END)) {
            val ws = espEventToWs(event(hex)) ?: continue
            s = voiceStep(s, ws)
        }
        assertEquals("turn on the lights", s.heard)
        assertEquals("Turned on the lights", s.reply)
        assertEquals("http://192.168.1.10:8123/api/tts_proxy/abc123.mp3", s.ttsUrl)
        assertEquals("01JCONV", s.conversationId)
        assertEquals(false, s.continueConversation)
        assertEquals(VoicePhase.SPEAKING, s.phase) // playback still to come
        assertNull(espEventToWs(event(EspGolden.HA_EVENT_RUN_START)))
        assertNull(espEventToWs(event(EspGolden.HA_EVENT_STT_VAD_END)))
    }

    @Test fun step3MessagesMatchTheLibraryByteForByte() {
        same(EspGolden.TABLET_DEVICE_INFO_STEP3, espDeviceInfo(id, espVoiceFlags(false)))
        same(EspGolden.TABLET_DEVICE_INFO_STEP3_VERIFY, espDeviceInfo(id, espVoiceFlags(true)))
        same(EspGolden.TABLET_CAPABILITIES_STEP3, espCapabilities(espVoiceFlags(false)))
        same(EspGolden.TABLET_CAPABILITIES_STEP3_VERIFY, espCapabilities(espVoiceFlags(true)))
        assertEquals(61L, espVoiceFlags(false))
        assertEquals(189L, espVoiceFlags(true))
        same(EspGolden.TABLET_START_VERIFY, espVoiceStart("Okay Nabu", EspWakeVerify("okay_nabu", ByteArray(48000), 0.97f, 0.5f)))
        same(EspGolden.TABLET_REPLY_FINISHED, espAnnounceFinished(true))
        same(EspGolden.TABLET_ANNOUNCE_FAILED, espAnnounceFinished(false))
    }

    @Test fun announceRequestsDecodeWithAbsoluteAndRelativeUrls() {
        val (type, payload) = frame(EspGolden.HA_ANNOUNCE)
        assertEquals(EspMsg.ANNOUNCE_REQUEST, type)
        val a = decodeEspAnnounce(payload)
        assertEquals(EspAnnounce("http://192.168.1.10:8123/api/tts_proxy/abc.mp3", "Dinner is ready",
            "http://192.168.1.10:8123/api/assist_satellite/static/announce.mp3", false), a)
        val base = "https://ha.example.com"
        assertEquals("https://ha.example.com/api/tts_proxy/abc.mp3", espReplyUrl(a.mediaId, base))
        assertEquals("https://ha.example.com/api/assist_satellite/static/announce.mp3", espReplyUrl(a.preannounce, base))
        val q = decodeEspAnnounce(frame(EspGolden.HA_START_CONVERSATION).second)
        assertEquals(EspAnnounce("/api/tts_proxy/q.mp3", "Garage is open. Close it?", "", true), q)
        assertEquals("https://ha.example.com/api/tts_proxy/q.mp3", espReplyUrl(q.mediaId, base))
    }

    @Test fun timerEventsDecode() {
        fun timer(hex: String) = frame(hex).also { assertEquals(EspMsg.TIMER_EVENT, it.first) }.let { decodeEspTimerEvent(it.second) }
        assertEquals(EspTimerEvent(EspTimer.STARTED, "t1", "pizza", 600, 600, true), timer(EspGolden.HA_TIMER_STARTED))
        assertEquals(EspTimerEvent(EspTimer.UPDATED, "t1", "pizza", 600, 412, false), timer(EspGolden.HA_TIMER_PAUSED))
        assertEquals(EspTimerEvent(EspTimer.CANCELLED, "t1", "pizza", 600, 0, false), timer(EspGolden.HA_TIMER_CANCELLED))
        assertEquals(EspTimerEvent(EspTimer.FINISHED, "t2", "", 60, 0, false), timer(EspGolden.HA_TIMER_FINISHED))
    }

    @Test fun subscribeFlagsSayWhetherHaWantsWakeWordAudio() {
        assertEquals(EspSubscribe(true, 9), decodeEspSubscribe(frame(EspGolden.HA_SUBSCRIBE_VOICE_VERIFY).second))
        assertEquals(0, decodeEspSubscribe(frame(EspGolden.HA_SUBSCRIBE_VOICE).second).flags and 8)
    }

    @Test fun aRejectedWakeWordEndsTheTurnSilently() {
        val e = event(EspGolden.HA_EVENT_WAKE_WORD_REJECTED)
        assertEquals(EspEvent(EspEvent.WAKE_WORD_REJECTED), e)
        val s = voiceStep(VoiceState(), espEventToWs(e)!!)
        assertEquals(VoicePhase.ERROR, s.phase)
        assertTrue(s.quiet)
        assertEquals("", s.reply)
        val timeout = voiceStep(VoiceState(), espEventToWs(EspEvent(EspEvent.ERROR, mapOf("code" to "wake-word-verification-timeout", "message" to "x")))!!)
        assertTrue(timeout.quiet)
        assertEquals("", timeout.reply)
    }

    @Test fun continueConversationAndErrors() {
        val e = EspEvent(EspEvent.INTENT_END, mapOf("conversation_id" to "c", "continue_conversation" to "1", "speech" to "Which room?"))
        val s = voiceStep(VoiceState(), espEventToWs(e)!!)
        assertEquals(true, s.continueConversation)
        assertEquals("Which room?", s.reply)
        val err = voiceStep(VoiceState(), espEventToWs(event(EspGolden.HA_EVENT_ERROR))!!)
        assertEquals(VoicePhase.ERROR, err.phase)
        assertEquals("Didn't catch that.", err.reply)
        assertEquals("stt-start", espEventToWs(EspEvent(EspEvent.STT_START))!!.getString("type"))
        assertEquals("intent-start", espEventToWs(EspEvent(EspEvent.INTENT_START))!!.getString("type"))
    }
}
