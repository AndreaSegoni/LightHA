package home.kiosk

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.wifi.WifiManager
import android.os.Bundle
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material.icons.rounded.Timer
import android.media.RingtoneManager
import android.media.AudioAttributes
import android.os.Debug
import android.os.SystemClock
import android.os.PowerManager
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.json.JSONObject


class MainActivity : ComponentActivity() {
    private lateinit var settings: Settings
    private var ha: HaClient? = null

    /** The ESPHome voice satellite; only listens while [Settings.espSatellite] is on. Built here so Settings can show its status. */
    val esp: EspServer = EspServer(
        identity = ::espId,
        wakeWords = ::espWakeWords,
        log = { Log.i("EspServer", it) },
        noiseKey = { espKeyFromText(settings.espNoiseKey) },
        saveNoiseKey = { settings.espNoiseKey = it?.let(::espKeyToText).orEmpty() },
        keyChanged = ::announceEsp,
        onTimer = { e -> lifecycleScope.launch { onEspTimer(e) } },
        voiceFlags = { espVoiceFlags(settings.espWakeVerify) },
        onAnnounce = { a, reply -> lifecycleScope.launch { onEspAnnounce(a, reply) } },
        onWakeWords = { ids -> lifecycleScope.launch { onEspWakeWords(ids) } },
        muteSwitch = { settings.espMuteSwitch },
        muted = { settings.wakePaused },
        onMute = { on -> lifecycleScope.launch { settings.wakePaused = on } },
        mediaPlayer = { settings.espMediaPlayer },
        playerState = { player.status() },
        onPlayerCommand = { c -> lifecycleScope.launch { player.command(c, settings.haUrl) } },
    )
    private val mdns by lazy { EspMdns(this) { Log.i("EspMdns", it) } }

    /** HA's media player for this tablet; built when first needed. Its state changes go to HA off the main thread. */
    private val player: TabletPlayer by lazy { TabletPlayer(this, { Log.i("TabletPlayer", it) }) { lifecycleScope.launch(Dispatchers.IO) { esp.pushPlayer() } } }

    /** What HA's wake word picker shows: the bundled words, the downloaded one if chosen, and the active one. */
    private fun espWakeWords() = espOfferedWords(WAKE_WORDS, settings.wakeWord, settings.wakeWordLabel)

    /** The wake word id HA's picker last set; the change it causes isn't one HA needs telling about. */
    private var wakeFromHa: String? = null

    /** HA's picker chose a wake word: take it if the tablet has it (and may listen), none = Off. */
    private fun onEspWakeWords(ids: List<String>) {
        val id = espWakeChoice(ids, espWakeWords().available) ?: run { Log.w("EspServer", "Ignoring unknown wake word from HA: $ids"); return }
        if (id == settings.wakeWord) return
        if (id.isNotEmpty() && ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w("EspServer", "Ignoring wake word from HA: no microphone permission"); return
        }
        wakeFromHa = id
        if (WAKE_WORDS.any { it.first == id }) settings.wakeWordLabel = ""
        settings.wakeWord = id
    }

