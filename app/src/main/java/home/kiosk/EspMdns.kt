package home.kiosk

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager

/**
 * Announces the satellite as an ESPHome device (_esphomelib._tcp) so Home Assistant lists it under "Discovered" and
 * follows it if its IP changes. Discovery is a convenience: every failure is only logged, and adding the tablet by
 * IP still works.
 */
class EspMdns(context: Context, private val log: (String) -> Unit) {
    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var listener: NsdManager.RegistrationListener? = null
    private var multicast: WifiManager.MulticastLock? = null

    /**
     * (Re-)announces on [port]. TXT records can't be updated in place, so a changed [encrypted] means unregistering
     * and registering again. HA reads mac (it gives up without one), friendly_name and the encryption entries.
     */
    @Synchronized fun register(id: EspIdentity, port: Int, encrypted: Boolean) {
        unregister()
        try {
            // Some devices drop multicast packets unless an app holds this.
            multicast = wifi.createMulticastLock("lightha-esp").apply { setReferenceCounted(false); acquire() }
            val info = NsdServiceInfo().apply {
                serviceName = id.name
                serviceType = "_esphomelib._tcp"
                this.port = port
                setAttribute("mac", id.mac.replace(":", "").lowercase())
                setAttribute("friendly_name", id.friendlyName)
                setAttribute("version", "2026.12.0")
                setAttribute("platform", "LightHA")
                setAttribute("network", "wifi")
                setAttribute(if (encrypted) "api_encryption" else "api_encryption_supported", ESP_NOISE_PROTOCOL)
            }
            val l = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) { log("mDNS: announced as ${info.serviceName}") }
                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) { log("mDNS: registration failed ($errorCode)") }
                override fun onServiceUnregistered(info: NsdServiceInfo) {}
                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) { log("mDNS: unregistering failed ($errorCode)") }
            }
            listener = l
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: Exception) {
            log("mDNS: couldn't announce: $e")
            unregister()
        }
    }

    @Synchronized fun unregister() {
        listener?.let { l -> runCatching { nsd.unregisterService(l) }.onFailure { log("mDNS: $it") } }
        listener = null
        multicast?.let { m -> runCatching { if (m.isHeld) m.release() } }
        multicast = null
    }
}
