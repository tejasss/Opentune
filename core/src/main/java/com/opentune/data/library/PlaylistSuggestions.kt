package com.opentune.data.library

import com.opentune.data.ContentFilter
import com.opentune.data.DebugLog as Log
import com.opentune.data.MusicRepository
import com.opentune.data.history.History
import com.opentune.data.model.SearchFilter
import com.opentune.data.model.SearchResult
import com.opentune.data.model.Song
import com.opentune.data.reco.Recommendations
import com.opentune.data.reco.SongIdentity
import com.opentune.data.reco.TasteModel
import com.opentune.data.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.random.Random

/**
 * Songs to offer someone building a playlist: what they played lately and
 * what they've liked (both on the phone, so instant), and recommendations
 * that fit the playlist, from three places at once.
 *
 *  - YouTube Music's (or the chosen engine's) songs to follow some of the
 *    playlist's own songs, taken from a few of them rather than all so a long
 *    playlist doesn't cost a long wait;
 *  - a search for the playlist's name, which is often a mood or a place
 *    ("Gym", "Late night drive") that no song in it says;
 *  - the listener's taste, which puts each source's picks in the order they're
 *    most likely to be played through (see [TasteModel]).
 *
 * A playlist with nothing in it yet is asked about from what was played and
 * liked lately instead. The sources are then taken in turn so no one of them
 * fills the list, with the songs already in the playlist, hidden songs, other
 * versions of the same song and anything that can't be played left out.
 *
 * Nothing here is saved: asking again with a different [Pool.round] gives a
 * fresh set, which is what a refresh is.
 */
object PlaylistSuggestions {
    private const val TAG = "PlaylistSuggestions"
    /** How many of the playlist's songs are asked about. */
    internal const val MAX_SEEDS = 4
    /** How many picks of each source are kept. */
    internal const val PER_SOURCE = 20
    /** Played-lately and liked songs the sheet offers at most. */
    const val SHORT_LIST = 10

    /** How many of the songs found nearby are followed one step further, for [discover]. */
    private const val HOPS = 2
    /** How many moods or genres [discover] takes songs from. */
    private const val MOODS = 2

    /** What a recommendation is asked of; [round] goes up with each refresh that needs new songs. */
    class Pool(
        /** The playlist's name, which can say what it's for. */
        val name: String,
        /** The playlist's songs, in order. */
        val own: List<Song>,
        /** Ids not to offer: the playlist's, and whatever else is already shown. */
        val exclude: Set<String>,
        /** Stays the same for one visit, so the seeds change from visit to visit but not under the listener's feet. */
        val salt: Long,
        val round: Int = 0,
    )

    /**
     * The most recently played songs not in [inList], without repeats, nor another version of
     * one in [own]. Any kind of song: a file on the phone can be added too.
     */
    fun played(inList: Set<String>, own: List<Song> = emptyList(), limit: Int = SHORT_LIST): List<Song> =
        playedFrom(History.recents(History.records.value, 200), inList, own, limit)

    internal fun playedFrom(recents: List<Song>, inList: Set<String>, own: List<Song>, limit: Int): List<Song> =
        SongIdentity.distinct(recents.filter { it.videoId !in inList }, known = own).take(limit)

    /** The liked songs not in [inList] or [also], the ones liked last first. */
    fun liked(inList: Set<String>, also: Set<String> = emptySet(), limit: Int = SHORT_LIST): List<Song> =
        likedFrom(LibraryStore.liked.value, inList, also, limit)

    internal fun likedFrom(liked: List<SongRef>, inList: Set<String>, also: Set<String>, limit: Int): List<Song> =
        liked.asSequence()
            .filter { it.videoId !in inList && it.videoId !in also }
            .distinctBy { it.videoId }
            .take(limit)
            .map { it.toSong() }
            .toList()

    /**
     * Songs that fit the playlist described by [pool]. Empty when nothing was found or the
     * sources couldn't be reached; the caller shows nothing rather than an error, since these
     * are only suggestions.
     */
    suspend fun recommend(pool: Pool, want: Int = 40): List<Song> = coroutineScope {
        val engine = AppSettings.playback.value.recommender
        val taste = TasteModel.Taste.now(History.records.value, LibraryStore.liked.value)
        val seeds = seeds(pool.own, fallback = (History.recents(History.records.value, 20) + liked(emptySet(), limit = 20)), round = pool.round, salt = pool.salt)
        val related = seeds.map { seed ->
            async {
                quietly("songs like ${seed.title}") { TasteModel.rank(Recommendations.after(seed, engine).songs, taste) }
            }
        }
        // The name says nothing when it's the one a new playlist gets, or too little to search for.
        val named = pool.name.trim().takeIf { it.length >= 3 && !isDefaultName(it) }?.let { name ->
            async {
                quietly("songs for $name") {
                    val found = MusicRepository.search(name, SearchFilter.SONGS)
                        .mapNotNull { (it as? SearchResult.Track)?.song ?: (it as? SearchResult.TopTrack)?.song }
                    TasteModel.rank(found, taste)
                }
            }
        }
        val lists = related.awaitAll() + listOfNotNull(named?.await())
        val hidden = LibraryStore.hidden.value
        val disliked = LibraryStore.disliked.value
        tidy(lists, pool.own, pool.exclude + disliked, want).let { ContentFilter.songs(hidden.songs(it)) }
    }

