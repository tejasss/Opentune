package com.opentune.playback

import com.opentune.data.history.PlayRecord
import com.opentune.data.model.Song
import com.opentune.data.reco.ListenerProfile
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShuffleOrderTest {
    private fun song(id: String, artist: String = "Artist $id", title: String = "Title $id", album: String? = null) =
        Song(id, title, artist, null, durationText = "3:00", albumName = album)

    private fun arrange(songs: List<Song>, seed: Int) = ShuffleOrder.arrange(songs, Random(seed), { it })

    private fun others(n: Int) = (1..n).map { song("x$it") }

    /** True over many seeds when no two songs [alike] ever come out next to each other. */
    private fun neverNextTo(songs: List<Song>, alike: (Song, Song) -> Boolean) = (0 until 200).all { seed ->
        arrange(songs, seed).zipWithNext().none { (a, b) -> alike(a, b) }
    }

    @Test fun everySongComesOutOnce() {
        val songs = (1..300).map { song("s$it", "Artist ${it % 7}", album = "Album ${it % 11}") }
        val out = arrange(songs, 1)
        assertEquals(songs.size, out.size)
        assertEquals(songs.toSet(), out.toSet())
    }

    @Test fun aFeaturedArtistCountsToo() {
        val together = listOf(song("a", "Alpha, Beta"), song("b", "Beta"), song("c", "Gamma & Beta")) + others(8)
        assertTrue(neverNextTo(together) { a, b -> "Beta" in a.artist && "Beta" in b.artist })
    }

    @Test fun aFilmsSongsAreApartByAlbumOrTitle() {
        val film = listOf(
            song("a", title = "One (From \"Murder 3\")"),
            song("b", title = "Two (From \"Murder 3\")"),
            song("c", album = "Murder 3"),
        )
        val ids = setOf("a", "b", "c")
        assertTrue(neverNextTo(film + others(8)) { a, b -> a.videoId in ids && b.videoId in ids })
    }

    @Test fun twoVersionsOfASongAreApart() {
        val songs = listOf(song("a", "One", "Husn"), song("b", "Two", "Husn (Lofi)"), song("c", "Three", "Husn - Remix")) + others(9)
        val ids = setOf("a", "b", "c")
        assertTrue(neverNextTo(songs) { a, b -> a.videoId in ids && b.videoId in ids })
    }

    @Test fun anArtistWithHalfTheListNeverPlaysTwiceInARow() {
        val songs = (1..10).map { song("m$it", "Main") } + others(9)
        assertTrue(neverNextTo(songs) { a, b -> a.artist == "Main" && b.artist == "Main" })
    }

    @Test fun aJarringStepIsAvoidedWhereSoundsAreKnown() {
        val songs = (1..40).map { song("s$it") }
        fun loud(s: Song) = s.videoId.drop(1).toInt() % 2 == 0
        fun jumps(order: List<Song>) = order.zipWithNext().count { (a, b) -> loud(a) != loud(b) }
        val plain = (0 until 20).sumOf { jumps(arrange(songs, it)) }
        val flowing = (0 until 20).sumOf { seed ->
            jumps(ShuffleOrder.arrange(songs, Random(seed), { it }, roughness = { a, b -> if (loud(a) != loud(b)) 1.0 else 0.0 }))
        }
        assertTrue("$flowing against $plain", flowing < plain / 2)
    }

    @Test fun aOneArtistListIsStillShuffledWhenItsSongsHaveHistory() {
        val now = 100 * 24 * 60 * 60_000L
        val songs = (1..12).map { song("s$it", "Solo") }
        val records = songs.mapIndexed { i, s ->
            PlayRecord(s.videoId, s.title, s.artist, durationText = "3:00", playedAt = now - (i + 1) * 86_400_000L, listenedMs = 30_000L + i * 12_000L)
        }
        val profile = ListenerProfile(records, now, ZoneOffset.UTC)
        val orders = (0 until 20).map { seed -> QueueEngine.shuffle(songs, Random(seed), profile) { it }.map { it.videoId } }
        assertTrue(orders.distinct().size > 15)
        assertTrue(orders.map { it.first() }.distinct().size > 4)
    }

    @Test fun theNextShuffleDoesntOpenTheSameWay() {
        val songs = (1..100).map { song("s$it") }
        var repeated = 0
        var without = 0
        repeat(50) { round ->
            val recall = ShuffleRecall()
            val first = QueueEngine.shuffle(songs, Random(round), null, recall) { it }.take(12).toSet()
            repeated += QueueEngine.shuffle(songs, Random(round + 1000), null, recall) { it }.take(12).count { it in first }
            without += QueueEngine.shuffle(songs, Random(round + 1000), null) { it }.take(12).count { it in first }
        }
        assertTrue("$repeated against $without", repeated < without / 2)
    }

    @Test fun aSongNotHeardForMonthsCountsAsRested() {
        val day = 86_400_000L
        val now = 200 * day
        val profile = ListenerProfile(
            listOf(PlayRecord("new", "n", "A", playedAt = now - day, listenedMs = 180_000),
                PlayRecord("old", "o", "B", playedAt = now - 90 * day, listenedMs = 180_000)),
            now, ZoneOffset.UTC,
        )
        assertEquals(0.0, profile.rested("new"), 0.0)
        assertEquals(1.0, profile.rested("old"), 0.0)
        assertEquals(0.0, profile.rested("never"), 0.0)
    }

    @Test fun theTitleIsReadWithoutItsDressing() {
        assertEquals("husn", ShuffleOrder.titleKey("Husn (Lofi)", "anuv jain"))
        assertEquals("husn", ShuffleOrder.titleKey("Anuv Jain - Husn [Official Video]", "anuv jain"))
        assertEquals("husn", ShuffleOrder.titleKey("Husn - Slowed", "anuv jain"))
        assertTrue(abs(ShuffleOrder.titleKey("तुम ही हो", "x").length - ShuffleOrder.titleKey("तम ह ह", "x").length) > 0)
    }
}
