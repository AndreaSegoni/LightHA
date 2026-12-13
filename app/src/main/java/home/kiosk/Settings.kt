package home.kiosk

import android.content.SharedPreferences
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** On-tablet settings: Compose state that writes through to SharedPreferences. */
class Settings(private val prefs: SharedPreferences) {
    var haUrl by string("ha_url", BuildConfig.HA_URL)
    var haToken by string("ha_token", BuildConfig.HA_TOKEN)
    /** Set when signed in with an HA account instead of a long-lived token; traded for access tokens as needed. */
    var haRefresh by string("ha_refresh", "")
    /** Who's signed in, for display. */
    var haUser by string("ha_user", "")
    var keepScreenOn by bool("keep_screen_on", true)
    var fullscreen by bool("fullscreen", true)
    /** Window brightness 0.05..1, or -1 to follow the system. */
    var brightness by float("brightness", -1f)
    /** Minutes without a touch before jumping back to the first view; 0 = never. */
    var returnHomeMinutes by int("return_home_minutes", 0)
    var allowTabletEditing by bool("allow_tablet_editing", true)
    /** Minutes without a touch before the screensaver; 0 = never. */
    var screensaverMinutes by int("screensaver_minutes", 0)
    var screensaverBrightness by float("screensaver_brightness", 0.02f)
    /** What the screensaver shows: 0 clock, 1 clock and weather, 2 a web page ([screensaverUrl]). */
    var screensaverStyle by int("screensaver_style", 0)
    /** Weather entity for the weather screensaver; empty = the first one HA has. */
    var screensaverWeather by string("screensaver_weather", "")
    /** Page for the web screensaver (ImmichFrame, a photo frame, anything). A path starting with / is on the HA server. */
    var screensaverUrl by string("screensaver_url", "")
    /** An HA entity the screen follows: wakes when it turns on, sleeps when it turns off. */
    var wakeEntity by string("wake_entity", "")
    /** How the screen sleeps for [wakeEntity] and outside active hours: 0 Android's screensaver, 1 off (needs [ScreenOff]). */
    var sleepAction by int("sleep_action", 0)
    /** Screen on only from [activeFrom] until [activeTo], minutes after midnight. See [offHours]. */
    var activeHours by bool("active_hours", false)
    var activeFrom by int("active_from", 7 * 60)
    var activeTo by int("active_to", 22 * 60)
    /** Wake on motion seen by the tablet's own camera. */
    var cameraMotion by bool("camera_motion", false)
    /** Percent of the picture that must change to count as motion: 15 low, 6 medium, 2 high sensitivity. */
    var motionSensitivity by int("motion_sensitivity", 6)
    /** Camera that watches for motion, as Camera.CameraInfo facing: 1 front, 0 back. Falls back to the first camera. */
    var motionCamera by int("motion_camera", 1)
    /** Report battery and camera motion to HA as a mobile_app device. */
    var reportSensors by bool("report_sensors", false)
    /** Sensor ids the user allows to be reported to HA (comma-separated). Default: every id in [REPORTABLE_SENSORS]. */
    var reportedSensors by string("reported_sensors", REPORTABLE_SENSORS.joinToString(",") { it.first })
    fun allowsSensor(id: String) = sensorListed(reportedSensors, id)
    /** The mobile_app webhook HA handed out when this tablet registered; empty = not registered yet. */
    var mobileWebhook by string("mobile_webhook", "")
    /** HA's device registry id for this tablet, so Assist timers know where to ring; empty = not looked up yet. */
    var mobileDeviceId by string("mobile_device_id", "")
    /** The device_id this tablet last registered with; see [MobileApp.registrationId]. */
    var mobileRegistrationId by string("mobile_registration_id", "")
    /** Count down this tablet's running Assist timers in the header. */
    var showTimers by bool("show_timers", true)
    /** Self-update from GitHub releases (Updater.kt). */
    var selfUpdate by bool("self_update", true)
    /** Mic button in the header for push-to-talk Assist. */
    var voiceButton by bool("voice_button", false)
    /** On-tablet wake word: an id from [WAKE_WORDS], or [WakeCatalog.PREFIX] + a downloaded slug; empty = off. */
    var wakeWord by string("wake_word", "")
    /** Display name of a downloaded wake word (the bundled ones are named in [WAKE_WORDS]). */
    var wakeWordLabel by string("wake_word_label", "")
    /**
     * Set when Android's audio service died while recording (LineageOS 14.1 on the Fire HD6 crashes it on any
     * capture). Keeps the mic closed across restarts until a wake word or the Assist button is chosen again.
     */
    var micBroken by bool("mic_broken", false)
    /** Decode spoken replies as they stream in; off = MediaPlayer, which waits seconds before it starts. */
    var streamReplies by bool("stream_replies", true)
    /** 1 low, 0 medium, -1 high; see [wakeCutoff]. */
    var wakeSensitivity by int("wake_sensitivity", 0)
    /** "Change when listening stops" switch; off = HA's own detection whatever [finishedSpeaking] says. */
    var finishedSpeakingOn by bool("finished_speaking_on", false)
    /** 1 relaxed, 0 regular (HA's own detection, as before), -1 aggressive; see [finishedSpeakingSeconds]. */
    var finishedSpeaking by int("finished_speaking", 0)
    /** Mute voices clearly quieter than whoever started the command (people further away); see [VoiceGate]. */
    var ignoreDistantVoices by bool("ignore_distant_voices", false)
    /** HA's Speex noise suppression for Assist audio: 0 off, 1..4 (15 dB per step). */
    var noiseSuppression by int("noise_suppression", 0)
    /** Assist pipeline id; empty = HA's preferred pipeline. */
    var voicePipeline by string("voice_pipeline", "")
    /** Show an AI agent's reply as it's written (pipeline `intent-progress` chat_log_delta), not only when it's done. */
    var liveReplyText by bool("live_reply_text", true)
    /** Start the spoken reply while a long AI answer is still being written (`tts_start_streaming`). */
    var speakEarly by bool("speak_early", false)
    /** When HA's answer asks something back (`continue_conversation`), listen again without the wake word. */
    var followUps by bool("follow_ups", false)
    /** Pause other audio on the tablet while the mic is open and lower it while a reply plays; see [AudioFocus]. */
    var duckOtherAudio by bool("duck_other_audio", false)
    /** Listen for "stop" while a reply plays or a timer rings, and cut it off; see [listenGate]. */
    var stopWord by bool("stop_word", false)
    /** Keep the wake word on while a reply plays: saying it cuts the reply off and starts a new turn. */
    var wakeInterrupts by bool("wake_interrupts", false)
    /** Send the wake word phrase so HA answers on only one tablet when several hear it (`wake_word_phrase`). */
    var oneTabletAnswers by bool("one_tablet_answers", true)
    /** Let HA pause/resume the wake word with the Companion-style `command_wake_word_detection` notify command. */
    var remoteWakeControl by bool("remote_wake_control", true)
    /** Set by `command_wake_word_detection` turn_off: the chosen [wakeWord] is kept but not listened for. */
    var wakePaused by bool("wake_paused", false)
    /** Wake the screen when HA sends a TTS message. */
    var announceWakesScreen by bool("announce_wakes_screen", false)
    /** No chime after the wake word; the mic starts at once and buffers until HA is ready, so you can talk straight away. */
    var quickStart by bool("quick_start", false)
    /** Experimental: listen for Home Assistant's ESPHome integration and take voice turns through it (see [EspServer]). Off = no socket. */
    var espSatellite by bool("esp_satellite", false)
    /** Random seed for the satellite's name and MAC on tablets without an ANDROID_ID; kept so they don't change. */
    var espSeed by string("esp_seed", "")
    /** Keep the satellite connected while another app is in front: a foreground service with a notification (see [SatelliteService]). */
    var espKeepConnected by bool("esp_keep_connected", true)
    /** Send HA the second before the wake word so its Labs next-generation voice can double-check it (WAKE_WORD_AUDIO); HA decides whether it uses it. */
    var espWakeVerify by bool("esp_wake_verify", false)
    /** Offer HA a Mute switch on the satellite's device page; it is [wakePaused]. */
    var espMuteSwitch by bool("esp_mute_switch", false)
    /** Offer HA a media player for this tablet (see [TabletPlayer]). */
    var espMediaPlayer by bool("esp_media_player", false)
    /** The satellite's Noise encryption key as base64: HA hands it over by itself when it adds the tablet. Empty = not encrypted yet. Only "Reset encryption" clears it, turning the satellite off doesn't. */
    var espNoiseKey by string("esp_noise_key", "")
    /** Show the animated assistant character with its speech bubble instead of the bottom bubble. */
    var assistantCharacter by bool("assistant_character", false)
    /** Which character: [ASSISTANT_ROBOT], [ASSISTANT_DRONE] or [ASSISTANT_ORB]. */
    var assistantStyle by int("assistant_style", ASSISTANT_ROBOT)
    /** Screen corner: 0 bottom right, 1 bottom left. */
    var assistantCorner by int("assistant_corner", 0)
    /** Character size: 0 small, 1 medium, 2 large. */
    var assistantSize by int("assistant_size", 1)
    /** Keep the character on screen between conversations; off = it pops up only while you talk. */
    var assistantShowIdle by bool("assistant_show_idle", false)
    /** Where the character lives: 0 = in a corner with its own speech bubble, 1 = in the bottom bubble instead of the colour bar. */
    var assistantPlacement by int("assistant_placement", 0)
    private val looks = HashMap<String, MutableState<Int>>()
    private fun lookState(key: String, def: Int) = looks.getOrPut(key) { mutableStateOf(prefs.getInt(key, def)) }
    /** One of the character's customize options (see [assistantOptions]) by pref key; [def] is today's look. */
    fun look(key: String, def: Int) = lookState(key, def).value
    fun setLook(key: String, value: Int) {
        lookState(key, value).value = value
        prefs.edit().putInt(key, value).apply()
    }
    /** Intercom: call other tablets from the header button. Only listens for their beacons. */
    var intercomCall by bool("intercom_call", false)
    /** Intercom: take calls. Opens the call port and announces this tablet on the LAN. Separate from [intercomCall]. */
    var intercomReceive by bool("intercom_receive", false)
    /** Hear Announce to all from other tablets (needs [intercomReceive]). */
    var intercomAnnouncements by bool("intercom_announcements", true)
    /** Answer calls after a chime and a 3 second countdown. The mic still only sends while Talk is held. */
    var intercomAutoAnswer by bool("intercom_auto_answer", false)
    /** Do not disturb: 0 off, 1 on, 2 scheduled from [intercomDndFrom] to [intercomDndTo] o'clock. See [dndAt]. */
    var intercomDnd by int("intercom_dnd", 0)
    var intercomDndFrom by int("intercom_dnd_from", 22)
    var intercomDndTo by int("intercom_dnd_to", 7)
    /** This tablet's intercom id, made on first use. Paired tablets know it by this. */
    var intercomId by string("intercom_id", "")
    /** Paired tablets as JSON: `{id: {name, key}}`, key in hex. Only these can call or be called. */
    var intercomPairs by string("intercom_pairs", "{}")
    /** What other tablets see in their call list. */
    var intercomName by string("intercom_name", android.os.Build.MODEL)
    /** How remote-card buttons look: [REMOTE_FILL], [REMOTE_CIRCLES] or [REMOTE_KEYPAD]. See [remoteLook]. */
    var remoteStyle by int("remote_style", REMOTE_FILL)
    /** Remote button size: 0 small, 1 medium, 2 large. */
    var remoteSize by int("remote_size", 1)
    /** Dashboard columns on this tablet: 0 = as many as fit (each at least 300dp), else exactly 1..4. */
    var dashColumns by int("dash_columns", 0)
    /** Background shades: an index into [PALETTES]; 0 = the original graphite. */
    var themePalette by int("theme_palette", 0)
    /** Accent colour: an index into [ACCENTS]; 0 = the original amber. */
    var themeAccent by int("theme_accent", 0)
    /** Tighter gaps between dashboard sections and cards. */
    var dashCompact by bool("dash_compact", false)
    /** Camere: 0 solo foto, 1 video live per le card con camera_view: live, 2 video live per tutte. Il tutto schermo è live se non 0. */
    var cameraLive by int("camera_live", 1)
    /** Fotogrammi al secondo massimi delle card live (il tutto schermo va a piena velocità). */
    var cameraLiveFps by int("camera_live_fps", 5)
    /** Icona delle righe: [ICON_CIRCLE], [ICON_SQUARE], [ICON_PLAIN] o [ICON_NONE]. */
    var iconStyle by int("icon_style", ICON_CIRCLE)
    /** Altezza delle righe: 0 compatta, 1 normale (originale), 2 grande. */
    var rowHeight by int("row_height", 1)
    /** Sfondo colorato sulle righe accese. */
    var activeRowTint by bool("active_row_tint", false)
    /** Interruttore a destra delle luci/prese; spento = si tocca la riga. */
    var rowSwitch by bool("row_switch", true)
    /** Slider della posizione nelle righe delle tapparelle. */
    var coverSlider by bool("cover_slider", true)
    /** Dimensione testo: indice in [FONT_SCALES]. */
    var fontScale by int("font_scale", 1)
    /** Angoli delle card: indice in [CARD_RADII]. */
    var cardRadius by int("card_radius", 2)
    /** Bordo sottile attorno alle card. */
    var cardBorder by bool("card_border", false)
    /** Orologio nella barra in alto. */
    var headerClock by bool("header_clock", false)
    /** Nasconde la matita di modifica dalla barra in alto. */
    var hideEditButton by bool("hide_edit_button", false)
    /** Nasconde le schede delle viste (si cambia vista scorrendo). */
    var hideTabs by bool("hide_tabs", false)
    /** Mostra a schermo i messaggi di notify.mobile_app_<tablet>. */
    var showNotifications by bool("show_notifications", true)
    /** Empty = no PIN. */
    var pin by string("pin", "")
    private var hidden by string("hidden_views", "")
    var lastView by string("last_view", "")

