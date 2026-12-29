package com.opentune.playback

import com.opentune.data.DebugLog as Log
import com.opentune.data.ExploreFeed
import com.opentune.data.isYouTubeId
import com.opentune.data.library.HiddenList
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.Song
import com.opentune.data.reco.Recommendations
import com.opentune.data.settings.AppSettings
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** The player's shuffle button: off, the list shuffled, or shuffled with similar songs mixed in. */
enum class ShuffleMode { OFF, ON, SMART }

/**
 * The mode the shuffle button moves to from this one: off, shuffle, then
 * smart shuffle when [smartAvailable] (a queue from a list), then off.
 */
fun ShuffleMode.next(smartAvailable: Boolean): ShuffleMode = when (this) {
    ShuffleMode.OFF -> ShuffleMode.ON
    ShuffleMode.ON -> if (smartAvailable) ShuffleMode.SMART else ShuffleMode.OFF
    ShuffleMode.SMART -> ShuffleMode.OFF
}

/**
 * Smart shuffle: a shuffled playlist or album with a few similar songs mixed
 * in at random places, about one to every four of the list's own. The songs come from the
 * same engine autoplay uses (see [Recommendations]) and skip whatever the
 * user hid.
 *
 * The queue rules are pure functions so they can be tested without a player;
 * [PlayerConnection] applies them. The state here — which list the queue came
 * from and whether smart shuffle is on for it — lives in the process rather
 * than in a screen, so the player shows it right after the app is reopened
 * while the music kept playing.
 */
object SmartShuffle {
    private const val TAG = "SmartShuffle"

    /** List songs per added song, on average (see [place]). */
    private const val EVERY = 4
    /** The fewest and most list songs between two added ones. */
    const val MIN_BETWEEN = 1
    const val MAX_BETWEEN = 2 * EVERY - MIN_BETWEEN

    /** Each seed's radio brings about twenty songs; more seeds give more variety. */
    private const val PICKS_PER_SEED = 15
    private const val MAX_SEEDS = 4
    /** Even a short list is asked about from a few songs: one song's radio brings the same picks. */
    private const val MIN_SEEDS = 3
    /** How far chance can move a pick against its rank, the whole of the radio being 1. */
    private const val DRAW = 1.0
    /** How many of the latest added songs make way for others. */
    private const val REMEMBERED = 200

    // ---- Queue rules -------------------------------------------------------------

    /**
     * Positions in [upcoming] (the songs after the current one) of added
     * songs to take out: every one not [kept], for turning smart shuffle
     * off; or, with [hidden], only those the user has since hidden. Highest
     * first, so removing them in order doesn't shift the rest.
     */
    fun toRemove(upcoming: List<Song>, kept: Set<String>, hidden: HiddenList? = null): List<Int> =
        upcoming.indices.filter { i ->
            val song = upcoming[i]
            song.smartShuffle && song.videoId !in kept && (hidden == null || hidden.hides(song))
        }.reversed()

    // ---- Where the queue came from ---------------------------------------------------

    /**
     * The list a queue was started from. [playlistId] is set when that list
     * is one of the app's own playlists, which "Keep in playlist" adds to.
     * [canMix] is false for a list with no YouTube Music songs (files on the
     * phone, a server's songs): the engines have nothing to start from.
     */
    data class Origin(val token: Long, val songIds: Set<String>, val playlistId: String?, val canMix: Boolean = true)

    private val _origin = MutableStateFlow<Origin?>(null)
    val origin: StateFlow<Origin?> = _origin.asStateFlow()

    private val _on = MutableStateFlow(false)
    /** Whether smart shuffle is on for [origin]'s queue. */
    val on: StateFlow<Boolean> = _on.asStateFlow()

    /** Added songs the user kept in the playlist; turning smart shuffle off leaves them queued. */
    private val kept = mutableSetOf<String>()
    fun kept(): Set<String> = kept.toSet()

    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** Short messages for the app's snackbar. */
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    private var tokens = 0L

    /** A queue from [songs] begins. A local playlist's rows carry its id as [Song.playbackSourceId]. */
    fun startList(songs: List<Song>): Origin {
        val playlistId = songs.firstOrNull()?.playbackSourceId?.takeIf { id -> LibraryStore.playlist(id) != null }
        val o = Origin(++tokens, songs.mapTo(HashSet()) { it.videoId }, playlistId, songs.any { isYouTubeId(it.videoId) })
        _origin.value = o
        _on.value = false
        kept.clear()
        return o
    }

    /** A queue that isn't a list began: a song on its own, a station, a radio. */
    fun clear() {
        _origin.value = null
        _on.value = false
        kept.clear()
    }

    fun setOn(on: Boolean) {
        _on.value = on && _origin.value != null
    }

    fun keep(videoId: String) {
        kept += videoId
    }

    internal fun notice(text: String) {
        _notices.tryEmit(text)
    }

    // ---- Finding the songs ------------------------------------------------------

    /** The songs smart shuffles added lately, oldest first, while the app runs. */
    private val offered = LinkedHashSet<String>()

