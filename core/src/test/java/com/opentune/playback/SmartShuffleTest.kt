package com.opentune.playback

import com.opentune.data.library.HiddenArtist
import com.opentune.data.library.HiddenList
import com.opentune.data.library.HiddenSong
import com.opentune.data.library.LibraryStore
import com.opentune.data.local.LocalMusic
import com.opentune.data.model.Song
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartShuffleTest {
    private fun song(id: String, artist: String = "Artist $id") = Song(id, "Song $id", artist, null)
    private val list = (1..12).map { song("l$it") }
    private val recs = (1..10).map { song("r$it") }

    @Test fun theSameRadioDoesntAddTheSameSongsEveryTime() {
        val radio = (1..20).map { Song("r$it", "R$it", "A$it", null) }
        val openings = (0 until 30).map { seed -> SmartShuffle.draw(radio, kotlin.random.Random(seed), recent = { false }).take(5) }
        assertTrue(openings.map { o -> o.map { it.videoId } }.distinct().size > 25)
        // Still leaning on the rank: the first half of the radio is picked more than the second.
        val top = openings.sumOf { o -> o.count { it.videoId.drop(1).toInt() <= 10 } }
        assertTrue(top > openings.size * 5 / 2)
    }

    @Test fun songsAddedLatelyMakeWayForOthers() {
        val radio = (1..20).map { Song("r$it", "R$it", "A$it", null) }
        val before = radio.take(8).map { it.videoId }.toSet()
        val out = SmartShuffle.draw(radio, kotlin.random.Random(3), recent = { it in before })
        assertEquals(radio.size, out.size)
        assertTrue(out.take(12).none { it.videoId in before })
    }

    /** [picks] from no song of the list, so only the drawn gaps place them. */
    private fun unseeded(picks: List<Song>) = picks.map { it to "elsewhere" }

    private fun place(songs: List<Song>, picks: List<Song>, hidden: HiddenList = HiddenList.EMPTY, seed: Int = 1) =
        SmartShuffle.place(songs, unseeded(picks), hidden, kotlin.random.Random(seed))

    /** The list songs before each added one, counted from the added one before it. */
    private fun gaps(queue: List<Song>): List<Int> {
        var since = 0
        return queue.mapNotNull { if (it.smartShuffle) since.also { since = 0 } else { since++; null } }
    }

    @Test fun addedSongsComeAtUnevenGaps() {
        val long = (1..400).map { song("l$it") }
        val many = (1..400).map { song("r$it") }
        val out = place(long, many)
        // Every list song is there once, in its order.
        assertEquals(long, out.filterNot { it.smartShuffle })
        val gaps = (1..20).flatMap { gaps(place(long, many, seed = it)) }
        assertEquals((SmartShuffle.MIN_BETWEEN..SmartShuffle.MAX_BETWEEN).toSet(), gaps.toSet())
        // Still about one to every four.
        assertTrue(gaps.average() in 3.5..4.5)
        assertTrue(place(long, many, seed = 2) != out)
        assertEquals(place(long, many), out)
    }

    @Test fun picksRespectTheHiddenListAndSkipWhatTheListHas() {
        val hidden = HiddenList(listOf(HiddenSong("r1", "", "")), listOf(HiddenArtist("Pritam")))
        val picks = listOf(song("r1"), song("l3"), song("r2", "Pritam, KK"), song("r3"), song("r3"), song("r4"))
        val long = (1..40).map { song("l$it") }
        val out = place(long, picks, hidden)
        assertEquals(listOf("r3", "r4"), out.filter { it.smartShuffle }.map { it.videoId })
        assertEquals(long.size + 2, out.size)
    }

    @Test fun theListIsNeverFilteredOrCutShort() {
        val hidden = HiddenList(listOf(HiddenSong("l1", "", "")), listOf(HiddenArtist("Artist l2")))
        val out = place(list, listOf(song("r1")), hidden)
        // The user's own songs stay even when hidden.
        assertEquals(list, out.filterNot { it.smartShuffle })
        assertEquals(list.size + 1, out.size)
    }

    @Test fun aShortListStillGetsAPick() {
        for (size in 1..3) for (seed in 0 until 30) {
            assertTrue(place(list.take(size), recs, seed = seed).any { it.smartShuffle })
        }
        assertEquals(emptyList<Song>(), place(emptyList(), recs))
    }

    @Test fun turningItOffRemovesOnlyAddedSongsNotKept() {
        val upcoming = listOf(song("l1"), song("r1").copy(smartShuffle = true), song("l2"), song("r2").copy(smartShuffle = true), song("r3").copy(smartShuffle = true))
        // Highest first, so removing in order doesn't shift the rest.
        assertEquals(listOf(4, 1), SmartShuffle.toRemove(upcoming, kept = setOf("r2")))
        assertEquals(listOf(4, 3, 1), SmartShuffle.toRemove(upcoming, kept = emptySet()))
    }

    @Test fun hidingASongDropsItFromTheAddedOnes() {
        val upcoming = listOf(song("l1"), song("r1", "Pritam").copy(smartShuffle = true), song("r2").copy(smartShuffle = true), song("l2", "Pritam"))
        val hidden = HiddenList(artists = listOf(HiddenArtist("Pritam")))
        // Only the added Pritam song goes; the list's own one stays.
        assertEquals(listOf(1), SmartShuffle.toRemove(upcoming, emptySet(), hidden))
    }

    @Test fun theShuffleButtonCyclesThroughSmartShuffleOnlyForLists() {
        assertEquals(ShuffleMode.ON, ShuffleMode.OFF.next(smartAvailable = true))
        assertEquals(ShuffleMode.SMART, ShuffleMode.ON.next(smartAvailable = true))
        assertEquals(ShuffleMode.OFF, ShuffleMode.SMART.next(smartAvailable = true))
        // A plain radio queue: off and on only.
        assertEquals(ShuffleMode.OFF, ShuffleMode.ON.next(smartAvailable = false))
        assertFalse(ShuffleMode.entries.any { it.next(false) == ShuffleMode.SMART })
    }

    @Test fun aListRemembersItsPlaylistAndWhetherItCanBeMixed() {
        LibraryStore.importJson(Json.parseToJsonElement("{}"))
        val id = LibraryStore.createPlaylist("Mine")
        val mine = SmartShuffle.startList(list.map { it.copy(playbackSourceId = id) })
        assertEquals(id, mine.playlistId)
        assertTrue(mine.canMix)
        // An album or someone else's playlist: no "Keep in playlist".
        assertNull(SmartShuffle.startList(list).playlistId)
        // Files on the phone give the engines nothing to start from.
        assertFalse(SmartShuffle.startList(listOf(song("${LocalMusic.PREFIX}1"), song("${LocalMusic.PREFIX}2"))).canMix)
        SmartShuffle.clear()
        LibraryStore.importJson(Json.parseToJsonElement("{}"))
    }
}