    /** Views are shown by default; this records the ones switched off, per dashboard. */
    fun isViewHidden(dashboard: String, viewKey: String) = "$dashboard/$viewKey" in hidden.split('\n')
    fun setViewHidden(dashboard: String, viewKey: String, hide: Boolean) {
        val set = hidden.split('\n').filter { it.isNotEmpty() }.toMutableSet()
        if (hide) set += "$dashboard/$viewKey" else set -= "$dashboard/$viewKey"
        hidden = set.joinToString("\n")
    }

    private inner class Pref<T>(private val key: String, def: T, read: SharedPreferences.(String, T) -> T, private val write: SharedPreferences.Editor.(String, T) -> Unit) :
        ReadWriteProperty<Any?, T> {
        private val state = mutableStateOf(prefs.read(key, def))
        override fun getValue(thisRef: Any?, property: KProperty<*>) = state.value
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) {
            state.value = value
            prefs.edit().apply { write(key, value) }.apply()
        }
    }

    private fun string(key: String, def: String) = Pref(key, def, { k, d -> getString(k, d)!! }, { k, v -> putString(k, v) })
    private fun bool(key: String, def: Boolean) = Pref(key, def, { k, d -> getBoolean(k, d) }, { k, v -> putBoolean(k, v) })
    private fun int(key: String, def: Int) = Pref(key, def, { k, d -> getInt(k, d) }, { k, v -> putInt(k, v) })
    private fun float(key: String, def: Float) = Pref(key, def, { k, d -> getFloat(k, d) }, { k, v -> putFloat(k, v) })
}