    private fun espId() = espIdentity(android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.ANDROID_ID),
        settings.espSeed, Build.MODEL, Build.MANUFACTURER, BuildConfig.VERSION_NAME)

    /** (Re-)announces the satellite over mDNS while it's listening; the TXT records say whether a key is stored. */
    private fun announceEsp() {
        if (settings.espSatellite && esp.localPort != 0) mdns.register(espId(), esp.localPort, settings.espNoiseKey.isNotEmpty())
    }

    /** Settings > Reset encryption: forget the key, hang up on HA (which then asks to re-confirm the tablet) and announce as unencrypted. */
    fun resetEspEncryption() {
        settings.espNoiseKey = ""
        lifecycleScope.launch(Dispatchers.IO) { esp.disconnectAll(); announceEsp() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC // hardware buttons move what volume_music reports, not the ringer
        val prefs = getSharedPreferences("kiosk", Context.MODE_PRIVATE)
        settings = Settings(prefs)
        themeSettings = settings
        applyWindow()
        // Device owner installs without asking, so keep up with releases on our own. Others update from HA (command_update) or Obtainium.
        if (Updater.silent(this)) lifecycleScope.launch {
            while (true) {
                Log.i("Updater", if (settings.selfUpdate) "checked: " + runCatching { Updater.update(this@MainActivity) }.getOrElse { "failed: $it" } else "skipped: Update LightHA by itself is off")
                delay(6 * 3_600_000L)
            }
        }

        val ha = HaClient(settings.haUrl, settings.haToken, lifecycleScope, settings.haRefresh).also { this.ha = it }
        val lovelace = Lovelace(ha, lifecycleScope, prefs, java.io.File(filesDir, "gallery.json").takeIf { BuildConfig.DEBUG })
        val voice = Voice(ha, settings.haUrl, lifecycleScope, settings, assets, chime = ::chime, esp = { esp.takeIf { it.ready } }, audio = getSystemService(AUDIO_SERVICE) as? AudioManager).also { this.voice = it }
        // A tablet without an ANDROID_ID keeps a saved seed, so the satellite's name and MAC survive restarts.
        if (android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.ANDROID_ID).isNullOrBlank() && settings.espSeed.isEmpty())
            settings.espSeed = java.util.UUID.randomUUID().toString()
        lifecycleScope.launch { snapshotFlow { settings.espSatellite }.collect { on -> withContext(Dispatchers.IO) { if (on) { esp.start(); announceEsp() } else { mdns.unregister(); esp.stop(); activeTimers.value = activeTimers.value.filterNot { it.satellite } } } } }
        // The foreground service (notification text, background connection) follows the satellite and its setting.
        lifecycleScope.launch { esp.status.collect { satelliteConnected.value = it is EspStatus.Connected } }
        lifecycleScope.launch { snapshotFlow { settings.espSatellite && settings.espKeepConnected }.collect { applyService() } }
        // The offered voice features changed: HA only reads them when it connects, so have it reconnect once.
        lifecycleScope.launch { snapshotFlow { settings.espWakeVerify }.drop(1).collect { withContext(Dispatchers.IO) { if (settings.espSatellite) esp.disconnectAll() } } }
        // The Mute switch is the wake word's pause: HA sees it however it changed (its own switch, the notify command, Resume in Settings).
        lifecycleScope.launch { snapshotFlow { settings.wakePaused }.drop(1).collect { withContext(Dispatchers.IO) { esp.pushMute() } } }
        // The entities offered changed: HA only lists them when it connects.
        lifecycleScope.launch { snapshotFlow { settings.espMuteSwitch }.drop(1).collect { withContext(Dispatchers.IO) { if (settings.espSatellite) esp.disconnectAll() } } }
        lifecycleScope.launch {
            snapshotFlow { settings.espMediaPlayer }.drop(1).collect { on ->
                if (!on) player.stop()
                withContext(Dispatchers.IO) { if (settings.espSatellite) esp.disconnectAll() }
            }
        }
        // With the satellite off HA can no longer stop what it started.
        lifecycleScope.launch { snapshotFlow { settings.espSatellite }.drop(1).collect { on -> if (!on && settings.espMediaPlayer) player.stop() } }
        // HA's wake word picker only reads the tablet's word when it connects, so a change made here has it reconnect (one HA made itself doesn't).
        lifecycleScope.launch {
            snapshotFlow { settings.wakeWord }.drop(1).collect { id ->
                if (id == wakeFromHa) wakeFromHa = null
                else withContext(Dispatchers.IO) { if (settings.espSatellite) esp.disconnectAll() }
            }
        }
        // An Assist turn holds the mic, so a call coming in then gets "busy".
        val intercom = Intercom(this, lifecycleScope, settings, busy = { voice.state.value != null }, onRing = ::wakeScreen).also { this.intercom = it }
        lifecycleScope.launch { snapshotFlow { settings.intercomCall to settings.intercomReceive }.collect { intercom.apply(it.first, it.second) } }
        val intercomOn = snapshotFlow { settings.intercomCall || settings.intercomReceive }
        // Intercom state for HA automations (missed calls, who's calling, Do not disturb). Schedules flip on the hour.
        lifecycleScope.launch {
            combine(intercomOn, intercom.state) { on, s -> (haStatus(s) to s?.peer.orEmpty()).takeIf { on } }.distinctUntilChanged()
                .collect { it?.let { (status, peer) -> report(Sensor("intercom", "Intercom", status), Sensor("intercom_peer", "Intercom peer", peer.ifEmpty { "none" })) } }
        }
        lifecycleScope.launch {
            combine(intercomOn, snapshotFlow { Triple(settings.intercomDnd, settings.intercomDndFrom, settings.intercomDndTo) }, minuteTicks()) { on, _, _ ->
                intercom.dnd().takeIf { on }
            }.distinctUntilChanged().collect { it?.let { dnd -> report(Sensor("intercom_dnd", "Intercom do not disturb", dnd)) } }
        }

        // Wake word: listens while no Assist turn or call is running, hands the mic over when it hears its word.
        // With "Say stop" it also listens for that while a reply plays or a timer rings, and with "Interrupt replies
        // with the wake word" for the wake word during a reply too: see listenGate.
        wake = WakeWordListener(this, onMicBroken = { settings.micBroken = true }, keepPreRoll = { settings.espSatellite && settings.espWakeVerify }, onStop = {
            if (timerAlert.value != null) stopTimer()
            if (voice.state.value?.settled == false) voice.stop() // a reply being played; a lingering bubble has nothing to cut off
        }) { pre, probability, cutoff ->
            wakeScreen()
            voice.start(settings.voicePipeline, wakePhrase(), pre?.let { EspWakeVerify(settings.wakeWord, it, probability, cutoff) })
        }
        lifecycleScope.launch {
            combine(voice.state, intercom.state, timerAlert, snapshotFlow { WakePrefs(settings.wakeWord, settings.wakeSensitivity, settings.wakePaused, settings.micBroken, settings.stopWord, settings.wakeInterrupts) }) { turn, call, ring, p ->
                val g = listenGate(turn, call != null, p.paused, p.micBroken, p.stopWord, p.wakeInterrupts, ring != null)
                Triple(p.word, p.sensitivity, g).takeIf { g.wake || g.stop }
            }
                .distinctUntilChanged()
                .collect { w -> if (w == null) wake?.stop() else wake?.start(w.first, w.second, w.third.wake, w.third.stop) }
        }
        // Watchdog: if the listener ever ends while no turn is running (a missed state change, an odd failure),
        // bring it back within a few seconds. start() is a no-op while it's healthy.
        lifecycleScope.launch {
            while (true) {
                delay(5_000)
                val g = listenGate(voice.state.value, intercom.state.value != null, settings.wakePaused, settings.micBroken, settings.stopWord, settings.wakeInterrupts, timerAlert.value != null)
                if (g.wake && settings.wakeWord.isNotEmpty() || g.stop) wake?.start(settings.wakeWord, settings.wakeSensitivity, g.wake, g.stop)
            }
        }
        ha.start()

        // Follow the chosen entity even while Android's own screensaver (e.g. ImmichFrame) covers the app,
        // when Compose is paused: on wakes the screen and keeps it on (not outside active hours), off sleeps it.
        lifecycleScope.launch {
            ha.states.map { it[settings.wakeEntity]?.let { e -> followAction(e, Long.MAX_VALUE, busy = false) } }
                .distinctUntilChanged()
                .collect { on ->
                    if (on == null) return@collect
                    followOn = on
                    if (on && !offHours()) wakeScreen()
                    applyWindow()
                    if (!on && idleMs() >= 60_000) sleep() // the minute's grace followAction gives the in-app screensaver
                }
        }
        // Active hours: wake when they start, sleep when they end, and sleep again after an idle minute in between.
        lifecycleScope.launch {
            var wasOff: Boolean? = null
            while (true) {
                val off = offHours()
                if (off != wasOff) {
                    applyWindow()
                    if (off) sleep() else if (wasOff == true) { wakeScreen(); commands.tryEmit("command_screen_on" to JSONObject()) }
                    wasOff = off
                } else if (off && awake() && idleMs() >= 60_000 && voice.state.value == null && intercom.state.value == null && timerAlert.value == null) sleep()
                delay(15_000)
            }
        }
        lifecycleScope.launch { snapshotFlow { settings.cameraMotion to settings.motionCamera }.collect { applyMotion() } }

        // Sensors go to HA when switched on; everything known so far is resent after each (re)connect.
        mobile = MobileApp(ha, settings, android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.ANDROID_ID))
        lifecycleScope.launch {
            combine(ha.status, snapshotFlow { settings.reportSensors }) { s, on -> s == Status.CONNECTED && on }
                .distinctUntilChanged()
                .collect { if (it) send(sensors.values.filter { s -> settings.allowsSensor(s.id) }) }
        }
        registerReceiver(battery, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        registerReceiver(screen, IntentFilter().apply {
            listOf(Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF, Intent.ACTION_DREAMING_STARTED, Intent.ACTION_DREAMING_STOPPED).forEach(::addAction)
        })
        // Not exported: still gets this system broadcast, and Android 14 requires choosing for non-protected ones.
        ContextCompat.registerReceiver(this, volume, IntentFilter("android.media.VOLUME_CHANGED_ACTION"), ContextCompat.RECEIVER_NOT_EXPORTED)
        reportVolume()
        (getSystemService(SENSOR_SERVICE) as SensorManager).run {
            getDefaultSensor(android.hardware.Sensor.TYPE_LIGHT)?.let { registerListener(light, it, SensorManager.SENSOR_DELAY_NORMAL) }
        }
        lifecycleScope.launch { view.collect { if (it.isNotEmpty()) report(Sensor("view", "Dashboard view", it)) } }
        // Values that drift: checked once a minute, sent only when they changed.
        lifecycleScope.launch {
            val iso = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZZZZZ", java.util.Locale.US)
            report(Sensor("app_started", "App started", iso.format(java.util.Date()), "timestamp"))
            val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            while (true) {
                @Suppress("DEPRECATION") val rssi = wifi.connectionInfo?.rssi ?: -127
                report(*listOfNotNull(
                    Sensor("wifi_signal", "Wifi signal", rssi, "signal_strength", "dBm").takeIf { rssi > -127 }, // -127 = not connected
                    lux?.let { Sensor("light", "Light", Math.round(it), "illuminance", "lx") },
                    Runtime.getRuntime().let { Sensor("app_memory", "App memory", (it.totalMemory() - it.freeMemory() + Debug.getNativeHeapAllocatedSize()) shr 20, "data_size", "MB") },
                    Sensor("screen_brightness", "Screen brightness", screenBrightnessPercent(), unit = "%"),
                    Sensor("ip_address", "IP address", localIp()),
                    runCatching { android.os.StatFs(filesDir.path).let { Sensor("storage_free", "Storage free", Math.round(it.availableBytes / 1e8) / 10.0, "data_size", "GB") } }.getOrNull(),
                    Sensor("app_version", "App version", BuildConfig.VERSION_NAME),
                    Sensor("in_use", "In use", idleMs() < 120_000, "occupancy"),
                ).toTypedArray())
                delay(60_000)
            }
        }

        // HA controls the tablet and intercom through notify.mobile_app_<tablet>; needs the mobile_app device (Sensors on).
        lifecycleScope.launch {
            combine(ha.status, snapshotFlow { settings.reportSensors }) { s, sensors -> s == Status.CONNECTED && sensors }
                .distinctUntilChanged()
                .collectLatest { on ->
                    if (!on) return@collectLatest
                    runCatching { mobile?.enablePush() }.onFailure { Log.w("MobileApp", "push setup failed: $it"); return@collectLatest }
                    val sub = mobile?.listen { message, data -> lifecycleScope.launch { onPush(message, data) } }
                    try { awaitCancellation() } finally { sub?.cancel() }
                }
        }

        // Running timers for the header. HA only pushes "finished", so ask after every voice turn (where timers are set
        // and cancelled), on connect and on finish, and once a minute while any run, in case one changed elsewhere.
        lifecycleScope.launch {
            combine(ha.status, snapshotFlow { settings.showTimers to settings.mobileDeviceId }, voice.state.map { it == null }, timerRefresh) { s, (show, dev), idle, _ ->
                Triple(show && dev.isNotEmpty(), s == Status.CONNECTED && idle, dev)
            }.collectLatest { (show, ask, dev) ->
                if (!show) activeTimers.value = emptyList()
                if (!show || !ask) return@collectLatest
                while (true) {
                    runCatching { ha.postJson("/api/intent/handle", JSONObject().put("name", "HassTimerStatus")) }
                        .onSuccess { activeTimers.value = parseTimers(it, dev, SystemClock.elapsedRealtime()) + activeTimers.value.filter { t -> t.satellite } }
                        .onFailure { Log.w("Timers", "status failed: $it") }
                    if (activeTimers.value.isEmpty()) break
                    delay(60_000)
                }
            }
        }

        setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalSettings provides settings, LocalHa provides ha,
                LocalDensity provides Density(density.density, density.fontScale * FONT_SCALES.getOrElse(settings.fontScale) { FONT_SCALES[1] }.second),
            ) {
                MaterialTheme(colorScheme = darkColorScheme(primary = Amber, onPrimary = CardBg, background = Bg, surface = Bg)) {
                    Box(Modifier.fillMaxSize().background(Bg)) {
                        Home(ha, lovelace, voice, intercom, onReconnect = ::recreate)
                        // Above everything, Settings included, so a call is never missed behind a screen.
                        val call by intercom.state.collectAsStateWithLifecycle()
                        call?.let { IntercomOverlay(it, intercom) }
                        val timer by timerAlert.collectAsStateWithLifecycle()
                        timer?.let { TimerAlert(it, onStop = ::stopTimer) }
                        val cam by cameraOverlay.collectAsStateWithLifecycle()
                        val states by ha.states.collectAsStateWithLifecycle()
                        cam?.let { id -> CameraFullScreen(id, states[id]?.name ?: id, states) { cameraOverlay.value = null } }
                        val n by notice.collectAsStateWithLifecycle()
                        n?.let { NoticeBanner(it, Modifier.align(Alignment.TopCenter)) { notice.value = null } }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        applyService() // Android 12+ only lets a visible app start it
    }

    /** Runs [SatelliteService] while the satellite and "Keep connected in the background" are on; starting waits for a visible activity. */
    private fun applyService() {
        if (!(settings.espSatellite && settings.espKeepConnected)) SatelliteService.stop(this)
        else if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) SatelliteService.start(this)
    }

    override fun onDestroy() {
        SatelliteService.stop(this) // the server stops below, so there's nothing left to keep alive; onStart brings it back after a recreate
        stopTimer()
        wake?.stop()
        if (settings.espMediaPlayer) player.stop()
        mdns.unregister()
        esp.stop()
        intercom?.apply(call = false, receive = false)
        unregisterReceiver(battery)
        unregisterReceiver(screen)
        unregisterReceiver(volume)
        (getSystemService(SENSOR_SERVICE) as SensorManager).unregisterListener(light)
        motion?.stop()
        ha?.stop()
        super.onDestroy()
    }

    // Sheets and dialogs bring the bars back; hide them again whenever the dashboard regains focus.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyWindow()
    }

    /** True while the followed entity is on: keeps the screen awake like [Settings.keepScreenOn], within active hours. */
    private var followOn = false

    private var motion: CameraMotion? = null
    private var motionOff: Job? = null

    /** Camera watching runs for the activity's whole life, so it keeps working under a system screensaver. */
    private fun applyMotion() {
        motion?.stop()
        motion = null
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (settings.cameraMotion) reportMotion(false)
        if (settings.cameraMotion && granted) motion = CameraMotion(settings.motionCamera, { settings.motionSensitivity / 100f }, ::onMotion).takeIf { it.start() }
    }

    /** Wake, then report binary_sensor.kiosk_<device>_motion to HA: on now, off after a quiet minute. */
    private fun onMotion() {
        if (!offHours()) { wakeScreen(); lastMotion.value = SystemClock.elapsedRealtime() }
        if (motionOff?.isActive != true) reportMotion(true)
        motionOff?.cancel()
        motionOff = lifecycleScope.launch { delay(60_000); reportMotion(false) }
    }

    private fun reportMotion(on: Boolean) = report(Sensor("camera_motion", "Camera motion", on, "motion"))

    private var wake: WakeWordListener? = null

    /** The wake word's display name, which HA compares between tablets to let only one answer; null if none. */
    private fun wakePhrase(): String? =
        (if (settings.wakeWord.startsWith(WakeCatalog.PREFIX)) settings.wakeWordLabel else WAKE_WORDS.firstOrNull { it.first == settings.wakeWord }?.second)
            ?.takeIf { it.isNotEmpty() }

    /** Commands from HA that the dashboard carries out (screensaver, screen on, open a view): message and data. */
    val commands = MutableSharedFlow<Pair<String, JSONObject>>(extraBufferCapacity = 8)
    /** The view on screen, as its path or index, for the view sensor. */
    val view = MutableStateFlow("")

    private fun onPush(message: String, data: JSONObject) {
        // Named like the Companion app's commands, so automations written for it work here too.
        when (message) {
            "command_screen_on" -> { wakeScreen(); commands.tryEmit(message to data) }
            "command_screensaver", "command_webview" -> commands.tryEmit(message to data)
            "command_screen_brightness_level" -> settings.brightness = data.optString("command").toIntOrNull()?.let { (it / 255f).coerceIn(0.05f, 1f) } ?: -1f
            "command_screen_off" -> if (!ScreenOff.lock(this)) { Log.w("MobileApp", "screen off needs Settings > Kiosk > Allow turning the screen off"); ScreenOff.dream(this) }
            "command_keep_screen_on" -> { settings.keepScreenOn = data.optString("command") == "turn_on"; applyWindow() }
            "command_volume_level" -> setVolume(data.optString("media_stream", "music_stream"), data.optString("command").toIntOrNull())
            "command_launch_app" -> packageManager.getLaunchIntentForPackage(data.optString("package_name"))
                ?.let { startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } ?: Log.w("MobileApp", "no app '${data.optString("package_name")}' to launch")
            "command_reload" -> recreate()
            "command_update" -> if (settings.selfUpdate) lifecycleScope.launch { Log.i("Updater", runCatching { Updater.update(this@MainActivity) }.getOrElse { "failed: $it" }) }
            "TTS" -> { if (settings.announceWakesScreen) wakeScreen(); voice?.say(data.optString("tts_text"), settings.voicePipeline) }
            // As the Companion app: HA pauses or resumes the on-tablet wake word.
            "command_wake_word_detection" -> if (settings.remoteWakeControl) when (data.optString("command")) {
                "turn_off" -> settings.wakePaused = true
                "turn_on" -> settings.wakePaused = false
            }
            // A camera full screen, e.g. when the doorbell rings: data.command = camera entity, data.duration = seconds (default 60).
            "command_camera" -> data.optString("command").takeIf { it.startsWith("camera.") }?.let { cam ->
                wakeScreen(); commands.tryEmit("command_screen_on" to JSONObject())
                cameraOverlay.value = cam
                val secs = data.optInt("duration", 60)
                if (secs > 0) lifecycleScope.launch { delay(secs * 1000L); if (cameraOverlay.value == cam) cameraOverlay.value = null }
            }
            "command_camera_close" -> cameraOverlay.value = null
            "clear_notification" -> notice.value = null
            else -> if (settings.showNotifications && !message.startsWith("command_") && !message.startsWith("intercom_") && data.optString("group") != "timers") {
                val n = Notice(data.optString("title"), message, data.optInt("duration", 20), System.currentTimeMillis())
                notice.value = n
                wakeScreen(); commands.tryEmit("command_screen_on" to JSONObject())
                if (n.seconds > 0) lifecycleScope.launch { delay(n.seconds * 1000L); if (notice.value == n) notice.value = null }
            }
        }
        // HA's own "timer finished" notification for timers started by voice on this tablet.
        if (data.optString("group") == "timers") { ringTimer(timerText(message)); timerRefresh.value++ }
        val ic = intercom ?: return
        when (message) {
            "intercom_call" -> if (!ic.callByName(data.optString("kiosk"))) Log.w("Intercom", "HA asked to call '${data.optString("kiosk")}': not found or busy")
            "intercom_hangup", "intercom_decline" -> ic.hangup()
            "intercom_answer" -> ic.answer()
            "intercom_dnd_on" -> settings.intercomDnd = 1
            "intercom_dnd_off" -> settings.intercomDnd = 0
        }
    }

    private var voice: Voice? = null

    /** The finished timer on screen ("10:00:00 timer finished"); null when none is ringing. */
    private val timerAlert = MutableStateFlow<String?>(null)
    private var ringing: Job? = null
    private var lastRing: Pair<String, Long>? = null
    /** Bumped to re-read [activeTimers] from HA. */
    private val timerRefresh = MutableStateFlow(0)

    /** Wakes the screen and rings the alarm sound until Stop, or for two minutes. The same text twice within seconds rings once. */
    private fun ringTimer(message: String) {
        val now = SystemClock.elapsedRealtime()
        if (!ringIsNew(lastRing, message, now)) return
        lastRing = message to now
        wakeScreen()
        timerAlert.value = message
        ringing?.cancel()
        ringing = lifecycleScope.launch {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val tone = RingtoneManager.getRingtone(this@MainActivity, uri)?.apply {
                audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
            }
            try {
                withTimeoutOrNull(120_000) { while (true) { if (tone?.isPlaying == false) tone.play(); delay(1_000) } } // no setLooping before API 28
            } finally {
                tone?.stop()
                timerAlert.value = null
            }
        }
    }

    /** HA's announcement: wakes the screen only if the spoken-message setting says so, then plays like a spoken message. */
    private fun onEspAnnounce(a: EspAnnounce, reply: (Boolean) -> Unit) {
        val v = voice
        if (v == null) { lifecycleScope.launch(Dispatchers.IO) { reply(false) }; return }
        if (settings.announceWakesScreen) wakeScreen()
        v.announce(a, reply)
    }

    private fun stopTimer() { ringing?.cancel() }

    /**
     * A timer event from HA over the satellite connection: chips are updated by [satelliteTimerStep], and a finished one
     * rings through [ringTimer], the same alert HA's "timer finished" push uses. With chips off only the ring remains.
     */
    private fun onEspTimer(e: EspTimerEvent) {
        val r = satelliteTimerStep(activeTimers.value, e, SystemClock.elapsedRealtime())
        if (settings.showTimers) activeTimers.value = r.timers
        r.ring?.let { ringTimer(it) }
    }

    private fun minuteTicks() = kotlinx.coroutines.flow.flow { while (true) { emit(Unit); delay(60_000) } }
    private var intercom: Intercom? = null

    /** The Voice Satellite wake sound (AGPL-3.0, see NOTICE), at the start of every voice turn. */
    private fun chime() {
        MediaPlayer.create(this, R.raw.wake)?.apply { setOnCompletionListener { it.release() }; start() }
    }

    private var mobile: MobileApp? = null
    /** Latest value of every sensor, by id. */
    private val sensors = mutableMapOf<String, Sensor>()

    private fun report(vararg changed: Sensor) {
        val fresh = changed.filter { settings.allowsSensor(it.id) && sensors[it.id] != it }
        fresh.forEach { sensors[it.id] = it }
        if (settings.reportSensors && ha?.status?.value == Status.CONNECTED) send(fresh)
    }

    private fun send(list: List<Sensor>) {
        val m = mobile ?: return
        if (list.isNotEmpty()) lifecycleScope.launch { runCatching { m.report(list) }.onFailure { Log.w("MobileApp", "report failed: $it") } }
    }

    // Fires on every small change (voltage too); only level, charger and whole degrees go to HA.
    private val battery = object : BroadcastReceiver() {
        private var last: Battery? = null
        override fun onReceive(context: Context, intent: Intent) {
            val now = Battery.from(intent)
            if (now != last) { last = now; report(*now.sensors().toTypedArray()) }
        }
    }

    /** Turns the screen on, which also ends a system screensaver, and restarts the screen timeout. */
    @Suppress("DEPRECATION") // no non-deprecated way to wake the screen from an app
    private fun wakeScreen() = (getSystemService(POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE, "kiosk:follow").acquire(3_000)

    /** The window's brightness when set here, else the system's (0..255 → %). */
    private fun screenBrightnessPercent(): Int =
        if (settings.brightness > 0f) Math.round(settings.brightness * 100)
        else runCatching { Math.round(android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS) * 100 / 255f) }.getOrDefault(0)

    private fun localIp(): String = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().asSequence().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.asSequence() }.filterIsInstance<java.net.Inet4Address>().firstOrNull()?.hostAddress
    }.getOrNull() ?: "unknown"

    /** A message from notify.mobile_app_<tablet> shown on screen; null = none. */
    val notice = MutableStateFlow<Notice?>(null)
    /** A camera HA asked to show full screen (command_camera); null = none. */
    val cameraOverlay = MutableStateFlow<String?>(null)

    private var lastTouch = SystemClock.elapsedRealtime()
    private fun idleMs() = SystemClock.elapsedRealtime() - lastTouch

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        lastTouch = SystemClock.elapsedRealtime()
        return super.dispatchTouchEvent(ev)
    }

    /** Outside the active hours: only the wake word, calls and timers wake the screen. */
    fun offHours() = offHours(settings.activeHours, settings.activeFrom, settings.activeTo,
        java.util.Calendar.getInstance().run { get(java.util.Calendar.HOUR_OF_DAY) * 60 + get(java.util.Calendar.MINUTE) })

    private fun awake() = (getSystemService(POWER_SERVICE) as PowerManager).isInteractive && !dreaming && !saverActive

    /** The chosen sleep: the screen off, or the screensaver (Android's now if the ROM allows, and the in-app one). */
    /** Switches the screen off now if allowed (device admin); false = not allowed, use the screensaver. */
    fun screenOffNow(): Boolean = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && ScreenOff.lock(this)

    private fun sleep() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && !dreaming) return // another app is in front
        if (settings.sleepAction == 1 && ScreenOff.lock(this)) return
        if (!dreaming) { commands.tryEmit("command_screensaver" to JSONObject()); ScreenOff.dream(this) }
    }

    /** [level] is a step on the stream's own scale (music is usually 0-15), as in the Companion app. */
    private fun setVolume(stream: String, level: Int?) {
        val s = STREAMS[stream] ?: run { Log.w("MobileApp", "unknown media_stream '$stream'"); return }
        val audio = getSystemService(AUDIO_SERVICE) as AudioManager
        // Ring and notification volume throw under Do Not Disturb.
        if (level != null) runCatching { audio.setStreamVolume(s, level.coerceIn(0, audio.getStreamMaxVolume(s)), 0) }.onFailure { Log.w("MobileApp", "volume: $it") }
        reportVolume()
    }

    private fun reportVolume() = report(Sensor("volume_music", "Volume music", (getSystemService(AUDIO_SERVICE) as AudioManager).getStreamVolume(AudioManager.STREAM_MUSIC)))

    private val volume = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            reportVolume()
            if (settings.espMediaPlayer) lifecycleScope.launch(Dispatchers.IO) { esp.pushPlayer() } // HA shows the same volume
        }
    }

    /**
     * After a device-admin screen off, wake straight to the dashboard instead of the swipe lock screen.
     * Only when no PIN, pattern or password is set: those still ask.
     */
    @Suppress("DEPRECATION")
    private fun overLockScreen(dismiss: Boolean) {
        val keyguard = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        val over = ScreenOff.allowed(this) && !keyguard.isKeyguardSecure // re-checked, so adding a PIN later takes effect
        val flags = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(over); if (over && dismiss) keyguard.requestDismissKeyguard(this, null) }
        else if (over) window.addFlags(flags) else window.clearFlags(flags)
    }

    /** True while the screensaver is showing: it dims the screen to its own brightness. */
    var saverActive = false
        set(v) { field = v; reportScreen() }
    /** True while Android's own screensaver (daydream, e.g. ImmichFrame) covers the app. */
    private var dreaming = false

    private fun reportScreen() {
        val on = (getSystemService(POWER_SERVICE) as PowerManager).isInteractive
        report(Sensor("screen", "Screen", when { !on -> "off"; dreaming || saverActive -> "screensaver"; else -> "on" }))
    }

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_DREAMING_STARTED -> dreaming = true
                Intent.ACTION_DREAMING_STOPPED -> dreaming = false
                Intent.ACTION_SCREEN_ON -> overLockScreen(dismiss = true)
            }
            reportScreen()
        }
    }

    /** Latest ambient light in lux; null on tablets without a light sensor. */
    private var lux: Float? = null
    private val light = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) { lux = e.values[0] }
        override fun onAccuracyChanged(s: android.hardware.Sensor, accuracy: Int) {}
    }

    /** Screen-on, brightness and fullscreen from [Settings]. */
    fun applyWindow() {
        if ((settings.keepScreenOn || followOn) && !offHours()) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        overLockScreen(dismiss = false)
        window.attributes = window.attributes.apply {
            screenBrightness = when {
                saverActive -> settings.screensaverBrightness
                settings.brightness < 0 -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                else -> settings.brightness
            }
        }
        WindowCompat.getInsetsController(window, window.decorView).run {
            if (settings.fullscreen) hide(WindowInsetsCompat.Type.systemBars()) else show(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Home(ha: HaClient, lovelace: Lovelace, voice: Voice, intercom: Intercom, onReconnect: () -> Unit) {
    val settings = LocalSettings.current
    val activity = LocalContext.current as MainActivity
    val states by ha.states.collectAsStateWithLifecycle()
    val status by ha.status.collectAsStateWithLifecycle()
    val config by lovelace.config.collectAsStateWithLifecycle()
    val error by lovelace.error.collectAsStateWithLifecycle()
    val dashboard by lovelace.urlPath.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    // Edit mode = a draft copy of the config; null when just viewing.
    var draft by remember { mutableStateOf<JSONObject?>(null) }
    var original by remember { mutableStateOf<JSONObject?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var conflict by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf(false) }
    var dialing by remember { mutableStateOf(false) }
    // First launch of a release build has no server yet: start in Settings.
    var showSettings by remember { mutableStateOf(settings.haUrl.isBlank() || (settings.haToken.isBlank() && settings.haRefresh.isBlank())) }
    var pinFor by remember { mutableStateOf<(() -> Unit)?>(null) }
    var popup by remember { mutableStateOf<String?>(null) }
    var moreInfo by remember { mutableStateOf<String?>(null) }
    var subview by remember { mutableStateOf<Int?>(null) }
    var confirmAct by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var confirmLock by remember { mutableStateOf<Pair<Entity, String>?>(null) }
    var renaming by remember { mutableStateOf<Triple<Int, Int, Int>?>(null) }
    var addingTo by remember { mutableStateOf<Pair<Int, Int>?>(null) }

    var saver by remember { mutableStateOf(false) }
    LaunchedEffect(settings.keepScreenOn, settings.brightness, settings.fullscreen, saver, settings.screensaverBrightness) {
        activity.saverActive = saver
        activity.applyWindow()
    }

    val editing = draft != null
    val cfg = draft ?: config
    val views = cfg?.let(::viewsOf).orEmpty()
    // Tabs: every non-subview view this HA user may see and the tablet hasn't switched off. Shown by default.
    val user by ha.user.collectAsStateWithLifecycle()
    val tabs = views.indices.filter {
        !views[it].optBoolean("subview") && viewVisible(views[it], user?.id) && !settings.isViewHidden(dashboard, viewKey(views[it], it))
    }
        .ifEmpty { views.indices.take(1) }
    val pager = rememberPagerState { tabs.size }
    val currentView = subview ?: tabs.getOrNull(pager.currentPage) ?: 0

    // Reopen on the last view, then remember where we are.
    var restored by remember(dashboard) { mutableStateOf(false) }
    LaunchedEffect(tabs, restored) {
        if (!restored && tabs.isNotEmpty()) {
            pager.scrollToPage(tabs.indexOfFirst { viewKey(views[it], it) == settings.lastView }.coerceAtLeast(0))
            restored = true
        }
    }
    LaunchedEffect(pager.currentPage, restored) {
        if (restored) tabs.getOrNull(pager.currentPage)?.let { settings.lastView = viewKey(views[it], it) }
    }

    // Return to the first view after N idle minutes.
    val lastTouch = remember { longArrayOf(System.currentTimeMillis()) }
    LaunchedEffect(settings.returnHomeMinutes) {
        val limit = settings.returnHomeMinutes * 60_000L
        while (limit > 0) {
            delay(10_000)
            val idle = System.currentTimeMillis() - lastTouch[0] > limit
            if (idle && draft == null && (pager.currentPage != 0 || subview != null)) {
                subview = null; popup = null; moreInfo = null
                pager.animateScrollToPage(0)
            }
        }
    }

    // Screensaver after N idle minutes (not while editing or with a sheet open).
    LaunchedEffect(settings.screensaverMinutes) {
        while (settings.screensaverMinutes > 0) {
            delay(5_000)
            val busy = draft != null || popup != null || moreInfo != null || sheet || showSettings
            if (!saver && shouldStartSaver(System.currentTimeMillis() - lastTouch[0], settings.screensaverMinutes, busy)) {
                // "Screen off" chosen (and allowed): really switch the screen off instead of the in-app screensaver.
                if (settings.sleepAction == 1 && activity.screenOffNow()) lastTouch[0] = System.currentTimeMillis() else saver = true
            }
        }
    }
    // Camera motion wakes the in-app screensaver too (the activity already woke the screen).
    val motionAt by lastMotion.collectAsStateWithLifecycle()
    LaunchedEffect(motionAt) { if (motionAt > 0) { saver = false; lastTouch[0] = System.currentTimeMillis() } }

    // Screen follows the chosen entity: wakes when it turns on, sleeps when it turns off.
    val follow = states[settings.wakeEntity]
    LaunchedEffect(follow?.state) {
        val busy = draft != null || popup != null || moreInfo != null || sheet || showSettings
        when (followAction(follow, System.currentTimeMillis() - lastTouch[0], busy)) {
            true -> if (!activity.offHours()) { saver = false; lastTouch[0] = System.currentTimeMillis() }
            false -> saver = true
            null -> {}
        }
    }

    fun guarded(action: () -> Unit) { if (settings.pin.isEmpty()) action() else pinFor = action }
    fun openView(path: String) {
        val idx = cfg?.let { viewIndexFor(it, path) } ?: return
        if (idx in tabs) { subview = null; scope.launch { pager.animateScrollToPage(tabs.indexOf(idx)) } } else subview = idx
    }

    LaunchedEffect(currentView, views) { activity.view.value = views.getOrNull(currentView)?.let { viewKey(it, currentView) }.orEmpty() }
    LaunchedEffect(cfg, tabs) {
        activity.commands.collect { (message, data) ->
            when (message) {
                "command_screen_on" -> { saver = false; lastTouch[0] = System.currentTimeMillis() }
                "command_screensaver" -> saver = true
                "command_webview" -> { showSettings = false; openView(data.optString("command")) }
            }
        }
    }

    if (showSettings) {
        BackHandler { showSettings = false }
        SettingsScreen(settings, ha, lovelace, activity.esp.status, activity.esp.identity().mac, onReconnect, onResetEncryption = activity::resetEspEncryption, onClose = { showSettings = false })
        return
    }
    BackHandler(enabled = subview != null) { subview = null }

    val call = Call { domain, service, ids, data -> ha.callService(domain, service, ids, data) }
    val ctx = CardContext(states, call, { e, s -> confirmLock = e to s }, { popup = it }, { moreInfo = it }, { text, run -> confirmAct = text to run }, ::openView, editing)
    val editsFor = { view: Int, section: Int ->
        if (!editing) null else SectionEdits(
            move = { i, d -> draft = Edits.move(draft!!, view, section, i, d) },
            remove = { i -> draft = Edits.remove(draft!!, view, section, i) },
            rename = { i -> renaming = Triple(view, section, i) },
            add = { addingTo = view to section },
        )
    }

    Column(
        Modifier.fillMaxSize().pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) { awaitPointerEvent(PointerEventPass.Initial); lastTouch[0] = System.currentTimeMillis() }
            }
        },
    ) {
        // Header: view tabs on the left; settings + pencil (or Cancel/Save while editing) on the right.
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (subview != null) {
                    Row(Modifier.clip(RoundedCornerShape(50)).clickable { subview = null }.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = Color.White)
                        Text("  " + viewTitle(views[subview!!], subview!!), color = Color.White, fontSize = 15.sp)
                    }
                } else if (tabs.size > 1 && !settings.hideTabs) tabs.forEachIndexed { page, v ->
                    // Text tabs with an underline, so they don't read as badges/chips.
                    val on = page == pager.currentPage
                    Column(
                        Modifier.clip(RoundedCornerShape(8.dp)).clickable { scope.launch { pager.animateScrollToPage(page) } }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            viewTitle(views[v], v), color = if (on) Color.White else TextDim, maxLines = 1,
                            fontSize = 17.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                        )
                        Box(Modifier.padding(top = 6.dp).width(24.dp).height(3.dp).clip(RoundedCornerShape(2.dp)).background(if (on) Amber else Color.Transparent))
                    }
                }
            }
            if (editing) {
                TextButton(onClick = { draft = null; saveError = null }) { Text("CANCEL") }
                Spacer(Modifier.width(8.dp))
                Button(onClick = {
                    scope.launch {
                        runCatching { lovelace.save(draft!!, original!!) }
                            .onSuccess { ok -> if (ok) { draft = null; saveError = null } else conflict = true }
                            .onFailure { saveError = "Save failed: ${it.message}" }
                    }
                }) { Text("SAVE") }
            } else {
                // Amber while the wake word is listening: the only sign the mic is open (Android 7 shows none).
                val hearing by wakeListening.collectAsStateWithLifecycle()
                val timers by activeTimers.collectAsStateWithLifecycle()
                TimerChips(timers)
                if (settings.headerClock) HeaderClock()
                if (settings.intercomCall) IconButton(onClick = { dialing = true }) { Icon(Icons.Rounded.Call, "Intercom", tint = TextDim) }
                if (settings.voiceButton || settings.wakeWord.isNotEmpty()) IconButton(onClick = { voice.start(settings.voicePipeline) }) {
                    Icon(Icons.Rounded.Mic, "Ask Assist", tint = if (hearing) Amber else TextDim)
                }
                IconButton(onClick = { guarded { showSettings = true } }) { Icon(Icons.Rounded.Settings, "Settings", tint = TextDim) }
                if (!settings.hideEditButton) IconButton(onClick = { guarded { sheet = true } }) { Icon(Icons.Rounded.Edit, "Edit dashboard", tint = TextDim) }
            }
        }
        val msg = when {
            status == Status.AUTH_FAILED -> "Home Assistant rejected the token. Open Settings to fix it."
            status == Status.NOT_CONFIGURED -> "Not connected: set up Home Assistant in Settings."
            status != Status.CONNECTED -> "Connecting to Home Assistant…"
            else -> saveError ?: error
        }
        msg?.let { Text(it, color = Color(0xFFE57373), fontSize = 14.sp, modifier = Modifier.padding(horizontal = 20.dp)) }

        if (cfg != null) {
            if (subview != null) ViewPage(cfg, subview!!, ctx, editsFor)
            else HorizontalPager(pager, Modifier.weight(1f), userScrollEnabled = !editing, key = { tabs.getOrElse(it) { it } }) { page ->
                ViewPage(cfg, tabs[page], ctx, editsFor)
            }
        }
    }

    if (saver) Screensaver(
        settings.screensaverStyle,
        settings.screensaverUrl.let { if (it.startsWith("/")) settings.haUrl.trimEnd('/') + it else it },
        states[settings.screensaverWeather] ?: states.values.filter { it.domain == "weather" }.let { w -> w.firstOrNull { it.state !in setOf("unavailable", "unknown") } ?: w.firstOrNull() },
        onWake = { saver = false; lastTouch[0] = System.currentTimeMillis() },
    )

    val talking by voice.state.collectAsStateWithLifecycle()
    val level by voice.level.collectAsStateWithLifecycle()
    val look = lookFor(settings.assistantStyle) { k, d -> settings.look(k, d) }
    if (settings.assistantCharacter && settings.assistantPlacement == 1) talking?.let { s ->
        VoiceOverlay(s, level, onClose = voice::stop, foot = { AssistantFoot(settings.assistantStyle, s, level, settings.assistantSize, look) })
    } else if (settings.assistantCharacter) AssistantOverlay(
        talking, level, settings.assistantStyle, settings.assistantCorner, settings.assistantSize,
        showIdle = settings.assistantShowIdle, hideIdle = saver,
        canTalk = settings.voiceButton || settings.wakeWord.isNotEmpty(),
        onTalk = { voice.start(settings.voicePipeline) }, onStop = voice::stop, look = look,
    ) else talking?.let { VoiceOverlay(it, level, onClose = voice::stop) }

    if (dialing) {
        val peers by intercom.peers.collectAsStateWithLifecycle()
        IntercomPicker(
            peers, parsePairs(settings.intercomPairs).keys, canAnnounce = intercom.canTalk(),
            onCall = { dialing = false; intercom.call(it) }, onPair = { dialing = false; intercom.pair(it) },
            onAnnounce = { dialing = false; intercom.announce(it) }, onDismiss = { dialing = false },
        )
    }

    pinFor?.let { action ->
        PinDialog("Enter PIN", onDismiss = { pinFor = null }) { if (it == settings.pin) { pinFor = null; action(); true } else false }
    }

    if (sheet) DashboardSheet(
        lovelace,
        onEditHere = { config?.let { draft = it; original = it }; sheet = false },
        onDismiss = { sheet = false },
    )

    popup?.let { hash ->
        val cards = cfg?.let { popupsOf(it)[hash] }.orEmpty()
        ModalBottomSheet(onDismissRequest = { popup = null }, containerColor = Bg) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                cards.forEach { CardView(it, ctx.copy(editing = false)) }
            }
        }
    }

    moreInfo?.let { id -> MoreInfoSheet(id, states, call, onDismiss = { moreInfo = null }) }

    renaming?.let { (v, s, i) ->
        val card = sectionsOf(draft!!, v)[s][i]
        RenameDialog(cardLabel(card, states), onDone = { draft = Edits.rename(draft!!, v, s, i, it); renaming = null }, onDismiss = { renaming = null })
    }

    addingTo?.let { (v, s) ->
        EntityPicker(states, onPick = { draft = Edits.add(draft!!, v, s, Edits.cardFor(it)); addingTo = null }, onDismiss = { addingTo = null })
    }

    if (conflict) AlertDialog(
        onDismissRequest = { conflict = false },
        title = { Text("Dashboard changed elsewhere") },
        text = { Text("Someone saved this dashboard since you started editing. Reload to see their version (your edits here are discarded).") },
        confirmButton = { TextButton(onClick = { conflict = false; draft = null; scope.launch { lovelace.load() } }) { Text("RELOAD") } },
        dismissButton = { TextButton(onClick = { conflict = false }) { Text("KEEP EDITING") } },
    )

    confirmAct?.let { (text, run) ->
        AlertDialog(
            onDismissRequest = { confirmAct = null },
            title = { Text(text) },
            confirmButton = { TextButton(onClick = { run(); confirmAct = null }) { Text("YES") } },
            dismissButton = { TextButton(onClick = { confirmAct = null }) { Text("CANCEL") } },
        )
    }

    confirmLock?.let { (e, service) ->
        AlertDialog(
            onDismissRequest = { confirmLock = null },
            title = { Text("${service.replaceFirstChar { it.uppercase() }} ${e.name}?") },
            confirmButton = { TextButton(onClick = { ha.callService(e.domain, service, listOf(e.id)); confirmLock = null }) { Text(service.uppercase()) } },
            dismissButton = { TextButton(onClick = { confirmLock = null }) { Text("CANCEL") } },
        )
    }
}

