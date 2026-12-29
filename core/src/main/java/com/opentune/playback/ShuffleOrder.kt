package com.opentune.playback

import com.opentune.data.library.HiddenList
import com.opentune.data.model.Song
import com.opentune.data.model.isPlaceholderArtist
import kotlin.math.abs
import kotlin.random.Random

/**
 * The order a shuffle plays a list in. A plain random order bunches: three songs by one artist
 * in a row, a film's soundtrack back to back, two versions of one song. This one works in two
 * steps.
 *
 *  1. Every song gets a place along the list: each artist's songs evenly spread from a random
 *     start, their albums taking turns, and the whole place moved later or earlier by what the
 *     listener does with the song (see [arrange]'s push).
 *  2. The order is then built one song at a time from the next few by place, taking the one
 *     that sits best after what's already there: no shared artist (featured ones count), not
 *     the same album or film, not another version of a song just played, and, where how songs
 *     sound is known, an easy step in tempo, key and energy without a long run at one level.
 *
 * Kept free of Android types and of either app's own classes, so the phone and the desktop
 * order their shuffles the same way.
 */
object ShuffleOrder {
    /**
     * [items] in a new order, different every time by [random]. [push] is how far to move a song
     * along the list, as a share of it: positive holds it back, negative brings it forward.
     * [roughness] is 0..1 for how badly one song follows another, and [energy] 0..1 for how busy
     * a song is, or null when not known.
     */
    fun <T> arrange(
        items: List<T>,
        random: Random,
        song: (T) -> Song,
        push: (T) -> Double = { 0.0 },
        roughness: (T, T) -> Double = { _, _ -> 0.0 },
        energy: (T) -> Float? = { null },
    ): List<T> {
        if (items.size < 2) return items
        val entries = items.mapIndexed { i, item -> entry(item, song(item), i, push(item), energy(item)) }
        place(entries, random)
        return sequence(entries.sortedBy { it.place }, roughness).map { it.item }
    }

    private class Entry<T>(
        val item: T,
        val main: String,
        val artists: Set<String>,
        val albums: Set<String>,
        val title: String,
        val push: Double,
        val energy: Float?,
    ) {
        var place = 0.0

        /** Everything another song could clash with this one over. */
        val keys: List<String> = artists.map { "a:$it" } + albums.map { "b:$it" } + listOfNotNull(title.ifEmpty { null }?.let { "t:$it" })
    }

    private fun <T> entry(item: T, song: Song, index: Int, push: Double, energy: Float?): Entry<T> {
        val line = song.artist.takeUnless { isPlaceholderArtist(it) }.orEmpty()
        // A song with no artist named is nobody else's.
        val main = HiddenList.normalize(HiddenList.mainArtist(line)).ifEmpty { "#$index" }
        val artists = HiddenList.artistNames(line).mapTo(HashSet()) { HiddenList.normalize(it) }
        artists += main
        val albums = HashSet<String>()
        song.albumId?.takeIf { it.isNotBlank() }?.let { albums += it }
        song.albumName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { albums += it }
        // A film's songs often carry it only in the title: Song (From "Film").
        FILM.find(song.title)?.let { albums += it.groupValues[1].trim().lowercase() }
        return Entry(item, main, artists, albums, titleKey(song.title, main), push, energy)
    }

    /** The song's own name: without bracketed asides, an artist in front, or "- Remix" behind. */
    internal fun titleKey(title: String, mainArtist: String): String {
        val bare = title.replace(ASIDE, " ")
        val parts = bare.split(DASH)
        val name = if (parts.size > 1 && HiddenList.normalize(parts[0]) == mainArtist) parts[1] else parts[0]
        // Letters, digits and the marks that are part of them (vowel signs in many scripts).
        return name.lowercase().filter { it.isLetterOrDigit() || it.category == CharCategory.NON_SPACING_MARK || it.category == CharCategory.COMBINING_SPACING_MARK }
    }

    /** Step 1: each artist's songs spread evenly through the list, their albums taking turns. */
    private fun <T> place(entries: List<Entry<T>>, random: Random) {
        for (group in entries.groupBy { it.main }.values) {
            // Which of an artist's songs come first is drawn each time, leaning on the push; sorted
            // by the push alone, a one-artist list would shuffle into the same order every time.
            val drawn = group.map { it to random.nextDouble() + it.push }.sortedBy { it.second }.map { it.first }
            val albumTurn = HashMap<String, Int>()
            val albumStart = HashMap<String, Double>()
            val sizes = drawn.groupingBy { it.albums.minOrNull() ?: "" }.eachCount()
            val turns = drawn.map { e ->
                val album = e.albums.minOrNull() ?: ""
                val turn = albumTurn.merge(album, 1, Int::plus)!! - 1
                e to (albumStart.getOrPut(album) { random.nextDouble() } + turn) / sizes.getValue(album)
            }.sortedBy { it.second }.map { it.first }
            val n = turns.size
            val start = random.nextDouble() / n
            turns.forEachIndexed { i, e ->
                val jitter = (random.nextDouble() - 0.5) * 0.3 / n
                e.place = start + i.toDouble() / n + jitter + e.push
            }
        }
    }

