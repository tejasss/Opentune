package com.opentune.ui.browse

import com.opentune.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Shuffle and a picked song in a playlist: smart shuffle when it's on and there's something to mix from. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PlayPlaylistTest {
    private val calls = mutableListOf<String>()
    private val actions = SongActions(
        currentVideoId = null, isPlaying = false,
        playAll = { songs, index, shuffle, source -> calls += "playAll ${songs.size} $index $shuffle $source" },
        playNext = {}, addToQueue = {},
        smartShuffle = { songs, source -> calls += "smartShuffle ${songs.size} $source" },
        smartPlay = { songs, index, source -> calls += "smartPlay ${songs.size} $index $source" },
    )
    private fun songs(n: Int, id: (Int) -> String = { "aaaaaaaaaa$it" }) = (0 until n).map { Song(id(it), "S$it", "A", null) }

    @Test fun shuffleIsSmartWhenItsOn() {
        actions.playPlaylist(songs(5), 0, true, "Mix", smartOn = true)
        assertEquals(listOf("smartShuffle 5 Mix"), calls)
    }

    @Test fun aPickedSongPlaysFirstWithSmartShuffleWhenItsOn() {
        actions.playPlaylist(songs(5), 3, false, "Mix", smartOn = true)
        assertEquals(listOf("smartPlay 5 3 Mix"), calls)
    }

    @Test fun nothingChangesWhenSmartShuffleIsOff() {
        actions.playPlaylist(songs(5), 0, true, "Mix", smartOn = false)
        actions.playPlaylist(songs(5), 2, false, "Mix", smartOn = false)
        assertEquals(listOf("playAll 5 0 true Mix", "playAll 5 2 false Mix"), calls)
    }

    @Test fun aListOfFilesHasNothingToMixFromSoPlaysAsBefore() {
        actions.playPlaylist(songs(4) { "local:$it" }, 1, false, "Files", smartOn = true)
        assertEquals(listOf("playAll 4 1 false Files"), calls)
    }

    @Test fun aSingleSongIsJustPlayed() {
        actions.playPlaylist(songs(1), 0, true, "One", smartOn = true)
        assertEquals(listOf("playAll 1 0 true One"), calls)
    }
}