/** One view: badges, then its sections in a staggered grid. */
@Composable
private fun ViewPage(cfg: JSONObject, view: Int, ctx: CardContext, editsFor: (Int, Int) -> SectionEdits?) {
    Box(Modifier.fillMaxSize()) {
        // The view's HA background image, faded to its opacity, under the cards (decoded once, cached).
        viewBackground(viewsOf(cfg).getOrNull(view))?.let { (url, alpha) ->
            rememberImage(url)?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alpha = alpha) }
        }
        val settings = LocalSettings.current
        val gap = if (settings.dashCompact) 8.dp else 16.dp
        LazyVerticalStaggeredGrid(
            columns = settings.dashColumns.let { if (it in 1..4) StaggeredGridCells.Fixed(it) else StaggeredGridCells.Adaptive(300.dp) },
            contentPadding = PaddingValues(if (settings.dashCompact) 10.dp else 20.dp),
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalItemSpacing = gap,
            modifier = Modifier.fillMaxSize(),
        ) {
            item(span = StaggeredGridItemSpan.FullLine) { Badges(badgesOf(cfg, view), ctx) }
            sectionsOf(cfg, view).forEachIndexed { s, cards ->
                item(key = "v$view-s$s") { Section(cards, ctx, editsFor(view, s)) }
            }
        }
    }
}

