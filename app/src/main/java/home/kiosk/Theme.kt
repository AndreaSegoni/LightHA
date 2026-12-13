package home.kiosk

import androidx.compose.ui.graphics.Color

/** One set of background shades. Text stays white on all of them; [textDim] is the secondary text. */
data class ThemePalette(val name: String, val bg: Color, val card: Color, val chip: Color, val textDim: Color)

/** Settings → Appearance → Background. The first is the original look. */
val PALETTES = listOf(
    ThemePalette("Graphite", Color(0xFF0E0F12), Color(0xFF17191E), Color(0xFF262930), Color(0xFF8A8F98)),
    ThemePalette("Black", Color(0xFF000000), Color(0xFF101113), Color(0xFF1F2125), Color(0xFF8A8F98)),
    ThemePalette("Slate", Color(0xFF0F141B), Color(0xFF18202A), Color(0xFF25303D), Color(0xFF8C99AA)),
    ThemePalette("Warm", Color(0xFF13110F), Color(0xFF1D1A17), Color(0xFF2D2824), Color(0xFF9C948B)),
    ThemePalette("Notte", Color(0xFF0A0F1F), Color(0xFF131A2E), Color(0xFF212B45), Color(0xFF8D97B3)),
    ThemePalette("Bosco", Color(0xFF0C1310), Color(0xFF15201A), Color(0xFF223229), Color(0xFF8FA396)),
    ThemePalette("Grigio", Color(0xFF1C1D21), Color(0xFF26282D), Color(0xFF35383F), Color(0xFF9EA2AB)),
)

/** Settings → Appearance → Accent: active tiles, selected chips, switches, primary buttons. The first is the original. */
val ACCENTS = listOf(
    "Amber" to Color(0xFFFFB74D),
    "Blue" to Color(0xFF64B5F6),
    "Teal" to Color(0xFF4DD0C4),
    "Green" to Color(0xFF81C784),
    "Purple" to Color(0xFFB39DDB),
    "Pink" to Color(0xFFF48FB1),
    "Rosso" to Color(0xFFEF5350),
    "Arancio" to Color(0xFFFF8A50),
    "Giallo" to Color(0xFFFFE082),
    "Ciano" to Color(0xFF4DD0E1),
    "Bianco" to Color(0xFFECEFF1),
)

fun paletteAt(i: Int) = PALETTES.getOrElse(i) { PALETTES[0] }
fun accentAt(i: Int) = ACCENTS.getOrElse(i) { ACCENTS[0] }.second

/**
 * The tablet's settings, for the colour getters in Tiles.kt. Set once in MainActivity.onCreate; null (unit tests)
 * means the default colours. The getters read Compose state, so changing a colour in Settings redraws everything.
 */
var themeSettings: Settings? = null
