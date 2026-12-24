package com.opentune.data.together

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A channel this phone has been in, to go back to. Its passphrase is never kept: the code it came to is enough. */
@Serializable
data class Channel(
    val code: String,
    /** "" when it was joined by its code alone, in an empty channel, where nobody could say. */
    val name: String,
    /** It was joined with a passphrase. */
    val locked: Boolean = false,
    val pinned: Boolean = false,
    /** When this phone was last in it. */
    val at: Long = 0,
) {
    val room: RoomCode? get() = RoomCode.parse(code)
    val title: String get() = name.ifBlank { room?.pretty ?: code }
}

/**
 * Channels: Listen together rooms with a name instead of a made-up code, so
 * the same people can meet in the same place again. There's still no server.
 * The name (and passphrase, if it has one) works out to a room code, the
 * same on every phone, and a channel is that room for as long as someone is
 * in it. Whoever comes to an empty one opens it (see [RoomSession]).
 *
 * A channel without a passphrase is as private as its name: someone who
 * guesses it can knock. With one, the name alone leads somewhere else, to a
 * different and empty room.
 */
object Channels {
    /** Slow on purpose: whoever guesses names or passphrases pays this for each guess. */
    private const val ITERATIONS = 200_000
    private const val SALT = "opentune/together/channel/v1"
    /** The code's last characters, which follow from the rest: they mark the code as a channel's. */
    private const val MARK = 2
    /** Unpinned channels kept in the list. */
    private const val RECENT_MAX = 12

    private val json = Json { ignoreUnknownKeys = true }
    private var prefs: SharedPreferences? = null
    private val _saved = MutableStateFlow<List<Channel>>(emptyList())
    /** Pinned channels first, then the others, the last one visited first. */
    val saved: StateFlow<List<Channel>> = _saved.asStateFlow()

    fun init(context: Context) {
        prefs = context.getSharedPreferences("together", Context.MODE_PRIVATE)
        _saved.value = prefs?.getString("channels", null)?.let { runCatching { json.decodeFromString<List<Channel>>(it) }.getOrNull() }.orEmpty()
            .filter { it.room != null }
    }

    /** [name] tidied for showing: no leading #, no stray spaces, not too long. */
    fun tidy(name: String): String = name.trim().trimStart('#').trim().replace(Regex("\\s+"), " ").take(CHANNEL_NAME_MAX).trim()

    /**
     * The room code of the channel called [name], the same for everyone who
     * types it, whatever the capitals and spaces. Capitals do count in the
     * [passphrase]. Takes a moment; not for the main thread.
     */
    fun codeFor(name: String, passphrase: String = ""): RoomCode {
        val plain = Normalizer.normalize(tidy(name), Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        require(plain.isNotEmpty()) { "A channel needs a name" }
        val secret = sha256Hex("$plain\n${Normalizer.normalize(passphrase.trim(), Normalizer.Form.NFKC)}")
        val spec = PBEKeySpec(secret.toCharArray(), SALT.toByteArray(), ITERATIONS, 256)
        val bits = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        val body = letters(bits, RoomCode.LENGTH - MARK)
        return RoomCode.parse(body + mark(body))!!
    }

    /** Whether [code] is a channel's, however it got here: typed, scanned or from a link. */
    fun isChannel(code: RoomCode): Boolean = code.raw.takeLast(MARK) == mark(code.raw.dropLast(MARK))

    private fun sha256Hex(s: String) = java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).toHex()

    private fun mark(body: String) = letters(sha256Hex("$SALT/mark/$body").hexToBytes(), MARK)

    /** The first [count] letters [bits] spell, five bits to a letter. */
    private fun letters(bits: ByteArray, count: Int) = buildString {
        for (i in 0 until count) {
            var v = 0
            for (b in i * 5 until i * 5 + 5) v = v shl 1 or (bits[b / 8].toInt() shr (7 - b % 8) and 1)
            append(RoomCode.ALPHABET[v])
        }
    }

    /** A link that opens the channel, carrying its name. Whoever has it needs no passphrase: the code is the way in. */
    fun link(code: RoomCode, name: String): String =
        code.appLink + if (name.isBlank()) "" else "?channel=" + URLEncoder.encode(tidy(name), "UTF-8")

    /** The channel's name from a [link] in [text], or null. */
    fun nameIn(text: String?): String? {
        val raw = Regex("""opentune://together/[^\s?]+\?channel=([^\s&#]+)""", RegexOption.IGNORE_CASE).find(text ?: return null)?.groupValues?.get(1) ?: return null
        return runCatching { tidy(URLDecoder.decode(raw, "UTF-8")) }.getOrNull()?.ifBlank { null }
    }

    fun of(code: RoomCode): Channel? = _saved.value.firstOrNull { it.code == code.raw }

    /** Remembers being in [code]; a [name] or [locked] not known now stays as it was. */
    fun visited(code: RoomCode, name: String, locked: Boolean? = null, now: Long = System.currentTimeMillis()) {
        val old = of(code)
        val c = Channel(code.raw, tidy(name).ifBlank { old?.name.orEmpty() }, locked ?: old?.locked ?: false, old?.pinned ?: false, now)
        save(_saved.value.filter { it.code != code.raw } + c)
    }

    fun pin(code: String, on: Boolean) = save(_saved.value.map { if (it.code == code) it.copy(pinned = on) else it })

    fun forget(code: String) = save(_saved.value.filter { it.code != code })

    private fun save(all: List<Channel>) {
        val sorted = all.sortedByDescending { it.at }
        _saved.value = sorted.filter { it.pinned } + sorted.filter { !it.pinned }.take(RECENT_MAX)
        prefs?.edit { putString("channels", json.encodeToString(_saved.value)) }
    }
}
