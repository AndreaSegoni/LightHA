package home.kiosk

import android.Manifest
import android.app.TimePickerDialog
import android.text.format.DateFormat
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.TabletAndroid
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.json.JSONArray
import org.json.JSONObject


/**
 * This tablet's private IPv4 addresses for the ESPHome setup text: home network ones, plus a Tailscale one
 * (100.64.0.0/10) labelled as such; "unknown" if it has none. Needs no permission.
 */
private fun siteLocalIp(): String = runCatching {
    java.net.NetworkInterface.getNetworkInterfaces().asSequence().flatMap { it.inetAddresses.asSequence() }
        .filterIsInstance<java.net.Inet4Address>()
        .mapNotNull { a ->
            val b = a.address
            when {
                a.isSiteLocalAddress -> a.hostAddress
                b[0].toInt() and 0xFF == 100 && b[1].toInt() and 0xC0 == 64 -> "${a.hostAddress} (Tailscale)"
                else -> null
            }
        }.joinToString(", ").ifEmpty { null }
}.getOrNull() ?: "unknown"

/** Full-screen on-tablet settings. [onReconnect] restarts the HA connection after URL/token changes. */
@Composable
fun SettingsScreen(settings: Settings, ha: HaClient, lovelace: Lovelace, esp: StateFlow<EspStatus>, espMac: String, onReconnect: () -> Unit, onResetEncryption: () -> Unit, onClose: () -> Unit) {
    val status by ha.status.collectAsStateWithLifecycle()
    val espStatus by esp.collectAsStateWithLifecycle()
    var confirmReset by remember { mutableStateOf(false) }
    val states by ha.states.collectAsStateWithLifecycle()
    val config by lovelace.config.collectAsStateWithLifecycle()
    val dashboard by lovelace.urlPath.collectAsStateWithLifecycle()
    var dashboards by remember { mutableStateOf<List<DashboardInfo>>(emptyList()) }
    var haVersion by remember { mutableStateOf<String?>(null) }
    val me by ha.user.collectAsStateWithLifecycle()
    LaunchedEffect(status, me) { // re-list once we know who's signed in (admin-only dashboards drop out)
        if (status == Status.CONNECTED) {
            dashboards = runCatching { lovelace.dashboards() }.getOrDefault(dashboards)
            haVersion = runCatching { (ha.request("get_config") as JSONObject).optString("version") }.getOrNull()
        }
    }

    // A list of categories, each opening its own page; null = the list. Back returns to the list first.
    var page by rememberSaveable { mutableStateOf<String?>(null) }
    BackHandler(enabled = page != null) { page = null }
    val context = LocalContext.current

    Column(Modifier.fillMaxSize().background(Bg)) {
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { if (page != null) page = null else onClose() }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = Color.White) }
            Text(page ?: "Settings", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        }
        key(page) { // each page opens scrolled to the top
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 40.dp).widthIn(max = 640.dp)) {

            if (page == null) Group("") {
                val homeApp = remember { KioskComponents.isHomeApp(context) }
                val wake = if (settings.wakeWord.startsWith(WakeCatalog.PREFIX)) settings.wakeWordLabel else WAKE_WORDS.firstOrNull { it.first == settings.wakeWord }?.second
                fun hm(m: Int) = "%02d:%02d".format(m / 60, m % 60)
                PageRow(Icons.Rounded.Home, PAGE_HA, statusText(status, haVersion, settings)) { page = PAGE_HA }
                PageRow(
                    Icons.Rounded.Dashboard, PAGE_DASHBOARD,
                    (dashboards.firstOrNull { it.urlPath == dashboard }?.title ?: "Default") + (config?.let { " · ${viewsOf(it).size} views" } ?: ""),
                ) { page = PAGE_DASHBOARD }
                PageRow(
                    Icons.Rounded.Palette, PAGE_APPEARANCE,
                    "${paletteAt(settings.themePalette).name}, ${ACCENTS.getOrElse(settings.themeAccent) { ACCENTS[0] }.first.lowercase()} · " +
                        listOf("Fill", "Circles", "Keypad")[settings.remoteStyle.coerceIn(0, 2)] + " buttons · " +
                        if (settings.dashColumns in 1..4) "${settings.dashColumns} columns" else "Auto columns",
                ) { page = PAGE_APPEARANCE }
                PageRow(
                    Icons.Rounded.LightMode, PAGE_SCREEN,
                    listOfNotNull(
                        if (settings.screensaverMinutes > 0) "Screensaver after ${settings.screensaverMinutes} min" else "No screensaver",
                        "Active ${hm(settings.activeFrom)}–${hm(settings.activeTo)}".takeIf { settings.activeHours },
                    ).joinToString(" · "),
                ) { page = PAGE_SCREEN }
                PageRow(
                    Icons.Rounded.Mic, PAGE_VOICE,
                    listOfNotNull(wake, "Assist button".takeIf { settings.voiceButton }).joinToString(" · ").ifEmpty { "Off" },
                ) { page = PAGE_VOICE }
                PageRow(
                    Icons.Rounded.Call, PAGE_INTERCOM,
                    when {
                        settings.intercomCall && settings.intercomReceive -> "Makes and receives calls"
                        settings.intercomCall -> "Makes calls"
                        settings.intercomReceive -> "Receives calls"
                        else -> "Off"
                    },
                ) { page = PAGE_INTERCOM }
                PageRow(
                    Icons.Rounded.TabletAndroid, PAGE_TABLET,
                    listOfNotNull("Home screen".takeIf { homeApp }, "Sensors on".takeIf { settings.reportSensors }, "PIN on".takeIf { settings.pin.isNotEmpty() })
                        .joinToString(" · ").ifEmpty { "Home screen, sensors, editing, PIN" },
                ) { page = PAGE_TABLET }
                PageRow(Icons.Rounded.Info, PAGE_ABOUT, "LightHA ${BuildConfig.VERSION_NAME}") { page = PAGE_ABOUT }
            }

            if (page == PAGE_HA) Group("") {
                var url by remember { mutableStateOf(settings.haUrl) }
                var token by remember { mutableStateOf(settings.haToken) }
                // Fresh installs default to signing in with an account; tablets already on a token stay on it.
                var useAccount by remember { mutableStateOf(settings.haToken.isEmpty()) }
                val scope = rememberCoroutineScope()
                Text(
                    statusText(status, haVersion, settings),
                    color = if (status == Status.CONNECTED) Color(0xFF81C784) else Color(0xFFE57373), fontSize = 14.sp,
                )
                OutlinedTextField(url, { url = it }, label = { Text("Server URL") }, placeholder = { Text("http://homeassistant.local:8123") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                Choices(listOf(1 to "Account", 0 to "Long-lived token"), if (useAccount) 1 else 0) { useAccount = it == 1 }
                /** Drop the account login (and remove it from the user's HA profile) when switching away from it. */
                suspend fun forgetAccount() {
                    if (settings.haRefresh.isNotEmpty()) HaAuth.revoke(settings.haUrl, settings.haRefresh)
                    settings.haRefresh = ""
                    settings.haUser = ""
                }
                if (useAccount) {
                    if (settings.haRefresh.isNotEmpty() && url.trim() == settings.haUrl && status != Status.AUTH_FAILED) {
                        Text("Signed in as ${settings.haUser}", color = Color.White, fontSize = 15.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Button(onClick = onReconnect) { Text("Reconnect") }
                            OutlinedButton(onClick = { scope.launch { forgetAccount(); onReconnect() } }) { Text("Sign out") }
                        }
                    } else {
                        SignInForm(url.trim()) { refresh, user ->
                            scope.launch {
                                forgetAccount()
                                settings.haUrl = url.trim(); settings.haRefresh = refresh; settings.haUser = user; settings.haToken = ""
                                onReconnect()
                            }
                        }
                    }
                } else {
                    OutlinedTextField(token, { token = it }, label = { Text("Long-lived access token") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        visualTransformation = PasswordVisualTransformation())
                    Text("Profile → Security → Long-lived access tokens in Home Assistant.", color = TextDim, fontSize = 13.sp)
                    Button(
                        enabled = url.isNotBlank() && token.isNotBlank(),
                        onClick = { scope.launch { forgetAccount(); settings.haUrl = url.trim(); settings.haToken = token.trim(); onReconnect() } },
                    ) { Text(if (url == settings.haUrl && token == settings.haToken) "Reconnect" else "Save & reconnect") }
                }
            }

            if (page == PAGE_DASHBOARD && dashboards.isEmpty() && config == null) Group("") {
                Text("Connect to Home Assistant first.", color = TextDim, fontSize = 13.sp)
            }

            if (page == PAGE_DASHBOARD && dashboards.isNotEmpty()) Group("") {
                dashboards.forEach { d ->
                    Row(Modifier.fillMaxWidth().clickable { lovelace.select(d.urlPath) }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(d.title, color = Color.White, fontSize = 16.sp, modifier = Modifier.weight(1f))
                        if (d.urlPath == dashboard) Icon(Icons.Rounded.Check, null, tint = Amber)
                    }
                }
            }

            if (page == PAGE_DASHBOARD) config?.let { cfg ->
                Group("Views") {
                    Text("Switched-off views don't get a tab, but cards can still open them.", color = TextDim, fontSize = 13.sp)
                    viewsOf(cfg).forEachIndexed { i, v ->
                        if (!viewVisible(v, me?.id)) return@forEachIndexed // HA hides it from this user
                        val key = viewKey(v, i)
                        Toggle(viewTitle(v, i) + if (v.optBoolean("subview")) " (subview)" else "", !settings.isViewHidden(dashboard, key)) {
                            settings.setViewHidden(dashboard, key, !it)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("Return to the first view after no touches for", color = Color.White, fontSize = 15.sp)
                    Choices(listOf(0 to "Never", 1 to "1 min", 2 to "2 min", 5 to "5 min", 10 to "10 min", 30 to "30 min"), settings.returnHomeMinutes) {
                        settings.returnHomeMinutes = it
                    }
                }
            }

            if (page == PAGE_SCREEN) Group("") {
                Toggle("Keep screen on", settings.keepScreenOn) { settings.keepScreenOn = it }
                Toggle("Fullscreen (hide status and navigation bars)", settings.fullscreen) { settings.fullscreen = it }
                Toggle("Use system brightness", settings.brightness < 0) { settings.brightness = if (it) -1f else 0.8f }
                if (settings.brightness >= 0) {
                    Slider(
                        settings.brightness, { settings.brightness = it }, valueRange = 0.05f..1f,
                        colors = SliderDefaults.colors(thumbColor = Amber, activeTrackColor = Amber, inactiveTrackColor = Chip),
                    )
                }
            }

            if (page == PAGE_SCREEN) Group("Screensaver") {
                Text("Screensaver after no touches for", color = Color.White, fontSize = 15.sp)
                Choices(listOf(0 to "Never", 1 to "1 min", 2 to "2 min", 5 to "5 min", 10 to "10 min", 30 to "30 min"), settings.screensaverMinutes) {
                    settings.screensaverMinutes = it
                }
                if (settings.screensaverMinutes > 0) {
                    Text("Screensaver shows", color = Color.White, fontSize = 15.sp)
                    Choices(listOf(0 to "Clock", 1 to "Clock and weather", 2 to "Web page"), settings.screensaverStyle) {
                        // Photos are lost at the clock's dim default.
                        if (it == 2 && settings.screensaverBrightness < 0.3f) settings.screensaverBrightness = 0.6f
                        settings.screensaverStyle = it
                    }
                    if (settings.screensaverStyle == 1) {
                        var pickingWeather by remember { mutableStateOf(false) }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(states[settings.screensaverWeather]?.name ?: "First weather entity", color = TextDim, fontSize = 13.sp, modifier = Modifier.weight(1f))
                            OutlinedButton(onClick = { pickingWeather = true }) { Text("Choose") }
                        }
                        if (pickingWeather) EntityPicker(
                            states.filterValues { it.domain == "weather" },
                            onPick = { settings.screensaverWeather = it; pickingWeather = false }, onDismiss = { pickingWeather = false },
                        )
                    }
                    if (settings.screensaverStyle == 2) {
                        OutlinedTextField(settings.screensaverUrl, { settings.screensaverUrl = it.trim() }, label = { Text("Page URL") },
                            placeholder = { Text("http://photo-frame.local:8080") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                        Text("Any web page, like ImmichFrame or another photo frame. A tap still wakes the dashboard.", color = TextDim, fontSize = 13.sp)
                    }
                    Text("Screensaver brightness", color = Color.White, fontSize = 15.sp)
                    Slider(
                        settings.screensaverBrightness, { settings.screensaverBrightness = it }, valueRange = 0.01f..1f,
                        colors = SliderDefaults.colors(thumbColor = Amber, activeTrackColor = Amber, inactiveTrackColor = Chip),
                    )
                }
            }

            if (page == PAGE_SCREEN) Group("Wake and sleep") {
                var picking by remember { mutableStateOf(false) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Screen follows an entity", color = Color.White, fontSize = 15.sp)
                        Text(states[settings.wakeEntity]?.name ?: "Off", color = TextDim, fontSize = 13.sp)
                    }
                    if (settings.wakeEntity.isNotEmpty()) TextButton(onClick = { settings.wakeEntity = "" }) { Text("CLEAR") }
                    OutlinedButton(onClick = { picking = true }) { Text("Choose") }
                }
                if (picking) EntityPicker(
                    states,
                    onPick = { settings.wakeEntity = it; picking = false }, onDismiss = { picking = false },
                )
                Text("Wakes when it turns on (motion, a room's lights, someone home) and sleeps when it turns off, unless the screen was touched in the last minute.", color = TextDim, fontSize = 13.sp)
                Toggle("Active hours", settings.activeHours) { settings.activeHours = it }
                if (settings.activeHours) {
                    TimeRow("Screen on from", settings.activeFrom) { settings.activeFrom = it }
                    TimeRow("Until", settings.activeTo) { settings.activeTo = it }
                    Text(
                        "Outside these hours the screen sleeps, and only the wake word, intercom calls and finished timers wake it. Motion and the followed entity don't. It sleeps again after a minute without touches.",
                        color = TextDim, fontSize = 13.sp,
                    )
                }
                var admin by remember { mutableStateOf(ScreenOff.allowed(context)) }
                val askAdmin = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { admin = ScreenOff.allowed(context) }
                Toggle("Allow turning the screen off", admin) { on ->
                    if (on) askAdmin.launch(ScreenOff.ask(context)) else { ScreenOff.remove(context); admin = false; settings.sleepAction = 0 }
                }
                Text(
                    "Makes LightHA a device admin, used only to switch the screen off. Android asks you to turn this off before uninstalling.",
                    color = TextDim, fontSize = 13.sp,
                )
                if (admin) {
                    Text("When the screen sleeps", color = Color.White, fontSize = 15.sp)
                    Choices(listOf(0 to "Screensaver", 1 to "Screen off"), settings.sleepAction) { settings.sleepAction = it }
                    Text("Per il timer di inattività, l'entità seguita e fuori dall'orario attivo. Con Screen off lo schermo si spegne davvero; si riaccende col tasto di accensione, con command_screen_on o quando l'entità seguita si accende.", color = TextDim, fontSize = 13.sp)
                }
                val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { settings.cameraMotion = it }
                Toggle("Wake on camera motion", settings.cameraMotion) { on ->
                    val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                    if (on && !granted) askCamera.launch(Manifest.permission.CAMERA) else settings.cameraMotion = on
                }
                if (settings.cameraMotion) {
                    Text("Sensitivity", color = Color.White, fontSize = 15.sp)
                    Choices(listOf(15 to "Low", 6 to "Medium", 2 to "High"), settings.motionSensitivity) { settings.motionSensitivity = it }
                    @Suppress("DEPRECATION") val cameras = remember { runCatching { android.hardware.Camera.getNumberOfCameras() }.getOrDefault(0) }
                    if (cameras > 1) {
                        Text("Camera", color = Color.White, fontSize = 15.sp)
                        Choices(listOf(1 to "Front", 0 to "Back"), settings.motionCamera) { settings.motionCamera = it }
                    }
                    Text(
                        "Compares tiny grayscale snapshots once a second. Nothing is saved or sent. Reported to Home Assistant when Report this tablet to Home Assistant is on (This tablet).",
                        color = TextDim, fontSize = 13.sp,
                    )
                }
            }

            if (page == PAGE_TABLET) Group("") {
                var home by remember { mutableStateOf(KioskComponents.isHomeApp(context)) }
                var boot by remember { mutableStateOf(KioskComponents.startsOnBoot(context)) }
                Toggle("Use as home screen", home) { KioskComponents.setHomeApp(context, it); home = it }
                Text(
                    if (home) "Pick LightHA in the list that opens, then Home and reboots land on the dashboard. Turn this off and pick your old launcher to leave."
                    else "Makes the Home button and reboots open the dashboard.",
                    color = TextDim, fontSize = 13.sp,
                )
                Toggle("Start after reboot", boot) { KioskComponents.setStartOnBoot(context, it); boot = it }
            }

            if (page == PAGE_TABLET) Group("Updates") {
                Toggle("Update LightHA by itself", settings.selfUpdate) { settings.selfUpdate = it }
                var owner by remember { mutableStateOf(Updater.silent(context)) }
                // Set with adb (dpm set-device-owner); this is the only way back out short of a factory reset.
                if (owner) Toggle("Install without asking (device owner)", true) { Updater.releaseOwner(context); owner = Updater.silent(context) }
                Text(
                    if (owner) "Checks GitHub every 6 hours and installs new releases without asking (LightHA is device owner). Home Assistant can also start a check with command_update."
                    else "Home Assistant can start a check with command_update; Android asks before installing. For tablets too old for Obtainium.",
                    color = TextDim, fontSize = 13.sp,
                )
                var checking by remember { mutableStateOf(false) }
                var checkResult by remember { mutableStateOf("") }
                val checkScope = rememberCoroutineScope()
                OutlinedButton(
                    enabled = !checking,
                    onClick = {
                        checking = true; checkResult = "Checking..."
                        checkScope.launch {
                            checkResult = runCatching { Updater.update(context) }.getOrElse { "failed: ${it.message ?: it}" }
                            checking = false
                        }
                    },
                ) { Text(if (checking) "Checking..." else "Check for updates now") }
                if (checkResult.isNotEmpty()) Text(checkResult, color = TextDim, fontSize = 13.sp)
            }

            if (page == PAGE_TABLET) Group("Sensors") {
                Toggle("Report this tablet to Home Assistant", settings.reportSensors) { settings.reportSensors = it }
                Text(
                    "Adds a ${Build.MODEL} device in Home Assistant with battery, charger, screen, volume, Wi-Fi signal, light level, current view, app memory and start time, plus camera motion when that's on. Home Assistant can also wake the screen or turn it off, start the screensaver, set brightness and volume, open a view or an app and reload. Works with any account.",
                    color = TextDim, fontSize = 13.sp,
                )
                if (settings.reportSensors) {
                    Text("Sensors to report", color = Color.White, fontSize = 15.sp)
                    REPORTABLE_SENSORS.chunked(2).forEach { pair ->
                        Row(Modifier.fillMaxWidth()) {
                            pair.forEach { (id, name) ->
                                val allowed = settings.allowsSensor(id)
                                Row(
                                    Modifier.weight(1f).clickable {
                                        val ids = settings.reportedSensors.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                                        settings.reportedSensors = REPORTABLE_SENSORS.map { it.first }
                                            .filter { if (it == id) !allowed else it in ids }.joinToString(",")
                                    },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(allowed, null, colors = CheckboxDefaults.colors(checkedColor = Amber, checkmarkColor = CardBg, uncheckedColor = TextDim))
                                    Column(Modifier.padding(start = 8.dp)) {
                                        Text(name, color = Color.White, fontSize = 14.sp)
                                        Text(id, color = TextDim, fontSize = 11.sp)
                                    }
                                }
                            }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }

            if (page == PAGE_TABLET) Group("Notifiche e comandi da Home Assistant") {
                Toggle("Mostra le notifiche a schermo", settings.showNotifications) { settings.showNotifications = it }
                Text(
                    "Con i sensori attivi, notify.mobile_app_<tablet> mostra il messaggio in alto (title, message; data.duration in secondi, 0 = finché non lo tocchi) e accende lo schermo. " +
                        "message: command_camera con data.command: camera.esterna apre la telecamera a tutto schermo (data.duration, default 60 s); command_camera_close la chiude; clear_notification toglie il messaggio.",
                    color = TextDim, fontSize = 13.sp,
                )
            }

            if (page == PAGE_VOICE) Group("") {
                val context = LocalContext.current
                val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { settings.voiceButton = it; if (it) settings.micBroken = false }
                Toggle("Assist button (push to talk)", settings.voiceButton) { on ->
                    val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    if (on && !granted) askMic.launch(Manifest.permission.RECORD_AUDIO) else { settings.voiceButton = on; if (on) settings.micBroken = false }
                }
                var pendingWake by remember { mutableStateOf("" to "") }
                val askMicWake = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
                    if (it) { settings.wakeWord = pendingWake.first; settings.wakeWordLabel = pendingWake.second; settings.micBroken = false }
                }
                fun setWake(id: String, label: String) {
                    val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    if (id.isNotEmpty() && !granted) { pendingWake = id to label; askMicWake.launch(Manifest.permission.RECORD_AUDIO) }
                    else { settings.wakeWord = id; settings.wakeWordLabel = label; if (id.isNotEmpty()) settings.micBroken = false }
                }
                var browsing by remember { mutableStateOf(false) }
                val downloaded = settings.wakeWord.startsWith(WakeCatalog.PREFIX)
                Text("Wake word", color = Color.White, fontSize = 15.sp)
                Choices(
                    listOf(-1 to "Off") + WAKE_WORDS.mapIndexed { i, w -> i to w.second } +
                        (if (downloaded) listOf(100 to settings.wakeWordLabel) else emptyList()) + (101 to "More…"),
                    if (downloaded) 100 else WAKE_WORDS.indexOfFirst { it.first == settings.wakeWord },
                ) { i ->
                    when (i) {
                        100 -> {}
                        101 -> browsing = true
                        else -> setWake(WAKE_WORDS.getOrNull(i)?.first.orEmpty(), "")
                    }
                }
                if (browsing) WakeWordBrowser(onPick = { w -> browsing = false; setWake(WakeCatalog.PREFIX + w.slug, w.label) }, onDismiss = { browsing = false })
                val wakeProblem by wakeError.collectAsStateWithLifecycle()
                (if (settings.micBroken) Voice.MIC_BROKEN else wakeProblem.takeIf { settings.wakeWord.isNotEmpty() })
                    ?.let { Text(it, color = Color(0xFFE57373), fontSize = 13.sp) }
                if (settings.wakeWord.isNotEmpty()) {
                    Text("Wake word sensitivity", color = Color.White, fontSize = 15.sp)
                    Choices(listOf(1 to "Low", 0 to "Medium", -1 to "High"), settings.wakeSensitivity) { settings.wakeSensitivity = it }
                    Text("Listens on the tablet itself. No audio leaves it until the wake word is heard. The mic in the header turns amber while it's listening. Try Low if a TV sets it off.", color = TextDim, fontSize = 13.sp)
                }
                if (settings.voiceButton || settings.wakeWord.isNotEmpty()) {
                    var pipelines by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
                    var preferred by remember { mutableStateOf("") }
                    var satSelect by remember { mutableStateOf<String?>(null) } // set once HA has added the satellite
                    var syncFailed by remember { mutableStateOf(false) }
                    val pipelineScope = rememberCoroutineScope()
                    LaunchedEffect(status, settings.espSatellite) {
                        if (status != Status.CONNECTED) return@LaunchedEffect
                        runCatching { ha.request("assist_pipeline/pipeline/list") as JSONObject }.onSuccess { r ->
                            val arr = r.getJSONArray("pipelines")
                            pipelines = (0 until arr.length()).map { arr.getJSONObject(it).let { p -> p.getString("id") to p.optString("name") } }
                            preferred = pipelines.firstOrNull { it.first == r.optString("preferred_pipeline") }?.second.orEmpty()
                        }
                        satSelect = if (!settings.espSatellite) null
                            else runCatching { espPipelineSelect(ha.request("config/entity_registry/list") as JSONArray, espMac) }.getOrNull()
                    }
                    // In satellite mode HA's select is what's used, so show its choice (it holds pipeline names).
                    val haChoice = satSelect?.let { states[it]?.state }
                    Text("Pipeline", color = Color.White, fontSize = 15.sp)
                    Choices(
                        listOf(-1 to if (preferred.isEmpty()) "Default" else "Default ($preferred)") + pipelines.mapIndexed { i, p -> i to p.second },
                        if (haChoice != null) pipelines.indexOfFirst { it.second == haChoice } else pipelines.indexOfFirst { it.first == settings.voicePipeline },
                    ) { i ->
                        val p = pipelines.getOrNull(i)
                        settings.voicePipeline = p?.first.orEmpty()
                        satSelect?.let { id ->
                            pipelineScope.launch {
                                syncFailed = runCatching {
                                    ha.request("call_service") {
                                        put("domain", "select"); put("service", "select_option")
                                        put("target", JSONObject().put("entity_id", id))
                                        put("service_data", JSONObject().put("option", p?.second ?: "preferred"))
                                    }
                                }.isFailure
                            }
                        }
                    }
                    Text("Say the wake word or tap the mic in the header, then talk. Home Assistant hears when you stop. Set up pipelines under Settings > Voice assistants in Home Assistant.", color = TextDim, fontSize = 13.sp)
                    if (settings.espSatellite && (satSelect == null || syncFailed)) Text(
                        if (syncFailed) "Couldn't change the satellite's assistant in Home Assistant. Pick it on the tablet's device page there."
                        else "In satellite mode the assistant is set on the tablet's device page in Home Assistant. Once Home Assistant has added the tablet, picking one here sets it there.",
                        color = Color(0xFFE57373), fontSize = 13.sp,
                    )
                }
            }

            if (page == PAGE_VOICE && (settings.voiceButton || settings.wakeWord.isNotEmpty())) Group("While you talk") {
                Toggle("Change when listening stops", settings.finishedSpeakingOn) { settings.finishedSpeakingOn = it }
                if (settings.finishedSpeakingOn) {
                    Choices(listOf(1 to "Relaxed", 0 to "Regular", -1 to "Aggressive"), settings.finishedSpeaking) { settings.finishedSpeaking = it }
                    Text("Relaxed waits longer for you to finish, so you can pause mid-sentence. Regular is Home Assistant's own timing, as before. Aggressive answers sooner but may cut you off.", color = TextDim, fontSize = 13.sp)
                    if (settings.finishedSpeaking != 0) Text("With Home Assistant's Next-generation voice (Labs), choose Regular so Home Assistant's improved detection is used.", color = TextDim, fontSize = 13.sp)
                }
                Toggle("Ignore distant voices", settings.ignoreDistantVoices) { settings.ignoreDistantVoices = it }
                if (settings.ignoreDistantVoices) Text("Mutes voices much quieter than yours, like other people talking across the room. Speak up and stay closer to the tablet than they are.", color = TextDim, fontSize = 13.sp)
                Toggle("Noise suppression", settings.noiseSuppression != 0) { settings.noiseSuppression = if (it) 2 else 0 }
                if (settings.noiseSuppression != 0) {
                    Choices(listOf(1 to "Low", 2 to "Medium", 3 to "High", 4 to "Max"), settings.noiseSuppression) { settings.noiseSuppression = it }
                    Text("Home Assistant filters steady noise like fans and hum. It doesn't remove voices. Turn it down if commands are misheard.", color = TextDim, fontSize = 13.sp)
                }
                Toggle("Quiet other audio while talking", settings.duckOtherAudio) { settings.duckOtherAudio = it }
                Text("Pauses music and videos on this tablet while it listens, and lowers them while it answers.", color = TextDim, fontSize = 13.sp)
            }

            if (page == PAGE_VOICE) Group("Replies") {
                Toggle("Start spoken replies immediately", settings.streamReplies) { settings.streamReplies = it }
                Text("Turn off if replies sound choppy or don't play.", color = TextDim, fontSize = 13.sp)
                Toggle("Show running timers", settings.showTimers) { settings.showTimers = it }
                Text("Timers set by voice on this tablet count down in the header. Needs Report this tablet to Home Assistant on (This tablet).", color = TextDim, fontSize = 13.sp)
            }

            if (page == PAGE_VOICE && (settings.voiceButton || settings.wakeWord.isNotEmpty())) Group("Conversation") {
                Toggle("Show replies as they're written", settings.liveReplyText) { settings.liveReplyText = it }
                Text("AI assistants' answers appear word by word instead of all at once.", color = TextDim, fontSize = 13.sp)
                Toggle("Speak long answers sooner", settings.speakEarly) { settings.speakEarly = it }
                Text("Starts talking while a long AI answer is still being written. Turn off if replies sound choppy.", color = TextDim, fontSize = 13.sp)
                Toggle("Listen for follow-up answers", settings.followUps) { settings.followUps = it }
                Text("When Home Assistant asks you something back, the tablet listens again without the wake word.", color = TextDim, fontSize = 13.sp)
                Toggle("Only one tablet answers", settings.oneTabletAnswers) { settings.oneTabletAnswers = it }
                Text("If several tablets hear the wake word, only the first one responds.", color = TextDim, fontSize = 13.sp)
                Toggle("Say \"stop\" to cut off a reply or a ringing timer", settings.stopWord) { settings.stopWord = it }
                Text("Listens for the word stop only while the tablet is talking or a timer is ringing, as the Voice Preview Edition does.", color = TextDim, fontSize = 13.sp)
                if (settings.wakeWord.isNotEmpty()) {
                    Toggle("Interrupt replies with the wake word", settings.wakeInterrupts) { settings.wakeInterrupts = it }
                    Text("Say the wake word while the tablet is talking to cut it off and ask something new. Turn off if the tablet's own voice sets it off.", color = TextDim, fontSize = 13.sp)
                }
                if (settings.wakeWord.isNotEmpty()) {
                    Toggle("Talk right after the wake word", settings.quickStart) { settings.quickStart = it }
                    Text("No chime: start your command straight after the wake word, in one breath.", color = TextDim, fontSize = 13.sp)
                }
                Toggle("Let Home Assistant pause the wake word", settings.remoteWakeControl) { settings.remoteWakeControl = it }
                Text("Automations can send command_wake_word_detection with turn_off or turn_on, like the Companion app.", color = TextDim, fontSize = 13.sp)
                if (settings.wakePaused) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Paused by Home Assistant", color = Amber, fontSize = 15.sp, modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = { settings.wakePaused = false }) { Text("Resume") }
                }
                Toggle("Wake the screen for spoken messages", settings.announceWakesScreen) { settings.announceWakesScreen = it }
                Text("Messages sent to this tablet with the TTS notify action turn the screen on before they're spoken.", color = TextDim, fontSize = 13.sp)
            }

            if (page == PAGE_VOICE && (settings.voiceButton || settings.wakeWord.isNotEmpty())) Group("Voice satellite (experimental)") {
                Toggle("Act as an ESPHome voice satellite", settings.espSatellite) { settings.espSatellite = it }
                Text("Home Assistant adds this tablet as an ESPHome voice device, the same kind as the Voice Preview Edition. Voice then goes through that device.", color = TextDim, fontSize = 13.sp)
                if (settings.espSatellite) {
                    Toggle("Keep connected in the background", settings.espKeepConnected) { settings.espKeepConnected = it }
                    Text("Stays connected to Home Assistant while another app is in front, with a notification in the status bar. Uses a little more battery.", color = TextDim, fontSize = 13.sp)
                    Toggle("Let Home Assistant double-check the wake word", settings.espWakeVerify) { settings.espWakeVerify = it }
                    Text("Sends the second before the wake word to Home Assistant so it can confirm it. Needs Next-generation voice (Labs) and a wake word it supports; otherwise nothing changes.", color = TextDim, fontSize = 13.sp)
                    Toggle("Show a mute switch in Home Assistant", settings.espMuteSwitch) { settings.espMuteSwitch = it }
                    Text("Adds a Mute switch to the tablet's device page. While it's on, the wake word is paused, like the switch on the Voice Preview Edition.", color = TextDim, fontSize = 13.sp)
                    Toggle("Play media from Home Assistant", settings.espMediaPlayer) { settings.espMediaPlayer = it }
                    Text("Adds a media player for this tablet in Home Assistant, so automations, text-to-speech and Music Assistant can play on it.", color = TextDim, fontSize = 13.sp)
                    Text(when (val s = espStatus) {
                        EspStatus.Off, EspStatus.Waiting -> "Waiting for Home Assistant"
                        is EspStatus.Connected -> "Connected to Home Assistant"
                        is EspStatus.Failed -> s.reason
                    }, color = Amber, fontSize = 15.sp)
                    val encrypted = settings.espNoiseKey.isNotEmpty()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (encrypted) "Encrypted" else "Not encrypted yet (Home Assistant sets this up automatically)", color = if (encrypted) Amber else TextDim, fontSize = 15.sp, modifier = Modifier.weight(1f))
                        if (encrypted) OutlinedButton(onClick = { confirmReset = true }) { Text("Reset encryption") }
                    }
                    val ip = remember { siteLocalIp() }
                    Text("In Home Assistant, the tablet should appear under Settings > Devices & services as \"Discovered\": click Add. If it doesn't, add the ESPHome integration yourself with Host: $ip and port 6053. Encryption is set up automatically.", color = TextDim, fontSize = 13.sp)
                    Text("The Pipeline setting above also sets this tablet's assistant on its device page in Home Assistant.", color = TextDim, fontSize = 13.sp)
                }
            }
            if (confirmReset) AlertDialog(
                onDismissRequest = { confirmReset = false },
                title = { Text("Reset encryption?") },
                text = { Text("Home Assistant will need to re-confirm this tablet. Only do this if you removed it from Home Assistant or it can't connect.") },
                confirmButton = { TextButton(onClick = { confirmReset = false; onResetEncryption() }) { Text("Reset") } },
                dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Cancel") } },
            )

            if (page == PAGE_VOICE && (settings.voiceButton || settings.wakeWord.isNotEmpty())) Group("Assistant character") {
                Toggle("Show an assistant character", settings.assistantCharacter) { settings.assistantCharacter = it }
                Text("A small animated helper pops up in a corner with the conversation, instead of the bubble at the bottom.", color = TextDim, fontSize = 13.sp)
                if (settings.assistantCharacter) {
                    Choices(listOf(ASSISTANT_ROBOT to "Robot", ASSISTANT_DRONE to "Drone", ASSISTANT_ORB to "Orb"), settings.assistantStyle) { settings.assistantStyle = it }
                    AssistantCustomize(settings)
                    Choices(listOf(0 to "Corner", 1 to "In the bottom bubble"), settings.assistantPlacement) { settings.assistantPlacement = it }
                    Text("Corner: it pops up beside the dashboard with its own speech bubble. In the bottom bubble: it takes the place of the colour bar under the reply.", color = TextDim, fontSize = 13.sp)
                    if (settings.assistantPlacement == 0) Choices(listOf(0 to "Bottom right", 1 to "Bottom left"), settings.assistantCorner) { settings.assistantCorner = it }
                    Choices(listOf(0 to "Small", 1 to "Medium", 2 to "Large"), settings.assistantSize) { settings.assistantSize = it }
                    if (settings.assistantPlacement == 0) {
                        Toggle("Keep it on screen", settings.assistantShowIdle) { settings.assistantShowIdle = it }
                        Text("Stays in its corner between conversations. Tap it to talk.", color = TextDim, fontSize = 13.sp)
                    }
                }
            }

            if (page == PAGE_INTERCOM) Group("") {
                val context = LocalContext.current
                // Calls work without the mic too (listen only), so a refusal still turns the switch on.
                var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
                val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { pending?.invoke(); pending = null }
                fun withMic(set: () -> Unit) {
                    val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    if (granted) set() else { pending = set; askMic.launch(Manifest.permission.RECORD_AUDIO) }
                }
                Toggle("Make calls", settings.intercomCall) { on -> if (on) withMic { settings.intercomCall = true } else settings.intercomCall = false }
                Toggle("Receive calls", settings.intercomReceive) { on -> if (on) withMic { settings.intercomReceive = true } else settings.intercomReceive = false }
                if (settings.intercomReceive) {
                    Toggle("Hear announcements", settings.intercomAnnouncements) { settings.intercomAnnouncements = it }
                    Toggle("Answer automatically", settings.intercomAutoAnswer) { settings.intercomAutoAnswer = it }
                    if (settings.intercomAutoAnswer) Text(
                        "Chimes, counts down 3 seconds with Decline on screen, then the caller is heard. Nothing is sent from here until the talk button is held.",
                        color = TextDim, fontSize = 13.sp,
                    )
                    Text("Do not disturb", color = Color.White, fontSize = 15.sp)
                    Choices(listOf(0 to "Off", 1 to "On", 2 to "Scheduled"), settings.intercomDnd) { settings.intercomDnd = it }
                    if (settings.intercomDnd == 2) {
                        HourStepper("From", settings.intercomDndFrom) { settings.intercomDndFrom = it }
                        HourStepper("Until", settings.intercomDndTo) { settings.intercomDndTo = it }
                    }
                }
                if (settings.intercomCall || settings.intercomReceive) {
                    OutlinedTextField(
                        settings.intercomName, { settings.intercomName = it.take(40) }, label = { Text("This tablet's name") },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                }
                val pairs = parsePairs(settings.intercomPairs)
                if (pairs.isNotEmpty()) {
                    Text("Paired tablets", color = Color.White, fontSize = 15.sp)
                    pairs.values.sortedBy { it.name }.forEach { p ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(p.name, color = Color.White, fontSize = 15.sp, modifier = Modifier.weight(1f))
                            TextButton(onClick = {
                                settings.intercomPairs = org.json.JSONObject(settings.intercomPairs).apply { remove(p.id) }.toString()
                            }) { Text("REMOVE") }
                        }
                    }
                }
                Text(
                    "Make calls puts a call button in the header. It lists every tablet with Receive calls on, but only paired ones can be called: " +
                        "tap Pair, then accept on the other tablet once both screens show the same code. Receive calls makes this tablet ring when " +
                        "a paired tablet calls. With it off nobody can call this tablet. Hold the button to talk. Calls go straight between tablets " +
                        "on your network, encrypted, and the wake word pauses during a call.",
                    color = TextDim, fontSize = 13.sp,
                )
                if (settings.intercomCall || settings.intercomReceive) Text(
                    "Home Assistant can place and end calls and set Do not disturb through notify.mobile_app_${Build.MODEL.lowercase().replace(Regex("[^a-z0-9]+"), "_")} " +
                        "with message intercom_call (data: kiosk: <name>), intercom_hangup, intercom_answer, intercom_decline, intercom_dnd_on or intercom_dnd_off. " +
                        "Needs Report this tablet to Home Assistant on.",
                    color = TextDim, fontSize = 13.sp,
                )
            }

            if (page == PAGE_APPEARANCE) Group("Theme") {
                Text("Background", color = Color.White, fontSize = 15.sp)
                Choices(PALETTES.mapIndexed { i, p -> i to p.name }, settings.themePalette) { settings.themePalette = it }
                Text("Accent", color = Color.White, fontSize = 15.sp)
                Swatches(ACCENTS.map { it.second }, settings.themeAccent) { settings.themeAccent = it }
                Text(
                    "Graphite and Amber are the original look. Black suits screens that glow in a dark room. Changes show right away.",
                    color = TextDim, fontSize = 13.sp,
                )
            }

            if (page == PAGE_APPEARANCE) Group("Pulsanti") {
                Text("Icona", color = Color.White, fontSize = 15.sp)
                Choices(listOf(ICON_CIRCLE to "Cerchio", ICON_SQUARE to "Quadrato", ICON_PLAIN to "Solo icona", ICON_NONE to "Nessuna"), settings.iconStyle) { settings.iconStyle = it }
                Text("Altezza righe", color = Color.White, fontSize = 15.sp)
                Choices(listOf(0 to "Compatta", 1 to "Normale", 2 to "Grande"), settings.rowHeight) { settings.rowHeight = it }
                Toggle("Colora le righe accese", settings.activeRowTint) { settings.activeRowTint = it }
                Toggle("Interruttore a destra di luci e prese", settings.rowSwitch) { settings.rowSwitch = it }
                Toggle("Slider posizione nelle tapparelle", settings.coverSlider) { settings.coverSlider = it }
                Text("Vale per tutte le righe delle entità e per le card mushroom. Le modifiche si vedono subito.", color = TextDim, fontSize = 13.sp)
            }

            if (page == PAGE_APPEARANCE) Group("Interfaccia") {
                Text("Dimensione testo", color = Color.White, fontSize = 15.sp)
                Choices(FONT_SCALES.mapIndexed { i, f -> i to f.first }, settings.fontScale) { settings.fontScale = it }
                Text("Angoli delle card", color = Color.White, fontSize = 15.sp)
                Choices(CARD_RADII.mapIndexed { i, r -> i to r.first }, settings.cardRadius) { settings.cardRadius = it }
                Toggle("Bordo attorno alle card", settings.cardBorder) { settings.cardBorder = it }
                Toggle("Orologio nella barra in alto", settings.headerClock) { settings.headerClock = it }
                Toggle("Nascondi le schede delle viste", settings.hideTabs) { settings.hideTabs = it }
                Toggle("Nascondi la matita di modifica", settings.hideEditButton) { settings.hideEditButton = it }
            }

            if (page == PAGE_APPEARANCE) Group("Telecamere") {
                Text("Video", color = Color.White, fontSize = 15.sp)
                Choices(listOf(0 to "Solo foto", 1 to "Live dove camera_view: live", 2 to "Sempre live"), settings.cameraLive) { settings.cameraLive = it }
                Text("Fotogrammi al secondo nelle card", color = Color.White, fontSize = 15.sp)
                Choices(listOf(2 to "2", 5 to "5", 10 to "10", 0 to "Max"), settings.cameraLiveFps) { settings.cameraLiveFps = it }
                Text(
                    "Il live usa lo stream MJPEG di Home Assistant: nessuna configurazione in più. Tenendo premuta una telecamera si apre a tutto schermo a piena velocità. " +
                        "Sui tablet lenti tieni 2–5 fps nelle card. Il video si ferma quando l'app non è in primo piano.",
                    color = TextDim, fontSize = 13.sp,
                )
            }

            if (page == PAGE_APPEARANCE) Group("Remote buttons") {
                Text("Style", color = Color.White, fontSize = 15.sp)
                Choices(listOf(REMOTE_FILL to "Fill the row", REMOTE_CIRCLES to "Circles", REMOTE_KEYPAD to "Keypad"), settings.remoteStyle) { settings.remoteStyle = it }
                Text("Size", color = Color.White, fontSize = 15.sp)
                Choices(listOf(0 to "Small", 1 to "Medium", 2 to "Large"), settings.remoteSize) { settings.remoteSize = it }
                Text(
                    when (settings.remoteStyle) {
                        REMOTE_CIRCLES -> "Round buttons spread across each row. Small is the original look."
                        REMOTE_KEYPAD -> "Square keys edge to edge with tight gaps, like a physical remote."
                        else -> "Buttons stretch to share each row's width."
                    } + " Applies to universal-remote-card remotes on this tablet only.",
                    color = TextDim, fontSize = 13.sp,
                )
            }

            if (page == PAGE_APPEARANCE) Group("Dashboard layout") {
                Text("Columns", color = Color.White, fontSize = 15.sp)
                Choices(listOf(0 to "Auto", 1 to "1", 2 to "2", 3 to "3", 4 to "4"), settings.dashColumns) { settings.dashColumns = it }
                Toggle("Compact spacing", settings.dashCompact) { settings.dashCompact = it }
                Text(
                    "Auto fits as many columns as the screen has room for. A set number stretches each dashboard section to fill its share " +
                        "of the width. Only changes this tablet; the dashboard in Home Assistant stays the same.",
                    color = TextDim, fontSize = 13.sp,
                )
            }

            if (page == PAGE_TABLET) Group("Editing & security") {
                Toggle("Allow editing dashboards on this tablet", settings.allowTabletEditing) { settings.allowTabletEditing = it }
                var settingPin by remember { mutableStateOf(false) }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("PIN for settings and editing", color = Color.White, fontSize = 15.sp)
                        Text(if (settings.pin.isEmpty()) "Off" else "On", color = TextDim, fontSize = 13.sp)
                    }
                    if (settings.pin.isEmpty()) OutlinedButton(onClick = { settingPin = true }) { Text("Set PIN") }
                    else OutlinedButton(onClick = { settings.pin = "" }) { Text("Remove") }
                }
                if (settingPin) PinDialog(title = "Choose a PIN", onDismiss = { settingPin = false }) { settings.pin = it; settingPin = false; true }
            }

            if (page == PAGE_ABOUT) Group("") {
                Text("LightHA ${BuildConfig.VERSION_NAME}", color = Color.White, fontSize = 15.sp)
                Text("github.com/TheDevRo/LightHA", color = TextDim, fontSize = 13.sp)
            }
        }
        }
    }
}

