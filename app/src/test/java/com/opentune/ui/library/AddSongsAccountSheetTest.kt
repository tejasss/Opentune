package com.opentune.ui.library

import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.Collection
import com.opentune.data.history.History
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.theme.OpenTuneTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Add songs on a playlist that lives on the account's YouTube Music, not one made in the app. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class AddSongsAccountSheetTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val inIt = Song("aaaaaaaaaaa", "Husn", "Anuv Jain", null, "3:38")
    private val played = Song("bbbbbbbbbbb", "Kesariya", "Arijit Singh", null, "4:28")
    private val playlist = Collection("VLPLaccountplaylist", "Road trip", "Playlist", null, listOf(inIt), owned = true)

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.app.Application>()
        AppSettings.init(context)
        AppSettings.updateUi { it.copy(reduceBlur = true) }
        LibraryStore.init(context)
        History.record(inIt, 200_000)
        History.record(played, 200_000)
    }

    private fun show(onAdded: () -> Unit = {}) = compose.setContent {
        OpenTuneTheme(ThemeSettings()) { Surface(color = MaterialTheme.colorScheme.background) {
            AddSongsToAccountSheet(playlist, onAdded = onAdded, onDismiss = {})
        } }
    }

    @Test fun leavesOutWhatsAlreadyInThePlaylistAndOffersTheRest() {
        show()
        compose.mainClock.advanceTimeBy(2_000)
        compose.onNodeWithText("Add songs").assertExists()
        compose.onNodeWithText("Played lately").assertExists()
        // Husn is in the playlist already, so it isn't offered; Kesariya can be added.
        compose.onNodeWithText("Husn").assertDoesNotExist()
        compose.onNodeWithText("Kesariya").assertExists()
        shoot("playlist/add-account")
    }

    @Test fun aSongYouTubeMusicRefusesShowsWhyAndCanBeTriedAgain() {
        var added = 0
        show { added++ }
        compose.mainClock.advanceTimeBy(2_000)
        compose.onNodeWithText("Kesariya").performScrollTo().performClick()
        // Not signed in here, so the edit is refused: the row says so instead of showing a check.
        compose.waitUntil(10_000) { compose.onAllNodesWithTextCount("Couldn't add it. Check the connection and try again.") > 0 }
        assertEquals(0, added)
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTextCount(text: String) =
        onAllNodes(androidx.compose.ui.test.hasText(text)).fetchSemanticsNodes().size

    private fun shoot(name: String) {
        compose.waitForIdle()
        val view = org.robolectric.shadows.ShadowDialog.getLatestDialog()?.window?.decorView ?: compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        File("build/screenshots/$name.png").apply { parentFile!!.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
