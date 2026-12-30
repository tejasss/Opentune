package com.opentune.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.audiobooks.Audiobooks
import com.opentune.data.history.History
import com.opentune.data.history.ListenedCollections
import com.opentune.data.library.LibraryStore
import com.opentune.data.library.ResumePoints
import com.opentune.data.model.Song
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.radio.Radio
import com.opentune.data.releases.NewReleases
import com.opentune.data.settings.AppSettings
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class AppBackupTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val hour = 60 * 60_000L

    @Before fun setUp() {
        AppSettings.init(context)
        History.init(context)
        LibraryStore.init(context)
        ListenedCollections.init(context)
        NewReleases.init(context)
        Podcasts.init(context)
        Radio.init(context)
        ResumePoints.init(context)
        Audiobooks.init(context)
        clear()
    }

    /** A phone with nothing on it. */
    private fun clear() {
        AppSettings.updatePlayback { it.copy(crossfadeSeconds = 0) }
        History.clear()
        LibraryStore.importJson(Json.parseToJsonElement("{}"))
        ListenedCollections.clear()
        NewReleases.followed.value.forEach { NewReleases.unfollow(context, it.browseId) }
        Radio.favourites.value.forEach { Radio.setFavourite(it, false) }
        Podcasts.readBackup(Json.parseToJsonElement("{}"))()
        ResumePoints.points.value.keys.forEach(ResumePoints::forget)
        Audiobooks.readBackup(Json.parseToJsonElement("[]"))()
    }

    private fun fill() {
        AppSettings.updatePlayback { it.copy(crossfadeSeconds = 7) }
        History.record(Song("aaaaaaaaaaa", "Played", "Someone", null), 60_000)
        LibraryStore.createPlaylist("Road trip")
        NewReleases.follow(context, "UC1", "An artist", null)
        Radio.addCustom("My station", "https://radio.example/stream")
        ListenedCollections.played("MPRE1", "An album", "Someone", null)
        ResumePoints.save("talk", 25 * 60_000, hour)
        Audiobooks.save("book:emma/01.mp3", 90_000, "Emma", "Jane Austen")
    }

    private fun assertFilled() {
        assertEquals(7, AppSettings.playback.value.crossfadeSeconds)
        assertEquals(listOf("Played"), History.records.value.map { it.title })
        assertEquals(listOf("Road trip"), LibraryStore.playlists.value.map { it.name })
        assertEquals(listOf("An artist"), NewReleases.followed.value.map { it.name })
        assertEquals(listOf("My station"), Radio.favourites.value.map { it.name })
        assertEquals(listOf("An album"), ListenedCollections.plays.value.map { it.title })
        assertEquals(25 * 60_000L, ResumePoints.resumeAt("talk"))
        assertEquals(90_000L, Audiobooks.resumeAt("book:emma/01.mp3"))
    }

    private fun problem(text: String): AppBackup.Problem {
        try {
            AppBackup.read(text)
        } catch (e: AppBackup.NotRestorable) {
            return e.problem
        }
        fail("read as a backup")
        throw AssertionError()
    }

    @Test fun everythingComesBackOnAnotherPhone() {
        fill()
        val text = AppBackup.make(now = 1_798_600_000_000)
        clear()
        val found = AppBackup.read(text)
        // Read, and nothing replaced yet.
        assertTrue(LibraryStore.playlists.value.isEmpty())
        assertEquals(java.time.Instant.ofEpochMilli(1_798_600_000_000).atZone(ZoneId.systemDefault()).toLocalDate(), found.day)
        assertEquals(listOf(0, 1, 1), listOf(found.liked, found.playlists, found.plays))
        found.restore()
        assertFilled()
    }

    @Test fun aDamagedPartChangesNothingAtAll() {
        fill()
        val good = Json.parseToJsonElement(AppBackup.make()).jsonObject
        // The last part to be read is the broken one: those before it are left alone too.
        val other = JsonObject(good + ("settings" to Json.parseToJsonElement("{}")) + ("history" to Json.parseToJsonElement("[]")) + ("audiobooks" to Json.parseToJsonElement("""[{"book":1}]""")))
        assertEquals(AppBackup.Problem.UNREADABLE, problem(other.toString()))
        assertFilled()
        assertEquals("cut short", AppBackup.Problem.UNREADABLE, problem(good.toString().dropLast(20)))
        assertFilled()
    }

    @Test fun filesThatArentBackupsAreSaidToBe() {
        assertEquals(AppBackup.Problem.UNREADABLE, problem(""))
        assertEquals(AppBackup.Problem.UNREADABLE, problem("[1,2]"))
        assertEquals(AppBackup.Problem.UNREADABLE, problem("""{"name":"package","version":1}"""))
        val newer = Json.parseToJsonElement(AppBackup.make()).jsonObject + ("version" to JsonPrimitive(AppBackup.FORMAT + 1))
        assertEquals(AppBackup.Problem.TOO_NEW, problem(JsonObject(newer).toString()))
    }

    @Test fun anOldExportRestoresAndLeavesTheRest() {
        fill()
        val old = Json.parseToJsonElement(AppBackup.make()).jsonObject.filterKeys { it in setOf("app", "settings", "history", "library") } + ("version" to JsonPrimitive(1))
        AppSettings.updatePlayback { it.copy(crossfadeSeconds = 0) }
        History.clear()
        val found = AppBackup.read(JsonObject(old).toString())
        assertNull(found.day)
        found.restore()
        // What it has comes back; what it never held isn't wiped.
        assertFilled()
    }

    @Test fun theMusicFolderOnThisPhoneStaysItsOwn() {
        AppSettings.updateLibrary { it.copy(localTree = "content://other/phone") }
        val text = AppBackup.make()
        AppSettings.updateLibrary { it.copy(localTree = "content://this/phone") }
        AppBackup.read(text).restore()
        assertEquals("content://this/phone", AppSettings.library.value.localTree)
    }

    @Test fun signInsAreNotInIt() {
        for (prefs in listOf("account", "lastfm", "subsonic", "listenbrainz", "discord", "telegram")) {
            context.getSharedPreferences(prefs, Context.MODE_PRIVATE).edit().putString("cookie", "s3cret-value").putString("token", "s3cret-value").putString("password", "s3cret-value").commit()
        }
        fill()
        assertFalse(AppBackup.make().contains("s3cret-value"))
    }

    @Test fun theFileIsNamedForTheDay() {
        assertEquals("NepTune-backup-2026-12-30.json", AppBackup.fileName(LocalDate.of(2026, 12, 30)))
        assertNotNull(AppBackup.read(AppBackup.make()).day)
    }
}
