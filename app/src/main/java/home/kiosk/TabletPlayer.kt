package home.kiosk

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import kotlin.math.roundToInt

/**
 * The tablet as Home Assistant's media player: plays the URLs HA sends, with [PlayerQueue] deciding what to do and
 * this class doing it with Android's MediaPlayer. Music takes audio focus, so a voice turn (or anything else that
 * asks for it) pauses it and it carries on afterwards. Announcements play over the music and then let it go on.
 * Call it from the main thread only (the MediaPlayer callbacks arrive there too); [status] may be read anywhere.
 * [onChange] says the state HA shows has changed.
 */
class TabletPlayer(context: Context, private val log: (String) -> Unit, private val onChange: () -> Unit) {
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val queue = PlayerQueue()
    private var music: MediaPlayer? = null
    private var musicReady = false
    private var announcer: MediaPlayer? = null
    private var focusRequest: AudioFocusRequest? = null
    private var hasFocus = false
    /** Paused because something else took focus for a moment: resume when it's back. */
    private var focusPaused = false
    /** Volume to go back to on unmute, before Android 6 (which has no stream mute); -1 while not muted. */
    private var volumeBeforeMute = -1

    fun status() = EspPlayerStatus(queue.state, volume(), muted())

    /** Carries out one command from HA; relative media URLs and HA's internal address become [baseUrl]'s. */
    fun command(c: EspPlayerCommand, baseUrl: String) {
        c.volume?.let { setVolume(it) }
        val url = c.mediaUrl?.takeIf { it.isNotEmpty() }?.let { espReplyUrl(it, baseUrl) }
        if (url != null) {
            run(if (c.announcement) queue.announce(url) else queue.play(url, c.command == EspPlayer.ENQUEUE))
        } else {
            when (c.command) {
                EspPlayer.PLAY -> run(queue.resume())
                EspPlayer.PAUSE -> { focusPaused = false; run(queue.pause()) }
                EspPlayer.STOP -> stop()
                EspPlayer.MUTE -> setMuted(true)
                EspPlayer.UNMUTE -> setMuted(false)
                EspPlayer.VOLUME_UP -> stepVolume(1)
                EspPlayer.VOLUME_DOWN -> stepVolume(-1)
                else -> Unit
            }
        }
        onChange()
    }

    /** Stops and forgets everything (HA's stop, or the setting turned off). */
    fun stop() { focusPaused = false; run(queue.stop()) }

    private fun run(actions: List<PlayerAction>) {
        for (a in actions) when (a) {
            is PlayerAction.StartMusic -> startMusic(a.url)
            PlayerAction.PauseMusic -> if (musicReady) runCatching { music?.pause() }
            PlayerAction.ResumeMusic -> { requestFocus(); if (musicReady) runCatching { music?.start() } }
            PlayerAction.StopMusic -> { releaseMusic(); abandonFocus() }
            is PlayerAction.StartAnnouncement -> startAnnouncement(a.url)
            PlayerAction.StopAnnouncement -> releaseAnnouncer()
        }
        onChange()
    }

    private fun startMusic(url: String) {
        releaseMusic()
        requestFocus()
        val p = MediaPlayer()
        music = p
        try {
            p.setAudioAttributes(attributes(AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_MUSIC))
            p.setDataSource(url)
            p.setOnPreparedListener {
                if (music !== p) return@setOnPreparedListener
                musicReady = true
                if (queue.state == EspPlayer.PLAYING) p.start() // not while an announcement or a focus loss has it waiting
            }
            p.setOnCompletionListener { if (music === p) run(queue.trackFinished()) }
            p.setOnErrorListener { _, what, extra ->
                if (music === p) { log("Media player error $what/$extra"); run(queue.trackFailed()) }
                true
            }
            p.prepareAsync()
        } catch (e: Exception) {
            log("Couldn't play the media: $e")
            run(queue.trackFailed())
        }
    }

    private fun startAnnouncement(url: String) {
        releaseAnnouncer()
        val p = MediaPlayer()
        announcer = p
        val done = {
            if (announcer === p) { releaseAnnouncer(); run(queue.announcementFinished()) }
        }
        try {
            val usage = if (Build.VERSION.SDK_INT >= 26) AudioAttributes.USAGE_ASSISTANT else AudioAttributes.USAGE_MEDIA
            p.setAudioAttributes(attributes(usage, AudioAttributes.CONTENT_TYPE_SPEECH))
            p.setDataSource(url)
            p.setOnPreparedListener { if (announcer === p) p.start() }
            p.setOnCompletionListener { done() }
            p.setOnErrorListener { _, what, extra -> log("Announcement error $what/$extra"); done(); true }
            p.prepareAsync()
        } catch (e: Exception) {
            log("Couldn't play the announcement: $e")
            done()
        }
    }

    private fun releaseMusic() {
        music?.let { runCatching { it.release() } }
        music = null
        musicReady = false
    }

    private fun releaseAnnouncer() {
        announcer?.let { runCatching { it.release() } }
        announcer = null
    }

    private fun attributes(usage: Int, content: Int) = AudioAttributes.Builder().setUsage(usage).setContentType(content).build()

    private fun onFocus(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (queue.state == EspPlayer.PLAYING) { focusPaused = true; run(queue.pause()) }
            AudioManager.AUDIOFOCUS_LOSS -> { focusPaused = false; hasFocus = false; run(queue.pause()) }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> music?.setVolume(0.2f, 0.2f)
            AudioManager.AUDIOFOCUS_GAIN -> {
                music?.setVolume(1f, 1f)
                if (focusPaused) { focusPaused = false; run(queue.resume()) }
            }
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { onFocus(it) }

    private fun requestFocus() {
        if (hasFocus) return
        val result = if (Build.VERSION.SDK_INT >= 26) {
            val r = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes(AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_MUSIC))
                .setOnAudioFocusChangeListener(focusListener).build()
            focusRequest = r
            audio.requestAudioFocus(r)
        } else {
            @Suppress("DEPRECATION") audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
        hasFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED // if it's refused, play anyway: a wall tablet's job is to be heard
    }

    private fun abandonFocus() {
        if (Build.VERSION.SDK_INT >= 26) {
            focusRequest?.let { audio.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION") audio.abandonAudioFocus(focusListener)
        }
        focusRequest = null
        hasFocus = false
    }

    private fun maxVolume() = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

    private fun volume() = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVolume()

    private fun muted() = if (Build.VERSION.SDK_INT >= 23) audio.isStreamMute(AudioManager.STREAM_MUSIC) else volumeBeforeMute >= 0

    private fun setIndex(i: Int) {
        runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, i.coerceIn(0, maxVolume()), 0) }.onFailure { log("volume: $it") }
    }

    private fun setVolume(v: Float) = setIndex((v.coerceIn(0f, 1f) * maxVolume()).roundToInt())

    private fun stepVolume(by: Int) = setIndex(audio.getStreamVolume(AudioManager.STREAM_MUSIC) + by)

    private fun setMuted(on: Boolean) {
        if (Build.VERSION.SDK_INT >= 23) {
            runCatching { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (on) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0) }
        } else if (on && volumeBeforeMute < 0) {
            volumeBeforeMute = audio.getStreamVolume(AudioManager.STREAM_MUSIC); setIndex(0)
        } else if (!on && volumeBeforeMute >= 0) {
            setIndex(volumeBeforeMute); volumeBeforeMute = -1
        }
    }
}
