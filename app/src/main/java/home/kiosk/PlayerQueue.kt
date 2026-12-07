package home.kiosk

/** What the Android player has to do after a [PlayerQueue] change. */
sealed interface PlayerAction {
    /** Load [url] as the music; it starts once ready if the queue says [EspPlayer.PLAYING] by then. */
    data class StartMusic(val url: String) : PlayerAction
    object PauseMusic : PlayerAction
    object ResumeMusic : PlayerAction
    /** Release the music player and give up audio focus. */
    object StopMusic : PlayerAction
    data class StartAnnouncement(val url: String) : PlayerAction
    object StopAnnouncement : PlayerAction
}

/**
 * The media player's logic without Android: what is playing, what waits, and what a command should do. Pure JVM so
 * tests can run it; [TabletPlayer] carries out the [PlayerAction]s it returns. Only the main thread changes it; the
 * fields are volatile so [state] can be read from the socket threads.
 */
class PlayerQueue {
    private val waiting = ArrayDeque<String>()
    @Volatile private var current: String? = null
    /** The music should be audible (it isn't while an announcement is on). */
    @Volatile private var playing = false
    @Volatile private var announcement: String? = null

    /** An [EspPlayer] state. */
    val state: Int get() = when {
        announcement != null -> EspPlayer.ANNOUNCING
        current == null -> EspPlayer.IDLE
        playing -> EspPlayer.PLAYING
        else -> EspPlayer.PAUSED
    }

    /** Plays [url] now, dropping what was queued; with [enqueue] it goes after the queue, unless nothing is playing. */
    fun play(url: String, enqueue: Boolean): List<PlayerAction> {
        if (enqueue && current != null) { waiting += url; return emptyList() }
        waiting.clear()
        current = url
        playing = true
        return listOf(PlayerAction.StartMusic(url))
    }

    fun pause(): List<PlayerAction> {
        if (current == null || !playing || announcement != null) return emptyList()
        playing = false
        return listOf(PlayerAction.PauseMusic)
    }

    fun resume(): List<PlayerAction> {
        if (current == null || playing || announcement != null) return emptyList()
        playing = true
        return listOf(PlayerAction.ResumeMusic)
    }

    /** Stops everything, announcement included. */
    fun stop(): List<PlayerAction> {
        val busy = current != null || announcement != null
        waiting.clear(); current = null; playing = false; announcement = null
        return if (busy) listOf(PlayerAction.StopMusic, PlayerAction.StopAnnouncement) else emptyList()
    }

    /** The track ended: the next one, or idle. */
    fun trackFinished(): List<PlayerAction> {
        val next = waiting.removeFirstOrNull()
        current = next
        playing = next != null
        return listOf(if (next != null) PlayerAction.StartMusic(next) else PlayerAction.StopMusic)
    }

    /** The track couldn't play (bad URL, unsupported format): back to idle, nothing left queued. */
    fun trackFailed(): List<PlayerAction> {
        waiting.clear(); current = null; playing = false
        return listOf(PlayerAction.StopMusic)
    }

    /** Plays [url] over the music, which waits paused and goes on after it. */
    fun announce(url: String): List<PlayerAction> {
        val pause = announcement == null && current != null && playing
        announcement = url
        return listOfNotNull(PlayerAction.PauseMusic.takeIf { pause }, PlayerAction.StartAnnouncement(url))
    }

    /** The announcement ended or failed: the music carries on if it was playing. */
    fun announcementFinished(): List<PlayerAction> {
        announcement = null
        return if (current != null && playing) listOf(PlayerAction.ResumeMusic) else emptyList()
    }
}
