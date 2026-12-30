package com.opentune.data.together

import android.content.Context
import androidx.core.content.edit
import com.opentune.data.model.Song
import com.opentune.playback.PlayerConnection
import com.opentune.playback.dsp.PrecisionAudioSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Listening together: one phone hosts a room and the others play what it
 * plays, in step. Rooms run over public Nostr relays. Each message is
 * encrypted with a key that comes from the room code, signed with a key
 * made fresh for the session, and sent as an ephemeral event, which relays
 * pass to whoever is listening and don't keep.
 *
 * Every phone fetches its own audio; only "what, where, playing or not"
 * travels. Guests follow the host's state, correcting when they drift more
 * than a second, and can add songs to the host's queue. When the host lets
 * them, they can also play, pause, seek and skip for everyone.
 *
 * The room lasts as long as someone is in it: when the host leaves or can't be
 * reached, whoever has been in it longest hosts from there (see [RoomSession]).
 */
object Together {
    const val KIND = 21420
    val RELAYS = listOf(
        "wss://relay.primal.net",
        "wss://relay.snort.social",
        "wss://relay.damus.io",
        "wss://nos.lol",
        "wss://nostr.mom",
        "wss://relay.nostr.net",
        "wss://nostr-pub.wellorder.net",
        "wss://offchain.pub",
    )

    enum class Phase { Connecting, FindingHost, Waiting, Live, LostHost, Ended }

    data class ChatLine(
        val name: String,
        val text: String,
        val mine: Boolean = false,
        val system: Boolean = false,
        val at: Long = System.currentTimeMillis(),
        val fromId: String? = null,
        /** A voice note or a piece of talk, instead of text. */
        val voice: VoiceClip? = null,
    )

    /** A voice clip as it arrives: AAC frames with the codec's setup, see [VoiceFrames]. */
    class VoiceClip(val id: String, val cfg: ByteArray?, val frames: List<ByteArray>, val ms: Long, val complete: Boolean, val live: Boolean)

    data class Room(
        val code: RoomCode,
        val hosting: Boolean,
        val myName: String,
        val phase: Phase = Phase.Connecting,
        val relays: Int = 0,
        val members: List<Member> = emptyList(),
        val hostName: String? = null,
        val open: Boolean = false,
        /** Guests may add songs to the queue. */
        val adds: Boolean = true,
        /** The room can be talked in (see [Msg.State.calls]). */
        val calls: Boolean = true,
        val chat: List<ChatLine> = emptyList(),
        val track: Track? = null,
        /** The next songs in the room's queue, in order, with who added each (see [Track.by]). */
        val queue: List<Track> = emptyList(),
        val hostPrivate: Boolean = false,
        /** A guest who paused for themselves; the room plays on without them. */
        val holding: Boolean = false,
        val endedReason: String? = null,
        /** This phone's id in [members]. */
        val myId: String? = null,
        /** For the host: people who knocked, waiting to be let in or turned away. */
        val requests: List<Member> = emptyList(),
        /** For the host: knocking needs approval; off lets anyone with the code straight in. */
        val askToJoin: Boolean = true,
        /** Member ids of the people talking right now (others; this phone's own talk is [Together.speaking]). */
        val talking: List<String> = emptyList(),
        /** The channel's name, "" when only its code is known, or null for a room that isn't a channel. */
        val channel: String? = null,
    ) {
        val following get() = !hosting && phase == Phase.Live
        /** The host muted this phone in the call. */
        val silenced get() = members.any { it.id == myId && it.silenced }
        /** This phone may play, pause and skip for everyone: its own room, everyone may, or the host let it. */
        val canControl get() = hosting || open || members.any { it.id == myId && it.control }
    }

    /** A playback control pressed on a guest's phone. */
    sealed interface Control {
        data object PlayPause : Control
        data object Next : Control
        data object Previous : Control
        data class Seek(val positionMs: Long) : Control
    }

    private val _room = MutableStateFlow<Room?>(null)
    val room: StateFlow<Room?> = _room.asStateFlow()

