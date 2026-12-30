package com.opentune.playback

/**
 * Keeps music paused through a phone call or an internet call.
 *
 * Audio focus alone doesn't. A call takes it for a while and Media3 waits for it back, but a
 * prepare or a play in that time (a stream tried again, an output opened afresh) asks for it
 * again, Android answers "delayed" while the call lasts, and Media3 takes that as yes: the
 * songs played on through the call, unheard, and were a song or two further on after it.
 *
 * So a call that begins while music is playing pauses it for real, which nothing but a press
 * of Play undoes, and playback carries on when the call ends. Only the call's beginning
 * pauses: Play pressed during a call plays.
 */
internal class CallHold {
    enum class Action { NONE, PAUSE, RESUME }

    /** Whether a call was on at the last look; null when nothing is being watched. */
    private var onCall: Boolean? = null

    /** When the call paused playback (elapsed realtime), or null when it didn't. */
    private var pausedAt: Long? = null
        set(value) {
            field = value
            pausing = value != null
        }

    /** True while playback is paused for a call, to carry on after it. */
    val holding: Boolean get() = pausedAt != null

    /** One look at the phone: whether a call is on, and whether the player is set to play. */
    fun look(inCall: Boolean, playing: Boolean, now: Long): Action {
        val was = onCall
        onCall = inCall
        // The first look only notes how things stand: music started during a call is wanted.
        if (was == null) return Action.NONE
        if (inCall) {
            if (!was && playing) {
                pausedAt = now
                return Action.PAUSE
            }
            // Played again during the call, by hand: the pause is no longer this class's.
            if (playing) pausedAt = null
            return Action.NONE
        }
        val since = pausedAt ?: return Action.NONE
        pausedAt = null
        return if (!playing && now - since <= WINDOW_MS) Action.RESUME else Action.NONE
    }

    /**
     * The call took the sound output from under playback, which is paused for it now: also when
     * Play was pressed during the call, as there's nothing to play through until it ends.
     */
    fun hold(now: Long) {
        onCall = true
        pausedAt = now
    }

    /** Something else paused it for its own reason (headphones coming out): it stays paused. */
    fun release() {
        pausedAt = null
    }

    /** Nothing is playing or held: the next look starts over. */
    fun forget() {
        onCall = null
        pausedAt = null
    }

    companion object {
        /** True while playback is paused for a call, for what would otherwise start it again (a listening room). */
        @Volatile var pausing = false
            private set

        /** After a call longer than this, music starting by itself would be a surprise. */
        const val WINDOW_MS = 60 * 60_000L
    }
}
