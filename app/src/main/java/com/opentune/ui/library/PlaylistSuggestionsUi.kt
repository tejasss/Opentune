package com.opentune.ui.library

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.opentune.data.Pills
import com.opentune.data.library.PlaylistSuggestions
import com.opentune.data.model.Song
import com.opentune.data.together.Together
import com.opentune.playback.TrackPreview
import com.opentune.ui.browse.SongActions
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * Which song is being previewed, and the one thing a row can ask of it: hear this one, or
 * stop. Made by [rememberPreview].
 */
@Stable
internal class PreviewState(
    /** The song being previewed, from the tap until it ends, or null. */
    val playing: String?,
    /** True once [playing] is audible; before that it's still loading. */
    val sounding: Boolean,
    val toggle: (Song) -> Unit,
    val stop: () -> Unit,
)

/**
 * A few seconds of a song to hear before adding it (see [TrackPreview]), over whatever is
 * playing: the app's own player is paused while a preview plays and carries on afterwards, if
 * it was playing, and a preview stops when the page or sheet using it goes. In a Listen
 * together room the music isn't this phone's to pause (a host's pause is everyone's), so there
 * the preview plays over it, ducked.
 */
@Composable
internal fun rememberPreview(actions: SongActions?): PreviewState {
    val context = LocalContext.current
    val latest = rememberUpdatedState(actions)
    // Whether the app's player was playing when the preview took over, so it can be set going again.
    val held = remember { booleanArrayOf(false) }
    val resume = remember {
        {
            if (held[0]) {
                held[0] = false
                latest.value?.takeIf { !it.isPlaying }?.togglePlayPause?.invoke()
            }
        }
    }
    val preview = remember { TrackPreview(context) { Pills.error("Couldn't play a preview of that song", context) } }
    val playing by preview.current.collectAsState()
    val sounding by preview.sounding.collectAsState()
    // A preview that ends by itself, or fails, hands the sound back.
    LaunchedEffect(playing) { if (playing == null) resume() }
    DisposableEffect(preview) {
        onDispose {
            preview.release()
            resume()
        }
    }
    return remember(playing, sounding) {
        PreviewState(playing, sounding, toggle = { song ->
            if (preview.current.value == song.videoId) preview.stop()
            else {
                val a = latest.value
                val inRoom = Together.room.value.let { it != null && it.phase != Together.Phase.Ended }
                if (!inRoom && a != null && a.isPlaying && !held[0]) {
                    held[0] = true
                    a.togglePlayPause()
                }
                preview.start(song, over = inRoom)
            }
        }, stop = preview::stop)
    }
}

/**
 * Songs that suit a playlist, a few at a time (see [PlaylistSuggestions.recommend]): [visible]
 * is what to show now, [refresh] passes over those for the next few, and more are asked for
 * when the ones found run out. Made by [rememberRecommended].
 */
@Stable
internal class RecommendedSongs(
    private val scope: CoroutineScope,
    private val name: String,
    private val salt: Long,
    private val source: suspend (PlaylistSuggestions.Pool) -> List<Song>,
) {
    private var pool by mutableStateOf(emptyList<Song>())
    private var passed by mutableStateOf(emptySet<String>())
    private var round = 0
    private var job: Job? = null

    var loading by mutableStateOf(false)
        private set
    /** True once the first answer is in, even when it was nothing. */
    var loaded by mutableStateOf(false)
        private set

    /** Up to [PAGE] songs not in [hide] and not passed over by a refresh. */
    fun visible(hide: Set<String> = emptySet()): List<Song> = pool.filter { it.videoId !in hide && it.videoId !in passed }.take(PAGE)

    /** Asks for songs for the playlist [own], not repeating any shown, in [exclude] or already asked for. */
    fun load(own: List<Song>, exclude: Set<String>) {
        if (job?.isActive == true) return
        loading = true
        job = scope.launch {
            try {
                val have = pool.mapTo(HashSet()) { it.videoId }
                val more = source(PlaylistSuggestions.Pool(name, own, exclude + have, salt, round++))
                pool = pool + more
                // Nothing new and everything seen: start the same ones over rather than show an empty list.
                if (more.isEmpty() && pool.isNotEmpty() && visible(exclude).isEmpty()) passed = emptySet()
            } catch (e: CancellationException) {
                throw e
            } finally {
                loading = false
                loaded = true
            }
        }
    }

    /** Passes over what's showing for the next songs, asking for more when there aren't enough left. */
    fun refresh(own: List<Song>, hide: Set<String>) {
        if (loading) return
        passed = passed + visible(hide).map { it.videoId }
        if (visible(hide).size < PAGE) load(own, hide)
    }

    companion object {
        /** How many are shown at a time. */
        const val PAGE = 10
    }
}

@Composable
internal fun rememberRecommended(
    playlistId: String,
    name: String,
    source: suspend (PlaylistSuggestions.Pool) -> List<Song> = { PlaylistSuggestions.recommend(it) },
): RecommendedSongs {
    val scope = rememberCoroutineScope()
    // The name is read when the first songs are asked for; renaming doesn't start it over.
    return remember(playlistId) { RecommendedSongs(scope, name, Random.nextLong(), source) }
}

/** A heading over a group of songs, with an optional round button at its end. */
@Composable
internal fun SuggestionHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    action: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        action?.invoke(this)
    }
}

/** The button that swaps what's recommended for the next few; spins while it looks. */
@Composable
internal fun RefreshSuggestionsButton(busy: Boolean, label: String = "Refresh recommended songs", onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = !busy) {
        if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        else Icon(ImageVector.vectorResource(AppIcons.Refresh), label, Modifier.size(22.dp))
    }
}

/**
 * Under a playlist's songs: songs that suit it, each with a + to add it and a way to hear it
 * first, and a refresh for others. Nothing is shown when none were found, since these are
 * only suggestions.
 */
internal fun LazyListScope.recommendedSongs(
    rec: RecommendedSongs,
    own: List<Song>,
    preview: PreviewState,
    /** Ids put in since [own] was read, which are in the list too. */
    alsoIn: Set<String> = emptySet(),
    onAdd: (Song) -> Unit,
) {
    val inList = own.mapTo(HashSet()) { it.videoId } + alsoIn
    val shown = rec.visible(inList)
    if (shown.isEmpty() && !rec.loading) return
    item(key = "recommended-head") {
        LaunchedEffect(rec) { if (!rec.loaded) rec.load(own, inList) }
        SuggestionHeader(
            "Recommended songs",
            Modifier.padding(horizontal = 6.dp).padding(top = 12.dp),
            subtitle = "Based on what's in this playlist",
        ) { RefreshSuggestionsButton(rec.loading) { rec.refresh(own, inList) } }
    }
    items(shown.size, key = { "recommended-" + shown[it].videoId }) { i ->
        val song = shown[i]
        Box(Modifier.padding(horizontal = 6.dp).animateItem()) {
            AddRow(
                song, added = false,
                previewing = preview.playing == song.videoId,
                previewLoading = preview.playing == song.videoId && !preview.sounding,
                onPreview = { preview.toggle(song) },
            ) { onAdd(song) }
        }
    }
    if (shown.isEmpty() && rec.loading) item(key = "recommended-loading") {
        Box(Modifier.fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) { com.opentune.ui.theme.AppLoading() }
    }
}
