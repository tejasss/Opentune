package com.opentune.data.together

import com.opentune.data.DebugLog as Log
import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import com.opentune.data.model.durationMillis
import com.opentune.data.radio.Radio
import com.opentune.data.together.Together.ChatLine
import com.opentune.data.together.Together.Control
import com.opentune.data.together.Together.Phase
import com.opentune.data.together.Together.Room
import com.opentune.playback.CallHold
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What a room needs from the player. */
internal interface RoomPlayer {
    val connected: StateFlow<Boolean>
    val currentSong: StateFlow<Song?>
    val queue: StateFlow<List<Song>>
    val upNext: StateFlow<List<Int>>
    val currentIndex: StateFlow<Int>
    val playWhenReady: StateFlow<Boolean>
    val isBuffering: StateFlow<Boolean>
    /** Fires when the position is moved by hand. */
    val seeks: SharedFlow<Unit>
    fun currentPositionMs(): Long
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    fun seekToItem(index: Int, positionMs: Long)
    fun playAll(songs: List<Song>, startIndex: Int, shuffle: Boolean, source: String?, startPositionMs: Long)
    fun replaceUpcoming(songs: List<Song>)
    fun addToQueue(song: Song)
    /** Takes the song at [index] in [queue] out of it. */
    fun removeAt(index: Int)
    /** Starts [song] now, keeping the rest of the queue after it. */
    fun playNow(song: Song)
    fun skipNext()
    fun skipPrevious()
}


/** Where a room's events go and come from; the relays in the app. */
internal interface RoomTransport {
    val events: SharedFlow<NostrEvent>
    val connected: StateFlow<Int>
    fun start()
    fun publish(event: NostrEvent): Boolean
    fun close()
    /** When the relays last said anything at all: the sign that this phone is still online. */
    val heardAt: Long get() = System.currentTimeMillis()
    /** Reconnects now to the relays it's waiting to try again. */
    fun wake() {}
}

/** Where a room's voice clips go to be heard as they arrive. */
internal fun interface TalkSink {
    /** More of clip [id], in order; [cfg] is the codec setup, [done] the clip's end. */
    fun talk(id: String, from: String, cfg: ByteArray, frames: List<ByteArray>, done: Boolean)
}

private const val HEARTBEAT_MS = 2_000L
/** A knock not repeated for this long is someone who gave up waiting. */
private const val REQUEST_TIMEOUT_MS = 30_000L
/** A piece of talk missing while later ones are here is waited for this long, then skipped. */
private const val TALK_GAP_MS = 400L
/** Talk with no new piece for this long has stopped. */
private const val TALK_QUIET_MS = 3_000L
/** How often a guest says it's still here. Anything else it sends counts too. */
private const val HERE_MS = 10_000L
/** A guest not heard from for this long has gone: several check-ins, all lost. */
private const val MEMBER_TIMEOUT_MS = 45_000L
private const val MAX_CHAT = 100
private const val TAG = "Together"
/**
 * How far a guest may drift before it seeks back into step. Inside this it's
 * left alone: the song plays as it would outside a room. It used to be played
 * a touch faster or slower to close every small gap, and that stretching,
 * changed several times a second, was heard as poor sound.
 */
internal const val DRIFT_MS = 1_000L
/** Within this of a song's end, a guest already on the next one is only a moment ahead (see [RoomSession.justAhead]). */
private const val ENDING_MS = 5_000L
/** How often a guest checks itself against the host. */
private const val SYNC_TICK_MS = 250L
/** After a seek or a new song, how long to let the player settle before checking again. */
private const val SETTLE_MS = 500L
/** After a guest's own button, how long to wait for the host to catch up before following it again. */
private const val LOCAL_MS = 1_500L
/** How long a song just added has to turn up in the player's queue before who added it is forgotten. */
private const val ADDED_MS = 10_000L
private class Added(val name: String, val at: Long)

private class Member0(val name: String, var lastSeen: Long, var heir: Int = Member.CANT_HOST, var control: Boolean = false, var call: Int = Member.NO_CALL, var silenced: Boolean = false)

/** How long a room waits at each point of changing hands. */
internal class HandoverTiming(
    /** A host silent this long is gone, and the first in line takes the room over. */
    val hostTimeoutMs: Long = 25_000,
    /** How much longer each place further back in line waits, so the ones ahead go first. */
    val turnMs: Long = 3_000,
    /** Someone else saying they host is believed only once our own host has been silent this long. */
    val acceptMs: Long = 10_000,
    /** A host online and hosting this long keeps its room when someone takes it over by mistake. */
    val settledMs: Long = 30_000,
    /** No word from any relay for this long: it's this phone that's offline, not the host. */
    val linkQuietMs: Long = 15_000,
    /** After a change of host, the longest to play on as we were while measuring its clock. */
    val clockMs: Long = 3_000,
    /** A channel nobody answers from for this long is empty, and whoever is knocking opens it. */
    val emptyMs: Long = 6_000,
    /** The same once there has been a sign of someone in it, who may only be between hosts. */
    val goneMs: Long = 40_000,
    /** How often a host tells the lobby it's hosting. */
    val beaconMs: Long = 5_000,
    /** Hearing of another host there, how long to wait for word from it in the room itself. */
    val provenMs: Long = 2_500,
)
/** A gap this long between checks means the phone was asleep, so silence before it says nothing. */
private const val ASLEEP_MS = 5_000L
/** How often the longer queue goes out again unasked, for whoever missed it. */
private const val QUEUE_MS = 60_000L

/**
 * One phone's part in one room. The player, the relays, where the room's
 * state is published and the scope it runs in all come from outside, so
 * a host and a guest can be run against each other in a test.
 *
 * The room outlives its host. Every phone has the song, the spot and the
 * queue, so when the host leaves it names the next in line ([heirs]), who
 * carries on from their own player ([promote]). When the host vanishes
 * instead, the first in line takes over after [HandoverTiming.hostTimeoutMs]
 * of silence, the next a little later, and so on. Two phones can end up
 * hosting at once (one was out of reach for a while); they settle it the
 * same way on every phone ([Claim]) and one steps down ([stepDown]).
 *
 * A [channel] can be joined with nobody in it: a guest who hears nothing for
 * [HandoverTiming.emptyMs] opens it, as its host ([openChannel]). Two doing
 * so at once each have a key the other hasn't, so they can't hear each other
 * in the room; they find out in the lobby, from [Msg.Hosting].
 */