    /** Step 2: [placed] (in place order) taken one at a time, each the best of the next few to follow. */
    private fun <T> sequence(placed: List<Entry<T>>, roughness: (T, T) -> Double): List<Entry<T>> {
        val left = ArrayList(placed)
        val counts = HashMap<String, Int>()
        for (e in left) for (k in e.keys) counts.merge(k, 1, Int::plus)
        // No count is above this, so the counts are only read through once it could matter.
        var most = counts.values.maxOrNull() ?: 0
        val out = ArrayList<Entry<T>>(left.size)
        while (left.isNotEmpty()) {
            val last = out.lastOrNull()
            // An artist, film or song on more than half of what's left has to go now, or be bunched at the end.
            var due: String? = null
            if (most * 2 > left.size) {
                most = 0
                var dueCount = 0
                for ((key, count) in counts) {
                    if (count > most) most = count
                    if (count * 2 > left.size && count > dueCount && (last == null || key !in last.keys)) {
                        due = key
                        dueCount = count
                    }
                }
            }
            val window = ArrayList<Int>(WINDOW + 1)
            var i = 0
            while (i < left.size && window.size < WINDOW) {
                if (due == null || due in left[i].keys) window += i
                i++
            }
            // All of them share an artist with the last song: look further for one that doesn't.
            if (due == null && last != null && window.all { shares(left[it].artists, last.artists) }) {
                val other = left.indexOfFirst { !shares(it.artists, last.artists) }
                if (other >= 0) window += other
            }
            var best = window[0]
            var bestCost = Double.MAX_VALUE
            window.forEachIndexed { rank, at ->
                val cost = rank * LATER + clash(out, left[at]) +
                    (if (last == null) 0.0 else roughness(last.item, left[at].item) * FLOW)
                if (cost < bestCost) { best = at; bestCost = cost }
            }
            val next = left.removeAt(best)
            out += next
            for (k in next.keys) if (counts.merge(k, -1, Int::plus) == 0) counts.remove(k)
        }
        return out
    }

    /** How badly [next] would sit after [out]'s last few songs. */
    private fun <T> clash(out: List<Entry<T>>, next: Entry<T>): Double {
        var cost = 0.0
        for (back in 1..minOf(out.size, TITLE_GAP)) {
            val before = out[out.size - back]
            if (back <= ARTIST.size && shares(before.artists, next.artists)) cost += ARTIST[back - 1]
            if (back <= ALBUM.size && shares(before.albums, next.albums)) cost += ALBUM[back - 1]
            if (next.title.isNotEmpty() && before.title == next.title) cost += SAME_TITLE
        }
        val energy = next.energy
        if (energy != null && out.size >= 2) {
            val run = listOf(out[out.size - 1].energy, out[out.size - 2].energy)
            val high = energy > HIGH && run.all { it != null && it > HIGH }
            val low = energy < LOW && run.all { it != null && it < LOW }
            if (high || low) cost += RUN
        }
        return cost
    }

    private fun shares(a: Set<String>, b: Set<String>): Boolean =
        if (a.size <= b.size) a.any { it in b } else b.any { it in a }

    /** How many of the next songs by place are weighed for each step. */
    private const val WINDOW = 10
    /** What each step down that window costs, so songs stay near their place. */
    private const val LATER = 0.25
    /** Sharing an artist with the song one, two or three back. */
    private val ARTIST = doubleArrayOf(100.0, 4.0, 1.5)
    /** The same album or film as the song one or two back. */
    private val ALBUM = doubleArrayOf(3.0, 1.0)
    /** Another version of one of the last [TITLE_GAP] songs. */
    private const val SAME_TITLE = 5.0
    private const val TITLE_GAP = 6
    /** A jarring step, at its roughest. */
    private const val FLOW = 1.5
    /** A third song in a row that's all drive, or all calm. */
    private const val RUN = 1.0
    private const val HIGH = 0.66f
    private const val LOW = 0.33f

    private val ASIDE = Regex("""[(\[【][^)\]】]*[)\]】]""")
    private val DASH = Regex("""\s+[-–—|]\s+""")
    private val FILM = Regex("""\(\s*from\s+["“'‘]?([^"”'’)]+)""", RegexOption.IGNORE_CASE)
}

/**
 * What the last few shuffles opened with, so shuffling the same list again doesn't start on the
 * same songs. Kept while the app runs.
 */
class ShuffleRecall(private val rounds: Int = 3) {
    private val openers = ArrayDeque<Set<String>>()

    /** How far back to move [videoId]: furthest for one the last shuffle opened with. */
    @Synchronized
    fun push(videoId: String): Double {
        val ago = openers.indexOfFirst { videoId in it }
        return if (ago < 0) 0.0 else OPENED_PUSH / (ago + 1)
    }

    /** A shuffle came out as [order]. A short list's opening is short too. */
    @Synchronized
    fun opened(order: List<String>) {
        val first = order.take(minOf(OPENERS, order.size / 4))
        if (first.isEmpty()) return
        openers.addFirst(first.toHashSet())
        while (openers.size > rounds) openers.removeLast()
    }

    companion object {
        /** The one the app's shuffles share. */
        val shared = ShuffleRecall()
        private const val OPENERS = 12
        private const val OPENED_PUSH = 0.3
    }
}