class SectionEdits(val move: (Int, Int) -> Unit, val remove: (Int) -> Unit, val rename: (Int) -> Unit, val add: () -> Unit)

/** One HA section: cards packed into rows of the 12-column grid. [edit] non-null = edit mode. */
@Composable
private fun Section(cards: List<JSONObject>, ctx: CardContext, edit: SectionEdits?) {
    val shown = if (edit != null) cards else cards.filter { visible(it, ctx.states) && !isPopup(it) }
    val gap = if (LocalSettings.current.dashCompact) 6.dp else 12.dp
    Column(verticalArrangement = Arrangement.spacedBy(gap)) {
        packRows(shown).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                row.forEach { card ->
                    Box(Modifier.weight(widthOf(card).toFloat())) {
                        if (edit == null) CardView(card, ctx) else {
                            val i = cards.indexOf(card)
                            EditFrame({ edit.move(i, -1) }, { edit.move(i, 1) }, { edit.rename(i) }, { edit.remove(i) }) { CardView(card, ctx) }
                        }
                    }
                }
                val used = row.sumOf(::widthOf)
                if (used < 12) Spacer(Modifier.weight((12 - used).toFloat()))
            }
        }
        if (edit != null) OutlinedButton(onClick = edit.add, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Rounded.Add, null)
            Text(" Add card", fontWeight = FontWeight.Medium)
        }
    }
}

