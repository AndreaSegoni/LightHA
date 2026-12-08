package home.kiosk

import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Updates LightHA from its GitHub releases, for tablets whose Android is too old to trust GitHub's
 * certificates (Android 6 has neither ISRG Root X1 nor USERTrust ECC), so Obtainium can't.
 * Trusts the system roots plus res/raw/update_roots.pem, taken from Mozilla's list: ISRG Root X1/X2,
 * USERTrust RSA/ECC, Sectigo Public Server Authentication Root E46/R46.
 * Installs silently when LightHA is device owner (`adb shell dpm set-device-owner home.kiosk/.ScreenAdmin`,
 * only possible with no accounts on the tablet); otherwise Android asks on screen.
 */
object Updater {
    private const val LATEST = "https://api.github.com/repos/AndreaSegoni/LightHA/releases/latest"

    fun silent(ctx: Context) =
        (ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager).isDeviceOwnerApp(ctx.packageName)

    /** Gives up device owner. Can't be undone from the tablet; set it again with adb. */
    @Suppress("DEPRECATION")
    fun releaseOwner(ctx: Context) =
        (ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager).clearDeviceOwnerApp(ctx.packageName)

    private fun http(ctx: Context): OkHttpClient {
        fun trust(ks: KeyStore?) = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(ks) }.trustManagers.filterIsInstance<X509TrustManager>().first()
        val bundled = ctx.resources.openRawResource(R.raw.update_roots)
            .use { CertificateFactory.getInstance("X.509").generateCertificates(it) }
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
        (trust(null).acceptedIssuers.asList() + bundled).forEachIndexed { i, c -> ks.setCertificateEntry("c$i", c) }
        val tm = trust(ks)
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        return OkHttpClient.Builder().sslSocketFactory(ssl.socketFactory, tm).build()
    }

    /** "1.10.0" > "1.9.2". */
    fun newer(a: String, b: String): Boolean {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }; val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) { val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }; if (d != 0) return d > 0 }
        return false
    }

    /** Installs the latest release if it's newer than this build, and says what happened. */
    suspend fun update(ctx: Context): String = withContext(Dispatchers.IO) {
        val http = http(ctx)
        val rel = http.newCall(Request.Builder().url(LATEST).build()).execute().use {
            check(it.isSuccessful) { "GitHub ${it.code}" }; JSONObject(it.body!!.string())
        }
        val latest = rel.optString("tag_name").removePrefix("v")
        if (!newer(latest, BuildConfig.VERSION_NAME)) return@withContext "up to date (${BuildConfig.VERSION_NAME})"
        val assets = rel.getJSONArray("assets")
        val url = (0 until assets.length()).map { assets.getJSONObject(it).optString("browser_download_url") }
            .firstOrNull { it.endsWith(".apk") } ?: return@withContext "no APK in $latest"
        val installer = ctx.packageManager.packageInstaller
        val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
        installer.openSession(id).use { s ->
            http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                check(r.isSuccessful) { "download ${r.code}" }
                s.openWrite("LightHA.apk", 0, r.body!!.contentLength()).use { out -> r.body!!.byteStream().copyTo(out); s.fsync(out) }
            }
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            s.commit(PendingIntent.getBroadcast(ctx, id, Intent(ctx, UpdateReceiver::class.java), flags).intentSender)
        }
        "installing $latest"
    }
}

/** Install results, plus relaunching after LightHA replaced itself. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return
        }
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        @Suppress("DEPRECATION")
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            ?.let { ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        else Log.i("Updater", "install status $status ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
    }
}
