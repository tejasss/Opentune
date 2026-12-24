package com.opentune.playback

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.opentune.data.DebugLog as Log
import com.opentune.data.model.Song
import com.opentune.data.model.durationMillis
import com.opentune.data.together.Focus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A few seconds of a song, to hear before deciding to add it somewhere: a
 * player of its own, apart from the app's, so its queue, its history and what
 * it has learned about the listener are left alone, and nothing is counted as
 * played. It reads songs through [SongSources], so a song is found the way the
 * main player finds it, and the cache it fills is shared.
 *
 * It starts a little way in, where a song has usually got going, and ends by
 * itself after [PREVIEW_MS] with a short fade. One song at a time: starting
 * another stops the first. By itself it asks for no audio focus, so whoever
 * uses this pauses the main player first and carries on afterwards. Where the
 * music mustn't stop (in a Listen together room, where pausing could pause
 * everyone), it plays over it instead, with the music ducked.
 *
 * Main thread only.
 */
@OptIn(UnstableApi::class)
class TrackPreview(context: Context, private val onFailed: (Song) -> Unit = {}) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val sources by lazy { SongSources(app) }
    private var player: ExoPlayer? = null
    private var song: Song? = null
    private val duck by lazy { Focus(app) }
    private var ducking = false

    private val _current = MutableStateFlow<String?>(null)
    /** The id of the song being previewed, from the moment it's asked for until it's over. */
    val current: StateFlow<String?> = _current.asStateFlow()

    private val _sounding = MutableStateFlow(false)
    /** True once [current] is actually audible, rather than still loading. */
    val sounding: StateFlow<Boolean> = _sounding.asStateFlow()

    private val end = Runnable { stop() }
    private val giveUp = Runnable {
        song?.let { Log.w(TAG, "Preview of ${it.videoId} didn't start in time") ; onFailed(it) }
        stop()
    }
    private val fade = object : Runnable {
        override fun run() {
            val p = player ?: return
            val left = endsAt - android.os.SystemClock.elapsedRealtime()
            p.volume = fadeLevel(left)
            if (left > 0) main.postDelayed(this, FADE_STEP_MS)
        }
    }
    private var endsAt = 0L

    /** Starts [song], first stopping whatever was playing; [over] the music, ducking it, or with it already paused. */
    fun start(song: Song, over: Boolean = false) {
        stop()
        this.song = song
        if (over) { ducking = true; duck.take() }
        _current.value = song.videoId
        val p = try {
            ExoPlayer.Builder(app)
                .setMediaSourceFactory(DefaultMediaSourceFactory(sources.routing))
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                    /* handleAudioFocus= */ false,
                )
                .setHandleAudioBecomingNoisy(true)
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "No player for the preview", e)
            fail(song)
            return
        }
        player = p
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (player !== p) return
                when (state) {
                    Player.STATE_READY -> if (!_sounding.value) {
                        _sounding.value = true
                        main.removeCallbacks(giveUp)
                        endsAt = android.os.SystemClock.elapsedRealtime() + PREVIEW_MS
                        main.postDelayed(end, PREVIEW_MS)
                        main.postDelayed(fade, (PREVIEW_MS - FADE_MS).coerceAtLeast(0))
                    }
                    Player.STATE_ENDED -> stop()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (player !== p) return
                Log.w(TAG, "Preview of ${song.videoId} failed", error)
                fail(song)
            }
        })
        p.setMediaItem(MediaItem.fromUri(trackUri(song.videoId)), startOffsetMs(song.durationText.durationMillis().takeIf { it > 0 }))
        p.playWhenReady = true
        p.prepare()
        main.postDelayed(giveUp, LOAD_TIMEOUT_MS)
    }

    /** Stops the preview, if there is one. */
    fun stop() {
        main.removeCallbacks(end)
        main.removeCallbacks(fade)
        main.removeCallbacks(giveUp)
        player?.release()
        player = null
        song = null
        if (ducking) { ducking = false; duck.drop() }
        _sounding.value = false
        _current.value = null
    }

    private fun fail(song: Song) {
        stop()
        onFailed(song)
    }

    /** Stops and lets go of everything; the preview isn't used again. */
    fun release() = stop()

    companion object {
        private const val TAG = "TrackPreview"
        /** How long a preview plays once it's sounding. */
        const val PREVIEW_MS = 20_000L
        private const val FADE_MS = 1_200L
        private const val FADE_STEP_MS = 80L
        private const val LOAD_TIMEOUT_MS = 15_000L

        /** Where in the song a preview of [durationMs] starts: about a third in, never so late it gets cut short. */
        fun startOffsetMs(durationMs: Long?): Long {
            if (durationMs == null || durationMs < PREVIEW_MS * 2) return 0
            return (durationMs / 3).coerceAtMost(durationMs - PREVIEW_MS - 5_000).coerceAtLeast(0)
        }

        /** The volume with [leftMs] of the preview to go: full, then down to silence over the last moments. */
        fun fadeLevel(leftMs: Long): Float = (leftMs.toFloat() / FADE_MS).coerceIn(0f, 1f)
    }
}
