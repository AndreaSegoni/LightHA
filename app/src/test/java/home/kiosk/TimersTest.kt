package home.kiosk

import org.junit.Assert.assertEquals
import org.junit.Test

class TimersTest {
    // Shape from HA 2026.10's HassTimerStatus via /api/intent/handle.
    private val response = """{"response_type":"action_done","speech_slots":{"timers":[
        {"id":"a","name":"pasta","device_id":"me","is_active":true,"total_seconds_left":117},
        {"id":"b","name":"","device_id":"me","is_active":false,"total_seconds_left":30},
        {"id":"c","name":"eggs","device_id":"other","is_active":true,"total_seconds_left":10}]}}"""

    @Test fun keepsThisTabletsTimersSoonestFirst() {
        val t = parseTimers(response, "me", 1_000)
        assertEquals(listOf("b", "a"), t.map { it.id })
        assertEquals(107, t[1].secondsLeft(11_000))
        assertEquals(30, t[0].secondsLeft(99_000)) // paused
        assertEquals(0, t[1].secondsLeft(999_000))
        assertEquals(emptyList<AssistTimer>(), parseTimers("""{"speech":{}}""", "me", 0))
    }

    @Test fun satelliteTimersStartPauseAndCancel() {
        val polled = parseTimers(response, "me", 1_000)
        fun ev(type: Int, id: String = "t1", left: Int = 600, active: Boolean = true) = EspTimerEvent(type, id, "pizza", 600, left, active)
        val started = satelliteTimerStep(polled, ev(EspTimer.STARTED), 5_000)
        assertEquals(null, started.ring)
        assertEquals(listOf("b", "a", "t1"), started.timers.map { it.id }) // merged by id: the polled ones are untouched
        assertEquals(true, started.timers.last().satellite)
        assertEquals(590, started.timers.last().secondsLeft(15_000))
        val paused = satelliteTimerStep(started.timers, ev(EspTimer.UPDATED, left = 412, active = false), 20_000)
        assertEquals(3, paused.timers.size) // replaced, not added again
        assertEquals(412, paused.timers.last().secondsLeft(99_000)) // frozen
        val cancelled = satelliteTimerStep(paused.timers, ev(EspTimer.CANCELLED), 21_000)
        assertEquals(listOf("b", "a"), cancelled.timers.map { it.id })
        assertEquals(null, cancelled.ring)
    }

    @Test fun aFinishedSatelliteTimerIsRemovedAndRings() {
        val running = satelliteTimerStep(emptyList(), EspTimerEvent(EspTimer.STARTED, "t2", "", 60, 60, true), 0).timers
        val unnamed = satelliteTimerStep(running, EspTimerEvent(EspTimer.FINISHED, "t2", "", 60, 0, false), 60_000)
        assertEquals(emptyList<AssistTimer>(), unnamed.timers)
        assertEquals("1 minute timer finished", unnamed.ring)
        val named = satelliteTimerStep(emptyList(), EspTimerEvent(EspTimer.FINISHED, "t3", "pasta", 600, 0, false), 0) // missed its start: still rings
        assertEquals("Pasta finished", named.ring)
    }

    @Test fun theSameTimerRingingTwiceInAFewSecondsRingsOnce() {
        assertEquals(true, ringIsNew(null, "Pasta finished", 1_000))
        assertEquals(false, ringIsNew("Pasta finished" to 1_000L, "Pasta finished", 3_000)) // satellite event, then HA's push
        assertEquals(true, ringIsNew("Pasta finished" to 1_000L, "Pasta finished", 6_000)) // a genuinely new ring
        assertEquals(true, ringIsNew("Pasta finished" to 1_000L, "Eggs finished", 2_000))
    }

    @Test fun clockFormats() {
        assertEquals("1:15", clock(75))
        assertEquals("0:05", clock(5))
        assertEquals("1:02:05", clock(3725))
    }
}
