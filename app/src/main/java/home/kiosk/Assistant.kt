package home.kiosk

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sin

/** What the character is doing, derived from the voice turn (IDLE when there is none). */
enum class AssistantMode { IDLE, LISTENING, THINKING, SPEAKING, ERROR }

fun assistantMode(s: VoiceState?) = when (s?.phase) {
    VoicePhase.LISTENING -> AssistantMode.LISTENING
    VoicePhase.THINKING -> AssistantMode.THINKING
    VoicePhase.SPEAKING -> AssistantMode.SPEAKING
    VoicePhase.ERROR -> AssistantMode.ERROR
    else -> AssistantMode.IDLE
}

/** Character height in dp for Settings' small / medium / large. */
fun assistantHeightDp(size: Int) = when (size) { 0 -> 88; 2 -> 152; else -> 120 }

/** Height in dp when the character sits in the bottom bubble: smaller than in a corner so the bubble stays slim. */
fun assistantFootHeightDp(size: Int) = when (size) { 0 -> 56; 2 -> 96; else -> 72 }

/** The drawing is 120 wide by 140 tall. */
fun assistantWidthDp(heightDp: Int) = heightDp * 6 / 7

/** The bubble sits beside the character, so it only gets what the screen has left, between 160 and 360 dp. */
fun assistantBubbleMaxWidthDp(screenWidthDp: Int, charHeightDp: Int) =
    (screenWidthDp - assistantWidthDp(charHeightDp) - 72).coerceIn(160, 360)

/** A long reply scrolls inside the bubble instead of covering the dashboard. */
fun assistantBubbleMaxHeightDp(screenHeightDp: Int) = screenHeightDp * 2 / 5

/** Eye openness: a quick blink every 3.6 s. */
fun assistantBlink(t: Float): Float = if (t % 3.6f < 0.14f) 0.1f else 1f

/** Loudness 0..1 that drives the animation: the real mic level while listening, a pulse while speaking (the reply audio isn't measured). */
fun assistantLevel(mode: AssistantMode, mic: Float, t: Float): Float = when (mode) {
    AssistantMode.LISTENING -> mic.coerceIn(0f, 1f)
    AssistantMode.SPEAKING -> (0.55f + 0.45f * sin(t * 9.3f) * sin(t * 2.9f + 2f)).coerceIn(0f, 1f)
    AssistantMode.THINKING -> 0.5f
    else -> 0f
}

const val ORB_POINTS = 24
private const val TAU = 6.2831855f

/** The orb's outline as [n] x,y pairs around ([cx],[cy]): radius [r] with a few sine wobbles of relative size [a] moving at [spd]. */
fun orbPoints(t: Float, r: Float, a: Float, spd: Float, cx: Float, cy: Float, n: Int = ORB_POINTS): FloatArray {
    val out = FloatArray(n * 2)
    for (i in 0 until n) {
        val th = i.toFloat() / n * TAU
        val rr = r * (1 + a * sin(3 * th + t * spd) + a * 0.7f * sin(5 * th - t * spd * 1.4f) + a * 0.5f * sin(2 * th + t * spd * 0.7f))
        out[2 * i] = cx + rr * cos(th)
        out[2 * i + 1] = cy + rr * sin(th)
    }
    return out
}

private val ErrorRed = Color(0xFFE57373)
private val Metal = Color(0xFF4A4F5A)
private val MetalLight = Color(0xFF8C919B)
private val Screen = Color(0xFF0B0C0F)
private val Ink = Color(0xFF14110C)

/** A palette colour as the light and dark ends of the gradient the characters' bodies are painted with (ARGB ints, so JVM tests need no Compose). */
class Swatch(val name: String, val light: Int, val dark: Int)

/** Graphite is the Robot's body and Silver the Drone's, exactly as they were drawn before colours could be picked. */
val ASSISTANT_SWATCHES = arrayOf(
    Swatch("Graphite", 0xFF3A3E48.toInt(), 0xFF23262D.toInt()),
    Swatch("Silver", 0xFFE9EBEF.toInt(), 0xFFAEB3BD.toInt()),
    Swatch("White", 0xFFFFFFFF.toInt(), 0xFFD5D8DE.toInt()),
    Swatch("Red", 0xFFEF5350.toInt(), 0xFFB71C1C.toInt()),
    Swatch("Orange", 0xFFFFA726.toInt(), 0xFFE65100.toInt()),
    Swatch("Yellow", 0xFFFFEE58.toInt(), 0xFFF9A825.toInt()),
    Swatch("Green", 0xFF66BB6A.toInt(), 0xFF2E7D32.toInt()),
    Swatch("Teal", 0xFF26A69A.toInt(), 0xFF00695C.toInt()),
    Swatch("Blue", 0xFF42A5F5.toInt(), 0xFF1565C0.toInt()),
    Swatch("Purple", 0xFFAB47BC.toInt(), 0xFF6A1B9A.toInt()),
    Swatch("Pink", 0xFFF06292.toInt(), 0xFFAD1457.toInt()),
)