internal class RoomSession(
    val code: RoomCode,
    val myName: String,
    hosting: Boolean,
    private val player: RoomPlayer,
    private val pool: RoomTransport,
    private val state: MutableStateFlow<Room?>,
    private val notice: (String) -> Unit,
    private val main: CoroutineScope,
    /** Whether people who knock wait for the host to let them in. */
    askToJoin: Boolean = true,
    private val talkSink: TalkSink = TalkSink { _, _, _, _, _ -> },
    private val hereMs: Long = HERE_MS,
    private val memberTimeoutMs: Long = MEMBER_TIMEOUT_MS,
    /** Told the next songs in the room each time they're sent or arrive, with who added each (see [Track.by]). */
    private val onQueue: (List<Track>) -> Unit = {},
    private val timing: HandoverTiming = HandoverTiming(),
    /** The channel's name, "" when only its code is known, or null for a room that isn't a channel. */
    private var channel: String? = null,
    /** Told the channel's name when someone in it says it. */
    private val onChannel: (String) -> Unit = {},
) {
    /** Changes when the room is handed to this phone, or taken from it. */
    var hosting = hosting
        private set

    private val key = Schnorr.newPrivateKey()
    private val me = Schnorr.publicKey(key).toHex()
    /**
     * The key the room's own messages travel under. The host makes it; a
     * guest gets it only when the host lets them in. The code opens just the
     * lobby, so someone with only the code can knock but can't listen in.
     */
    @Volatile private var roomKey: RoomKey? = if (hosting) RoomKey.random(code.tag) else null
    /** Goes up each time the host changes the key, after putting someone out. */
    private var epoch = 0
    private var askToJoin = askToJoin
    private val requests = linkedMapOf<String, Member0>()
    private val outbox = Channel<Msg>(Channel.BUFFERED)
    private val jobs = mutableListOf<Job>()
    /** What this phone does as the host, or as a guest; ended when it changes from one to the other. */
    private val roleJobs = mutableListOf<Job>()
    private val members = linkedMapOf<String, Member0>()
    /**
     * For the host: guests dropped for not being heard from, by name. They
     * still hold the room key, so when they turn up again they're simply
     * back, without knocking and waiting again.
     */
    private val dropped = linkedMapOf<String, Member0>()

    // who hosts
    /** See [Msg.State.term] and [Msg.State.rank]: this phone's own while hosting, its host's otherwise. */
    private var term = 0
    private var rank = 0
    private var hostingSince = System.currentTimeMillis()
    /** See [Msg.State.since], of whoever hosts. */
    private var since = if (hosting) hostingSince else 0L
    private var beaconAt = 0L
    /** Another host the lobby told of, and when it was first heard. */
    private var rival: Pair<Claim, Long>? = null
    private var rivalName = ""
    /** When this host last kept its room from each other one: not twice in a row, so two never go on overruling each other. */
    private val overruled = mutableMapOf<String, Long>()
    /** Since when this phone has been online without a break. */
    private var onlineSince = System.currentTimeMillis()
    private var online = true
    private var checkedAt = System.currentTimeMillis()

    // host
    private var seq = 0L
    private var open = false
    private var adds = true
    private var calls = true
    private var lastSent: Msg.State? = null
    private var lastSentLocal = 0L
    /** Who added what to the queue, by song, and when. */
    private val addedBy = mutableMapOf<String, Added>()
    private var queueSent = Msg.Queue()
    private var queueSentAt = 0L

    // guest
    private var hostKey: String? = null
    private var last: Msg.State? = null
    private var lastAt = 0L
    /** The highest [Msg.State.seq] from the host there is now; -1 until it has said something. */
    private var lastSeq = -1L
    private var queueKept: Msg.Queue? = null
    /** People who said goodbye since the host last listed who's in. */
    private val gone = mutableSetOf<String>()
    private var greeted = false
    /** Since when this phone has been knocking, when it last heard a sign of anyone inside, and who else is knocking. */
    private var knockingSince = System.currentTimeMillis()
    private var lifeAt = 0L
    private val knocking = mutableMapOf<String, Long>()
    private var lastHere = 0L
    private var pingJob: Job? = null
    // With a new host, play on as we were until its clock is known.
    private var quietUntil = 0L
    private var offset = 0L
    private var bestRtt = Long.MAX_VALUE
    private var settleUntil = 0L
    private var holding = false
    /** Whether this phone is in the call (see [Member.call]). */
    private var myCall = Member.NO_CALL
    // How far ahead of the target to seek, to cover the time the seek itself
    // takes; learned from how far off each seek lands.
    private var seekLead = 150L
    private var measureSeek = false
    // A guest's own button, done here at once: until the host's state agrees
    // with it (or [LOCAL_MS] passes), states from before it aren't followed.
    private var localUntil = 0L

    fun start() {
        update { it.copy(myId = me) }
        pool.start()
        jobs += main.launch { pool.connected.collect { n -> update { it.copy(relays = n, phase = if (it.phase == Phase.Connecting && n > 0) (if (hosting) Phase.Live else Phase.FindingHost) else it.phase) } } }
        // Opening a message is AES and JSON (and, the first time, the room
        // key's derivation): done off the main thread, handled on it in order.
        jobs += main.launch {
            pool.events.collect { event ->
                if (event.pubkey == me) return@collect
                val opened = withContext(Dispatchers.Default) {
                    roomKey?.open(event.content)?.let { Msg.decode(it)?.to(true) }
                        ?: code.open(event.content)?.let { Msg.decode(it)?.to(false) }
                }
                if (opened == null) {
                    // Said in the room, under a key we don't have: there's someone in there.
                    if (roomKey == null) lifeAt = System.currentTimeMillis()
                    return@collect
                }
                val (msg, inRoom) = opened
                // Only knocking and the host's answers travel under the code; anything
                // else sealed that way is from someone who wasn't let in.
                if (!inRoom && !Msg.inLobby(msg)) return@collect
                if (hosting) hostHandle(event.pubkey, msg) else guestHandle(event.pubkey, msg)
            }
        }
        // Signing is BigInteger work; keep it off the main thread, in order.
        // Not in [jobs]: it has to outlive stop() long enough to send the goodbye.
        CoroutineScope(Dispatchers.Default).launch {
            // The signing table and the room key, ready before the first message.
            Schnorr.warmUp()
            code.seal("")
            for (m in outbox) {
                val text = Msg.encode(m)
                // A guest not yet let in has no room key, and nothing to say in the room.
                val content = if (Msg.inLobby(m)) code.seal(text) else roomKey?.seal(text) ?: continue
                val event = NostrEvent.signed(key, Together.KIND, listOf(listOf("t", code.tag)), content)
                if (!pool.publish(event)) Log.w(TAG, "no relay connected for ${m::class.simpleName}")
            }
        }
        if (hosting) {
            addChat(ChatLine("", "Room open. Share the code so friends can join.", system = true))
            startHost()
        } else {
            update { it.copy(phase = Phase.Connecting) }
            startGuest()
        }
    }

    /**
     * Leaves the room, [saying] so. A host's room goes on without it, handed
     * to the next in line, unless it's to [end] or there's no one to have it.
     */
    fun stop(saying: Boolean, end: Boolean = false) {
        if (saying) {
            val heir = if (hosting && !end) successor() else null
            send(if (heir != null) Msg.Handover(heir, term + 1) else if (hosting) Msg.End else Msg.Bye)
        }
        main.launch {
            delay(600) // let the goodbye go out
            outbox.close()
            pool.close()
        }
        (jobs + roleJobs).forEach { it.cancel() }
        pingJob?.cancel()
    }

    /** Ends what this phone was doing as host or guest, before it becomes the other. */
    private fun endRole() {
        roleJobs.forEach { it.cancel() }
        roleJobs.clear()
        pingJob?.cancel()
        pingJob = null
        localUntil = 0
    }

    /** Notes whether this phone is online, on each check it makes of the room. */
    private fun checkOnline(now: Long) {
        val asleep = now - checkedAt > ASLEEP_MS
        checkedAt = now
        val was = online
        online = now - pool.heardAt < timing.linkQuietMs
        if (asleep || !online || !was) onlineSince = now
    }

    private fun send(m: Msg) {
        outbox.trySend(m)
    }

    private fun update(f: (Room) -> Room) {
        state.update { r -> if (r == null || r.code != code) r else f(r) }
    }

    private fun addChat(line: ChatLine) = update { it.copy(chat = (it.chat + line).takeLast(MAX_CHAT)) }

    // ---------------- host ----------------

    private fun startHost() {
        update { it.copy(hostName = myName, members = memberList(), askToJoin = askToJoin, phase = if (pool.connected.value > 0) Phase.Live else Phase.Connecting) }
        val p = player
        roleJobs += main.launch {
            combine(
                p.currentSong.map { it?.videoId }.distinctUntilChanged(),
                p.playWhenReady,
                p.isBuffering,
                p.queue.map { q -> q.map { it.videoId } },
                p.currentIndex,
            ) { a, b, c, d, e -> listOf(a, b, c, d, e) }.collectLatest {
                delay(40) // one message for a burst of changes
                sendState()
                sendQueue()
            }
        }
        // A seek goes out at once rather than waiting for the check below.
        roleJobs += main.launch { p.seeks.collect { sendState() } }
        roleJobs += main.launch {
            while (isActive) {
                delay(500)
                val now = System.currentTimeMillis()
                checkOnline(now)
                if (now - queueSentAt > QUEUE_MS) sendQueue(again = true)
                if (now - beaconAt > timing.beaconMs) beacon()
                if (giveWay(now)) return@launch
                val sent = lastSent
                val pos = p.currentPositionMs()
                // A seek shows up as the position jumping from where it should be.
                val jumped = sent != null && sent.track != null &&
                    kotlin.math.abs(pos - targetPosition(sent, now, 0)) > 2_000
                if (jumped || now - lastSentLocal > HEARTBEAT_MS) sendState()
                if (requests.values.removeAll { now - it.lastSeen > REQUEST_TIMEOUT_MS }) update { it.copy(requests = requestList()) }
                val gone = members.filterValues { now - it.lastSeen > memberTimeoutMs }
                if (gone.isNotEmpty()) {
                    gone.forEach { (id, m) -> members.remove(id); dropped[id] = m }
                    while (dropped.size > 50) dropped.remove(dropped.keys.first())
                    gone.values.forEach { addChat(ChatLine("", com.opentune.i18n.Tr.f("{0} left", it.name), system = true)) }
                    update { it.copy(members = memberList()) }
                }
            }
        }
    }

    private fun memberList() = listOf(Member(me, myName, host = true, call = myCall)) +
        members.map { (id, m) -> Member(id, m.name, heir = m.heir, control = m.control, call = m.call, silenced = m.silenced) }
    private fun requestList() = requests.map { (id, m) -> Member(id, m.name) }

    /** Hands [id] the room key, sealed so only their phone can open it. */
    private fun admit(id: String) {
        val wrapped = runCatching { roomKey?.wrapFor(key, id.hexToBytes()) }.getOrNull() ?: return
        send(Msg.Admit(id, wrapped, epoch, myName))
    }

    /** Who has the room next: the first in line this phone has heard from lately, or failing that, the first. */
    private fun successor(): String? {
        val line = heirs(memberList(), me)
        val now = System.currentTimeMillis()
        return (line.firstOrNull { now - members.getValue(it.id).lastSeen < hereMs * 5 / 2 } ?: line.firstOrNull())?.id
    }

    private fun letIn(id: String, name: String, heir: Int, now: Long) {
        requests.remove(id)
        members[id] = Member0(name, now, heir)
        admit(id)
        addChat(ChatLine("", com.opentune.i18n.Tr.f("{0} joined", name), system = true))
        update { it.copy(members = memberList(), requests = requestList()) }
        sendState()
        sendQueue(again = true)
    }

    /** [id], dropped for silence, turned up again: back in, with the key and the state. */
    private fun rejoin(id: String, name: String, heir: Int, now: Long) {
        val was = dropped.remove(id)
        requests.remove(id)
        members[id] = Member0(name, now, heir, was?.control == true, silenced = was?.silenced == true)
        admit(id)
        addChat(ChatLine("", com.opentune.i18n.Tr.f("{0} is back", name), system = true))
        update { it.copy(members = memberList(), requests = requestList()) }
        sendState()
        sendQueue(again = true)
    }

    fun approve(id: String) {
        if (!hosting) return
        val r = requests[id] ?: return
        letIn(id, r.name, r.heir, System.currentTimeMillis())
    }

    fun reject(id: String) {
        if (!hosting) return
        requests.remove(id) ?: return
        send(Msg.Deny(id, host = myName))
        update { it.copy(requests = requestList()) }
    }

    /**
     * Puts [id] out of the room. The room moves to a new key, handed to
     * everyone else, so the old one they hold opens nothing from now on.
     */
    fun remove(id: String) {
        if (!hosting) return
        val m = members.remove(id) ?: return
        roomKey = RoomKey.random(code.tag)
        epoch++
        send(Msg.Deny(id, removed = true, host = myName))
        members.keys.forEach(::admit)
        addChat(ChatLine("", com.opentune.i18n.Tr.f("{0} was removed", m.name), system = true))
        update { it.copy(members = memberList()) }
        sendState()
    }

    fun setAskToJoin(on: Boolean) {
        if (!hosting) return
        askToJoin = on
        update { it.copy(askToJoin = on) }
        // Nobody needs to wait any more: everyone knocking comes in.
        if (!on) requests.entries.toList().forEach { (id, r) -> letIn(id, r.name, r.heir, System.currentTimeMillis()) }
    }

    private fun added(track: Track, name: String) {
        addedBy[track.id] = Added(name, System.currentTimeMillis())
    }

    /** Lets go of who added songs that have left the queue; one just added may not have reached it yet. */
    private fun forgetAdded() {
        if (addedBy.isEmpty()) return
        val now = System.currentTimeMillis()
        val queued = player.queue.value.mapTo(HashSet()) { it.videoId }
        addedBy.entries.removeAll { (id, a) -> id !in queued && now - a.at > ADDED_MS }
    }

    /** [song] as the room passes it around, with who added it. */
    private fun shared(song: Song): Track? = Track.of(song)?.let { it.copy(by = addedBy[it.id]?.name) }

    private fun sendState() {
        val p = player
        forgetAdded()
        val song = p.currentSong.value
        val track = song?.let(::shared)
        val upcoming = p.upNext.value.take(NEXT_MAX).mapNotNull { i -> p.queue.value.getOrNull(i)?.let(::shared) }
        val s = Msg.State(
            seq = ++seq,
            host = myName,
            track = track,
            private = song != null && track == null,
            playing = p.playWhenReady.value && !p.isBuffering.value,
            pos = p.currentPositionMs(),
            at = System.currentTimeMillis(),
            next = upcoming,
            members = memberList(),
            open = open,
            adds = adds,
            calls = calls,
            term = term,
            rank = rank,
            since = since,
            channel = channel?.ifEmpty { null },
            ask = askToJoin,
        )
        lastSent = s
        lastSentLocal = System.currentTimeMillis()
        onQueue(upcoming)
        update { it.copy(track = track, hostPrivate = s.private, open = open, adds = adds, calls = calls, members = s.members) }
        send(s)
    }

    /** Sends the longer queue when there's more of it than the state carries, and it changed or it's to go [again]. */
    private fun sendQueue(again: Boolean = false) {
        val p = player
        val items = p.upNext.value.take(QUEUE_MAX).mapNotNull { i -> p.queue.value.getOrNull(i)?.let(::shared) }
        // Down to what the state carries, it goes out once more, so nobody keeps a longer one from before.
        val q = if (items.size < NEXT_MAX) Msg.Queue() else Msg.Queue(p.currentSong.value?.videoId, items)
        if (q == queueSent && (!again || q.items.isEmpty())) return
        queueSent = q
        queueSentAt = System.currentTimeMillis()
        send(q)
    }

    /**
     * Another phone says it hosts this room. Behind us, it will hear that
     * and step down. Ahead of us, either we were out of reach and the room
     * moved on, so we follow; or we've been here all along and it's the one
     * that missed us, so we go one better and keep the room.
     */
    private fun rival(from: String, s: Msg.State) {
        if (rival?.first?.id == from) rival = null // settled here, between two with the same key
        if (!(Claim(s.term, s.rank, s.since, from) outranks claim())) return
        val now = System.currentTimeMillis()
        val settled = now - maxOf(hostingSince, onlineSince) > timing.settledMs &&
            members.any { (id, m) -> id != from && now - m.lastSeen < memberTimeoutMs }
        if (settled && now - (overruled[from] ?: 0) > timing.settledMs) {
            overruled[from] = now
            term = s.term + 1
            rank = 0
            sendState()
        } else stepDown(from, s)
    }

    /** This phone's own claim while hosting, its host's otherwise. */
    private fun claim() = Claim(term, rank, since, if (hosting) me else hostKey.orEmpty())

    private fun beacon() {
        beaconAt = System.currentTimeMillis()
        send(Msg.Hosting(myName, term, rank, since))
    }

    /** Word in the lobby of another host: answered if the room is ours, noted if it may be theirs. */
    private fun rivalInLobby(from: String, m: Msg.Hosting) {
        val theirs = Claim(m.term, m.rank, m.since, from)
        val now = System.currentTimeMillis()
        if (!(theirs outranks claim())) {
            if (now - beaconAt > 1_000) beacon()
            return
        }
        rivalName = m.host.take(30)
        rival = theirs to (rival?.takeIf { it.first.id == from }?.second ?: now)
    }

    /**
     * Whether this host gave its room up to one the lobby told of. Anyone
     * with the code can speak there, so only a host with nobody in its room,
     * or one that has just opened it or just come back online, believes it;
     * one that others have been following a while stays. When both have the same key it's settled in the room
     * instead ([rival]), which is given time to happen first.
     */
    private fun giveWay(now: Long): Boolean {
        val (theirs, heard) = rival ?: return false
        if (now - heard < timing.provenMs) return false
        rival = null
        val followed = members.values.any { now - it.lastSeen < memberTimeoutMs }
        if (!(theirs outranks claim()) || followed && now - maxOf(hostingSince, onlineSince) > timing.settledMs) return false
        send(Msg.Handover(theirs.id, theirs.term, knock = true))
        endRole()
        hosting = false
        requests.clear()
        members.clear()
        dropped.clear()
        update { it.copy(hosting = false, requests = emptyList()) }
        val name = rivalName
        main.launch {
            delay(200) // the word to our own guests goes out under the key we're about to drop
            if (state.value?.code != code) return@launch
            knockAgain()
            startGuest()
        }
        tell(com.opentune.i18n.Tr.f("{0} was here first. Joining them", name))
        return true
    }

    /** Starts over at the door: whoever hosts now has a room key we don't. */
    private fun knockAgain() {
        roomKey = null
        epoch = 0
        hostKey = null
        last = null
        lastSeq = -1
        queueKept = null
        greeted = false
        gone.clear()
        knockingSince = System.currentTimeMillis()
        lifeAt = knockingSince
        lastAt = 0
        onQueue(emptyList())
        update { it.copy(phase = Phase.FindingHost, hostName = null, members = emptyList(), track = null, holding = false) }
        holding = false
        measureClock()
    }

    /** Whether the channel is empty, and this phone the one to open it: of several knocking, the lowest id goes first. */
    private fun mayOpen(now: Long): Boolean {
        if (channel == null || roomKey != null || !online || pool.connected.value == 0) return false
        val quiet = now - maxOf(knockingSince, onlineSince, lifeAt)
        val ahead = knocking.count { (id, at) -> id < me && now - at < timing.emptyMs }
        return quiet > (if (lifeAt == 0L) timing.emptyMs else timing.goneMs) + ahead * timing.turnMs
    }

    /** Opens the channel as its host, with a key of its own for whoever comes. */
    private fun openChannel() {
        endRole()
        hosting = true
        hostKey = null
        last = null
        lastSeq = -1
        roomKey = RoomKey.random(code.tag)
        epoch = 0
        term = 0
        rank = 0
        hostingSince = System.currentTimeMillis()
        since = hostingSince
        lastSent = null
        greeted = true
        members.clear()
        requests.clear()
        dropped.clear()
        update { it.copy(hosting = true, requests = emptyList()) }
        startHost()
        addChat(ChatLine("", "Nobody was here, so you opened the channel. It lasts while someone is in it.", system = true))
        beacon()
        sendState()
    }

    /** Gives the room up to [to], who is hosting it as [s] says, and joins the guests. */
    private fun stepDown(to: String, s: Msg.State) {
        // For anyone still following this phone.
        send(Msg.Handover(to, s.term))
        endRole()
        hosting = false
        requests.clear()
        members.clear()
        dropped.clear()
        last = null
        greeted = true
        update { it.copy(hosting = false, requests = emptyList()) }
        rival = null
        followHost(to, s.host, Claim(s.term, s.rank, s.since, to))
        startGuest()
        guestHandle(to, s)
        tell(com.opentune.i18n.Tr.f("{0} took over the room while you were out of reach", s.host))
    }

    /** Something everyone should notice: said in a notice, and kept in the chat. */
    private fun tell(text: String) {
        notice(text)
        addChat(ChatLine("", text, system = true))
    }

    private fun hostHandle(from: String, msg: Msg) {
        val now = System.currentTimeMillis()
        val p = player
        if (msg is Msg.State) return rival(from, msg)
        if (msg is Msg.Hosting) return rivalInLobby(from, msg)
        // Only a host sends these; one that hasn't seen yet that it isn't.
        if (msg is Msg.Queue || msg is Msg.Handover) return
        // Inside the room, only people let in are listened to. Someone dropped
        // for silence who still talks in the room never really left.
        if (!Msg.inLobby(msg) && from !in members) {
            val m = dropped[from] ?: return
            rejoin(from, m.name, m.heir, now)
        }
        // Anything a guest sends shows it's still here, not just its check-ins.
        members[from]?.lastSeen = now
        when (msg) {
            is Msg.Hello -> {
                val name = msg.name.take(30)
                val member = members[from]
                when {
                    // In already, and knocking again: it missed the key or the state.
                    member != null -> { member.lastSeen = now; member.heir = msg.heir; admit(from); sendState() }
                    from in dropped -> rejoin(from, name, msg.heir, now)
                    !askToJoin -> letIn(from, name, msg.heir, now)
                    else -> {
                        val known = requests[from]
                        if (known == null) {
                            requests[from] = Member0(name, now, msg.heir)
                            update { it.copy(requests = requestList()) }
                            notice(com.opentune.i18n.Tr.f("{0} wants to join", name))
                        } else known.lastSeen = now
                        send(Msg.Pending(from, myName))
                    }
                }
            }
            is Msg.Here -> members[from]?.let {
                it.lastSeen = now
                it.heir = msg.heir
                if (it.call != msg.call) {
                    it.call = msg.call
                    update { r -> r.copy(members = memberList()) }
                    sendState()
                }
            }
            // A goodbye is signed by whoever leaves, so it can't be faked for someone else.
            Msg.Bye -> if (requests.remove(from) != null) update { it.copy(requests = requestList()) } else members.remove(from)?.let { m ->
                addChat(ChatLine("", com.opentune.i18n.Tr.f("{0} left", m.name), system = true))
                update { it.copy(members = memberList()) }
                sendState()
            }
            is Msg.Ping -> send(Msg.Pong(msg.c, now, from))
            is Msg.Ask -> {
                val who = members[from]?.name ?: "Someone"
                members[from]?.lastSeen = now
                val may = open || members[from]?.control == true
                if (msg.action == "add" || (msg.action == "now" && !may)) {
                    if (!adds && !may) return
                    val t = msg.track ?: return
                    t.station?.let(Radio::played)
                    added(t, who)
                    p.addToQueue(t.toSong())
                    addChat(ChatLine("", com.opentune.i18n.Tr.f("{0} added {1}", who, t.title), system = true))
                    return
                }
                if (msg.action == "now") {
                    // Guests may control playback: their pick starts for everyone.
                    val t = msg.track ?: return
                    t.station?.let(Radio::played)
                    added(t, who)
                    p.playNow(t.toSong())
                    addChat(ChatLine("", com.opentune.i18n.Tr.f("{0} played {1}", who, t.title), system = true))
                    return
                }
                if (!may) return
                when (msg.action) {
                    "play" -> p.play()
                    "pause" -> p.pause()
                    "seek" -> p.seekTo(msg.pos)
                    "next" -> p.skipNext()
                    "prev" -> p.skipPrevious()
                }
            }
            is Msg.Chat -> addChat(ChatLine(members[from]?.name ?: "Someone", msg.text.take(300), fromId = from))
            is Msg.Voice -> voiceIn(from, msg)
            else -> Unit
        }
    }

    fun setOpen(on: Boolean) {
        if (!hosting) return
        open = on
        update { it.copy(open = on) }
        sendState()
    }

    /** Whether guests may add songs; those who can control playback always may. */
    fun setAdds(on: Boolean) {
        if (!hosting) return
        adds = on
        update { it.copy(adds = on) }
        sendState()
    }

    /** Lets [id] control playback, or takes that back. */
    fun setControl(id: String, on: Boolean) {
        if (!hosting) return
        val m = members[id] ?: return
        if (m.control == on) return
        m.control = on
        addChat(ChatLine("", com.opentune.i18n.Tr.f(if (on) "{0} can control playback now" else "{0} can't control playback any more", m.name), system = true))
        update { it.copy(members = memberList()) }
        sendState()
    }

    /** Whether the room can be talked in. Off, everyone in the call leaves it. */
    fun setCalls(on: Boolean) {
        if (!hosting || calls == on) return
        calls = on
        update { it.copy(calls = on) }
        addChat(ChatLine("", com.opentune.i18n.Tr.t(if (on) "The call is open" else "The call is turned off"), system = true))
        sendState()
    }

    /**
     * Mutes [id], or lets them talk again. Their app stops sending, and everyone else's stops
     * playing them, so an app that doesn't know about it is muted all the same.
     */
    fun setSilenced(id: String, on: Boolean) {
        if (!hosting) return
        val m = members[id] ?: return
        if (m.silenced == on) return
        m.silenced = on
        update { it.copy(members = memberList()) }
        sendState()
    }

    /** The place in the player's queue of the next song still to come with id [track]. */
    private fun upcomingIndex(track: String): Int? = player.upNext.value.firstOrNull { player.queue.value.getOrNull(it)?.videoId == track }

    /** Takes a song still to come out of the room's queue. */
    fun removeFromQueue(track: String) {
        if (hosting) upcomingIndex(track)?.let(player::removeAt)
    }

    /** Plays a song still to come at once, for everyone; the ones ahead of it stay queued. */
    fun playFromQueue(track: String) {
        if (!hosting) return
        val index = upcomingIndex(track) ?: return
        val song = player.queue.value[index]
        player.removeAt(index)
        player.playNow(song)
    }

    /**
     * Gives the room to [id] and stays in it as a guest. Should [id] never take it up, the
     * room finds a host as it does when one vanishes (see [myTurn]).
     */
    fun makeHost(id: String) {
        if (!hosting) return
        val m = members[id] ?: return
        if (m.heir == Member.CANT_HOST) return
        sendState()
        sendQueue(again = true)
        send(Msg.Handover(id, term + 1, stays = true))
        val said = lastSent
        endRole()
        hosting = false
        rival = null
        requests.clear()
        members.clear()
        dropped.clear()
        last = said
        queueKept = queueSent
        greeted = true
        gone.clear()
        update { it.copy(hosting = false, requests = emptyList()) }
        followHost(id, m.name, Claim(term + 1, 0, 0, id))
        startGuest()
        tell(com.opentune.i18n.Tr.f("{0} is hosting now", m.name))
    }

    /** Tells the room whether this phone is in the call, and muted (see [Member.call]). */
    fun setCall(call: Int) {
        if (myCall == call) return
        myCall = call
        if (hosting) {
            update { it.copy(members = memberList()) }
            sendState()
        } else if (roomKey != null) checkIn()
    }

    // ---------------- guest ----------------

    private fun startGuest() {
        roleJobs += main.launch {
            // Knock until the host lists this phone among the members, then
            // check in now and then. Hearing from the host isn't enough: the
            // host's state can arrive before the host has heard our hello.
            // Knocking starts again whenever the host's list leaves this phone
            // out (it stopped hearing us) or the host goes quiet.
            while (isActive) {
                val now = System.currentTimeMillis()
                val listed = roomKey != null && last?.members?.any { it.id == me } == true
                val lost = state.value?.phase == Phase.LostHost
                if (pool.connected.value > 0) {
                    if (!listed || lost) send(Msg.Hello(myName, heir()))
                    else if (now - lastHere >= hereMs) checkIn()
                }
                delay(minOf(2_000L, hereMs))
            }
        }
        measureClock()
        roleJobs += main.launch {
            while (isActive) {
                delay(SYNC_TICK_MS)
                val r = state.value ?: continue
                val now = System.currentTimeMillis()
                checkOnline(now)
                if (mayOpen(now)) {
                    openChannel()
                    return@launch
                }
                if (myTurn(now)) {
                    promote(term + 1, com.opentune.i18n.Tr.f("Lost touch with {0}. You're hosting now", r.hostName ?: com.opentune.i18n.Tr.t("the host")), left = false)
                    return@launch
                }
                if (r.phase == Phase.Live && now - lastAt > timing.hostTimeoutMs) {
                    update { it.copy(phase = Phase.LostHost) }
                    notice("Lost touch with the host")
                }
                if (r.phase == Phase.Live && lastSeq >= 0) last?.let { follow(it, fresh = false) }
            }
        }
    }

    /** Works out how far the host's clock is from ours, now and then again; started over for a new host. */
    private fun measureClock() {
        pingJob?.cancel()
        pingJob = main.launch {
            // Nobody in the room answers someone who isn't in it yet.
            while (isActive && (hostKey == null || roomKey == null)) delay(100)
            // A quick burst first, keeping the fastest round trip, so the
            // clock gap is known well within a second or two of joining.
            repeat(6) {
                send(Msg.Ping(System.currentTimeMillis()))
                delay(300)
            }
            while (isActive) {
                delay(15_000)
                send(Msg.Ping(System.currentTimeMillis()))
            }
        }
    }

    private fun heir() = if (holding) Member.HOST_LAST else Member.CAN_HOST

    private fun checkIn() {
        send(Msg.Here(myName, heir(), myCall))
        lastHere = System.currentTimeMillis()
    }

    /** This phone's place in line for the room, 0 the first. */
    private fun place(): Int {
        val line = heirs(last?.members.orEmpty(), hostKey).filter { it.id !in gone }
        return line.indexOfFirst { it.id == me }.let { if (it < 0) line.size else it }
    }

    /**
     * Whether the host is gone and the room is this phone's to take. Silence
     * counts only while this phone was online to hear it: coming out of a
     * tunnel, it's this phone that went missing, not the host.
     */
    private fun myTurn(now: Long): Boolean {
        if (roomKey == null || last == null) return false
        val silent = now - maxOf(lastAt, onlineSince)
        return silent > timing.hostTimeoutMs && silent > timing.hostTimeoutMs + place() * timing.turnMs
    }

    /**
     * Takes the room over: what this phone is playing is what the room plays
     * from here on, so nothing stops or jumps, here or on the phones following.
     */
    private fun promote(newTerm: Int, telling: String, left: Boolean, stays: Boolean = false) {
        val s = last ?: return
        val now = System.currentTimeMillis()
        val before = hostKey
        val beforeName = state.value?.hostName ?: s.host
        val place = place()
        endRole()
        hosting = true
        hostKey = null
        term = newTerm
        rank = place
        hostingSince = now
        since = now
        rival = null
        overruled.clear()
        seq = maxOf(seq, s.seq)
        lastSent = null
        open = s.open
        adds = s.adds
        calls = s.calls
        askToJoin = s.ask
        requests.clear()
        dropped.clear()
        members.clear()
        s.members.filter { it.id != me && it.id != before && it.id !in gone }.forEach { members[it.id] = Member0(it.name, now, it.heir, it.control, it.call, it.silenced) }
        // The last host gave the room away and is in it still.
        if (stays && before != null) members[before] = Member0(beforeName, now, Member.CAN_HOST, call = s.members.firstOrNull { it.id == before }?.call ?: Member.NO_CALL)
        // A host that only lost its connection comes back as a guest, without knocking.
        if (!left && !stays && before != null) dropped[before] = Member0(beforeName, now, Member.CAN_HOST)
        (listOfNotNull(s.track) + queueKept?.items.orEmpty() + s.next).forEach { t -> t.by?.let { added(t, it) } }
        if (holding) {
            // Paused for themselves, and there was no one else: the room waits where it had got to.
            holding = false
            if (s.track != null && s.track.id == player.currentSong.value?.videoId) player.seekTo(targetPosition(s, now, offset))
        }
        upcomingAfter(player.currentSong.value?.videoId, s, queueKept)?.let { next ->
            // What people added stays ahead of the rest, and new songs go after it.
            player.replaceUpcoming(next.map { t -> t.toSong().let { if (t.by != null) it.copy(queueTier = QueueTier.USER) else it } })
        }
        queueKept = null
        queueSent = Msg.Queue()
        update { it.copy(hosting = true, holding = false, open = open, adds = adds, calls = calls, requests = emptyList()) }
        startHost()
        tell(telling)
        sendState()
    }

    /** Follows [id] as the host from now on. Its song and spot are the room's, so this phone plays on meanwhile. */
    private fun followHost(id: String, name: String, claim: Claim) {
        val now = System.currentTimeMillis()
        hostKey = id
        term = claim.term
        rank = claim.rank
        since = claim.since
        lastSeq = -1
        lastAt = now
        // Its clock isn't the last host's: no correcting until it's measured.
        offset = 0
        bestRtt = Long.MAX_VALUE
        quietUntil = now + timing.clockMs
        update { it.copy(hostName = name) }
        measureClock()
        checkIn()
    }

    private fun guestHandle(from: String, msg: Msg) {
        val now = System.currentTimeMillis()
        when (msg) {
            is Msg.Hello -> { if (knocking.size > 50) knocking.clear(); knocking[from] = now }
            is Msg.Hosting -> lifeAt = now
            // The room may change hands while we wait: once the host we knocked for stops answering, another may.
            is Msg.Pending -> if (msg.to == me && roomKey == null && (hostKey == null || from == hostKey || now - lastAt > timing.acceptMs)) {
                hostKey = from
                lastAt = now
                lifeAt = now
                update { it.copy(phase = Phase.Waiting, hostName = msg.host) }
            }
            // Out of reach while the room changed hands and its key, the answer to
            // knocking comes from someone who isn't our host, but was in the room with us.
            is Msg.Admit -> if (msg.to == me && msg.epoch >= epoch && (hostKey == null || from == hostKey ||
                    now - lastAt > timing.acceptMs && (roomKey == null || last?.members?.any { it.id == from } == true))) {
                val k = runCatching { RoomKey.unwrap(msg.key, key, from.hexToBytes(), code.tag) }.getOrNull() ?: return
                if (roomKey != null && hostKey != null && from != hostKey) followHost(from, msg.host, claim())
                hostKey = from
                roomKey = k
                epoch = msg.epoch
                update { if (it.phase == Phase.Waiting || it.phase == Phase.Connecting) it.copy(phase = Phase.FindingHost, hostName = msg.host) else it }
            }
            is Msg.Deny -> if (msg.to == me && (hostKey == null || from == hostKey)) {
                val host = msg.host.ifBlank { state.value?.hostName ?: "The host" }
                update { it.copy(phase = Phase.Ended, endedReason = if (msg.removed) com.opentune.i18n.Tr.f("{0} removed you from the room", host) else com.opentune.i18n.Tr.f("{0} didn't let you in", host)) }
                stop(saying = false)
            }
            is Msg.State -> {
                if (hostKey == null) hostKey = from
                if (from != hostKey) {
                    // Someone else hosting: only once ours has gone quiet, so nobody can take the room from under it.
                    if (now - lastAt < timing.acceptMs || !(Claim(msg.term, msg.rank, msg.since, from) outranks claim())) return
                    val was = state.value?.hostName ?: com.opentune.i18n.Tr.t("the host")
                    followHost(from, msg.host, Claim(msg.term, msg.rank, msg.since, from))
                    tell(com.opentune.i18n.Tr.f("Lost touch with {0}. {1} is hosting now", was, msg.host))
                }
                if (lastSeq >= msg.seq) return
                val first = !greeted
                greeted = true
                val before = last?.members
                last = msg
                lastSeq = msg.seq
                lastAt = now
                term = msg.term
                rank = msg.rank
                since = msg.since
                gone.clear()
                if (channel != null && !msg.channel.isNullOrBlank() && msg.channel != channel) {
                    channel = msg.channel.take(CHANNEL_NAME_MAX)
                    onChannel(channel!!)
                }
                update {
                    it.copy(
                        phase = Phase.Live, hostName = msg.host, members = withMe(msg.members), open = msg.open, adds = msg.adds, calls = msg.calls,
                        track = msg.track, hostPrivate = msg.private,
                    )
                }
                onQueue(msg.next)
                if (first) addChat(ChatLine("", com.opentune.i18n.Tr.f("You joined {0}'s room", msg.host), system = true))
                else if (before != null) {
                    // Comings and goings, from the host's list of who's in.
                    val old = before.mapTo(HashSet()) { it.id }
                    val new = msg.members.mapTo(HashSet()) { it.id }
                    msg.members.filter { it.id !in old && it.id != me }.forEach { addChat(ChatLine("", com.opentune.i18n.Tr.f("{0} joined", it.name), system = true)) }
                    before.filter { it.id !in new && it.id != me }.forEach { addChat(ChatLine("", com.opentune.i18n.Tr.f("{0} left", it.name), system = true)) }
                }
                follow(msg, fresh = true)
            }
            is Msg.Queue -> if (from == hostKey) queueKept = msg
            is Msg.Handover -> if (from == hostKey) {
                val was = state.value?.hostName ?: com.opentune.i18n.Tr.t("The host")
                if (!msg.stays) gone += from
                if (msg.knock) {
                    knockAgain()
                    tell(com.opentune.i18n.Tr.f("{0} found this channel already open. Joining it", was))
                } else if (msg.to == me && msg.stays) promote(msg.term, com.opentune.i18n.Tr.f("{0} made you the host", was), left = false, stays = true)
                else if (msg.to == me) promote(msg.term, com.opentune.i18n.Tr.f("{0} left. You're hosting now", was), left = true)
                else {
                    val name = last?.members?.firstOrNull { it.id == msg.to }?.name ?: com.opentune.i18n.Tr.t("Someone")
                    followHost(msg.to, name, Claim(msg.term, 0, 0, msg.to))
                    tell(com.opentune.i18n.Tr.f("{0} is hosting now", name))
                }
            }
            // Only someone still here can be in line for the room.
            Msg.Bye -> gone += from
            // Not let in yet, and the room is over: it's free to open again in a moment.
            Msg.End -> if (hostKey == null) { lifeAt = 0; knockingSince = now } else if (from == hostKey) {
                update { it.copy(phase = Phase.Ended, endedReason = com.opentune.i18n.Tr.f("{0} ended the room", it.hostName ?: com.opentune.i18n.Tr.t("The host"))) }
                stop(saying = false)
            }
            is Msg.Pong -> if (from == hostKey && msg.to == me) {
                val rtt = now - msg.c
                if (rtt in 0..10_000 && rtt <= bestRtt + 50) {
                    bestRtt = minOf(bestRtt, rtt)
                    offset = clockOffset(msg.c, msg.h, now)
                    quietUntil = 0
                }
            }
            is Msg.Chat -> addChat(ChatLine(nameOf(from), msg.text.take(300), fromId = from))
            is Msg.Voice -> voiceIn(from, msg)
            else -> Unit
        }
    }

    /** The host's member list, with this phone in it even before the host has heard it arrive. */
    private fun withMe(members: List<Member>) =
        if (members.any { it.id == me }) members else members + Member(me, myName)

    /**
     * Brings this phone in line with the host's [s]: the same song, playing
     * or not, and the same spot. Run on each state and every [SYNC_TICK_MS].
     * Only what the host does is followed: this phone streams the song itself,
     * untouched. A gap over [DRIFT_MS] is a seek, aimed [seekLead] ahead so it
     * lands in step; a smaller one is left.
     */
    private fun follow(s: Msg.State, fresh: Boolean) {
        val p = player
        if (!p.connected.value) return
        val now = System.currentTimeMillis()
        if (now < quietUntil) return
        if (now < localUntil) {
            // Our own button got here first; wait for the host to agree.
            if (agrees(s, now)) localUntil = 0 else return
        }
        val track = s.track
        if (track == null) {
            if (s.private && p.playWhenReady.value && !holding) p.pause()
            return
        }
        val target = targetPosition(s, now, offset)
        val current = p.currentSong.value?.videoId
        if (current != track.id) {
            if (!fresh && now < settleUntil) return
            if (justAhead(s, track, current, target)) return
            track.station?.let(Radio::played)
            s.next.forEach { t -> t.station?.let(Radio::played) }
            val start = if (s.playing) target + seekLead else target
            val index = p.queue.value.indexOfFirst { it.videoId == track.id }
            if (index >= 0) p.seekToItem(index, start)
            else p.playAll(listOf(track.toSong()) + s.next.map { it.toSong() }, 0, false, "Listening together", start)
            settleUntil = now + SETTLE_MS
            measureSeek = s.playing
            if (!s.playing || holding || CallHold.pausing) p.pause() else p.play()
            return
        }
        // Same song: keep what comes next the same, so the next song starts in step too.
        val after = p.upNext.value.mapNotNull { p.queue.value.getOrNull(it)?.videoId }
        if (fresh && after.take(s.next.size) != s.next.map { it.id }) p.replaceUpcoming(s.next.map { it.toSong() })
        if (holding) return
        if (s.playing) {
            // Paused for a phone call: the room is caught up with once it ends.
            if (CallHold.pausing) return
            if (!p.playWhenReady.value) p.play()
            if (p.isBuffering.value || now < settleUntil) return
            val drift = p.currentPositionMs() - target
            if (measureSeek) {
                // Where the last seek landed says how much lead the next one needs.
                measureSeek = false
                seekLead = (seekLead - drift).coerceIn(0L, 3_000L)
            }
            if (kotlin.math.abs(drift) > DRIFT_MS) {
                p.seekTo(target + seekLead)
                settleUntil = now + SETTLE_MS
                measureSeek = true
            }
        } else {
            if (p.playWhenReady.value) p.pause()
            // Paused, a seek can't be heard, so line up exactly.
            if (kotlin.math.abs(p.currentPositionMs() - s.pos) > 100) p.seekTo(s.pos)
        }
    }

    /**
     * Whether this phone finished the host's song a moment before the host and is already
     * into the next: it's waited for there, not taken back to the last second of the old one.
     */
    private fun justAhead(s: Msg.State, track: Track, current: String?, target: Long): Boolean {
        if (!s.playing || current == null || current != s.next.firstOrNull()?.id) return false
        val length = track.toSong().durationMillis()
        return length > 0 && target >= length - ENDING_MS && player.currentPositionMs() < 2 * DRIFT_MS
    }

    /** Whether the host's [s] has caught up with what this phone is doing after a button press here. */
    private fun agrees(s: Msg.State, now: Long): Boolean {
        val p = player
        return s.track?.id == p.currentSong.value?.videoId &&
            s.playing == p.playWhenReady.value &&
            kotlin.math.abs(targetPosition(s, now, offset) - p.currentPositionMs()) < 1_500
    }

    fun intercept(control: Control): Boolean {
        if (hosting) return false
        val r = state.value ?: return false
        if (r.phase != Phase.Live) return false
        if (r.canControl) {
            // Done here at once, so the button answers like it does alone,
            // and asked of the host, who does it for everyone.
            val p = player
            val ask = when (control) {
                Control.PlayPause -> if (p.playWhenReady.value) { p.pause(); Msg.Ask("pause") } else { p.play(); Msg.Ask("play") }
                Control.Next -> { p.skipNext(); Msg.Ask("next") }
                Control.Previous -> { p.skipPrevious(); Msg.Ask("prev") }
                is Control.Seek -> { p.seekTo(control.positionMs); Msg.Ask("seek", control.positionMs) }
            }
            localUntil = System.currentTimeMillis() + LOCAL_MS
            send(ask)
            return true
        }
        when (control) {
            Control.PlayPause -> {
                // Without control, play/pause is just for you; the room plays on.
                holding = !holding
                update { it.copy(holding = holding) }
                checkIn() // it changes who has the room next
                if (holding) {
                    player.pause()
                    notice("Paused for you. The room keeps playing.")
                } else {
                    settleUntil = 0
                    last?.let { follow(it, fresh = true) }
                }
            }
            else -> notice(com.opentune.i18n.Tr.f("Only {0} can change the song", r.hostName ?: com.opentune.i18n.Tr.t("the host")))
        }
        return true
    }

    /**
     * A song picked on this phone. A guest's goes into the room's queue, or,
     * with [now] and the host letting guests control playback, starts for
     * everyone.
     */
    fun suggest(song: Song, now: Boolean = false): Boolean {
        val t = Track.of(song)
        if (t == null) {
            notice("Songs from your phone can't be shared to the room")
            return true
        }
        if (hosting) {
            added(t, myName)
            player.addToQueue(song)
            addChat(ChatLine("", com.opentune.i18n.Tr.f("{0} added {1}", myName, t.title), system = true))
            return true
        }
        val r = state.value ?: return false
        if (r.phase != Phase.Live) return false
        if (!r.adds && !r.canControl) {
            notice(com.opentune.i18n.Tr.f("Only {0} can add songs", r.hostName ?: com.opentune.i18n.Tr.t("the host")))
            return true
        }
        when {
            now && r.canControl -> {
                send(Msg.Ask("now", track = t))
                notice(com.opentune.i18n.Tr.f("Playing \"{0}\" for everyone", song.title))
            }
            now -> {
                send(Msg.Ask("add", track = t))
                notice(com.opentune.i18n.Tr.f("Added \"{0}\" to the queue. {1} hasn't let guests control playback", song.title, r.hostName ?: com.opentune.i18n.Tr.t("The host")))
            }
            else -> {
                send(Msg.Ask("add", track = t))
                notice(com.opentune.i18n.Tr.f("Sent \"{0}\" to the room", song.title))
            }
        }
        return true
    }

    fun say(text: String) {
        val t = text.trim().take(300)
        if (t.isEmpty()) return
        if (roomKey == null) { notice("You can chat once you're let in"); return }
        send(Msg.Chat(t))
        addChat(ChatLine(myName, t, mine = true, fromId = me))
    }

    private fun nameOf(id: String): String =
        if (hosting) members[id]?.name ?: "Someone" else state.value?.members?.firstOrNull { it.id == id }?.name ?: "Someone"

    // ---------------- voice ----------------

    /** A clip coming in, piece by piece; pieces can arrive out of order. */
    private class Incoming(val live: Boolean) {
        var cfg: ByteArray? = null
        val parts = java.util.TreeMap<Int, List<ByteArray>>()
        var lastSeq: Int? = null
        var ms = 0L
        /** For talk: the next piece to hand on to be heard. */
        var played = 0
        val complete get() = lastSeq != null && parts.size == lastSeq!! + 1
        /** For talk: all of it handed on, less any piece that never came. */
        val over get() = lastSeq != null && played > lastSeq!!
        fun frames() = parts.values.flatten()
    }

    private val incoming = mutableMapOf<String, Incoming>()

    /** Each talker's codec setup: the same for all they say, so talk whose first piece is lost is still heard. */
    private val talkSetup = mutableMapOf<String, ByteArray>()

    /** Whether [id] may talk live: the room's calls are on, and the host hasn't muted them. */
    private fun mayTalk(id: String): Boolean {
        val r = state.value ?: return false
        return r.calls && r.members.none { it.id == id && it.silenced }
    }

    /** Hands on what's here of talk [clipId], in order, up to a piece still missing. */
    private fun hearTalk(clipId: String, from: String, c: Incoming) {
        val cfg = c.cfg ?: talkSetup[from] ?: return
        while (true) {
            val part = c.parts[c.played] ?: break
            talkSink.talk(clipId, from, cfg, part, c.lastSeq == c.played)
            c.played++
        }
        if (c.over) {
            incoming.remove(clipId)
            talking(from, false)
            return
        }
        if (c.parts.isEmpty() || c.parts.lastKey() < c.played) return
        // Later pieces are here and this one isn't. One lost used to silence the rest of the sentence.
        val missing = c.played
        main.launch {
            delay(TALK_GAP_MS)
            if (incoming[clipId] !== c || c.played != missing) return@launch
            c.played = c.parts.higherKey(missing) ?: return@launch
            hearTalk(clipId, from, c)
        }
    }

    private fun voiceIn(from: String, v: Msg.Voice) {
        if (v.live && !mayTalk(from)) return
        val frames = runCatching { VoiceFrames.unpack(java.util.Base64.getDecoder().decode(v.data)) }.getOrNull() ?: return
        val clipId = "$from/${v.id}"
        if (incoming.size > 32) incoming.keys.take(incoming.size - 32).forEach(incoming::remove)
        val c = incoming.getOrPut(clipId) { Incoming(v.live) }
        if (v.seq in c.parts || c.live && v.seq < c.played) return
        v.cfg?.let { c.cfg = runCatching { java.util.Base64.getDecoder().decode(it) }.getOrNull() }
        c.parts[v.seq] = frames
        if (v.last) c.lastSeq = v.seq
        c.ms = maxOf(c.ms, v.ms)
        if (c.live) {
            // Talk is only heard, as it comes and in order; it doesn't stay in the chat.
            c.cfg?.let { talkSetup[from] = it }
            talking(from, true)
            hearTalk(clipId, from, c)
        } else if (c.complete) {
            showClip(clipId, nameOf(from), from, c.cfg, c.frames(), c.ms, complete = true, live = false, mine = false)
        }
    }

    private val talkSeen = mutableMapOf<String, Long>()

    /** Who's talking now, by member id, for the room screen; a talker gone quiet for a few seconds has stopped. */
    private fun talking(from: String, on: Boolean) {
        if (on) {
            val at = System.currentTimeMillis()
            talkSeen[from] = at
            update { if (from in it.talking) it else it.copy(talking = it.talking + from) }
            main.launch {
                delay(TALK_QUIET_MS)
                if (talkSeen[from] == at) talking(from, false)
            }
        } else {
            talkSeen.remove(from)
            update { it.copy(talking = it.talking - from) }
        }
    }

    private fun showClip(id: String, name: String, from: String, cfg: ByteArray?, frames: List<ByteArray>, ms: Long, complete: Boolean, live: Boolean, mine: Boolean) {
        val clip = Together.VoiceClip(id, cfg, frames, ms, complete, live)
        update { r ->
            val i = r.chat.indexOfFirst { it.voice?.id == id }
            val line = ChatLine(name, "", mine = mine, fromId = from, voice = clip)
            r.copy(chat = if (i >= 0) r.chat.toMutableList().also { it[i] = line.copy(at = r.chat[i].at) } else (r.chat + line).takeLast(MAX_CHAT))
        }
    }

    /**
     * Sends a piece of this phone's voice clip [id]: [frames] in order,
     * [cfg] with the first piece. Shows in this phone's chat as well.
     */
    fun sendVoice(id: String, seq: Int, cfg: ByteArray?, frames: List<ByteArray>, ms: Long, last: Boolean, live: Boolean, allFrames: List<ByteArray>, allCfg: ByteArray?) {
        if (roomKey == null || live && !mayTalk(me)) return
        send(Msg.Voice(id, seq, java.util.Base64.getEncoder().encodeToString(VoiceFrames.pack(frames)), last, live,
            cfg?.let { java.util.Base64.getEncoder().encodeToString(it) }, ms))
        // Only a voice note shows in the chat; talk is heard live and gone.
        if (!live && last) showClip("$me/$id", myName, me, allCfg, allFrames, ms, complete = true, live = false, mine = true)
    }
}
