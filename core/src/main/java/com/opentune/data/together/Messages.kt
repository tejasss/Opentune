package com.opentune.data.together

import com.opentune.data.isYouTubeId
import com.opentune.data.model.Song
import com.opentune.data.radio.Radio
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A song as a room passes it around: enough for another phone to play it. */
@Serializable
data class Track(
    val id: String,
    val title: String,
    val artist: String,
    val thumb: String? = null,
    val length: String? = null,
    val album: String? = null,
    /** For a radio station, the station itself, since its stream isn't looked up by id. */
    val station: Radio.Station? = null,
    /** Who put it in the room's queue, by name; null for a song that came with the host's own queue. */
    val by: String? = null,
) {
    fun toSong() = Song(videoId = id, title = title, artist = artist, thumbnailUrl = thumb, durationText = length, albumName = album)

    companion object {
        /** The track for [song], or null for one only this phone can play (its own files, a private server). */
        fun of(song: Song): Track? = when {
            isYouTubeId(song.videoId) -> Track(song.videoId, song.title, song.artist, song.thumbnailUrl, song.durationText, song.albumName)
            Radio.isRadio(song.videoId) -> Radio.station(song.videoId)?.let { Track(song.videoId, song.title, song.artist, song.thumbnailUrl, station = it) }
            else -> null
        }
    }
}

@Serializable
data class Member(
    val id: String,
    val name: String,
    val host: Boolean = false,
    /** Whether this phone can take the room over: [CANT_HOST], [HOST_LAST] or [CAN_HOST]. */
    val heir: Int = CANT_HOST,
    /** The host lets this one control playback, whether or not everyone may (see [Msg.State.open]). */
    val control: Boolean = false,
    /** Whether they're in the room's call: [NO_CALL], [IN_CALL] or [CALL_MUTED]. */
    val call: Int = NO_CALL,
    /** The host muted this one: nothing they say live is sent, or played by anyone. */
    val silenced: Boolean = false,
) {
    companion object {
        const val NO_CALL = 0
        const val IN_CALL = 1
        /** In the call with their microphone muted. */
        const val CALL_MUTED = 2

        /** An app from before rooms were handed over; it wouldn't know what to do. */
        const val CANT_HOST = 0
        /** Paused for themselves, so the room would go quiet: only when there's no one else. */
        const val HOST_LAST = 1
        const val CAN_HOST = 2
    }
}

/** Everything said in a room. Sent encrypted; relays never see these. */
@Serializable
sealed interface Msg {
    /** A guest arriving, and asking for the room's state. */
    @Serializable @SerialName("hello") data class Hello(val name: String, val heir: Int = Member.CANT_HOST) : Msg

    /** A guest still here. */
    @Serializable @SerialName("here") data class Here(val name: String, val heir: Int = Member.CANT_HOST, val call: Int = Member.NO_CALL) : Msg

    @Serializable @SerialName("bye") data object Bye : Msg

    /** The host's playback, sent on every change and every few seconds. */
    @Serializable @SerialName("state")
    data class State(
        val seq: Long,
        val host: String,
        val track: Track? = null,
        /** The host is playing something guests can't (a file on their phone). */
        val private: Boolean = false,
        val playing: Boolean = false,
        /** Position in ms at host time [at]. */
        val pos: Long = 0,
        val at: Long = 0,
        val next: List<Track> = emptyList(),
        val members: List<Member> = emptyList(),
        /** Guests may control playback, not only add songs. */
        val open: Boolean = false,
        /** Guests may add songs to the queue. */
        val adds: Boolean = true,
        /** The room can be talked in: the call, and holding to talk. Voice notes are chat, and always can be sent. */
        val calls: Boolean = true,
        /** Goes up each time the room changes hands; with two hosts, the higher one is the room's (see [outranks]). */
        val term: Int = 0,
        /** The host's place in line when it took over, which settles two taking over at once. */
        val rank: Int = 0,
        /** When the host took the room, by its own clock. */
        val since: Long = 0,
        /** The channel's name, when the room is one (see [Channels]). */
        val channel: String? = null,
        /** Knocking needs approval, so whoever takes over keeps it that way. */
        val ask: Boolean = true,
    ) : Msg

    /**
     * More of the room's queue than [State.next] has room for: up to
     * [QUEUE_MAX] songs following the one with id [after]. Everyone keeps it,
     * so the queue outlives the host.
     */
    @Serializable @SerialName("queue") data class Queue(val after: String? = null, val items: List<Track> = emptyList()) : Msg

    /**
     * The host leaving, or giving way to another host: [to] has the room from
     * now on. With [knock], [to]'s room has a key of its own, to knock for.
     * With [stays], the host only gave the room to [to] and is a guest from now on.
     */
    @Serializable @SerialName("handover") data class Handover(val to: String, val term: Int, val knock: Boolean = false, val stays: Boolean = false) : Msg

    /** The host closed the room. */
    @Serializable @SerialName("end") data object End : Msg

    /** Clock check: [c] is the asker's clock. */
    @Serializable @SerialName("ping") data class Ping(val c: Long) : Msg

    /** The host's answer: [h] is the host's clock when it answered. */
    @Serializable @SerialName("pong") data class Pong(val c: Long, val h: Long, val to: String) : Msg