/**
 * How a character is customised: one int per option, always in range after [assistantPick] / [assistantSwatchIndex],
 * so a stored value from a future or broken version falls back to the default. The default is today's look. For the
 * Orb [accent] is its core colour. [body] -1 = the character's own colour; [accent] -1 = follow the app theme.
 */
data class AssistantLook(
    val body: Int = -1, val accent: Int = -1,
    /** Robot: 0 single, 1 twin, 2 none. */
    val antenna: Int = 0,
    /** Robot and Drone: 0 as before, 1 visor, 2 pixel. */
    val eyes: Int = 0,
    /** Robot: 0 dark, 1 glow. */
    val screen: Int = 0,
    /** Drone: 0 two, 1 four, 2 none. */
    val rotors: Int = 0,
    /** Orb: 0 as before, 1 sparkles, 2 none. */
    val rings: Int = 0,
    /** Orb: 0 soft, 1 normal, 2 strong. */
    val glow: Int = 1,
)

/** One setting in Settings' Customize section; no [choices] means a colour picker, with a Theme chip when [theme]. */
class LookOpt(val id: String, val label: String, val def: Int, val choices: List<Pair<Int, String>> = emptyList(), val theme: Boolean = false)

private val EyeChoices = listOf(0 to "Round", 1 to "Visor", 2 to "Pixel")
private val RobotOptions = listOf(
    LookOpt("body", "Body color", -1),
    LookOpt("accent", "Accent", -1, theme = true),
    LookOpt("antenna", "Antenna", 0, listOf(0 to "Single", 1 to "Twin", 2 to "None")),
    LookOpt("eyes", "Eyes", 0, EyeChoices),
    LookOpt("screen", "Face screen", 0, listOf(0 to "Dark", 1 to "Glow")),
)
private val DroneOptions = listOf(
    LookOpt("body", "Shell color", -1),
    LookOpt("accent", "Accent", -1, theme = true),
    LookOpt("rotors", "Rotors", 0, listOf(0 to "Two", 1 to "Four", 2 to "None")),
    LookOpt("eyes", "Eyes", 0, listOf(0 to "As before", 1 to "Visor", 2 to "Pixel")),
)
private val OrbOptions = listOf(
    LookOpt("accent", "Core color", -1, theme = true),
    LookOpt("rings", "Rings", 0, listOf(0 to "As before", 1 to "Sparkles", 2 to "None")),
    LookOpt("glow", "Glow", 1, listOf(0 to "Soft", 1 to "Normal", 2 to "Strong")),
)

fun assistantOptions(style: Int) = when (style) { ASSISTANT_DRONE -> DroneOptions; ASSISTANT_ORB -> OrbOptions; else -> RobotOptions }

/** The preference key of [id] for [style]; every character keeps its own, so switching style keeps each one's look. */
fun assistantKey(style: Int, id: String) =
    "assistant_${when (style) { ASSISTANT_DRONE -> "drone"; ASSISTANT_ORB -> "orb"; else -> "robot" }}_${if (style == ASSISTANT_ORB && id == "accent") "core" else id}"

/** [style]'s look from stored values; [get] reads a pref key with its default (the Orb's core is stored as `accent`). */
fun lookFor(style: Int, get: (String, Int) -> Int): AssistantLook {
    var l = AssistantLook()
    for (o in assistantOptions(style)) {
        val v = get(assistantKey(style, o.id), o.def)
        l = when (o.id) {
            "body" -> l.copy(body = v); "accent" -> l.copy(accent = v); "antenna" -> l.copy(antenna = v); "eyes" -> l.copy(eyes = v)
            "screen" -> l.copy(screen = v); "rotors" -> l.copy(rotors = v); "rings" -> l.copy(rings = v); else -> l.copy(glow = v)
        }
    }
    return l
}

