package com.opentune.ui.library

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.opentune.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A row in Add songs: its cover previews the song, the rest of the row adds it, and the two don't mix. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class AddRowPreviewTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val song = Song("aaaaaaaaaaa", "Song", "Artist", null)

    @Test fun theCoverPreviewsAndTheRowAdds() {
        var previews = 0
        var adds = 0
        compose.setContent {
            MaterialTheme { AddRow(song, added = false, onPreview = { previews++ }) { adds++ } }
        }
        compose.onNodeWithContentDescription("Preview", useUnmergedTree = true).performClick()
        assertEquals(1, previews)
        assertEquals(0, adds)
        compose.onNodeWithText("Song").performClick()
        assertEquals(1, previews)
        assertEquals(1, adds)
    }

    @Test fun thePreviewMarkBecomesAStopWhilePlaying() {
        val playing = mutableStateOf(false)
        var previews = 0
        compose.setContent {
            MaterialTheme { AddRow(song, added = false, previewing = playing.value, onPreview = { previews++ }) {} }
        }
        compose.onNodeWithContentDescription("Preview", useUnmergedTree = true).assertExists()
        compose.runOnIdle { playing.value = true }
        compose.onNodeWithContentDescription("Preview", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("Stop preview", useUnmergedTree = true).performClick()
        assertEquals(1, previews)
    }

    @Test fun aRowWithoutPreviewShowsNoMark() {
        compose.setContent { MaterialTheme { AddRow(song, added = false) {} } }
        compose.onNodeWithContentDescription("Preview", useUnmergedTree = true).assertDoesNotExist()
    }
}