    /** A guest asking the host to do something: play, pause, seek, next, previous or add. */
    @Serializable @SerialName("ask") data class Ask(val action: String, val pos: Long = 0, val track: Track? = null) : Msg

    @Serializable @SerialName("chat") data class Chat(val text: String) : Msg

    // ---- The lobby: sealed with the room code, so anyone with the code can knock. ----

    /** The host telling a guest who knocked to wait to be let in. */
    @Serializable @SerialName("pending") data class Pending(val to: String, val host: String) : Msg

    /** The host letting [to] in: the room key, sealed for [to] alone (see [RoomKey.wrapFor]). */
    @Serializable @SerialName("admit") data class Admit(val to: String, val key: String, val epoch: Int, val host: String) : Msg

    /** The host turning [to] away, or, with [removed], putting them out of the room. */
    @Serializable @SerialName("deny") data class Deny(val to: String, val removed: Boolean = false, val host: String = "") : Msg

    /**
     * Someone hosting this room, said now and then. Two rooms can start
     * under one code, each with its own key and so deaf to the other; this
     * is how their hosts find out. Anyone with the code can say it, so
     * it's believed only by a host with little to lose (see [RoomSession]).
     */
    @Serializable @SerialName("hosting") data class Hosting(val host: String, val term: Int = 0, val rank: Int = 0, val since: Long = 0) : Msg

    // ---- In the room, sealed with the room key. ----

    /**
     * Part of a voice clip: [data] is AAC frames (see [VoiceFrames]), about a
     * second's worth, numbered from 0 by [seq]. The first carries the codec's
     * setup in [cfg]. A [live] clip is talk, played as it arrives; otherwise
     * it's a voice note, shown in the chat once [last] is in.
     */
    @Serializable @SerialName("voice")
    data class Voice(
        val id: String,
        val seq: Int,
        val data: String,
        val last: Boolean = false,
        val live: Boolean = false,
        val cfg: String? = null,
        /** Length of the clip so far, in ms. */
        val ms: Long = 0,
    ) : Msg

    companion object {
        /** Whether [m] travels in the lobby, under the room code, rather than under the room key. */
        fun inLobby(m: Msg) = m is Hello || m is Bye || m is Pending || m is Admit || m is Deny || m is End || m is Hosting
        val json = Json { classDiscriminator = "t"; ignoreUnknownKeys = true; encodeDefaults = false }
        fun encode(m: Msg) = json.encodeToString(serializer(), m)
        fun decode(s: String): Msg? = runCatching { json.decodeFromString(serializer(), s) }.getOrNull()
    }
}

/** The longest a channel's name can be. */
const val CHANNEL_NAME_MAX = 40
/** How many of the next songs each [Msg.State] carries, and how many a [Msg.Queue] does. */
internal const val NEXT_MAX = 10
/** Relays turn away events much over 64 KB; this many songs come to about half that. */
internal const val QUEUE_MAX = 60

/**
 * Who takes the room over from [host], first in line first: whoever has been
 * in longest (the host lists people in the order they came), with those
 * paused for themselves after everyone else.
 */
fun heirs(members: List<Member>, host: String?): List<Member> {
    val able = members.filter { !it.host && it.id != host && it.heir > Member.CANT_HOST }
    return able.filter { it.heir >= Member.CAN_HOST } + able.filter { it.heir < Member.CAN_HOST }
}

/**
 * One phone's claim to host the room. With two of them, the room is with the
 * later [term][Msg.State.term], then the one nearer the front of the line,
 * then whoever has hosted longer, then the lower id. Every phone works out
 * the same answer from the same messages.
 */
internal data class Claim(val term: Int, val rank: Int, val since: Long, val id: String) {
    infix fun outranks(other: Claim): Boolean = when {
        term != other.term -> term > other.term
        rank != other.rank -> rank < other.rank
        since != other.since -> since < other.since
        else -> id < other.id
    }
}

/**
 * The songs to follow [playing] in the room, from the host's last [state]
 * and the longer [queue] kept for this; null when [playing] isn't one of the
 * room's, so there's nothing to go by.
 */
internal fun upcomingAfter(playing: String?, state: Msg.State, queue: Msg.Queue?): List<Track>? {
    playing ?: return null
    fun List<Track>.after(id: String?) = indexOfFirst { it.id == id }.let { if (it < 0) null else drop(it + 1) }
    // The queue may be from a song or two ago; the state says which song it is now.
    val rest = if (queue == null || state.next.size < NEXT_MAX) emptyList()
    else if (queue.after == state.track?.id) queue.items
    else queue.items.after(state.track?.id) ?: queue.items
    val known = state.next.mapTo(HashSet()) { it.id }
    val all = state.next + rest.filter { it.id !in known }
    return if (playing == state.track?.id) all else all.after(playing)
}

/** How far a guest should be into the song right now, given the host's last [state] and the clock gap. */
internal fun targetPosition(state: Msg.State, localNow: Long, offsetMs: Long): Long =
    if (!state.playing) state.pos else (state.pos + (localNow + offsetMs - state.at)).coerceAtLeast(0)

/**
 * The host clock's lead over ours from one ping: it answered at [hostAt],
 * which we take to be halfway through the round trip.
 */
internal fun clockOffset(sentAt: Long, hostAt: Long, receivedAt: Long): Long = hostAt - (sentAt + (receivedAt - sentAt) / 2)
