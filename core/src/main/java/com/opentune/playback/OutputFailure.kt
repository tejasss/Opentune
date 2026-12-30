package com.opentune.playback

import androidx.media3.common.PlaybackException
import androidx.media3.common.util.StuckPlayerException

/**
 * Playback errors that are the phone's sound output failing, not the song: it couldn't be opened
 * or written to, or it took the sound and never moved on. A phone call taking the output over
 * does this to a song that's playing (one that's paused writes nothing, so it's spared), and so
 * can the moment after the call, while the output is handed back.
 *
 * Taken for a bad song, each cost a retry and then a skip, so a call was over a song or more
 * further on. The song is kept instead, and tried again where it stopped.
 */
internal object OutputFailure {
    private val CODES = setOf(
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED,
    )

    fun of(error: PlaybackException): Boolean = error.errorCode in CODES ||
        generateSequence<Throwable>(error) { it.cause }.take(12)
            .any { it is StuckPlayerException && it.stuckType == StuckPlayerException.STUCK_PLAYING_NO_PROGRESS }

    enum class Action {
        /** Leave the song where it is until the call ends. */
        HOLD,
        /** Try the same song again shortly, where it stopped. */
        RETRY,
        /** Not the output, or not only: handled as any other error. */
        PASS,
    }

    /**
     * What to do with an error, [output] when it's the output's (see [of]). [held] is playback
     * already paused for a call, when no error may move the queue; [tries] is how often this
     * song's output has been tried again already.
     */
    fun decide(output: Boolean, held: Boolean, inCall: Boolean, tries: Int): Action = when {
        held -> Action.HOLD
        !output -> Action.PASS
        inCall -> Action.HOLD
        tries < RETRY_DELAYS_MS.size -> Action.RETRY
        // Still failing with no call on: it may be this song's format after all.
        else -> Action.PASS
    }

    /** The wait before each try: the output is usually back within a second or two of a call. */
    val RETRY_DELAYS_MS = longArrayOf(500, 1_000, 2_000, 4_000)
}
