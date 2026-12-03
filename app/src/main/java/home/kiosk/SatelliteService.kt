package home.kiosk

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Whether Home Assistant is connected to the satellite; MainActivity sets it from [EspServer.status] and the notification follows. */
val satelliteConnected = MutableStateFlow(false)

/**
 * Keeps the process and the Wi-Fi link alive while the app is in the background, so Home Assistant stays connected to
 * the satellite. It owns nothing else: [EspServer] stays with MainActivity. The microphone service type is what lets a
 * voice turn open the mic from the background on Android 11+. Started from the visible activity only (Android 12+
 * refuses a foreground service started from the background).
 */
class SatelliteService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watcher: Job? = null
    private var cpu: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION") // WIFI_MODE_FULL_HIGH_PERF: the replacement (low latency) needs API 29, this works everywhere
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL, "Voice satellite", NotificationManager.IMPORTANCE_LOW))
        try {
            val n = notification(satelliteConnected.value)
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, serviceType()) else startForeground(ID, n)
        } catch (e: Exception) { // e.g. not allowed to start from the background, or the mic type without its permission
            Log.w(TAG, "couldn't go foreground: $e")
            stopSelf()
            return START_NOT_STICKY
        }
        if (cpu == null) cpu = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lightha:satellite").apply { setReferenceCounted(false); acquire() }
        if (wifi == null) wifi = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "lightha:satellite").apply { setReferenceCounted(false); acquire() }
        watcher?.cancel()
        watcher = scope.launch { satelliteConnected.collect { nm.notify(ID, notification(it)) } }
        return START_NOT_STICKY // the activity starts it again when it's visible; nothing to restart on its own
    }

    override fun onDestroy() {
        scope.cancel()
        cpu?.takeIf { it.isHeld }?.release()
        wifi?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    /** microphone (Android 11+) for voice turns in the background, plus specialUse (14+) for the server itself. */
    private fun serviceType(): Int {
        val mic = ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        return when {
            // Android 14 refuses the microphone type without RECORD_AUDIO; the service still runs on specialUse alone.
            Build.VERSION.SDK_INT >= 34 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or (if (mic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
            Build.VERSION.SDK_INT >= 30 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
        }
    }

    private fun notification(connected: Boolean): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0))
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("LightHA")
            .setContentText(if (connected) "LightHA voice satellite is connected to Home Assistant" else "LightHA voice satellite is waiting for Home Assistant")
            .setOngoing(true).setOnlyAlertOnce(true).setPriority(NotificationCompat.PRIORITY_LOW).setContentIntent(open)
            .build()
    }

    companion object {
        private const val TAG = "SatelliteService"
        private const val CHANNEL = "satellite"
        private const val ID = 54

        /** Only call while an activity is visible. */
        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, SatelliteService::class.java)) }
                .onFailure { Log.w(TAG, "couldn't start: $it") }
        }

        fun stop(context: Context) { context.stopService(Intent(context, SatelliteService::class.java)) }
    }
}
