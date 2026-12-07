package home.kiosk

import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerQueueTest {
    private val q = PlayerQueue()
    private fun start(url: String) = listOf(PlayerAction.StartMusic(url))

    @Test fun startsIdle() {
        assertEquals(EspPlayer.IDLE, q.state)
        assertEquals(emptyList<PlayerAction>(), q.pause())
        assertEquals(emptyList<PlayerAction>(), q.resume())
        assertEquals(emptyList<PlayerAction>(), q.stop())
    }

    @Test fun playingReplacesWhatWasThere() {
        assertEquals(start("a"), q.play("a", enqueue = false))
        q.play("b", enqueue = true)
        assertEquals(start("c"), q.play("c", enqueue = false)) // drops a and the queued b
        assertEquals(EspPlayer.PLAYING, q.state)
        assertEquals(listOf(PlayerAction.StopMusic), q.trackFinished())
        assertEquals(EspPlayer.IDLE, q.state)
    }

    @Test fun enqueuedTracksFollowInOrder() {
        q.play("a", enqueue = false)
        assertEquals(emptyList<PlayerAction>(), q.play("b", enqueue = true))
        q.play("c", enqueue = true)
        assertEquals(start("b"), q.trackFinished())
        assertEquals(start("c"), q.trackFinished())
        assertEquals(EspPlayer.PLAYING, q.state)
        assertEquals(listOf(PlayerAction.StopMusic), q.trackFinished())
        assertEquals(EspPlayer.IDLE, q.state)
    }

    @Test fun enqueueingWhileIdleJustPlays() {
        assertEquals(start("a"), q.play("a", enqueue = true))
        assertEquals(EspPlayer.PLAYING, q.state)
    }

    @Test fun pauseAndResume() {
        q.play("a", enqueue = false)
        assertEquals(listOf(PlayerAction.PauseMusic), q.pause())
        assertEquals(EspPlayer.PAUSED, q.state)
        assertEquals(emptyList<PlayerAction>(), q.pause())
        assertEquals(listOf(PlayerAction.ResumeMusic), q.resume())
        assertEquals(EspPlayer.PLAYING, q.state)
    }

    @Test fun stopClearsTheQueue() {
        q.play("a", enqueue = false)
        q.play("b", enqueue = true)
        assertEquals(listOf(PlayerAction.StopMusic, PlayerAction.StopAnnouncement), q.stop())
        assertEquals(EspPlayer.IDLE, q.state)
        assertEquals(start("c"), q.play("c", enqueue = true)) // b is gone
        assertEquals(listOf(PlayerAction.StopMusic), q.trackFinished())
    }

    @Test fun aFailedTrackGoesIdleWithNothingLeftQueued() {
        q.play("a", enqueue = false)
        q.play("b", enqueue = true)
        assertEquals(listOf(PlayerAction.StopMusic), q.trackFailed())
        assertEquals(EspPlayer.IDLE, q.state)
    }

    @Test fun anAnnouncementPausesTheMusicAndGivesItBack() {
        q.play("a", enqueue = false)
        assertEquals(listOf(PlayerAction.PauseMusic, PlayerAction.StartAnnouncement("x")), q.announce("x"))
        assertEquals(EspPlayer.ANNOUNCING, q.state)
        assertEquals(emptyList<PlayerAction>(), q.pause()) // not while announcing
        assertEquals(listOf(PlayerAction.ResumeMusic), q.announcementFinished())
        assertEquals(EspPlayer.PLAYING, q.state)
    }

    @Test fun anAnnouncementLeavesPausedOrIdleMusicAlone() {
        assertEquals(listOf(PlayerAction.StartAnnouncement("x")), q.announce("x"))
        assertEquals(EspPlayer.ANNOUNCING, q.state)
        assertEquals(emptyList<PlayerAction>(), q.announcementFinished())
        assertEquals(EspPlayer.IDLE, q.state)
        q.play("a", enqueue = false)
        q.pause()
        q.announce("y")
        assertEquals(emptyList<PlayerAction>(), q.announcementFinished())
        assertEquals(EspPlayer.PAUSED, q.state)
    }

    @Test fun aSecondAnnouncementDoesNotPauseTwiceAndStopEndsIt() {
        q.play("a", enqueue = false)
        q.announce("x")
        assertEquals(listOf(PlayerAction.StartAnnouncement("y")), q.announce("y"))
        assertEquals(listOf(PlayerAction.StopMusic, PlayerAction.StopAnnouncement), q.stop())
        assertEquals(EspPlayer.IDLE, q.state)
    }

    @Test fun musicStartedDuringAnAnnouncementWaitsForIt() {
        q.announce("x")
        assertEquals(start("a"), q.play("a", enqueue = false))
        assertEquals(EspPlayer.ANNOUNCING, q.state) // the player won't start it yet
        assertEquals(listOf(PlayerAction.ResumeMusic), q.announcementFinished())
        assertEquals(EspPlayer.PLAYING, q.state)
    }
}
