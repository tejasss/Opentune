package com.opentune.playback

import com.opentune.playback.CallHold.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallHoldTest {
    private val hold = CallHold()

    /** Music playing, then a call. */
    private fun pausedForCall() {
        assertEquals(Action.NONE, hold.look(inCall = false, playing = true, now = 0))
        assertEquals(Action.PAUSE, hold.look(inCall = true, playing = true, now = 1_000))
        assertEquals(Action.NONE, hold.look(inCall = true, playing = false, now = 2_000))
    }

    @Test fun `a call pauses, and playback carries on after it`() {
        pausedForCall()
        assertTrue(hold.holding)
        assertTrue(CallHold.pausing)
        assertEquals(Action.RESUME, hold.look(inCall = false, playing = false, now = 120_000))
        assertFalse(hold.holding)
        assertFalse(CallHold.pausing)
    }

    @Test fun `play pressed during a call plays, and nothing more is done`() {
        pausedForCall()
        assertEquals(Action.NONE, hold.look(inCall = true, playing = true, now = 3_000))
        assertFalse(hold.holding)
        // Paused again by hand before the call ends: it stays paused.
        assertEquals(Action.NONE, hold.look(inCall = true, playing = false, now = 4_000))
        assertEquals(Action.NONE, hold.look(inCall = false, playing = false, now = 5_000))
    }

    @Test fun `music started during a call isn't paused`() {
        assertEquals(Action.NONE, hold.look(inCall = true, playing = true, now = 0))
        assertEquals(Action.NONE, hold.look(inCall = true, playing = true, now = 1_000))
        assertFalse(hold.holding)
    }

    @Test fun `a call while paused doesn't start music after it`() {
        hold.look(inCall = false, playing = false, now = 0)
        assertEquals(Action.NONE, hold.look(inCall = true, playing = false, now = 1_000))
        assertEquals(Action.NONE, hold.look(inCall = false, playing = false, now = 2_000))
    }

    @Test fun `headphones coming out during the call keep it paused`() {
        pausedForCall()
        hold.release()
        assertEquals(Action.NONE, hold.look(inCall = false, playing = false, now = 3_000))
    }

    @Test fun `an output the call took holds playback even after play was pressed`() {
        pausedForCall()
        assertEquals(Action.NONE, hold.look(inCall = true, playing = true, now = 3_000))
        assertFalse(hold.holding)
        // The output fails and the service pauses.
        hold.hold(now = 4_000)
        assertTrue(CallHold.pausing)
        assertEquals(Action.NONE, hold.look(inCall = true, playing = false, now = 5_000))
        assertEquals(Action.RESUME, hold.look(inCall = false, playing = false, now = 6_000))
    }

    @Test fun `a very long call doesn't end in music`() {
        pausedForCall()
        assertEquals(Action.NONE, hold.look(inCall = false, playing = false, now = 1_001 + CallHold.WINDOW_MS))
        assertFalse(hold.holding)
    }
}
