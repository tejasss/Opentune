package com.opentune.data.library

import com.opentune.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistSuggestionsTest {
    private fun song(id: String, title: String = "Song $id", artist: String = "Artist $id") =
        Song(videoId = id, title = title, artist = artist, thumbnailUrl = null, durationText = "3:30")

    private val any: (String) -> Boolean = { true }

    @Test fun sourcesAreTakenInTurnSoNoneFillsTheList() {
        val a = listOf(song("a1"), song("a2"), song("a3"))
        val b = listOf(song("b1"), song("b2"))
        val out = PlaylistSuggestions.tidy(listOf(a, b), own = emptyList(), exclude = emptySet(), limit = 10, playable = any)
        assertEquals(listOf("a1", "b1", "a2", "b2", "a3"), out.map { it.videoId })
    }

    @Test fun whatsAlreadyInThePlaylistIsNotOffered() {
        val own = listOf(song("own"))
        val out = PlaylistSuggestions.tidy(listOf(listOf(song("own"), song("new"))), own, exclude = setOf("own"), limit = 10, playable = any)
        assertEquals(listOf("new"), out.map { it.videoId })
    }

    @Test fun anotherVersionOfASongInThePlaylistIsNotOffered() {
        val own = listOf(song("own", title = "Blinding Lights", artist = "The Weeknd"))
        val again = song("other-id", title = "Blinding Lights", artist = "The Weeknd")
        val out = PlaylistSuggestions.tidy(listOf(listOf(again, song("fresh"))), own, exclude = emptySet(), limit = 10, playable = any)
        assertEquals(listOf("fresh"), out.map { it.videoId })
    }

    @Test fun theSameSongFromTwoSourcesIsOfferedOnce() {
        val out = PlaylistSuggestions.tidy(listOf(listOf(song("x")), listOf(song("x"), song("y"))), emptyList(), emptySet(), 10, any)
        assertEquals(listOf("x", "y"), out.map { it.videoId })
    }

    @Test fun songsThatCantBePlayedAreLeftOut() {
        val out = PlaylistSuggestions.tidy(listOf(listOf(song("yt"), song("local:1"))), emptyList(), emptySet(), 10) { !it.startsWith("local:") }
        assertEquals(listOf("yt"), out.map { it.videoId })
    }

    @Test fun playedLatelyLeavesOutWhatsInThePlaylistAndStillFillsTheList() {
        val own = listOf(song("own", title = "Blinding Lights", artist = "The Weeknd"))
        val recents = listOf(song("own"), song("again", title = "Blinding Lights", artist = "The Weeknd"), song("p1"), song("p2"), song("p3"))
        val out = PlaylistSuggestions.playedFrom(recents, inList = setOf("own"), own = own, limit = 2)
        assertEquals(listOf("p1", "p2"), out.map { it.videoId })
    }

    @Test fun theResultIsCappedAtTheLimit() {
        val many = (1..20).map { song("s$it") }
        assertEquals(5, PlaylistSuggestions.tidy(listOf(many), emptyList(), emptySet(), 5, any).size)
    }

    @Test fun noSourcesGiveNothing() {
        assertTrue(PlaylistSuggestions.tidy(emptyList(), emptyList(), emptySet(), 5, any).isEmpty())
        assertTrue(PlaylistSuggestions.tidy(listOf(emptyList(), emptyList()), emptyList(), emptySet(), 5, any).isEmpty())
    }

    @Test fun seedsComeFromThePlaylistFirst() {
        val own = (1..10).map { song("own$it") }
        val seeds = PlaylistSuggestions.seeds(own, fallback = listOf(song("recent")), round = 0, salt = 1, playable = any)
        assertEquals(PlaylistSuggestions.MAX_SEEDS, seeds.size)
        assertTrue(seeds.all { it.videoId.startsWith("own") })
    }

    @Test fun aShortPlaylistIsMadeUpFromWhatWasPlayedAndLiked() {
        val own = listOf(song("own1"), song("own2"))
        val fallback = listOf(song("own1"), song("r1"), song("r2"), song("r3"))
        val seeds = PlaylistSuggestions.seeds(own, fallback, round = 0, salt = 1, playable = any)
        assertEquals(PlaylistSuggestions.MAX_SEEDS, seeds.size)
        assertEquals(seeds.size, seeds.map { it.videoId }.toSet().size)
        assertTrue("own1" in seeds.map { it.videoId } && "own2" in seeds.map { it.videoId })
    }

    @Test fun anEmptyPlaylistIsSeededFromWhatWasPlayedAndLiked() {
        val seeds = PlaylistSuggestions.seeds(emptyList(), listOf(song("r1"), song("r2")), round = 0, salt = 1, playable = any)
        assertEquals(setOf("r1", "r2"), seeds.map { it.videoId }.toSet())
    }

    @Test fun nothingToSeedFromGivesNoSeeds() {
        assertTrue(PlaylistSuggestions.seeds(emptyList(), emptyList(), 0, 1, playable = any).isEmpty())
    }

    @Test fun aRefreshAsksAboutOtherSongsButTheSameVisitIsStable() {
        val own = (1..30).map { song("own$it") }
        fun ids(round: Int) = PlaylistSuggestions.seeds(own, emptyList(), round, salt = 42, playable = any).map { it.videoId }
        assertEquals(ids(0), ids(0))
        assertFalse(ids(0) == ids(1))
    }

    @Test fun theNameAFreshPlaylistGetsSaysNothingAboutIt() {
        assertTrue(PlaylistSuggestions.isDefaultName("New playlist"))
        assertTrue(PlaylistSuggestions.isDefaultName("  My Playlist #3 "))
        assertTrue(PlaylistSuggestions.isDefaultName("Playlist 2"))
        assertFalse(PlaylistSuggestions.isDefaultName("Gym"))
        assertFalse(PlaylistSuggestions.isDefaultName("Late night drive"))
        assertFalse(PlaylistSuggestions.isDefaultName("Playlist for the road trip"))
    }
}
