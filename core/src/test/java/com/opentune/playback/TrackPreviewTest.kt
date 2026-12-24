package com.opentune.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackPreviewTest {
    @Test fun startsAboutAThirdIntoALongSong() {
        assertEquals(60_000L, TrackPreview.startOffsetMs(180_000))
    }

    @Test fun startsAtTheBeginningWhenTheLengthIsUnknownOrShort() {
        assertEquals(0L, TrackPreview.startOffsetMs(null))
        assertEquals(0L, TrackPreview.startOffsetMs(30_000))
    }

    @Test fun neverStartsSoLateThePreviewIsCutShort() {
        val duration = 45_000L
        val start = TrackPreview.startOffsetMs(duration)
        assertTrue(start + TrackPreview.PREVIEW_MS <= duration)
        // A very long track is still started a third in, which leaves plenty after it.
        assertEquals(1_200_000L, TrackPreview.startOffsetMs(3_600_000))
    }

    @Test fun fadesOutOverTheLastMoments() {
        assertEquals(1f, TrackPreview.fadeLevel(10_000), 0f)
        assertEquals(0f, TrackPreview.fadeLevel(0), 0f)
        assertEquals(0f, TrackPreview.fadeLevel(-50), 0f)
        assertTrue(TrackPreview.fadeLevel(600) in 0.1f..0.9f)
    }
}
