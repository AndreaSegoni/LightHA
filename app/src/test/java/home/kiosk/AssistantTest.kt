package home.kiosk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantTest {
    @Test fun sizesMapToHeights() {
        assertEquals(88, assistantHeightDp(0))
        assertEquals(120, assistantHeightDp(1))
        assertEquals(152, assistantHeightDp(2))
        assertEquals(120, assistantHeightDp(9))
        assertEquals(102, assistantWidthDp(120)) // 120 * 6 / 7, rounded down
    }

    @Test fun bottomBubbleCharacterIsSmallerThanTheCornerOne() {
        assertEquals(56, assistantFootHeightDp(0))
        assertEquals(72, assistantFootHeightDp(1))
        assertEquals(96, assistantFootHeightDp(2))
        for (i in 0..2) assertTrue(assistantFootHeightDp(i) < assistantHeightDp(i))
    }

    @Test fun bubbleIsClampedToWhatTheScreenLeaves() {
        assertEquals(360, assistantBubbleMaxWidthDp(1280, 152))
        assertEquals(160, assistantBubbleMaxWidthDp(300, 152))
        assertEquals(800 * 2 / 5, assistantBubbleMaxHeightDp(800))
    }

    @Test fun modeFollowsTheVoicePhase() {
        assertEquals(AssistantMode.IDLE, assistantMode(null))
        assertEquals(AssistantMode.LISTENING, assistantMode(VoiceState(VoicePhase.LISTENING)))
        assertEquals(AssistantMode.THINKING, assistantMode(VoiceState(VoicePhase.THINKING)))
        assertEquals(AssistantMode.SPEAKING, assistantMode(VoiceState(VoicePhase.SPEAKING)))
        assertEquals(AssistantMode.ERROR, assistantMode(VoiceState(VoicePhase.ERROR)))
        assertEquals(AssistantMode.IDLE, assistantMode(VoiceState(VoicePhase.DONE)))
    }

    @Test fun blinksBrieflyEveryFewSeconds() {
        assertEquals(0.1f, assistantBlink(0.05f), 0f)
        assertEquals(1f, assistantBlink(1f), 0f)
        assertEquals(0.1f, assistantBlink(3.65f), 0f)
    }

    @Test fun levelStaysInRange() {
        assertEquals(0.7f, assistantLevel(AssistantMode.LISTENING, 0.7f, 1f), 0f)
        assertEquals(1f, assistantLevel(AssistantMode.LISTENING, 5f, 1f), 0f)
        assertEquals(0f, assistantLevel(AssistantMode.IDLE, 0.9f, 1f), 0f)
        for (i in 0..200) assertTrue(assistantLevel(AssistantMode.SPEAKING, 0f, i * 0.05f) in 0f..1f)
    }

    @Test fun orbOutlineHasAllPointsAroundTheCentre() {
        val p = orbPoints(1.3f, 34f, 0.1f, 3f, 60f, 80f)
        assertEquals(ORB_POINTS * 2, p.size)
        for (i in 0 until ORB_POINTS) {
            val d = Math.hypot((p[2 * i] - 60f).toDouble(), (p[2 * i + 1] - 80f).toDouble())
            assertTrue(d in 34.0 * 0.7..34.0 * 1.3)
        }
        // No wobble: the first point is straight to the right of the centre.
        val flat = orbPoints(0f, 30f, 0f, 1f, 10f, 20f, 8)
        assertEquals(40f, flat[0], 0.001f)
        assertEquals(20f, flat[1], 0.001f)
        assertEquals(16, flat.size)
    }

    private val styles = listOf(ASSISTANT_ROBOT, ASSISTANT_DRONE, ASSISTANT_ORB)

    @Test fun defaultLookIsTodaysColours() {
        val robot = bodyColors(AssistantLook(), ASSISTANT_ROBOT)
        assertEquals(0xFF3A3E48.toInt(), robot.light)
        assertEquals(0xFF23262D.toInt(), robot.dark)
        val drone = bodyColors(AssistantLook(), ASSISTANT_DRONE)
        assertEquals(0xFFE9EBEF.toInt(), drone.light)
        assertEquals(0xFFAEB3BD.toInt(), drone.dark)
        assertEquals(null, accentSwatch(AssistantLook()))
        assertEquals(1f, glowScale(AssistantLook()), 0f)
        // Nothing stored: every character's look is the default one.
        for (s in styles) assertEquals(AssistantLook(), lookFor(s) { _, d -> d })
    }

    @Test fun everyPaletteIndexResolvesToALightAndDarkPair() {
        assertEquals(11, ASSISTANT_SWATCHES.size)
        assertEquals(ASSISTANT_SWATCHES.size, ASSISTANT_SWATCHES.map { it.name }.toSet().size)
        for (i in ASSISTANT_SWATCHES.indices) {
            val s = bodyColors(AssistantLook(body = i), ASSISTANT_ROBOT)
            assertEquals(ASSISTANT_SWATCHES[i].light, s.light)
            assertEquals(ASSISTANT_SWATCHES[i].dark, s.dark)
            assertTrue(s.light != s.dark)
            assertEquals(s.light, bodyColors(AssistantLook(body = i), ASSISTANT_DRONE).light)
        }
        assertEquals(ASSISTANT_SWATCHES[3].light, accentSwatch(AssistantLook(accent = 3))!!.light)
    }

    @Test fun outOfRangeValuesFallBackToTheDefault() {
        for (bad in listOf(-7, -1, 11, 99)) {
            assertEquals(0xFF3A3E48.toInt(), bodyColors(AssistantLook(body = bad), ASSISTANT_ROBOT).light)
            assertEquals(0xFFE9EBEF.toInt(), bodyColors(AssistantLook(body = bad), ASSISTANT_DRONE).light)
            assertEquals(null, accentSwatch(AssistantLook(accent = bad)))
        }
        assertEquals(null, accentSwatch(AssistantLook(accent = 0))) // Graphite can't light a face
        assertEquals(0, assistantPick(3, 3))
        assertEquals(0, assistantPick(-2, 3))
        assertEquals(2, assistantPick(2, 3))
        assertEquals(1f, glowScale(AssistantLook(glow = 42)), 0f)
        // Garbage in every pref still resolves to the default look's colours.
        for (s in styles) {
            val l = lookFor(s) { _, _ -> 99 }
            assertEquals(bodyColors(AssistantLook(), s).light, bodyColors(l, s).light)
            assertEquals(null, accentSwatch(l))
        }
    }

    @Test fun glowScalesTheHalo() {
        assertEquals(0.6f, glowScale(AssistantLook(glow = 0)), 0f)
        assertEquals(1f, glowScale(AssistantLook(glow = 1)), 0f)
        assertEquals(1.4f, glowScale(AssistantLook(glow = 2)), 0f)
    }

    @Test fun eachCharacterKeepsItsOwnPrefKeys() {
        val keys = styles.flatMap { s -> assistantOptions(s).map { assistantKey(s, it.id) } }
        assertEquals(keys.size, keys.toSet().size)
        assertTrue(keys.all { it.startsWith("assistant_") })
        assertTrue("assistant_robot_body" in keys && "assistant_drone_rotors" in keys && "assistant_orb_core" in keys)
        // Changing the robot's body doesn't touch the drone's.
        val stored = mapOf("assistant_robot_body" to 5)
        assertEquals(5, lookFor(ASSISTANT_ROBOT) { k, d -> stored[k] ?: d }.body)
        assertEquals(-1, lookFor(ASSISTANT_DRONE) { k, d -> stored[k] ?: d }.body)
    }

    @Test fun optionDefaultsAreAmongTheirChoices() {
        for (s in styles) for (o in assistantOptions(s)) {
            if (o.choices.isNotEmpty()) assertTrue("${o.id} default", o.choices.any { it.first == o.def })
            else assertEquals(-1, o.def)
        }
    }
}