/** A finished Assist timer: [message] from HA and a big Stop. Sits above everything, like a call. */
/** HH:mm in the header, updated on the minute. */
@Composable
private fun HeaderClock() {
    val now by produceState(System.currentTimeMillis()) {
        while (true) { value = System.currentTimeMillis(); delay(60_000 - value % 60_000) }
    }
    Text(
        java.text.SimpleDateFormat("HH:mm", java.util.Locale.ITALY).format(java.util.Date(now)),
        color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(horizontal = 12.dp),
    )
}

@Composable
private fun TimerAlert(message: String, onStop: () -> Unit) {
    Box(Modifier.fillMaxSize().background(Color(0xCC000000)).pointerInput(Unit) { detectTapGestures {} }, contentAlignment = Alignment.Center) {
        Column(
            Modifier.padding(24.dp).clip(RoundedCornerShape(28.dp)).background(CardBg).padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Icon(Icons.Rounded.Timer, null, tint = Amber, modifier = Modifier.size(48.dp))
            Text(message, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
            Button(onStop) { Text("STOP", fontSize = 18.sp) }
        }
    }
}

/** HA says "0:10:00 timer finished"; show "10 minute timer finished". Named timers ("Pasta finished") pass through. */
fun timerText(message: String): String {
    val m = Regex("""^(\d+):(\d\d):(\d\d) timer finished$""").find(message) ?: return message
    val (h, min, sec) = m.destructured.toList().map { it.toInt() }
    val parts = listOf(h to "hour", min to "minute", sec to "second").filter { it.first > 0 }.joinToString(" ") { "${it.first} ${it.second}" }
    return "${parts.ifEmpty { "0 second" }} timer finished"
}
