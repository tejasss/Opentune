package com.opentune.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.foundation.layout.PaddingValues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import com.opentune.ui.together.TogetherScreen
import com.opentune.data.together.Channels
import com.opentune.data.together.Member
import com.opentune.data.together.RoomCode
import com.opentune.data.together.Together
import com.opentune.data.together.Track
import com.opentune.ui.together.RoomView
import com.opentune.ui.together.StartRoom
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.GlassStyle
import java.io.File
import androidx.compose.ui.test.assertIsNotEnabled
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Draws the Listen together screens to build/screenshots. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class TogetherScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    /** The room's island is glass; Robolectric can't draw the Liquid Glass shaders, so it's drawn frosted. */
    @Before fun plainGlass() {
        AppSettings.init(ApplicationProvider.getApplicationContext())
        AppSettings.updateUi { it.copy(reduceBlur = true, glassStyle = GlassStyle.LIQUID) }
    }

    private fun shoot(name: String, content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent {
            MaterialTheme(darkColorScheme(primary = Color(0xFFFF8A65), primaryContainer = Color(0xFF5A2E22), onPrimaryContainer = Color(0xFFFFDBCF))) {
                androidx.compose.material3.Surface(color = Color(0xFF0B0B0E), contentColor = Color(0xFFECE6F0)) {
                    Box(Modifier.fillMaxSize().background(Color(0xFF0B0B0E))) { content() }
                }
            }
        }
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        File(File("build/screenshots").apply { mkdirs() }, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Draws the window on top, which a sheet or a dialog has to itself. */
    private fun saveTop(name: String) {
        val global = Class.forName("android.view.WindowManagerGlobal")
        val views = global.getDeclaredField("mViews").apply { isAccessible = true }.get(global.getMethod("getInstance").invoke(null)) as List<*>
        val view = views.last() as android.view.View
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        File("build/screenshots/$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun start() = shoot("together-start") { StartRoom(code = null, onBack = {}) }

    /** Join a room: the code, Paste, and Join as the one main button. */
    @Test fun startOnJoin() {
        shoot("together-start-join") { StartRoom(code = null, onBack = {}) }
        compose.onNodeWithText("Join").performClick()
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
        compose.onNodeWithText("Room code").assertExists()
        compose.onNodeWithText("Paste").assertExists()
        compose.onNodeWithText("Join a room").assertIsNotEnabled()
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        File(File("build/screenshots").apply { mkdirs() }, "together-start-join.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun inviteWaitsForJoinAndDoesNotAskForTheCodeAgain() {
        shoot("together-invite") {
            TogetherScreen(PaddingValues(), "K7QXM2PA9DTE", onBack = {})
        }
        compose.onNodeWithText("You’re invited").assertExists()
        compose.onNodeWithText("K7QX-M2PA-9DTE").assertExists()
        compose.onNodeWithText("Join").assertIsEnabled()
        compose.onNodeWithText("Start a room").assertDoesNotExist()
        compose.onNodeWithText("Room code").assertDoesNotExist()
        assertNull("Opening an invite must not join before confirmation", Together.room.value)
    }

    /** Start a room: the button turns into a spinner until the room opens, then the invite rises over it. */
    @Test fun startingARoomOpensTheInvite() {
        try {
            shoot("together-starting") { TogetherScreen(PaddingValues(), null, onBack = {}) }
            compose.onNodeWithContentDescription("Your name").performTextInput("Asha")
            compose.onNodeWithText("Start a room").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("Opening the room…").assertExists()
            // No relays here, so the room opens when the wait runs out.
            compose.mainClock.advanceTimeBy(6_000)
            compose.waitForIdle()
            compose.onNodeWithText("Your room").assertExists()
            compose.onNodeWithText("Invite friends to your room").assertExists()
            compose.onNodeWithText("Share link").assertExists()
        } finally {
            Together.leave()
        }
    }

    @Test fun room() {
        val code = RoomCode.parse("K7QX-M2PA-9DTE")!!
        val room = Together.Room(
            code = code, hosting = true, myName = "Asha", phase = Together.Phase.Live, relays = 6,
            members = listOf(Member("a", "Asha", host = true), Member("b", "Ravi"), Member("c", "Meera")),
            hostName = "Asha", open = false,
            track = Track("4NRXx6U8ABQ", "Blinding Lights", "The Weeknd"),
            chat = listOf(
                Together.ChatLine("", "Room open. Share the code so friends can join.", system = true),
                Together.ChatLine("", "Ravi joined", system = true),
                Together.ChatLine("Ravi", "this one's a classic"),
                Together.ChatLine("Asha", "turn it up", mine = true),
                Together.ChatLine("", "Meera added Levitating", system = true),
            ),
        )
        shoot("together-room") { RoomView(room, onBack = {}) }
    }

    private val queued = Together.Room(
        code = RoomCode.parse("K7QX-M2PA-9DTE")!!, hosting = false, myName = "Ravi", phase = Together.Phase.Live, relays = 6, myId = "b",
        members = listOf(Member("a", "Asha", host = true), Member("b", "Ravi"), Member("c", "Meera")), hostName = "Asha",
        track = Track("4NRXx6U8ABQ", "Blinding Lights", "The Weeknd", by = "Meera"),
        queue = listOf(
            Track("aaaaaaaaaaa", "Levitating", "Dua Lipa", by = "Ravi"),
            Track("bbbbbbbbbbb", "As It Was", "Harry Styles"),
        ),
    )

    /** The room's queue, with who added each song; what came with the host's own queue names no one. */
    @Test @Config(sdk = [35], qualifiers = "w411dp-h1400dp-xxhdpi", application = android.app.Application::class)
    fun roomQueue() {
        shoot("together-room-queue") { RoomView(queued, onBack = {}) }
        compose.onNodeWithText("Up next").assertIsDisplayed()
        compose.onNodeWithText("Added by Ravi").assertIsDisplayed()
        compose.onNodeWithText("Added by Meera").assertIsDisplayed()
        compose.onNodeWithText("As It Was").assertIsDisplayed()
        compose.onNodeWithText("Added by Asha").assertDoesNotExist()
    }

    /** What the host can do: with a song in the queue, and with a person, by tapping them. */
    @Test @Config(sdk = [35], qualifiers = "w411dp-h1400dp-xxhdpi", application = android.app.Application::class)
    fun theHostRunsTheRoom() {
        val members = listOf(Member("a", "Asha", host = true), Member("b", "Ravi", heir = Member.CAN_HOST, control = true, call = Member.IN_CALL),
            Member("c", "Meera", heir = Member.HOST_LAST, call = Member.CALL_MUTED), Member("d", "Kabir", call = Member.CALL_MUTED, silenced = true))
        shoot("together-room-host") { RoomView(queued.copy(hosting = true, myName = "Asha", myId = "a", members = members), onBack = {}) }
        compose.onNodeWithContentDescription("Play Levitating now").assertIsDisplayed()
        compose.onNodeWithContentDescription("Take Levitating out of the queue").assertIsDisplayed()
        compose.onNodeWithText("Guests can add songs").assertExists()
        compose.onNodeWithText("In control").assertIsDisplayed()
        compose.onNodeWithContentDescription("In the call").assertIsDisplayed()
        compose.onNodeWithContentDescription("In the call, muted").assertIsDisplayed()
        compose.onNodeWithContentDescription("Muted by the host").assertIsDisplayed()
        compose.onNodeWithText("3 in the call").assertIsDisplayed()
        compose.onNodeWithText("Voice call").assertExists()
        compose.onNodeWithText("Ravi").performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onNodeWithText("Can control playback").assertIsDisplayed()
        compose.onNodeWithText("Can talk").assertIsDisplayed()
        compose.onNodeWithText("Make host").assertIsDisplayed()
        saveTop("together-room-person")
        // Removing still asks first.
        compose.onNodeWithText("Remove").performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onNodeWithText("Remove Ravi?").assertExists()
    }

    /** A guest sees none of the host's buttons, nor Add songs where only the host adds. */
    @Test fun aGuestWhoCantAddIsntOfferedIt() {
        shoot("together-room-no-adding") { RoomView(queued.copy(adds = false), onBack = {}) }
        compose.onNodeWithText("Add songs").assertDoesNotExist()
        compose.onNodeWithText("Only Asha can add songs").assertExists()
        compose.onNodeWithContentDescription("Play Levitating now").assertDoesNotExist()
    }

    /** With the call turned off, nothing offers to talk. */
    @Test fun aRoomWithTheCallOffHasNoCallButtons() {
        shoot("together-room-no-call") { RoomView(queued.copy(calls = false), onBack = {}) }
        compose.onNodeWithContentDescription("Join the call").assertDoesNotExist()
        compose.onNodeWithContentDescription("Hold to talk").assertDoesNotExist()
    }

    @Test fun addSongsOpensInTheRoom() {
        shoot("together-room-add") { RoomView(queued, onBack = {}) }
        compose.onNodeWithText("Search for songs").assertDoesNotExist()
        compose.onNodeWithText("Add songs").performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onNodeWithText("Search for songs").assertExists()
        saveTop("together-room-add")
    }

    /** A host with someone to take over leaves the room to them; ending it for everyone is a second choice. */
    @Test fun theHostLeavingSaysWhoTakesOver() {
        val room = queued.copy(hosting = true, myName = "Asha", myId = "a", members = queued.members.map { it.copy(heir = Member.CAN_HOST) })
        shoot("together-room-leave") { RoomView(room, onBack = {}) }
        compose.onNodeWithText("End room").assertDoesNotExist()
        compose.onNodeWithText("Leave room").performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onNodeWithText("The music plays on, and Ravi hosts from here.").assertExists()
        compose.onNodeWithText("End it for everyone instead").assertExists()
        saveTop("together-room-leave")
    }

    /** With no one able to take over, leaving is ending. */
    @Test fun aHostAloneEndsTheRoom() {
        val room = queued.copy(hosting = true, myName = "Asha", myId = "a", members = queued.members.take(1))
        shoot("together-room-alone") { RoomView(room, onBack = {}) }
        compose.onNodeWithText("End room").performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onNodeWithText("End the room?").assertExists()
    }

    /** Channels to go back to, pinned first, and a name and passphrase for another. */
    @Test @Config(sdk = [35], qualifiers = "w411dp-h1200dp-xxhdpi", application = android.app.Application::class)
    fun channels() {
        Channels.init(ApplicationProvider.getApplicationContext())
        val (a, b, c) = List(3) { RoomCode.generate() }
        Channels.visited(a, "Night drive", locked = true, now = 1)
        Channels.visited(b, "Sunday cooking", now = 2)
        Channels.visited(c, "Gym", now = 3)
        Channels.pin(a.raw, true)
        shoot("together-channels") { StartRoom(code = null, onBack = {}) }
        compose.onNodeWithContentDescription("Your name").performTextInput("Asha")
        compose.onNodeWithText("Channels").performClick()
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
        compose.onNodeWithText("Pinned · Passphrase").assertExists()
        compose.onNodeWithText("Join channel").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Remove Gym from the list").performClick()
        compose.onNodeWithText("Gym").assertDoesNotExist()
        compose.onNodeWithContentDescription("Channel name").performTextInput("Road trip")
        compose.onNodeWithText("Join channel").assertIsEnabled()
        compose.onNodeWithText("Without a passphrase, anyone who guesses the name can ask to come in.").assertExists()
        saveTop("together-channels")
        // A tap on one goes straight in.
        try {
            compose.onNodeWithText("Night drive").performClick()
            compose.waitForIdle()
            assertEquals(a, Together.room.value?.code)
        } finally {
            Together.leave()
        }
    }

    @Test fun aChannelsInviteShowsItsName() {
        val code = Channels.codeFor("Night drive")
        val link = Links.targetOf(Channels.link(code, "Night drive")) as LinkTarget.Together
        shoot("together-channel-invite") { TogetherScreen(PaddingValues(), link.code, onBack = {}, channel = link.channel) }
        compose.onNodeWithText("Night drive").assertExists()
        compose.onNodeWithText("Join").assertIsEnabled()
        try {
            compose.onNodeWithText("Join").performClick()
            compose.waitForIdle()
            assertEquals("Night drive", Together.room.value?.channel)
        } finally {
            Together.leave()
        }
    }

    @Test fun aChannelIsCalledByItsName() {
        shoot("together-channel") { RoomView(queued.copy(channel = "Night drive"), onBack = {}) }
        compose.onNodeWithText("Night drive").assertIsDisplayed()
        compose.onNodeWithText("CHANNEL CODE").assertIsDisplayed()
        compose.onNodeWithText("Leave channel").assertIsDisplayed()
    }

    /** Nothing can be sent before the host lets a guest in, so there's no button for it. */
    @Test fun noAddSongsWhileWaiting() {
        shoot("together-room-waiting") { RoomView(queued.copy(phase = Together.Phase.Waiting, track = null, queue = emptyList()), onBack = {}) }
        compose.onNodeWithText("Add songs").assertDoesNotExist()
    }

    /** A new room's first messages arrive once it's open; it stays at its top, on the code and the invite. */
    @Test fun roomOpensAtItsTop() {
        val line = Together.ChatLine("", "Ravi joined", system = true)
        val room = androidx.compose.runtime.mutableStateOf(
            Together.Room(
                code = RoomCode.parse("K7QX-M2PA-9DTE")!!, hosting = true, myName = "Asha", phase = Together.Phase.Live,
                members = listOf(Member("a", "Asha", host = true)), hostName = "Asha",
            ),
        )
        shoot("together-room-start") { RoomView(room.value, onBack = {}) }
        room.value = room.value.copy(chat = List(30) { line })
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        compose.onNodeWithText("ROOM CODE").assertIsDisplayed()
        compose.onNodeWithText("End room").assertIsDisplayed()
    }

    /** The whole room on one tall screen: someone knocking, talk, and voice notes in the chat. */
    @Test @Config(sdk = [35], qualifiers = "w411dp-h2000dp-xxhdpi", application = android.app.Application::class)
    fun roomWithRequestsAndVoice() {
        val code = RoomCode.parse("K7QX-M2PA-9DTE")!!
        val note = Together.VoiceClip("b/n1", byteArrayOf(0x14, 0x08), listOf(ByteArray(10)), 12_000, complete = true, live = false)
        val talk = Together.VoiceClip("c/t1", byteArrayOf(0x14, 0x08), listOf(ByteArray(10)), 4_000, complete = true, live = true)
        val room = Together.Room(
            code = code, hosting = true, myName = "Asha", phase = Together.Phase.Live, relays = 6, myId = "a",
            members = listOf(Member("a", "Asha", host = true), Member("b", "Ravi"), Member("c", "Meera")),
            requests = listOf(Member("d", "Kabir")),
            hostName = "Asha", open = true,
            talking = listOf("c"),
            track = Track("4NRXx6U8ABQ", "Blinding Lights", "The Weeknd"),
            chat = listOf(
                Together.ChatLine("", "Ravi joined", system = true, at = 1_760_000_000_000),
                Together.ChatLine("Ravi", "this one's a classic", at = 1_760_000_060_000),
                Together.ChatLine("Ravi", "", voice = note, at = 1_760_000_090_000),
                Together.ChatLine("Asha", "turn it up", mine = true, at = 1_760_000_120_000),
                Together.ChatLine("Meera", "", voice = talk, at = 1_760_000_150_000),
            ),
        )
        shoot("together-room-full") { RoomView(room, onBack = {}) }
    }
}
