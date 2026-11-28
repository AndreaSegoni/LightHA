package home.kiosk

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test

class ThemeTest {
    @Test fun defaultsAreTheOriginalColours() {
        // No settings (or the defaults) must look exactly like the app did before themes.
        assertEquals(Color(0xFF0E0F12), Bg)
        assertEquals(Color(0xFF17191E), CardBg)
        assertEquals(Color(0xFF262930), Chip)
        assertEquals(Color(0xFF8A8F98), TextDim)
        assertEquals(Color(0xFFFFB74D), Amber)
    }

    @Test fun unknownIndexesFallBackToTheDefault() {
        assertEquals(PALETTES[0], paletteAt(99))
        assertEquals(PALETTES[0], paletteAt(-1))
        assertEquals(ACCENTS[0].second, accentAt(42))
        assertEquals("Black", paletteAt(1).name)
    }
}
