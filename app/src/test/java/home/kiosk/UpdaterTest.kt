package home.kiosk

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterTest {
    @Test fun versions() {
        assertTrue(Updater.newer("0.6.9", "0.6.8"))
        assertTrue(Updater.newer("0.10.0", "0.9.9"))
        assertTrue(Updater.newer("1.0", "0.9.9"))
        assertFalse(Updater.newer("0.6.8", "0.6.8"))
        assertFalse(Updater.newer("0.6.7", "0.6.8"))
        assertFalse(Updater.newer("", "0.6.8"))
    }
}
