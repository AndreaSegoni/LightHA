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
}