/** [v] if it is one of [n] options, else [def]. */
fun assistantPick(v: Int, n: Int, def: Int = 0) = if (v in 0 until n) v else def

fun assistantSwatchIndex(v: Int, def: Int) = if (v in ASSISTANT_SWATCHES.indices) v else def

/** The palette index of the body: Silver for the Drone, Graphite otherwise, unless picked. */
fun assistantBodyIndex(look: AssistantLook, style: Int) = assistantSwatchIndex(look.body, if (style == ASSISTANT_DRONE) 1 else 0)

/** The light and dark ends of the body gradient. */
fun bodyColors(look: AssistantLook, style: Int) = ASSISTANT_SWATCHES[assistantBodyIndex(look, style)]

/** The picked accent, or null to follow the app theme. Graphite is too dark to light a face, so it isn't offered and counts as Theme. */
fun accentSwatch(look: AssistantLook) = if (look.accent in 1 until ASSISTANT_SWATCHES.size) ASSISTANT_SWATCHES[look.accent] else null

/** What the Orb's halo alpha is multiplied by. */
fun glowScale(look: AssistantLook) = when (assistantPick(look.glow, 3, 1)) { 0 -> 0.6f; 2 -> 1.4f; else -> 1f }

/** The body gradients of a look, made once per look instead of every frame. They are painted in the drawing's own 120x140 space. */
private class LookBrushes(look: AssistantLook, style: Int) {
    private val s = bodyColors(look, style)
    private val ends = listOf(Color(s.light), Color(s.dark))
    val head = Brush.verticalGradient(ends, startY = 36f, endY = 106f)
    val body = Brush.verticalGradient(ends, startY = 104f, endY = 132f)
    val shell = Brush.verticalGradient(ends, startY = 30f, endY = 86f)
}

private fun DrawScope.rr(c: Color, x: Float, y: Float, w: Float, h: Float, r: Float, alpha: Float = 1f) =
    drawRoundRect(c, Offset(x, y), Size(w, h), CornerRadius(r), alpha = alpha)

private fun DrawScope.rrb(b: Brush, x: Float, y: Float, w: Float, h: Float, r: Float) =
    drawRoundRect(b, Offset(x, y), Size(w, h), CornerRadius(r))

private fun DrawScope.oval(c: Color, cx: Float, cy: Float, rx: Float, ry: Float, alpha: Float = 1f) =
    drawOval(c, Offset(cx - rx, cy - ry), Size(2 * rx, 2 * ry), alpha = alpha)

private fun DrawScope.line(c: Color, x1: Float, y1: Float, x2: Float, y2: Float, w: Float) =
    drawLine(c, Offset(x1, y1), Offset(x2, y2), w, StrokeCap.Round)

/** An antenna lamp: a glow and a bulb, [k] times the size of the Robot's single one. */
private fun DrawScope.lamp(c: Color, x: Float, y: Float, la: Float, k: Float) {
    drawCircle(c, (8f + 6f * la) * k, Offset(x, y), alpha = 0.35f * la)
    drawCircle(c, 6f * k, Offset(x, y), alpha = la)
}

/** A square-cornered eye of 2x2 blocks, or one solid block when it's too thin (blinking) to split. */
private fun DrawScope.pixelEye(c: Color, x: Float, w: Float, cy: Float, h: Float) {
    val y = cy - h / 2
    if (h < 6f) { rr(c, x, y, w, h, 0f); return }
    val g = 1.5f; val cw = (w - g) / 2; val ch = (h - g) / 2
    rr(c, x, y, cw, ch, 0f); rr(c, x + cw + g, y, cw, ch, 0f)
    rr(c, x, y + ch + g, cw, ch, 0f); rr(c, x + cw + g, y + ch + g, cw, ch, 0f)
}

/** The two eyes of width [w] at [left] and [right], centred on [cy]: round as before, one wide visor bar, or pixel blocks. */
private fun DrawScope.eyes(c: Color, kind: Int, left: Float, right: Float, w: Float, cy: Float, h: Float, rad: Float) {
    when (assistantPick(kind, 3)) {
        1 -> { val bh = max(2f, h * 0.6f); rr(c, left, cy - bh / 2, right + w - left, bh, rad) }
        2 -> { pixelEye(c, left, w, cy, h); pixelEye(c, right, w, cy, h) }
        else -> { rr(c, left, cy - h / 2, w, h, rad); rr(c, right, cy - h / 2, w, h, rad) }
    }
}