    /**
     * Songs the listener hasn't met: never played, liked or put in a playlist here. Half are
     * a step past the recommendations (songs that follow songs that follow [Pool.own]), so
     * they're near what's in the playlist; the rest come from a couple of moods or genres
     * picked at random, which may be nothing like it. A different pick each [Pool.round].
     * Empty when nothing was found.
     */
    suspend fun discover(pool: Pool, want: Int = 40): List<Song> = coroutineScope {
        val engine = AppSettings.playback.value.recommender
        val random = Random(pool.salt xor (pool.round * 31L + 7))
        val records = History.records.value
        val liked = LibraryStore.liked.value
        val known = History.recents(records, records.size) + liked.map { it.toSong() } +
            LibraryStore.playlists.value.flatMap { p -> p.songs.map { it.toSong() } } + pool.own
        val exclude = pool.exclude + LibraryStore.disliked.value + known.map { it.videoId }
        val seeds = seeds(pool.own, fallback = History.recents(records, 20) + liked(emptySet(), limit = 20), round = pool.round, salt = pool.salt.inv(), max = HOPS)
        val near = seeds.map { seed ->
            async {
                quietly("songs a step past ${seed.title}") {
                    val next = Recommendations.after(seed, engine).songs.filter { isPlayable(it.videoId) }
                    val hop = next.shuffled(Random(pool.salt + pool.round + seed.videoId.hashCode())).firstOrNull()
                    hop?.let { Recommendations.after(it, engine).songs.filter { s -> s.videoId !in exclude } }.orEmpty()
                }
            }
        }
        val moods = try {
            MusicRepository.moodsAndGenres().flatMap { it.items }.shuffled(random).take(MOODS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't list moods and genres", e)
            emptyList()
        }
        val far = moods.map { mood ->
            val pick = Random(random.nextLong())
            async {
                quietly("songs for ${mood.title}") {
                    val lists = MusicRepository.shelves(mood.browseId, mood.params)
                        .flatMap { it.items }.mapNotNull { it.browseId }.filter { it.startsWith("VL") }
                    val id = lists.shuffled(pick).firstOrNull() ?: return@quietly emptyList()
                    MusicRepository.playlistStart(id).filter { it.videoId !in exclude }.shuffled(pick)
                }
            }
        }
        val hidden = LibraryStore.hidden.value
        tidy(near.awaitAll() + far.awaitAll(), known, exclude, want).let { ContentFilter.songs(hidden.songs(it)) }
    }

    /**
     * The songs to ask about: a few of [own], a different few each [round], and when the
     * playlist has too few, some of [fallback] (what was played and liked) to make up the number.
     */
    internal fun seeds(own: List<Song>, fallback: List<Song>, round: Int, salt: Long, max: Int = MAX_SEEDS, playable: (String) -> Boolean = ::isPlayable): List<Song> {
        fun List<Song>.asSeeds() = filter { playable(it.videoId) }.distinctBy { it.videoId }
        val mine = own.asSeeds().shuffled(Random(salt xor (round * 0x9E3779B97F4A7C15uL.toLong())))
        if (mine.size >= max) return mine.take(max)
        val ids = mine.mapTo(HashSet()) { it.videoId }
        val extra = fallback.asSeeds().filter { it.videoId !in ids }
            .shuffled(Random(salt xor (round * 31L + 17)))
        return (mine + extra).take(max)
    }

    /**
     * [lists] taken in turn (the first of each, then the second of each, ...), so no source
     * fills the result, less what's in [exclude], what's already in [own] under another id
     * (another version of the same song), and repeats; at most [limit].
     */
    internal fun tidy(lists: List<List<Song>>, own: List<Song>, exclude: Set<String>, limit: Int, playable: (String) -> Boolean = ::isPlayable): List<Song> {
        val turns = ArrayList<Song>()
        val longest = lists.maxOfOrNull { it.size } ?: 0
        for (i in 0 until longest) lists.forEach { l -> l.getOrNull(i)?.let(turns::add) }
        val fresh = turns.filter { it.videoId !in exclude && playable(it.videoId) }
        return SongIdentity.distinct(fresh.distinctBy { it.videoId }, known = own).take(limit)
    }

    /** The name a new playlist is given, which says nothing about what it's for. */
    internal fun isDefaultName(name: String): Boolean {
        return DEFAULT_NAME.matches(name.trim().lowercase())
    }

    private val DEFAULT_NAME = Regex("""(new |my )?playlist( #?\d+)?""")

    private fun isPlayable(videoId: String): Boolean = com.opentune.data.isYouTubeId(videoId)

    private suspend fun quietly(what: String, block: suspend () -> List<Song>): List<Song> = try {
        block().take(PER_SOURCE)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Couldn't find $what", e)
        emptyList()
    }
}
