package home.kiosk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileAppTest {
    @Test fun batteryFromAndroidUnits() {
        assertEquals(Battery(50, true, 31), Battery.of(level = 25, scale = 50, plugged = 2, tenthsC = 312))
        assertEquals(Battery(87, false, 0), Battery.of(level = 87, scale = 0, plugged = 0, tenthsC = 0))
    }

    @Test fun booleanStateIsBinarySensor() {
        val (level, charger) = Battery(80, true, 30).sensors()
        assertEquals("sensor", level.type)
        assertEquals("%", level.registration().getString("unit_of_measurement"))
        assertEquals("binary_sensor", charger.type)
        assertEquals(true, charger.update().get("state"))
        assertFalse(charger.registration().has("unit_of_measurement"))
    }

    @Test fun findsThisTabletsDeviceByWebhookPrefix() {
        val list = org.json.JSONArray("""[
            {"unique_id":"abc_battery_level","device_id":null},
            {"unique_id":"other_battery_level","device_id":"d2"},
            {"unique_id":"abcd_battery_level","device_id":"d3"},
            {"unique_id":"abc_charger","device_id":"d1"}
        ]""")
        assertEquals("d1", MobileApp.deviceIdFor(list, "abc"))
        assertEquals(null, MobileApp.deviceIdFor(list, "zzz"))
    }

    @Test fun everySensorIsAllowedByDefault() {
        val default = REPORTABLE_SENSORS.joinToString(",") { it.first }
        assertEquals(14, REPORTABLE_SENSORS.size)
        REPORTABLE_SENSORS.forEach { assertTrue(it.first, sensorListed(default, it.first)) }
        assertTrue(sensorListed("battery_level, charger", "charger"))
    }

    @Test fun removedOrUnknownSensorsAreNotAllowed() {
        assertFalse(sensorListed("battery_level,charger", "light"))
        assertFalse(sensorListed("battery_level", "battery"))
        assertFalse(sensorListed("", "charger"))
    }

    @Test fun batterySensorsMatchTheReportableList() {
        val ids = REPORTABLE_SENSORS.map { it.first }
        Battery(80, true, 30).sensors().forEach { assertTrue(it.id, it.id in ids) }
    }

    @Test fun registersWithTheSameIdEveryTime() {
        assertEquals("a1b2", MobileApp.registrationId("a1b2", ""))
        assertEquals("a1b2", MobileApp.registrationId("a1b2", "saved"))
        assertEquals("saved", MobileApp.registrationId(null, "saved"))
        assertEquals("saved", MobileApp.registrationId("", "saved"))
        assertTrue(MobileApp.registrationId(null, "").isNotEmpty())
    }

    @Test fun reregisterWhenHaForgotWebhookOrSensor() {
        assertTrue(MobileApp.needsRegistering(""))
        assertTrue(MobileApp.needsRegistering("""{"charger":{"success":false,"error":{"code":"not_registered","message":"x"}}}"""))
        assertFalse(MobileApp.needsRegistering("""{"charger":{"success":true}}"""))
        assertFalse(MobileApp.needsRegistering("""{"success":true}"""))
    }
}