/** Robot: rounded head with a visor, LED eyes, an antenna lamp and an LED-bar mouth. Drawn in a 120x140 box. */
private fun DrawScope.robot(t: Float, m: AssistantMode, lv: Float, blink: Float, c: Color, look: AssistantLook, br: LookBrushes) {
    val err = m == AssistantMode.ERROR
    oval(Color.Black, 60f, 136f, 34f, 4f, 0.35f)
    rrb(br.body, 38f, 104f, 44f, 28f, 12f)
    drawRoundRect(Metal, Offset(38f, 104f), Size(44f, 28f), CornerRadius(12f), style = Stroke(1.5f))
    var la = 1f
    when (m) {
        AssistantMode.LISTENING -> la = 0.5f + lv * 0.5f
        AssistantMode.THINKING -> la = if (sin(t * 14f) > 0) 1f else 0.2f
        AssistantMode.SPEAKING -> la = 0.6f + 0.4f * lv
        AssistantMode.IDLE -> { val s = sin(t * 2f); la = 0.55f + 0.45f * s * s }
        else -> {}
    }
    drawCircle(c, 5f, Offset(60f, 118f), alpha = if (m == AssistantMode.IDLE) 0.4f else la)
    val bob = when (m) { AssistantMode.IDLE -> sin(t * 1.6f) * 1.5f; AssistantMode.SPEAKING -> sin(t * 9f) * 1.2f * lv; else -> 0f }
    val tilt = when (m) { AssistantMode.THINKING -> sin(t * 1.4f) * 7f; AssistantMode.ERROR -> sin(t * 30f) * 2.5f; AssistantMode.LISTENING -> lv * 3f; else -> 0f }
    translate(0f, bob) { rotate(tilt, Offset(60f, 100f)) {
        val ant = assistantPick(look.antenna, 3)
        if (ant == 0) {
            line(Color(0xFF6A707C), 60f, 36f, 60f, 18f, 3f)
            lamp(c, 60f, 14f, la, 1f)
        } else if (ant == 1) for (i in 0..1) {
            val x = 46f + 28f * i
            line(Color(0xFF6A707C), x, 36f, x, 22f, 3f)
            lamp(c, x, 19f, la, 0.75f)
        }
        rr(Metal, 14f, 56f, 8f, 22f, 4f)
        rr(Metal, 98f, 56f, 8f, 22f, 4f)
        rrb(br.head, 20f, 36f, 80f, 70f, 26f)
        drawRoundRect(Metal, Offset(20f, 36f), Size(80f, 70f), CornerRadius(26f), style = Stroke(1.5f))
        rr(Screen, 28f, 46f, 64f, 34f, 14f)
        if (assistantPick(look.screen, 2) == 1) rr(c, 28f, 46f, 64f, 34f, 14f, 0.14f)
        if (err) {
            line(c, 38f, 54f, 54f, 72f, 4f); line(c, 54f, 54f, 38f, 72f, 4f)
            line(c, 66f, 54f, 82f, 72f, 4f); line(c, 82f, 54f, 66f, 72f, 4f)
        } else {
            var h = 18f * blink
            val sq = if (m == AssistantMode.SPEAKING) 1 - 0.15f * lv else 1f
            if (m == AssistantMode.LISTENING) h = 18f + lv * 4f
            if (m == AssistantMode.THINKING) h = 10f
            val eh = max(2f, h * sq)
            val ox = if (m == AssistantMode.THINKING) sin(t * 2f) * 6f else 0f
            eyes(c, look.eyes, 38f + ox, 66f + ox, 16f, 63f, eh, 6f)
        }
        rr(Screen, 34f, 86f, 52f, 12f, 6f)
        for (i in 0 until 7) {
            val hh = when {
                m == AssistantMode.SPEAKING -> 2f + 10f * (lv * (0.5f + 0.5f * sin(t * 16f + i * 1.7f))).coerceIn(0f, 1f)
                m == AssistantMode.LISTENING -> 2f + 8f * (lv - abs(i - 3) * 0.12f).coerceIn(0f, 1f)
                m == AssistantMode.THINKING -> if (floor(t * 6f).toInt() % 7 == i) 8f else 2f
                err -> if (i % 2 == 1) 2f else 5f
                else -> 3f
            }
            rr(c, 38f + i * 6.6f, 92f - hh / 2, 4.6f, hh, 1.5f)
        }
    } }
}