private const val PAGE_HA = "Home Assistant"
private const val PAGE_DASHBOARD = "Dashboard"
private const val PAGE_APPEARANCE = "Appearance"
private const val PAGE_SCREEN = "Screen"
private const val PAGE_VOICE = "Voice"
private const val PAGE_INTERCOM = "Intercom"
private const val PAGE_TABLET = "This tablet"
private const val PAGE_ABOUT = "About"

private fun statusText(status: Status, haVersion: String?, settings: Settings) = when (status) {
    Status.CONNECTED -> "Connected" + (haVersion?.let { " · HA $it" } ?: "")
    Status.CONNECTING -> "Connecting…"
    Status.AUTH_FAILED -> if (settings.haRefresh.isNotEmpty()) "Signed out in Home Assistant. Sign in again." else "Token rejected"
    Status.NOT_CONFIGURED -> "Enter your Home Assistant address, then sign in."
}

/** A category on the main settings list: icon, name, a one-line summary of what's set, and a chevron. */
@Composable
private fun PageRow(icon: ImageVector, title: String, summary: String, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = open).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(Chip), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = Amber, modifier = Modifier.size(20.dp))
        }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(title, color = Color.White, fontSize = 16.sp)
            Text(summary, color = TextDim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.Rounded.ChevronRight, null, tint = TextDim)
    }
}

