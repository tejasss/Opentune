package com.opentune.data

import com.opentune.data.audiobooks.Audiobooks
import com.opentune.data.history.History
import com.opentune.data.history.ListenedCollections
import com.opentune.data.library.LibraryStore
import com.opentune.data.library.ResumePoints
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.radio.Radio
import com.opentune.data.releases.NewReleases
import com.opentune.data.settings.AppSettings
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The app's backup: one JSON file with what the listener has made of it, to keep somewhere safe
 * or take to another phone. Sign-ins aren't in it, since the file can be read by anyone who has
 * it, and neither are downloaded songs, which can be fetched again.
 *
 * Restoring is in two steps. [read] goes through the whole file and changes nothing, so a file
 * that's damaged, or isn't a backup, is found out before anything is replaced; [Found.restore]
 * then puts all of it in place. A part the file doesn't have (one saved by "Export data" before
 * there was more to it) leaves what's here alone.
 */
object AppBackup {
    /** 1 was "Export data": settings, history and library alone. */
    const val FORMAT = 2
    private const val SETTINGS = "settings"
    private const val HISTORY = "history"
    private const val LIBRARY = "library"

    private class Part(val key: String, val export: () -> JsonElement, val read: (JsonElement) -> () -> Unit)

    private val PARTS = listOf(
        Part(SETTINGS, AppSettings::exportJson, AppSettings::readBackup),
        Part(HISTORY, History::exportJson, History::readBackup),
        Part(LIBRARY, LibraryStore::exportJson, LibraryStore::readBackup),
        Part("followedArtists", NewReleases::exportJson, NewReleases::readBackup),
        Part("podcasts", Podcasts::exportJson, Podcasts::readBackup),
        Part("radio", Radio::exportJson, Radio::readBackup),
        Part("listenedLists", ListenedCollections::exportJson, ListenedCollections::readBackup),
        Part("resumePoints", ResumePoints::exportJson, ResumePoints::readBackup),
        Part("audiobooks", Audiobooks::exportJson, Audiobooks::readBackup),
    )

    fun fileName(day: LocalDate = LocalDate.now()) = "NepTune-backup-$day.json"

    /** Everything, as the file's text. */
    fun make(now: Long = System.currentTimeMillis()): String = buildJsonObject {
        put("app", "NepTune")
        put("version", FORMAT)
        put("madeAt", now)
        PARTS.forEach { put(it.key, it.export()) }
    }.toString()

    enum class Problem {
        /** Not one of the app's files, or damaged. */
        UNREADABLE,
        /** From a later version of the app, which may keep things this one would lose. */
        TOO_NEW,
    }

    class NotRestorable(val problem: Problem, cause: Throwable? = null) : Exception(problem.name, cause)

    /** A backup that reads through, with enough about it to know it's the right one. */
    class Found internal constructor(
        /** The day it was made, or null for one that doesn't say. */
        val day: LocalDate?,
        val liked: Int,
        val playlists: Int,
        val plays: Int,
        private val steps: List<() -> Unit>,
    ) {
        /** Replaces what's on this phone with the backup's. */
        fun restore() = steps.forEach { it() }
    }

    /** Reads [text] through without changing anything; throws [NotRestorable] when it can't be restored. */
    fun read(text: String): Found {
        val doc = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: throw NotRestorable(Problem.UNREADABLE)
        val parts = PARTS.filter { it.key in doc }
        // Any JSON file opens; only the app's own has these.
        if (parts.none { it.key == SETTINGS || it.key == LIBRARY }) throw NotRestorable(Problem.UNREADABLE)
        if (((doc["version"] as? JsonPrimitive)?.intOrNull ?: 1) > FORMAT) throw NotRestorable(Problem.TOO_NEW)
        val steps = parts.map { p ->
            try {
                p.read(doc.getValue(p.key))
            } catch (e: Exception) {
                throw NotRestorable(Problem.UNREADABLE, e)
            }
        }
        val library = doc[LIBRARY] as? JsonObject
        fun size(key: String) = (library?.get(key) as? JsonArray)?.size ?: 0
        val at = (doc["madeAt"] as? JsonPrimitive)?.takeIf { it.contentOrNull != null }?.longOrNull
        return Found(
            day = at?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate() },
            liked = size("liked"),
            playlists = size("playlists") + size("smartPlaylists"),
            plays = (doc[HISTORY] as? JsonArray)?.size ?: 0,
            steps = steps,
        )
    }
}