/** Orb: a glowing blob with a wobbling outline, simple face, ripples while listening/speaking and orbiting dots while thinking. */
private fun DrawScope.orb(t: Float, m: AssistantMode, lv: Float, blink: Float, c: Color, look: AssistantLook) {
    var r = 34f; var a = 0.03f; var spd = 1.2f; var cy = 80f
    when (m) {
        AssistantMode.IDLE -> { r = 33f + sin(t * 1.8f) * 1.5f; a = 0.025f }
        AssistantMode.LISTENING -> { r = 34f + lv * 6f; a = 0.04f + lv * 0.14f; spd = 3f }
        AssistantMode.THINKING -> { r = 32f; a = 0.06f; spd = 5f }
        AssistantMode.SPEAKING -> { r = 34f + lv * 3f; a = 0.05f + lv * 0.16f; spd = 4f }
        AssistantMode.ERROR -> { r = 29f; a = 0.02f; spd = 1f; cy = 84f }
    }
    val live = m == AssistantMode.SPEAKING || m == AssistantMode.LISTENING
    val haloR = 52f + if (live) lv * 14f else sin(t * 1.8f) * 3f
    val rg = assistantPick(look.rings, 3)
    drawCircle(Brush.radialGradient(listOf(c.copy(alpha = (0.5f * glowScale(look)).coerceAtMost(1f)), c.copy(alpha = 0f)), Offset(60f, cy), haloR), haloR, Offset(60f, cy))
    if (live && rg == 0) for (ph in floatArrayOf(0f, 0.5f)) {
        val k = (t * (if (m == AssistantMode.SPEAKING) 1.2f else 0.9f) + ph) % 1f
        drawCircle(c, r + k * 24f, Offset(60f, cy), alpha = ((1 - k) * (0.25f + 0.6f * lv)).coerceIn(0f, 1f), style = Stroke(2f))
    }
    val p = orbPoints(t, r, a, spd, 60f, cy)
    val n = p.size / 2
    val body = Path()
    body.moveTo((p[2 * n - 2] + p[0]) / 2, (p[2 * n - 1] + p[1]) / 2)
    for (i in 0 until n) {
        val j = (i + 1) % n
        body.quadraticTo(p[2 * i], p[2 * i + 1], (p[2 * i] + p[2 * j]) / 2, (p[2 * i + 1] + p[2 * j + 1]) / 2)
    }
    body.close()
    val fill = Brush.radialGradient(
        0f to Color.White.copy(alpha = 0.9f), 0.25f to c, 1f to c.copy(alpha = 0.55f),
        center = Offset(60f - r + 0.76f * r, cy - r + 0.64f * r), radius = 1.6f * r,
    )
    drawPath(body, fill)
    val err = m == AssistantMode.ERROR
    var eh = 7f * blink
    if (m == AssistantMode.THINKING) eh = 4f
    if (m == AssistantMode.LISTENING) eh = 7f + lv * 2f
    if (err) eh = 2.5f
    val gaze = if (m == AssistantMode.THINKING) sin(t * 2f) * 5f else 0f
    val ey = cy - 4f - (if (m == AssistantMode.THINKING) 4f else 0f) + (if (err) 4f else 0f)
    val rx = if (err) 7f else 5f
    val ry = max(1.5f, eh)
    translate(gaze * 0.4f, 0f) {
        oval(Ink, 48f + gaze, ey, rx, ry)
        oval(Ink, 72f + gaze, ey, rx, ry)
        val my = cy + 13f
        val mouth = Path()
        val open = m == AssistantMode.SPEAKING || m == AssistantMode.LISTENING
        if (m == AssistantMode.SPEAKING) {
            val o = 1f + 9f * (lv * (0.4f + 0.6f * abs(sin(t * 11f)))).coerceIn(0f, 1f)
            mouth.moveTo(52f, my); mouth.quadraticTo(60f, my + o * 1.6f, 68f, my); mouth.quadraticTo(60f, my + 0.5f, 52f, my); mouth.close()
        } else if (m == AssistantMode.LISTENING) {
            val o = 1f + lv * 3f
            mouth.moveTo(55f, my); mouth.quadraticTo(60f, my + o, 65f, my); mouth.quadraticTo(60f, my + 0.5f, 55f, my); mouth.close()
        } else if (err) {
            mouth.moveTo(52f, my + 3f); mouth.quadraticTo(60f, my - 4f, 68f, my + 3f)
        } else {
            mouth.moveTo(53f, my); mouth.quadraticTo(60f, my + 4f, 67f, my)
        }
        if (open) drawPath(mouth, Ink)
        drawPath(mouth, Ink, style = Stroke(2f, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
    val think = m == AssistantMode.THINKING
    if (think && rg == 0 || rg == 1 && !err) for (i in 0 until 3) {
        val th = t * (if (think) 3f else 1.2f) + i * 2.094f
        drawCircle(c, 3.5f, Offset(60f + cos(th) * 46f, cy - 6f + sin(th) * 22f), alpha = if (think) 1f else 0.6f)
    }
}

/** Drone: a hovering body with a screen face (eyes, waveform, spinner or '!'), a shadow and blurred rotors. */
private fun DrawScope.drone(t: Float, m: AssistantMode, lv: Float, blink: Float, c: Color, look: AssistantLook, br: LookBrushes) {
    val hov = when (m) {
        AssistantMode.IDLE -> sin(t * 1.5f) * 4f
        AssistantMode.ERROR -> sin(t * 25f) * 1.5f
        else -> sin(t * 2.2f) * 3f - lv * (if (m == AssistantMode.SPEAKING) 2f else 0f)
    }
    val roll = when (m) { AssistantMode.THINKING -> sin(t * 1.5f) * 6f; AssistantMode.ERROR -> -8f; else -> sin(t * 1.1f) * 2f }
    oval(Color.Black, 60f, 134f, max(8f, 26f - hov * 1.2f), 4f, (0.4f - hov * 0.02f).coerceIn(0.05f, 0.6f))
    translate(0f, hov) { rotate(roll, Offset(60f, 60f)) {
        val bl = abs(sin(t * 60f))
        val rs = if (m == AssistantMode.ERROR) 0.3f else 1f
        val rot = assistantPick(look.rotors, 3)
        if (rot == 2) oval(c, 60f, 96f, 30f, 5f, 0.2f + 0.2f * lv) else {
            oval(c, 14f, 50f, (6f + 10f * bl) * rs, 3f, 0.45f)
            oval(c, 106f, 50f, (6f + 10f * (1 - bl)) * rs, 3f, 0.45f)
            rr(MetalLight, 14f, 50f, 20f, 6f, 3f)
            rr(MetalLight, 86f, 50f, 20f, 6f, 3f)
            rr(Color(0xFF6A707C), 11f, 44f, 6f, 8f, 2f)
            rr(Color(0xFF6A707C), 103f, 44f, 6f, 8f, 2f)
            if (rot == 1) {
                oval(c, 14f, 64f, (6f + 10f * (1 - bl)) * rs, 3f, 0.45f)
                oval(c, 106f, 64f, (6f + 10f * bl) * rs, 3f, 0.45f)
                rr(MetalLight, 14f, 64f, 20f, 6f, 3f)
                rr(MetalLight, 86f, 64f, 20f, 6f, 3f)
                rr(Color(0xFF6A707C), 11f, 58f, 6f, 8f, 2f)
                rr(Color(0xFF6A707C), 103f, 58f, 6f, 8f, 2f)
            }
        }
        rrb(br.shell, 26f, 30f, 68f, 56f, 22f)
        rr(Screen, 32f, 37f, 56f, 38f, 13f)
        when (m) {
            AssistantMode.IDLE -> {
                val h = max(2f, 14f * blink); val dx = sin(t * 0.7f) * 3f
                eyes(c, look.eyes, 42f + dx, 66f + dx, 12f, 54f, h, 5f)
            }
            AssistantMode.LISTENING, AssistantMode.SPEAKING -> {
                val wave = Path()
                val speaking = m == AssistantMode.SPEAKING
                for (i in 0..14) {
                    val x = 38f + i * (44f / 14)
                    val e = sin(3.1415927f * i / 14)
                    val y = 56f + (if (speaking) 16f else 14f) * lv * e * sin(t * (if (speaking) 18f else 12f) + i * 1.3f)
                    if (i == 0) wave.moveTo(x, y) else wave.lineTo(x, y)
                }
                drawPath(wave, c, style = Stroke(2.5f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            AssistantMode.THINKING -> drawArc(
                c, t * 5f * 57.29578f, 240f, false, Offset(48f, 44f), Size(24f, 24f), style = Stroke(4f, cap = StrokeCap.Round),
            )
            AssistantMode.ERROR -> { line(c, 60f, 43f, 60f, 59f, 5f); drawCircle(c, 3f, Offset(60f, 68f)) }
        }
        rr(c, 34f, 38f + (t * 20f) % 36f, 52f, 2f, 0f, 0.12f)
        oval(c, 60f, 90f, 12f, 3.5f, if (m == AssistantMode.IDLE) 0.5f else (0.6f + 0.4f * lv).coerceIn(0f, 1f))
        rr(MetalLight, 44f, 84f, 32f, 5f, 2.5f)
        if (m == AssistantMode.LISTENING) {
            val cone = Path()
            cone.moveTo(50f, 92f); cone.lineTo(70f, 92f); cone.lineTo(80f, 126f); cone.lineTo(40f, 126f); cone.close()
            drawPath(cone, c, alpha = 0.08f + 0.2f * lv)
        }
    } }
}

/**
 * One animated character in a 120x140 box scaled to [heightDp]. A single frame clock drives it and only runs while it's
 * composed; with nothing going on ([AssistantMode.IDLE]) it ticks at about 10 fps to spare old tablets' batteries.
 */
@Composable
fun AssistantCharacter(style: Int, mode: AssistantMode, mic: Float, heightDp: Int, modifier: Modifier = Modifier, look: AssistantLook = AssistantLook()) {
    val modeNow by rememberUpdatedState(mode)
    val micNow by rememberUpdatedState(mic)
    val brushes = remember(look, style) { LookBrushes(look, style) }
    var clock by remember { mutableFloatStateOf(0f) }
    var level by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        var start = 0L
        while (true) {
            if (modeNow == AssistantMode.IDLE) delay(90)
            withFrameNanos { now ->
                if (start == 0L) start = now
                clock = (now - start) / 1e9f
                level += (assistantLevel(modeNow, micNow, clock) - level) * 0.35f
            }
        }
    }
    val accent = if (mode == AssistantMode.ERROR) ErrorRed else accentSwatch(look)?.let { Color(it.light) } ?: Amber
    Canvas(modifier.size(assistantWidthDp(heightDp).dp, heightDp.dp)) {
        val k = size.height / 140f
        val t = clock; val lv = level; val blink = assistantBlink(t)
        scale(k, k, Offset.Zero) {
            when (style) {
                ASSISTANT_DRONE -> drone(t, mode, lv, blink, accent, look, brushes)
                ASSISTANT_ORB -> orb(t, mode, lv, blink, accent, look)
                else -> robot(t, mode, lv, blink, accent, look, brushes)
            }
        }
    }
}

private val PreviewModes = arrayOf(AssistantMode.IDLE, AssistantMode.LISTENING, AssistantMode.THINKING, AssistantMode.SPEAKING)
private val PreviewNames = arrayOf("Idle", "Listening", "Thinking", "Speaking")

/** [AssistantCharacter] for Settings: walks through idle, listening, thinking and speaking every two seconds, naming the state. */
@Composable
fun AssistantPreview(style: Int, look: AssistantLook) {
    var step by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(2000); step = (step + 1) % PreviewModes.size } }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        AssistantCharacter(style, PreviewModes[step], 0.6f, 96, look = look)
        Text(PreviewNames[step], color = TextDim, fontSize = 12.sp)
    }
}

/**
 * The assistant character in a bottom corner with the conversation in a speech bubble beside it, instead of the
 * bottom [VoiceOverlay]. Only the character and bubble take touches, so the dashboard stays usable around them.
 * Tapping either during a turn cancels it; tapping the idle character ([showIdle]) starts one when [canTalk].
 */
@Composable
fun AssistantOverlay(
    s: VoiceState?, level: Float, style: Int, corner: Int, size: Int, showIdle: Boolean, hideIdle: Boolean,
    canTalk: Boolean, onTalk: () -> Unit, onStop: () -> Unit, look: AssistantLook = AssistantLook(),
) {
    val visible = s != null || (showIdle && !hideIdle)
    val pop by animateFloatAsState(if (visible) 1f else 0f, tween(200), label = "assistantPop")
    // Keep the last turn around so its bubble fades out with the character instead of vanishing.
    val last = remember { arrayOfNulls<VoiceState>(1) }
    if (s != null) last[0] = s
    if (!visible && pop == 0f) return
    val shown = s ?: if (!visible) last[0] else null
    val right = corner == 0
    val h = assistantHeightDp(size)
    val cfg = LocalConfiguration.current
    Box(Modifier.fillMaxSize().padding(20.dp), contentAlignment = if (right) Alignment.BottomEnd else Alignment.BottomStart) {
        Row(
            Modifier.graphicsLayer {
                val k = 0.6f + 0.4f * pop
                scaleX = k; scaleY = k; alpha = pop
                transformOrigin = TransformOrigin(if (right) 1f else 0f, 1f)
            },
            verticalAlignment = Alignment.Bottom,
        ) {
            val say: @Composable () -> Unit = {
                if (shown != null && assistantHasText(shown)) {
                    AssistantBubble(
                        shown, assistantBubbleMaxWidthDp(cfg.screenWidthDp, h), assistantBubbleMaxHeightDp(cfg.screenHeightDp),
                        Modifier.padding(bottom = (h * 0.2f).dp), onStop,
                    )
                    AssistantTail(right, Modifier.padding(bottom = (h * 0.2f + 14).dp).offset(x = if (right) (-1).dp else 1.dp))
                    Spacer(Modifier.width(4.dp))
                }
            }
            val face: @Composable () -> Unit = {
                Box(
                    Modifier.clickable(remember { MutableInteractionSource() }, null) {
                        if (s != null) onStop() else if (visible && canTalk) onTalk()
                    },
                ) { AssistantCharacter(style, assistantMode(s), level, h, look = look) }
            }
            if (right) { say(); face() } else { face(); say() }
        }
    }
}

/** The character centred at the foot of [VoiceOverlay], in place of its colour bar. */
@Composable
fun AssistantFoot(style: Int, s: VoiceState, level: Float, size: Int, look: AssistantLook = AssistantLook()) {
    Box(Modifier.fillMaxWidth().padding(bottom = 8.dp), contentAlignment = Alignment.Center) {
        AssistantCharacter(style, assistantMode(s), level, assistantFootHeightDp(size), look = look)
    }
}

private fun assistantHasText(s: VoiceState) =
    s.phase == VoicePhase.LISTENING || s.phase == VoicePhase.THINKING || s.heard.isNotEmpty() || s.reply.isNotEmpty()

/** The same look as [VoiceOverlay]'s bubble; the reply may grow while it streams in, so it scrolls to the end. */
@Composable
private fun AssistantBubble(s: VoiceState, maxWidthDp: Int, maxHeightDp: Int, modifier: Modifier, onClose: () -> Unit) {
    val shape = RoundedCornerShape(24.dp)
    val scroll = rememberScrollState()
    LaunchedEffect(s.reply.length, s.heard.length) { withFrameNanos { }; scroll.scrollTo(scroll.maxValue) }
    Box(
        modifier.widthIn(min = 120.dp, max = maxWidthDp.dp).heightIn(max = maxHeightDp.dp).shadow(16.dp, shape)
            .border(1.dp, Color(0x33FFFFFF), shape).clip(shape).background(CardBg).clickable(onClick = onClose),
    ) {
        Column(Modifier.verticalScroll(scroll).padding(horizontal = 20.dp, vertical = 14.dp)) {
            when {
                s.phase == VoicePhase.LISTENING -> Text("Listening…", color = Color.White, fontSize = 18.sp)
                s.heard.isNotEmpty() -> Text("“${s.heard}”", color = TextDim, fontSize = 15.sp)
            }
            when {
                s.phase == VoicePhase.ERROR -> Text(s.reply, color = ErrorRed, fontSize = 17.sp)
                s.reply.isNotEmpty() -> Text(s.reply, color = Color.White, fontSize = 17.sp)
                s.phase == VoicePhase.THINKING -> Text("…", color = Color.White, fontSize = 17.sp)
            }
        }
    }
}

/** The little point from the bubble towards the character; [right] means the character is on the bubble's right. */
@Composable
private fun AssistantTail(right: Boolean, modifier: Modifier) {
    Canvas(modifier.size(9.dp, 18.dp)) {
        val w = size.width; val h = size.height
        val x0 = if (right) 0f else w; val x1 = if (right) w else 0f
        val p = Path().apply { moveTo(x0, 0f); lineTo(x1, h / 2); lineTo(x0, h); close() }
        drawPath(p, CardBg)
        val edge = Path().apply { moveTo(x0, 0f); lineTo(x1, h / 2); lineTo(x0, h) }
        drawPath(edge, Color(0x33FFFFFF), style = Stroke(1.dp.toPx()))
    }
}