/** Asks for a PIN; [onPin] returns whether it was accepted (wrong PINs keep the dialog open). */
@Composable
fun PinDialog(title: String, onDismiss: () -> Unit, onPin: (String) -> Boolean) {
    var pin by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                pin, { pin = it.filter(Char::isDigit).take(8); wrong = false },
                singleLine = true, isError = wrong, label = { Text(if (wrong) "Wrong PIN" else "4–8 digits") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            )
        },
        confirmButton = { TextButton(enabled = pin.length >= 4, onClick = { wrong = !onPin(pin) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("CANCEL") } },
    )
}

@Composable
private fun Group(title: String, content: @Composable () -> Unit) {
    Spacer(Modifier.height(if (title.isEmpty()) 8.dp else 24.dp))
    if (title.isNotEmpty()) {
        Text(title.uppercase(), color = TextDim, fontSize = 12.sp, letterSpacing = 1.5.sp)
        Spacer(Modifier.height(8.dp))
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(CardBg).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        content()
    }
}

@Composable
private fun Toggle(label: String, on: Boolean, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { set(!on) }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Color.White, fontSize = 15.sp, modifier = Modifier.weight(1f))
        Switch(on, set, colors = SwitchDefaults.colors(checkedTrackColor = Amber, checkedThumbColor = CardBg, uncheckedTrackColor = Chip, uncheckedBorderColor = Chip))
    }
}

