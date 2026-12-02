package home.kiosk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimerListCardTest {
    private val now = parseIso("2026-12-02T12:00:00+00:00")!!.time

    private fun timer(id: String, status: String = "active", name: String? = null, finishes: String? = null, ended: String? = null, paused: Double? = null, created: Double = 300.0) =
        ListTimer(
            id, name, status, created, created, finishes?.let { parseIso(it)!!.time }, ended?.let { parseIso(it)!!.time }, paused,
        )

    private fun json(s: String) = JSONObject(s)

    private fun raw(id: String, status: String = "active") =
        """{"timer_id":"$id","name":null,"status":"$status","created_duration":300.0,"total_duration":300.0,"finishes_at":null,"ended_at":null,"paused_remaining":null}"""

    @Test fun snapshotThenChanges() {
        var list = applyTimerListMessage(emptyList(), json("""{"type":"timers","timers":[${raw("a")},${raw("b")}]}"""))
        assertEquals(listOf("a", "b"), list.map { it.id })
        list = applyTimerListMessage(list, json("""{"type":"change","event_type":"created","timer":${raw("c")}}"""))
        assertEquals(listOf("a", "b", "c"), list.map { it.id })
        list = applyTimerListMessage(list, json("""{"type":"change","event_type":"paused","timer":${raw("b", "paused")}}"""))
        assertEquals(listOf("active", "paused", "active"), list.map { it.status })
        list = applyTimerListMessage(list, json("""{"type":"change","event_type":"removed","timer":${raw("a")}}"""))
        assertEquals(listOf("b", "c"), list.map { it.id })
        list = applyTimerListMessage(list, json("""{"type":"timers","timers":[${raw("z")}]}"""))
        assertEquals(listOf("z"), list.map { it.id }) // a later snapshot replaces everything
    }

    @Test fun remainingByStatus() {
        assertEquals(90.0, timerRemaining(timer("a", finishes = "2026-12-02T12:01:30+00:00"), now), 0.001)
        assertEquals(0.0, timerRemaining(timer("a", finishes = "2026-12-02T11:59:00+00:00"), now), 0.001)
        assertEquals(42.5, timerRemaining(timer("p", "paused", paused = 42.5), now), 0.001)
        assertEquals(0.0, timerRemaining(timer("f", "finished", ended = "2026-12-02T11:59:00+00:00"), now), 0.001)
    }

    @Test fun visibilityWindow() {
        assertTrue(timerVisible(timer("f", "finished", ended = "2026-12-02T11:56:00+00:00"), now)) // 4 min ago
        assertFalse(timerVisible(timer("f", "finished", ended = "2026-12-02T11:54:00+00:00"), now)) // 6 min ago
        assertFalse(timerVisible(timer("c", "cancelled"), now))
        assertTrue(timerVisible(timer("p", "paused", paused = 5.0), now))
    }

    @Test fun sortFinishedActivePausedThenSoonest() {
        val sorted = sortTimers(
            listOf(
                timer("paused", "paused", paused = 10.0),
                timer("late", finishes = "2026-12-02T12:10:00+00:00"),
                timer("done", "finished", ended = "2026-12-02T11:59:00+00:00"),
                timer("soon", finishes = "2026-12-02T12:01:00+00:00"),
            ),
            now,
        )
        assertEquals(listOf("done", "soon", "late", "paused"), sorted.map { it.id })
    }

    @Test fun formatting() {
        assertEquals("0:59", formatTimerRemaining(59.0))
        assertEquals("10:00", formatTimerRemaining(600.0))
        assertEquals("1:02:05", formatTimerRemaining(3725.0))
        assertEquals("0:10", formatTimerRemaining(9.2))
    }

    @Test fun displayName() {
        assertEquals("Pasta", timerDisplayName(timer("a", name = "Pasta")))
        assertEquals("5 minutes", timerDisplayName(timer("a", created = 300.0)))
        assertEquals("1 hour 1 minute 1 second", timerDisplayName(timer("a", created = 3661.0)))
    }

    @Test fun rendererDispatch() {
        assertEquals(Renderer.TIMER_LIST, rendererOf(json("""{"type":"timer-list","entity":"timer_list.kitchen"}""")))
    }
}
