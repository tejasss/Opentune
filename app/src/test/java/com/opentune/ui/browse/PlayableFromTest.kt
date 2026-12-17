package com.opentune.ui.browse

import org.junit.Assert.assertEquals
import org.junit.Test

class PlayableFromTest {
    private data class Row(val id: String)

    @Test fun aTappedMatchPlaysTheWholeListFromThatSong() {
        val ordered = listOf(Row("a"), Row("b"), Row("c"), Row("d"))
        val shown = listOf(ordered[1], ordered[3])
        assertEquals(ordered to 3, playableFrom(ordered, shown, 1))
        assertEquals(ordered to 1, playableFrom(ordered, shown, 0))
    }

    @Test fun aSongListedTwiceStaysTheCopyThatWasTapped() {
        val ordered = listOf(Row("a"), Row("b"), Row("a"))
        val shown = listOf(ordered[0], ordered[2])
        assertEquals(ordered to 2, playableFrom(ordered, shown, 1))
    }

    @Test fun withoutASearchItIsTheListItself() {
        val ordered = listOf(Row("a"), Row("b"))
        assertEquals(ordered to 1, playableFrom(ordered, ordered, 1))
    }

    @Test fun aSongOutsideTheListFallsBackToTheShownList() {
        val shown = listOf(Row("x"))
        assertEquals(shown to 0, playableFrom(listOf(Row("a")), shown, 0))
    }
}