/** Every sensor id the tablet can report to HA, with its name. */
val REPORTABLE_SENSORS = listOf(
    "battery_level" to "Battery level",
    "charger" to "Charger",
    "battery_temperature" to "Battery temperature",
    "intercom" to "Intercom",
    "intercom_peer" to "Intercom peer",
    "intercom_dnd" to "Intercom do not disturb",
    "view" to "Dashboard view",
    "app_started" to "App started",
    "wifi_signal" to "Wifi signal",
    "light" to "Light",
    "app_memory" to "App memory",
    "volume_music" to "Volume music",
    "screen" to "Screen",
    "camera_motion" to "Camera motion",
    "battery_state" to "Battery state",
    "screen_brightness" to "Screen brightness",
    "ip_address" to "IP address",
    "storage_free" to "Storage free",
    "app_version" to "App version",
    "in_use" to "In use",
)

const val ICON_CIRCLE = 0
const val ICON_SQUARE = 1
const val ICON_PLAIN = 2
const val ICON_NONE = 3
val FONT_SCALES = listOf("90%" to 0.9f, "100%" to 1f, "115%" to 1.15f, "130%" to 1.3f)
val CARD_RADII = listOf("Squadrati" to 8, "Medi" to 16, "Arrotondati" to 24)
val ROW_HEIGHTS = listOf(48, 60, 72)

/** Whether [id] is in the comma-separated [csv] (see [Settings.reportedSensors]). */
fun sensorListed(csv: String, id: String) = csv.split(",").map { it.trim() }.contains(id)

const val ASSISTANT_ROBOT = 0
const val ASSISTANT_DRONE = 1
const val ASSISTANT_ORB = 2

val LocalSettings = compositionLocalOf<Settings> { error("Settings not provided") }
