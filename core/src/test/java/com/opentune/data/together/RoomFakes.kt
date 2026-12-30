package com.opentune.data.together

import com.opentune.data.model.Song
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Everyone hears everything, the way a relay subscription on one tag does. */
internal class Hub {
    val flow = MutableSharedFlow<NostrEvent>(extraBufferCapacity = 256)
    fun transport() = object : RoomTransport {
        override val events: SharedFlow<NostrEvent> = flow
        override val connected: StateFlow<Int> = MutableStateFlow(1)
        override fun start() = Unit
        override fun publish(event: NostrEvent) = flow.tryEmit(event)
        override fun close() = Unit
    }

    private val links = java.util.concurrent.CopyOnWriteArrayList<Link>()
    fun link() = Link().also { links += it }

    /** One phone's connection, which can go down, or reach only the phones on the same [side]. */
    inner class Link : RoomTransport {
        @Volatile var up = true
            set(value) { if (!value) wentDown = System.currentTimeMillis(); field = value }
        @Volatile var side = 0
        private var wentDown = 0L
        private val heard = MutableSharedFlow<NostrEvent>(extraBufferCapacity = 256)
        override val events: SharedFlow<NostrEvent> = heard
        override val connected: StateFlow<Int> = MutableStateFlow(1)
        override val heardAt get() = if (up) System.currentTimeMillis() else wentDown
        override fun start() = Unit
        override fun publish(event: NostrEvent): Boolean {
            if (up) links.forEach { if (it.up && it.side == side) it.heard.tryEmit(event) }
            return true
        }
        override fun close() = Unit
    }
}

/** A player whose position runs on the wall clock while it plays. */
internal class FakePlayer : RoomPlayer {
    private val _queue = MutableStateFlow<List<Song>>(emptyList())
    private val _index = MutableStateFlow(0)
    private val _song = MutableStateFlow<Song?>(null)
    private val _upNext = MutableStateFlow<List<Int>>(emptyList())
    private val _pwr = MutableStateFlow(false)
    override val connected = MutableStateFlow(true).asStateFlow()
    override val currentSong = _song.asStateFlow()
    override val queue = _queue.asStateFlow()
    override val upNext = _upNext.asStateFlow()
    override val currentIndex = _index.asStateFlow()
    override val playWhenReady = _pwr.asStateFlow()
    override val isBuffering = MutableStateFlow(false).asStateFlow()
    private val _seeks = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    override val seeks: SharedFlow<Unit> = _seeks
    private var base = 0L
    private var baseAt = 0L
    var skips = 0
    var seekCount = 0

    override fun currentPositionMs() = if (_pwr.value) base + (System.currentTimeMillis() - baseAt) else base
    private fun rebase(pos: Long) { base = pos; baseAt = System.currentTimeMillis() }
    private fun refresh() {
        _song.value = _queue.value.getOrNull(_index.value)
        _upNext.value = ((_index.value + 1) until _queue.value.size).toList()
    }
    override fun play() { rebase(currentPositionMs()); _pwr.value = true }
    override fun pause() { rebase(currentPositionMs()); _pwr.value = false }
    override fun seekTo(positionMs: Long) { seekCount++; rebase(positionMs); _seeks.tryEmit(Unit) }
    override fun seekToItem(index: Int, positionMs: Long) { _index.value = index; rebase(positionMs); refresh() }
    override fun playAll(songs: List<Song>, startIndex: Int, shuffle: Boolean, source: String?, startPositionMs: Long) {
        _queue.value = songs; _index.value = startIndex; rebase(startPositionMs); _pwr.value = true; refresh()
    }
    override fun replaceUpcoming(songs: List<Song>) { _queue.value = _queue.value.take(_index.value + 1) + songs; refresh() }
    override fun addToQueue(song: Song) { _queue.value = _queue.value + song; refresh() }
    override fun removeAt(index: Int) {
        _queue.value = _queue.value.filterIndexed { i, _ -> i != index }
        if (index < _index.value) _index.value--
        refresh()
    }
    override fun playNow(song: Song) {
        _queue.value = _queue.value.take(_index.value + 1) + song + _queue.value.drop(_index.value + 1)
        seekToItem(_index.value + 1, 0)
    }
    override fun skipNext() { skips++; if (_index.value + 1 < _queue.value.size) seekToItem(_index.value + 1, 0) }
    override fun skipPrevious() = seekTo(0)
}