    @Synchronized
    internal fun offered(videoIds: List<String>) {
        for (id in videoIds) {
            offered.remove(id)
            offered.add(id)
        }
        while (offered.size > REMEMBERED) offered.remove(offered.first())
    }

    @Synchronized
    private fun wasOffered(videoId: String) = videoId in offered

    /**
     * One seed's songs ([ranked], likeliest first) in the order to offer them this time: still
     * leaning on the rank, but drawn afresh by [random], with those a recent smart shuffle
     * added at the back. Always taking them from the top added the same songs every time.
     */
    internal fun draw(ranked: List<Song>, random: Random, recent: (String) -> Boolean = ::wasOffered): List<Song> =
        ranked.mapIndexed { i, song ->
            val place = i.toDouble() / ranked.size + random.nextDouble() * DRAW
            song to if (recent(song.videoId)) place + 2 + DRAW else place
        }.sortedBy { it.second }.map { it.first }

    /**
     * Songs similar to [list], from a few of its songs picked by [seed], each with the id of the
     * list song it came from. Each seed's songs are put in the order the listener most likely
     * plays through (see [com.opentune.playback.QueueEngine]), then taken in turn from each so no
     * one seed fills the mix. Disliked songs are left out here; hidden ones are dropped by
     * [Recommendations] and again by [place].
     */
    suspend fun recommendationsFor(list: List<Song>, seed: Long): List<Pair<Song, String>> = coroutineScope {
        val wanted = list.size / EVERY + 1
        val seeds = list.filter { isYouTubeId(it.videoId) }.distinctBy { it.videoId }
            .shuffled(Random(seed xor 0x5EED))
            .take(((wanted + PICKS_PER_SEED - 1) / PICKS_PER_SEED).coerceIn(MIN_SEEDS, MAX_SEEDS))
        val engine = AppSettings.playback.value.recommender
        val taste = com.opentune.data.reco.TasteModel.Taste.now(com.opentune.data.history.History.records.value, LibraryStore.liked.value)
        seeds.map { s ->
            async {
                try {
                    val ranked = com.opentune.data.reco.TasteModel.rank(Recommendations.after(s, engine).songs, taste)
                    draw(ranked, Random(seed + s.videoId.hashCode())).map { it to s.videoId }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Couldn't find songs like ${s.title}", e)
                    emptyList()
                }
            }
        }.awaitAll()
            .let { ExploreFeed.weave(it) }
            .filterNot { LibraryStore.isDisliked(it.first.videoId) }
    }

    /**
     * [upcoming] (the songs to come, in the order they'll play) with [picks] slotted in, each
     * pick paired with the id of the list song it came from. The number of list songs between
     * two picks is drawn by [random] each time, from [MIN_BETWEEN] to [MAX_BETWEEN], so they
     * don't come on a beat. A pick plays right after the song it came from where it can, so it
     * follows something it's like; one whose song has played already or isn't in [upcoming]
     * waits for the next gap to run out. Picks already queued, hidden or twice are dropped,
     * and they come back marked [Song.smartShuffle].
     */
    fun place(upcoming: List<Song>, picks: List<Pair<Song, String>>, hidden: HiddenList, random: Random = Random.Default): List<Song> {
        val have = upcoming.mapTo(HashSet()) { it.videoId }
        val usable = picks.filter { (s, _) -> s.videoId !in have && !hidden.hides(s) }.distinctBy { it.first.videoId }
        val own = upcoming.count { !it.smartShuffle }
        if (usable.isEmpty() || own == 0) return upcoming
        val bySeed = usable.groupByTo(HashMap(), { it.second }, { it.first }).mapValues { ArrayDeque(it.value) }
        val waiting = ArrayDeque(usable.map { it.first })
        val placed = HashSet<String>()
        val ahead = HashSet(have)
        val out = ArrayList<Song>(upcoming.size + usable.size)
        var since = 0
        // A short list's first gap fits inside it, so it still gets a pick.
        var gap = random.nextInt(MIN_BETWEEN, minOf(own, MAX_BETWEEN).coerceAtLeast(MIN_BETWEEN) + 1)
        for (song in upcoming) {
            out += song
            if (song.smartShuffle) { since = 0; continue }
            since++
            ahead -= song.videoId
            val seeded = bySeed[song.videoId]?.firstOrNull { it.videoId !in placed }
            if (since < MIN_BETWEEN || (seeded == null && since < gap)) continue
            // Another song's next pick is left for it while that song is still to come.
            val held = bySeed.keys.filter { it in ahead }.mapNotNullTo(HashSet()) { seed -> bySeed[seed]?.firstOrNull { it.videoId !in placed }?.videoId }
            val pick = seeded ?: waiting.firstOrNull { it.videoId !in placed && it.videoId !in held } ?: continue
            placed += pick.videoId
            out += pick.copy(smartShuffle = true)
            since = 0
            gap = random.nextInt(MIN_BETWEEN, MAX_BETWEEN + 1)
        }
        return out
    }
}