/** A time of day as minutes after midnight; tap to pick. */
@Composable
private fun TimeRow(label: String, minute: Int, set: (Int) -> Unit) {
    val context = LocalContext.current
    Row(
        Modifier.fillMaxWidth().clickable {
            TimePickerDialog(context, { _, h, m -> set(h * 60 + m) }, minute / 60, minute % 60, DateFormat.is24HourFormat(context)).show()
        }.padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = Color.White, fontSize = 15.sp, modifier = Modifier.weight(1f))
        Text("%02d:%02d".format(minute / 60, minute % 60), color = Color.White, fontSize = 17.sp)
    }
}

/** Colour dots; the selected one gets a white ring. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Swatches(colors: List<Color>, selected: Int, pick: (Int) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        colors.forEachIndexed { i, c ->
            Box(
                Modifier.size(44.dp).clip(CircleShape).clickable { pick(i) }.border(3.dp, if (i == selected) Color.White else Color.Transparent, CircleShape)
                    .padding(6.dp).clip(CircleShape).background(c),
            )
        }
    }
}

/** The selected character's colours and parts with a live preview that cycles through its states. Each character keeps its own. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AssistantCustomize(settings: Settings) {
    val style = settings.assistantStyle
    val opts = assistantOptions(style)
    val look = lookFor(style) { k, d -> settings.look(k, d) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        key(style) { AssistantPreview(style, look) }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Customize", color = Color.White, fontSize = 15.sp)
            Text("Reset to default", color = Amber, fontSize = 14.sp, modifier = Modifier.clip(RoundedCornerShape(50)).clickable {
                opts.forEach { settings.setLook(assistantKey(style, it.id), it.def) }
            }.padding(vertical = 6.dp))
        }
    }
    opts.forEach { o ->
        val key = assistantKey(style, o.id)
        val cur = settings.look(key, o.def)
        Text(o.label, color = TextDim, fontSize = 13.sp)
        if (o.choices.isEmpty()) {
            val sel = if (o.theme) (if (cur in 1 until ASSISTANT_SWATCHES.size) cur else -1) else assistantBodyIndex(look, style)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (o.theme) Text(
                    "Theme", color = if (sel == -1) CardBg else Color.White, fontSize = 14.sp,
                    modifier = Modifier.clip(RoundedCornerShape(50)).background(if (sel == -1) Amber else Chip).clickable { settings.setLook(key, -1) }
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                )
                ASSISTANT_SWATCHES.forEachIndexed { i, s ->
                    if (o.theme && i == 0) return@forEachIndexed // Graphite is too dark to light a face
                    Box(
                        Modifier.size(32.dp).clip(CircleShape).background(Color(s.light))
                            .border(if (i == sel) 3.dp else 1.dp, if (i == sel) Color.White else Color(0x33FFFFFF), CircleShape)
                            .clickable { settings.setLook(key, i) },
                    )
                }
            }
        } else Choices(o.choices, if (o.choices.any { it.first == cur }) cur else o.def) { settings.setLook(key, it) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Choices(options: List<Pair<Int, String>>, selected: Int, pick: (Int) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (value, label) ->
            val on = value == selected
            Text(
                label, color = if (on) CardBg else Color.White, fontSize = 14.sp,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(if (on) Amber else Chip).clickable { pick(value) }
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
    }
}

/** Search the Tater Wake Words catalog; [onPick] only gets a word once it's downloaded. */
@Composable
private fun WakeWordBrowser(onPick: (WakeCatalog.Word) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var words by remember { mutableStateOf<List<WakeCatalog.Word>?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var fetching by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { runCatching { WakeCatalog.list() }.onSuccess { words = it }.onFailure { problem = "Couldn't load the list: ${it.message}" } }
    val matches = remember(query, words) { words.orEmpty().filter { query.isBlank() || it.label.contains(query, true) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Wake words") },
        text = {
            Column {
                OutlinedTextField(query, { query = it }, placeholder = { Text(words?.let { "Search ${it.size} wake words" } ?: "Search") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                (problem ?: fetching?.let { "Downloading $it…" } ?: "Loading…".takeIf { words == null })
                    ?.let { Text(it, color = if (problem != null) Color(0xFFE57373) else TextDim, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp)) }
                LazyColumn(Modifier.height(320.dp)) {
                    items(matches, key = { it.slug }) { w ->
                        Text(
                            w.label, color = Color.White, fontSize = 15.sp,
                            modifier = Modifier.fillMaxWidth().clickable(enabled = fetching == null) {
                                fetching = w.label; problem = null
                                scope.launch {
                                    runCatching { WakeCatalog.download(context, w) }
                                        .onSuccess { onPick(w) }.onFailure { problem = "Couldn't download ${w.label}: ${it.message}" }
                                    fetching = null
                                }
                            }.padding(vertical = 10.dp),
                        )
                    }
                }
                Text("From Tater Wake Words. The one you pick downloads once from GitHub, then works offline.", color = TextDim, fontSize = 12.sp)
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("CANCEL") } },
    )
}

/** Username + password, then a 2-factor code if the account has one. [onSignedIn] gets the refresh token. */
@Composable
private fun SignInForm(url: String, onSignedIn: (refresh: String, user: String) -> Unit) {
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var mfa by remember { mutableStateOf<HaAuth.Step?>(null) } // set while HA waits for the 2-factor code
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    if (mfa == null) {
        OutlinedTextField(user, { user = it }, label = { Text("Username") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(pass, { pass = it }, label = { Text("Password") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
    } else {
        Text("Enter the code from your authenticator app.", color = Color.White, fontSize = 14.sp)
        OutlinedTextField(code, { code = it }, label = { Text("Code") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
    }
    error?.let { Text(it, color = Color(0xFFE57373), fontSize = 14.sp) }
    Button(
        enabled = !busy && url.isNotBlank() && (if (mfa == null) user.isNotBlank() && pass.isNotEmpty() else code.isNotBlank()),
        onClick = {
            busy = true; error = null
            scope.launch {
                try {
                    val step = mfa?.let { HaAuth.answer(url, it.flowId, mapOf("code" to code.trim())) }
                        ?: HaAuth.begin(url).let { HaAuth.answer(url, it.flowId, mapOf("username" to user.trim(), "password" to pass)) }
                    when {
                        step.code != null -> { pass = ""; onSignedIn(HaAuth.exchange(url, step.code).refresh, user.trim()) }
                        step.error != null -> { error = step.error; if (step.stepId != "mfa") mfa = null; code = "" }
                        step.stepId == "mfa" -> mfa = step
                        else -> { error = "This account's sign-in step (${step.stepId}) isn't supported yet"; mfa = null }
                    }
                } catch (e: Exception) {
                    error = "Couldn't reach Home Assistant: ${e.message}"
                } finally { busy = false }
            }
        },
    ) { Text(if (busy) "Signing in…" else "Sign in") }
}

@Composable
private fun HourStepper(label: String, hour: Int, set: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Color.White, fontSize = 15.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = { set((hour + 23) % 24) }) { Text("−", fontSize = 20.sp) }
        Text("%02d:00".format(hour), color = Color.White, fontSize = 17.sp)
        TextButton(onClick = { set((hour + 1) % 24) }) { Text("+", fontSize = 20.sp) }
    }
}
