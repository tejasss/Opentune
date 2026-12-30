package com.opentune.playback

import androidx.media3.common.PlaybackException
import androidx.media3.common.util.StuckPlayerException
import com.opentune.playback.OutputFailure.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The sound output failing, as a call taking it does, is told from a song that fails, and never costs the song. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class OutputFailureTest {
    private fun error(code: Int, cause: Throwable? = null) = PlaybackException("failed", cause, code)

    @Test fun `an output that can't be opened, written to or moved on`() {
        assertTrue(OutputFailure.of(error(PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED)))
        assertTrue(OutputFailure.of(error(PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED)))
        val stuck = StuckPlayerException(StuckPlayerException.STUCK_PLAYING_NO_PROGRESS, 10_000)
        assertTrue(OutputFailure.of(error(PlaybackException.ERROR_CODE_TIMEOUT, stuck)))
    }

    @Test fun `a song or stream that fails isn't the output`() {
        assertFalse(OutputFailure.of(error(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)))
        assertFalse(OutputFailure.of(error(PlaybackException.ERROR_CODE_DECODING_FAILED)))
        val slow = StuckPlayerException(StuckPlayerException.STUCK_BUFFERING_NO_PROGRESS, 600_000)
        assertFalse(OutputFailure.of(error(PlaybackException.ERROR_CODE_TIMEOUT, slow)))
    }

    @Test fun `during a call the song is held however often its output fails`() {
        for (tries in 0..20) assertEquals(Action.HOLD, OutputFailure.decide(output = true, held = false, inCall = true, tries = tries))
    }

    @Test fun `paused for a call, no error moves the queue`() {
        assertEquals(Action.HOLD, OutputFailure.decide(output = false, held = true, inCall = true, tries = 0))
        assertEquals(Action.HOLD, OutputFailure.decide(output = true, held = true, inCall = false, tries = 9))
    }

    @Test fun `after a call the output gets a few tries before the song is blamed`() {
        val most = OutputFailure.RETRY_DELAYS_MS.size
        for (tries in 0 until most) assertEquals(Action.RETRY, OutputFailure.decide(output = true, held = false, inCall = false, tries = tries))
        assertEquals(Action.PASS, OutputFailure.decide(output = true, held = false, inCall = false, tries = most))
    }

    @Test fun `music played on purpose during a call still skips a song that can't play`() {
        assertEquals(Action.PASS, OutputFailure.decide(output = false, held = false, inCall = true, tries = 0))
    }
}