    /** Short messages for the UI to show, like "Only the host can skip". */
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    private val main by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    private var player: RoomPlayer? = null
    private var session: RoomSession? = null
    private var prefs: android.content.SharedPreferences? = null

    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        prefs = context.getSharedPreferences("together", Context.MODE_PRIVATE)
        Channels.init(context)
        _picksPlayNow.value = prefs?.getBoolean("picks_play_now", false) ?: false
        _talkMuted.value = prefs?.getBoolean("talk_muted", false) ?: false
    }

    /** Whether people who knock wait for approval in rooms this phone hosts. */
    val askToJoin: Boolean
        get() = prefs?.getBoolean("ask_to_join", true) ?: true

    fun approve(id: String) = session?.approve(id)
    fun reject(id: String) = session?.reject(id)
    fun remove(id: String) = session?.remove(id)
    fun setAskToJoin(on: Boolean) {
        // A channel goes by whether it has a passphrase, and hands the choice on with the room.
        if (_room.value?.channel == null) prefs?.edit { putBoolean("ask_to_join", on) }
        session?.setAskToJoin(on)
    }

    // ---- voice ----

    private val voicePlayer by lazy { appContext?.let { VoicePlayer(it).apply { onPlaying = { id -> _playingClip.value = id } } } }
    private val _playingClip = MutableStateFlow<String?>(null)
    /** The voice clip being heard now, by its chat id. */
    val playingClip: StateFlow<String?> = _playingClip.asStateFlow()

    private val _talkMuted = MutableStateFlow(false)
    /** Talk from others isn't played as it arrives (it still shows in the chat). */
    val talkMuted: StateFlow<Boolean> = _talkMuted.asStateFlow()

    fun setTalkMuted(on: Boolean) {
        _talkMuted.value = on
        prefs?.edit { putBoolean("talk_muted", on) }
        if (on) voicePlayer?.stop()
    }

    private val _recording = MutableStateFlow<Boolean?>(null)
    /** Recording now: true for talk, false for a voice note, null when not. */
    val recording: StateFlow<Boolean?> = _recording.asStateFlow()
    private var recorder: VoiceRecorder? = null

    /**
     * Starts recording: [live] talk, heard by everyone as it's said, or a
     * voice note sent when it's done. The caller has the microphone permission.
     */
    fun startVoice(live: Boolean): Boolean {
        val s = session ?: return false
        val context = appContext ?: return false
        if (recorder?.isRecording == true) return false
        if (live && !mayTalk()) return false
        val id = java.util.UUID.randomUUID().toString().take(12)
        var seq = 0
        val all = mutableListOf<ByteArray>()
        var cfg: ByteArray? = null
        val r = VoiceRecorder(context, if (live) 30_000 else 60_000, duck = !live, live = live) { pieceCfg, frames, ms, last ->
            main.launch {
                if (pieceCfg != null) cfg = pieceCfg
                // Talk is heard and gone; only a note keeps every frame, to show in the chat.
                if (!live) all += frames
                s.sendVoice(id, seq++, pieceCfg, frames, ms, last, live, all.toList(), cfg)
                if (last) { _recording.value = null; if (live) _speaking.value = false }
            }
        }
        if (!r.start()) { notice("Couldn't use the microphone"); return false }
        recorder = r
        _recording.value = live
        if (live) _speaking.value = true
        return true
    }

    fun stopVoice() {
        if (_inCall.value) return
        recorder?.stop()
        recorder = null
    }

    // ---- call: an open mic that sends only while you speak ----

    private val _inCall = MutableStateFlow(false)
    /** This phone is in the room's call: its mic is open and speech goes out as it's said. */
    val inCall: StateFlow<Boolean> = _inCall.asStateFlow()

    private val _callMuted = MutableStateFlow(false)
    val callMuted: StateFlow<Boolean> = _callMuted.asStateFlow()

    private val _speaking = MutableStateFlow(false)
    /** This phone's own voice is going out right now (talk held, or speech in a call). */
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    /** Whether this phone may talk now, saying why not. */
    private fun mayTalk(): Boolean {
        val r = _room.value ?: return false
        val host = r.hostName ?: com.opentune.i18n.Tr.t("The host")
        when {
            !r.calls -> notice(com.opentune.i18n.Tr.f("{0} turned the call off", host))
            r.silenced -> notice(com.opentune.i18n.Tr.f("{0} muted you", host))
            else -> return true
        }
        return false
    }

    /** Sends the microphone or not, and tells the room which, from the listener's own mute and the host's. */
    private fun applyMute() {
        val muted = _callMuted.value || _room.value?.silenced == true
        if (_inCall.value) recorder?.muted = muted
        session?.setCall(if (!_inCall.value) Member.NO_CALL else if (muted) Member.CALL_MUTED else Member.IN_CALL)
    }

    /** Follows what the host allows, and the room's end, for as long as the room lasts. */
    private suspend fun followRules() {
        var silenced = false
        _room.collect { r ->
            r ?: return@collect
            if (r.phase == Phase.Ended) { endCall(); stopVoice() }
            if (!r.calls) {
                if (_inCall.value) { endCall(); notice(com.opentune.i18n.Tr.f("{0} turned the call off", r.hostName ?: com.opentune.i18n.Tr.t("The host"))) }
                else if (_recording.value == true) stopVoice()
            }
            if (r.silenced == silenced) return@collect
            silenced = r.silenced
            if (silenced && _recording.value == true) stopVoice()
            applyMute()
            if (!r.hosting) notice(com.opentune.i18n.Tr.f(if (silenced) "{0} muted you" else "{0} lets you talk again", r.hostName ?: com.opentune.i18n.Tr.t("The host")))
        }
    }

    private var dimmer: Job? = null

    /**
     * Turns the music down while someone talks, this phone or anyone heard on it, and back up
     * once it's quiet: never paused. It waits [DIM_HOLD_MS] before coming back, so it doesn't
     * go up and down between sentences.
     */
    private suspend fun dimUnderTalk() =
        combine(_room.map { it?.talking?.isNotEmpty() == true }, _speaking, _talkMuted) { others, me, muted -> me || others && !muted }
            .distinctUntilChanged()
            .collectLatest { talk ->
                val from = PrecisionAudioSink.talkGain
                val to = if (talk) TALK_GAIN else 1f
                if (from == to) return@collectLatest
                if (!talk) delay(DIM_HOLD_MS)
                val steps = ((if (talk) DIM_DOWN_MS else DIM_UP_MS) / DIM_STEP_MS).toInt()
                for (i in 1..steps) {
                    PrecisionAudioSink.talkGain = if (i == steps) to else from + (to - from) * i / steps
                    delay(DIM_STEP_MS)
                }
            }

    /** The music's level under talk: about 10 dB down, still there but well under a voice. */
    private const val TALK_GAIN = 0.3f
    private const val DIM_HOLD_MS = 1_000L
    private const val DIM_DOWN_MS = 200L
    private const val DIM_UP_MS = 700L
    private const val DIM_STEP_MS = 20L

    /**
     * Joins the call. Each stretch of speech goes out as live talk, so
     * everyone with Hear talk on hears it as it's said; silence sends
     * nothing. The caller has the microphone permission.
     */
    fun startCall(): Boolean {
        val s = session ?: return false
        val context = appContext ?: return false
        if (recorder?.isRecording == true) return false
        // Muted by the host, they can be in it, but not heard.
        if (_room.value?.calls != true) return mayTalk()
        var id = newClipId()
        var seq = 0
        _callMuted.value = false
        val r = VoiceRecorder(
            context, maxMs = 6L * 60 * 60 * 1000, gate = true, duck = false, live = true,
            // The microphone went (another app took it): not left showing a call nobody hears.
            onEnd = { main.launch { if (_inCall.value && recorder?.isRecording != true) { endCall(); notice("The microphone was taken, so you left the call") } } },
            onSpeaking = { on -> main.launch { _speaking.value = on } },
        ) { cfg, frames, ms, last ->
            val clip = id
            val n = seq++
            if (last) { id = newClipId(); seq = 0 }
            main.launch { s.sendVoice(clip, n, cfg, frames, ms, last, live = true, allFrames = emptyList(), allCfg = null) }
        }
        if (!r.start()) { notice("Couldn't use the microphone"); return false }
        recorder = r
        _inCall.value = true
        applyMute()
        return true
    }

    fun setCallMuted(on: Boolean) {
        _callMuted.value = on
        applyMute()
    }

    fun endCall() {
        if (!_inCall.value) return
        _inCall.value = false
        _speaking.value = false
        applyMute()
        recorder?.stop()
        recorder = null
    }

    private fun newClipId() = java.util.UUID.randomUUID().toString().take(12)

    /** Plays a clip from the chat, or stops it if it's the one playing. */
    fun playClip(clip: VoiceClip) {
        val cfg = clip.cfg ?: return
        voicePlayer?.play(clip.id, cfg, clip.frames)
    }

    private val _picksPlayNow = MutableStateFlow(false)
    /** As a guest, a song picked starts for everyone (when the host allows it) rather than joining the queue. */
    val picksPlayNow: StateFlow<Boolean> = _picksPlayNow.asStateFlow()

    fun setPicksPlayNow(on: Boolean) {
        _picksPlayNow.value = on
        prefs?.edit { putBoolean("picks_play_now", on) }
    }

    fun attach(connection: PlayerConnection) {
        player = ConnectionPlayer(connection)
    }

    /** Leaves any room and lets go of the player, when the screen that owns it goes away. */
    fun detach() {
        leave()
        player = null
    }

    /** The name last used in a room, to fill in next time. */
    var savedName: String
        get() = prefs?.getString("name", null).orEmpty()
        private set(value) { prefs?.edit { putString("name", value) } }

    fun create(name: String): RoomCode {
        leave()
        // One in a thousand would pass for a channel's.
        val code = generateSequence { RoomCode.generate() }.first { !Channels.isChannel(it) }
        start(code, name, hosting = true)
        return code
    }

    /**
     * Joins a room by its code. A channel's code opens the channel when
     * there's no one in it; [channel] is its name and [locked] whether it has
     * a passphrase, where they're known.
     */
    fun join(code: RoomCode, name: String, channel: String? = null, locked: Boolean? = null) {
        if (session?.code == code && _room.value?.phase != Phase.Ended) return
        leave()
        val title = if (Channels.isChannel(code)) channel?.let(Channels::tidy) ?: Channels.of(code)?.name.orEmpty() else null
        start(code, name, hosting = false, channel = title, locked = locked)
    }

    /** Remembers the channel once in it, so one that never answered isn't kept. */
    private var visit: Job? = null
    private var rules: Job? = null

    private fun start(code: RoomCode, name: String, hosting: Boolean, channel: String? = null, locked: Boolean? = null) {
        val clean = name.trim().take(30).ifBlank { "Someone" }
        savedName = clean
        _room.value = Room(code, hosting, clean, channel = channel)
        if (channel != null) visit = main.launch {
            val r = _room.first { it?.code == code && it.phase == Phase.Live } ?: return@launch
            Channels.visited(code, r.channel.orEmpty(), locked)
        }
        val p = player ?: return
        // A passphrase already keeps strangers out; a name alone doesn't.
        val ask = if (channel == null) askToJoin else !(locked ?: Channels.of(code)?.locked ?: false)
        val filter = buildJsonObject {
            put("kinds", JsonArray(listOf(JsonPrimitive(KIND))))
            put("#t", JsonArray(listOf(JsonPrimitive(code.tag))))
            put("since", System.currentTimeMillis() / 1000 - 10)
        }
        val talk = TalkSink { id, from, cfg, frames, done -> if (!_talkMuted.value) voicePlayer?.talk(id, from, cfg, frames, done) }
        session = RoomSession(code, clean, hosting, p, RelayPool(RELAYS, filter), _room, ::notice, main, ask, talk,
            onQueue = { q -> _room.update { r -> if (r?.code == code) r.copy(queue = q) else r } },
            channel = channel, onChannel = { n ->
                _room.update { r -> if (r?.code == code) r.copy(channel = n) else r }
                if (_room.value?.phase == Phase.Live) Channels.visited(code, n)
            }).also { it.start() }
        rules = main.launch { followRules() }
        if (dimmer == null) dimmer = main.launch { dimUnderTalk() }
    }

    /** Leaves the room. A room this phone hosts goes on with someone else hosting, if there's anyone. */
    fun leave() = stop(end = false)

    /** Ends the room this phone hosts, for everyone in it. */
    fun endRoom() = stop(end = true)

    private fun stop(end: Boolean) {
        visit?.cancel()
        visit = null
        rules?.cancel()
        rules = null
        endCall()
        stopVoice()
        voicePlayer?.stop()
        session?.stop(saying = true, end = end)
        session = null
        _room.value = null
    }

    fun setOpen(open: Boolean) = session?.setOpen(open)

    // For the host (see [RoomSession]).
    fun setAdds(on: Boolean) = session?.setAdds(on)
    fun setCalls(on: Boolean) = session?.setCalls(on)
    fun setSilenced(id: String, on: Boolean) = session?.setSilenced(id, on)
    fun setControl(id: String, on: Boolean) = session?.setControl(id, on)
    fun makeHost(id: String) = session?.makeHost(id)
    fun removeFromQueue(track: String) = session?.removeFromQueue(track)
    fun playFromQueue(track: String) = session?.playFromQueue(track)

    fun say(text: String) = session?.say(text)

    /**
     * Adds [song] to the room's queue: straight in for the host, as a request
     * for a guest; or, for a guest who chose [picksPlayNow], plays it for everyone.
     */
    fun suggest(song: Song): Boolean = session?.suggest(song, now = _picksPlayNow.value) ?: false

    /**
     * For a guest following a room, sends [control] to the host instead of
     * acting on it here. True when the room took it, so the caller does
     * nothing locally.
     */
    fun intercept(control: Control): Boolean = session?.intercept(control) ?: false

    private fun notice(text: String) {
        _notices.tryEmit(text)
    }


}
