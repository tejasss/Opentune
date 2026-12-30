package com.opentune.data.together

import androidx.test.core.app.ApplicationProvider
import com.opentune.data.model.Song
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Channels: a name that leads to the same room, which whoever comes to first opens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ChannelTest {
    private val thread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + thread)
    private val hub = Hub()
    private val code = Channels.codeFor("Night drive")
    private val quick = HandoverTiming(
        hostTimeoutMs = 3_000, turnMs = 500, acceptMs = 2_500, settledMs = 8_000, linkQuietMs = 800, clockMs = 1_000,
        emptyMs = 1_500, goneMs = 5_000, beaconMs = 1_000, provenMs = 2_500,
    )

    private inner class Phone(val name: String, channel: String?, ask: Boolean, side: Int) {
        val player = FakePlayer()
        val link = hub.link().also { it.side = side }
        val state = MutableStateFlow<Together.Room?>(Together.Room(code, false, name, channel = channel))
        val notices = java.util.concurrent.CopyOnWriteArrayList<String>()
        val session = RoomSession(code, name, false, player, link, state, { notices += it }, scope, askToJoin = ask, hereMs = 500, timing = quick,
            channel = channel, onChannel = { n -> state.value = state.value!!.copy(channel = n) })
        val room get() = state.value!!
        val hosts get() = room.hosting
        val live get() = room.phase == Together.Phase.Live
        val song get() = player.currentSong.value?.videoId
    }

    @After fun tearDown() {
        scope.cancel()
        thread.close()
    }

    private suspend fun <T> onThread(f: () -> T): T = withContext(thread) { f() }

    private suspend fun waitFor(what: String, timeoutMs: Long = 12_000, check: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            if (onThread(check)) return
            delay(50)
        }
        throw AssertionError("timed out waiting for: $what")
    }

    private suspend fun phone(name: String, song: Int, channel: String? = "Night drive", ask: Boolean = false, side: Int = 0) = onThread {
        Phone(name, channel, ask, side).also { p ->
            p.player.playAll(listOf(Song("song%07d".format(song), "Song $song", "Artist", null, "3:30")), 0, false, null, 30_000)
            p.session.start()
        }
    }

    @Test fun theFirstOneInOpensItAndTheNextHearsWhatIsPlaying() = runBlocking {
        val asha = phone("Asha", 1)
        waitFor("Asha opened it") { asha.hosts && asha.live }
        // Knowing only the code, Ravi learns the name from Asha.
        val ravi = phone("Ravi", 2, channel = "")
        waitFor("Ravi hears Asha's song") { ravi.live && ravi.song == asha.song && abs(ravi.player.currentPositionMs() - asha.player.currentPositionMs()) < DRIFT_MS }
        assertFalse(ravi.hosts)
        assertEquals("Night drive", ravi.room.channel)

        // Asha leaves, Ravi has it; Ravi leaves, and it's empty for whoever comes next.
        waitFor("Ravi in line") { heirs(asha.room.members, asha.room.myId).size == 1 }
        onThread { asha.session.stop(saying = true) }
        waitFor("Ravi hosting") { ravi.hosts }
        onThread { ravi.session.stop(saying = true) }
        delay(200)
        val meera = phone("Meera", 3)
        waitFor("Meera opened it again") { meera.hosts && meera.room.members.size == 1 }
        assertEquals("nothing is left of what played before", "song0000003", meera.song)
    }

    @Test fun twoComingAtOnceEndUpTogether() = runBlocking {
        val phones = listOf(phone("Asha", 1), phone("Ravi", 2), phone("Meera", 3))
        waitFor("one host, everyone in") { phones.count { it.hosts } == 1 && phones.all { it.live && it.room.members.size == 3 } }
        delay(2_000)
        assertEquals(1, phones.count { it.hosts })
        assertEquals("one song for all", 1, phones.map { it.song }.toSet().size)
    }

    /** Both opened it, each unheard by the other: two keys, so only the lobby can tell them. */
    @Test fun openedTwiceItComesBackTogether() = runBlocking {
        val asha = phone("Asha", 1)
        waitFor("Asha opened it") { asha.hosts }
        val ravi = phone("Ravi", 2, side = 1)
        val meera = phone("Meera", 3, side = 1)
        waitFor("Ravi's side opened it too") { listOf(ravi, meera).count { it.hosts } == 1 && listOf(ravi, meera).all { it.live && it.room.members.size == 2 } }
        listOf(ravi, meera).forEach { it.link.side = 0 }
        waitFor("everyone with Asha, who was first") {
            asha.hosts && listOf(ravi, meera).all { !it.hosts && it.live && it.room.hostName == "Asha" && it.room.members.size == 3 && it.song == asha.song }
        }
    }

    /** Each alone in it for a good while, out of the other's reach: there's nobody to lose by joining up. */
    @Test fun twoLongAloneInItStillFindEachOther() = runBlocking {
        val asha = phone("Asha", 1)
        waitFor("Asha opened it") { asha.hosts }
        val ravi = phone("Ravi", 2, side = 1)
        waitFor("Ravi opened it too") { ravi.hosts }
        delay(8_500)
        ravi.link.side = 0
        waitFor("Ravi with Asha") { asha.hosts && !ravi.hosts && ravi.live && ravi.room.hostName == "Asha" && ravi.song == asha.song }
    }

    /** Anyone who guesses the name can speak in the lobby; saying they host mustn't get them the room. */
    @Test fun aStrangerInTheLobbyCannotTakeTheChannel() = runBlocking {
        val asha = phone("Asha", 1)
        waitFor("Asha opened it") { asha.hosts }
        val ravi = phone("Ravi", 2)
        waitFor("Ravi in") { ravi.live }
        delay(8_500) // here for a while now
        val stranger = Schnorr.newPrivateKey()
        repeat(6) { i ->
            val lie = code.seal(Msg.encode(Msg.Hosting("Mallory", term = 100 + i)))
            onThread { asha.link.publish(NostrEvent.signed(stranger, Together.KIND, listOf(listOf("t", code.tag)), lie)) }
            delay(700)
        }
        assertTrue(asha.hosts)
        assertEquals("Asha", ravi.room.hostName)
        assertTrue(ravi.live)
    }

    @Test fun aRoomThatIsNoChannelNeverOpensItself() = runBlocking {
        val asha = phone("Asha", 1, channel = null)
        delay(3_500)
        assertFalse(asha.hosts)
        assertEquals(Together.Phase.FindingHost, asha.room.phase)
    }

    /** Let in only by whoever is there: waiting isn't an empty channel, however long it takes. */
    @Test fun waitingAtTheDoorDoesNotOpenAnother() = runBlocking {
        val asha = phone("Asha", 1, ask = true)
        waitFor("Asha opened it") { asha.hosts }
        val ravi = phone("Ravi", 2, ask = true)
        waitFor("Ravi waiting") { ravi.room.phase == Together.Phase.Waiting }
        delay(6_000)
        assertFalse(ravi.hosts)
        assertEquals(listOf("Ravi"), asha.room.requests.map { it.name })
    }

    // ---- names and codes ----

    @Test fun aNameLeadsToOneCodeHoweverItIsTyped() {
        listOf("night drive", "  NIGHT   Drive ", "#Night drive", "Ｎight drive").forEach { assertEquals(it, code, Channels.codeFor(it)) }
        assertNotEquals(code, Channels.codeFor("Night drives"))
        // The same on every phone and in every version, or people would miss each other.
        assertEquals("DBG5XN5RRR8H", code.raw)
    }

    @Test fun aPassphraseLeadsSomewhereElse() {
        val locked = Channels.codeFor("Night drive", "open sesame")
        assertNotEquals(code, locked)
        assertNotEquals("capitals count", locked, Channels.codeFor("Night drive", "Open sesame"))
        assertEquals("a keyboard's stray space doesn't", locked, Channels.codeFor("night drive", "open sesame "))
        assertTrue(Channels.isChannel(locked))
        assertEquals("W226TVFXMPTN", locked.raw)
    }

    @Test fun aChannelIsKnownByItsCode() {
        assertTrue(Channels.isChannel(code))
        val rooms = generateSequence { RoomCode.generate() }.take(2_000).count(Channels::isChannel)
        assertTrue("about one in a thousand made-up codes: $rooms", rooms < 15)
    }

    @Test fun aLinkCarriesTheNameAndStillOpensAsARoomElsewhere() {
        val link = Channels.link(code, "Night & day")
        assertEquals("opentune://together/${code.raw}?channel=Night+%26+day", link)
        assertEquals(code, RoomCode.find("Join us\n$link"))
        assertEquals("Night & day", Channels.nameIn("Join us\n$link"))
        assertNull(Channels.nameIn(code.appLink))
        assertNull(Channels.nameIn("https://example.com/?channel=x"))
        assertEquals(code.appLink, Channels.link(code, ""))
    }

    @Test fun pinnedChannelsStayAndRecentOnesMakeRoom() {
        val context = ApplicationProvider.getApplicationContext<android.app.Application>()
        Channels.init(context)
        val codes = generateSequence { RoomCode.generate() }.distinct().take(15).toList()
        codes.forEachIndexed { i, c -> Channels.visited(c, "Channel $i", locked = i == 0, now = i.toLong()); if (i == 0) Channels.pin(c.raw, true) }
        assertEquals("Channel 0", Channels.saved.value.first().name)
        assertEquals(13, Channels.saved.value.size)
        assertEquals("Channel 14", Channels.saved.value[1].name)

        // Back in by its code alone: the name and the lock are remembered.
        Channels.visited(codes[0], "", now = 99)
        assertEquals(Channel(codes[0].raw, "Channel 0", locked = true, pinned = true, at = 99), Channels.of(codes[0]))
        val before = Channels.saved.value
        Channels.init(context)
        assertEquals("kept for next time", before, Channels.saved.value)
        Channels.forget(codes[0].raw)
        assertNull(Channels.of(codes[0]))
    }
}
