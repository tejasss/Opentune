package com.opentune.data.together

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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The room outliving its host: phones in one room, with the host leaving, vanishing and coming back. */
class HandoverTest {
    private val thread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + thread)
    private val hub = Hub()
    private val code = RoomCode.generate()
    private val songs = (0 until 20).map { Song("song%07d".format(it), "Song $it", "Artist", null, "3:30") }

    /** The host's state goes out every 2 s, so nothing here waits less than that for it. */
    private val quick = HandoverTiming(hostTimeoutMs = 3_000, turnMs = 1_000, acceptMs = 2_500, settledMs = 60_000, linkQuietMs = 800, clockMs = 1_000)

    private inner class Phone(val name: String, hosting: Boolean, ask: Boolean, timing: HandoverTiming) {
        val player = FakePlayer()
        val link = hub.link()
        val state = MutableStateFlow<Together.Room?>(Together.Room(code, hosting, name))
        val notices = java.util.concurrent.CopyOnWriteArrayList<String>()
        @Volatile var queue: List<Track> = emptyList()
        val session = RoomSession(code, name, hosting, player, link, state, { notices += it }, scope, askToJoin = ask, hereMs = 500, onQueue = { queue = it }, timing = timing)
        val room get() = state.value!!
        val hosts get() = room.hosting
        val id get() = room.myId
        val at get() = player.currentPositionMs()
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

    private suspend fun phone(name: String, hosting: Boolean = false, ask: Boolean = false, timing: HandoverTiming = quick) = onThread {
        Phone(name, hosting, ask, timing).also { p ->
            if (hosting) p.player.playAll(songs, 0, false, null, 30_000)
            p.session.start()
        }
    }

    /** Asha hosting, then Ravi and Meera, who came in that order, both in step. */
    private suspend fun three(timing: HandoverTiming = quick): Triple<Phone, Phone, Phone> {
        val asha = phone("Asha", hosting = true, timing = timing)
        val ravi = phone("Ravi", timing = timing)
        waitFor("Ravi in") { ravi.room.phase == Together.Phase.Live && ravi.room.members.size == 2 }
        val meera = phone("Meera", timing = timing)
        waitFor("everyone in step") { listOf(ravi, meera).all { p -> p.room.members.size == 3 && p.song == asha.song && abs(p.at - asha.at) < DRIFT_MS } }
        // Checked in, so the host knows they can take over.
        waitFor("a line") { heirs(meera.room.members, asha.id).map { it.name } == listOf("Ravi", "Meera") }
        return Triple(asha, ravi, meera)
    }

    @Test fun theHostLeavingHandsTheRoomToWhoeverHasBeenInLongest() = runBlocking {
        val (asha, ravi, meera) = three()
        val extra = Song("extra000000", "Meera's pick", "Artist", null, "3:30")
        onThread { asha.session.setOpen(true); meera.session.suggest(extra) }
        waitFor("the pick everywhere") { ravi.queue.isNotEmpty() && asha.player.queue.value.any { it.videoId == extra.videoId } && ravi.room.open }
        delay(500)
        val (seeks, spot, whenAt) = onThread {
            asha.session.stop(saying = true)
            Triple(ravi.player.seekCount, ravi.at, System.currentTimeMillis())
        }
        waitFor("Ravi hosting", 1_500) { ravi.hosts }
        waitFor("Meera with Ravi", 1_500) { meera.room.hostName == "Ravi" && meera.room.members.map { it.name } == listOf("Ravi", "Meera") }
        assertEquals("Meera never lost the room", Together.Phase.Live, meera.room.phase)
        assertTrue(ravi.notices.any { it == "Asha left. You're hosting now" })
        assertTrue(meera.notices.any { it == "Ravi is hosting now" })

        // The music went straight on: the same song, no seek, the spot it would have been at anyway.
        onThread {
            assertEquals(songs[0].videoId, ravi.song)
            assertTrue(ravi.player.playWhenReady.value)
            assertEquals(seeks, ravi.player.seekCount)
            assertTrue(abs(ravi.at - (spot + System.currentTimeMillis() - whenAt)) < 200)
        }
        // The whole queue came with it, not only the ten songs each state carries, and who added what.
        assertEquals(songs.drop(1).map { it.videoId } + extra.videoId, onThread { ravi.player.upNext.value.map { ravi.player.queue.value[it].videoId } })
        assertTrue("guests keep the control they had", ravi.room.open)
        onThread { ravi.player.seekToItem(ravi.player.queue.value.size - 2, 0) }
        waitFor("Meera follows Ravi, and her pick is still hers") { meera.song == songs.last().videoId && meera.queue.singleOrNull()?.by == "Meera" }
        // Ravi answers like any host.
        onThread { meera.session.intercept(Together.Control.Next) }
        waitFor("Ravi skipped for Meera") { ravi.song == extra.videoId }
    }

    @Test fun aHostCanGiveTheRoomAwayAndStay() = runBlocking {
        val (asha, ravi, meera) = three()
        onThread {
            asha.session.setAdds(false)
            asha.session.setControl(meera.id!!, true)
        }
        waitFor("Meera in control") { meera.room.canControl && !ravi.room.canControl && !ravi.room.adds }
        val seeks = onThread { asha.session.makeHost(ravi.id!!); ravi.player.seekCount }
        waitFor("Ravi hosting, the others with him", 3_000) {
            ravi.hosts && !asha.hosts && !meera.hosts && listOf(asha, meera).all { it.room.hostName == "Ravi" && it.room.phase == Together.Phase.Live }
        }
        waitFor("all three in the room") { listOf(asha, ravi, meera).all { it.room.members.size == 3 } }
        assertTrue(ravi.notices.any { it == "Asha made you the host" })
        assertTrue("nobody had to knock", ravi.room.requests.isEmpty())
        assertEquals("the music went straight on", seeks, onThread { ravi.player.seekCount })
        assertTrue("what was allowed still is", meera.room.canControl && !asha.room.canControl && !asha.room.adds)
        onThread { ravi.player.skipNext() }
        waitFor("everyone follows Ravi") { asha.song == songs[1].videoId && meera.song == songs[1].videoId }
        // Long enough for a silent host to be replaced: nothing changes hands again.
        delay(3_000)
        assertEquals(listOf(false, true, false), listOf(asha, ravi, meera).map { it.hosts })
        // And back again.
        onThread { ravi.session.makeHost(asha.id!!) }
        waitFor("Asha hosts again") { asha.hosts && !ravi.hosts && meera.room.hostName == "Asha" && ravi.room.members.size == 3 }
    }

    @Test fun aVanishedHostIsReplacedAndComesBackAsAGuest() = runBlocking {
        val (asha, ravi, meera) = three()
        asha.link.up = false
        // The last word from Asha may already be 2 s old.
        delay(500)
        assertFalse("too soon to say", ravi.hosts)
        waitFor("Ravi hosting") { ravi.hosts }
        assertTrue("the music never stopped", onThread { ravi.player.playWhenReady.value && meera.player.playWhenReady.value })
        waitFor("Meera with Ravi") { meera.room.hostName == "Ravi" && meera.room.phase == Together.Phase.Live }
        assertFalse(meera.hosts)
        assertTrue(ravi.notices.any { it == "Lost touch with Asha. You're hosting now" })
        onThread { ravi.player.skipNext() }
        waitFor("Meera on the next song") { meera.song == songs[1].videoId }

        asha.link.up = true
        waitFor("Asha steps down and follows") { !asha.hosts && asha.room.hostName == "Ravi" && asha.song == songs[1].videoId }
        waitFor("all three in one room") { listOf(asha, ravi, meera).all { it.room.members.size == 3 } }
        assertTrue(asha.notices.any { it.startsWith("Ravi took over") })
        assertTrue("no knocking to get back in", ravi.room.requests.isEmpty())
        delay(2_500)
        assertEquals(listOf(false, true, false), listOf(asha, ravi, meera).map { it.hosts })
    }

    @Test fun whenTheFirstInLineIsGoneTooTheNextTakesOver() = runBlocking {
        val (asha, ravi, meera) = three()
        asha.link.up = false
        ravi.link.up = false
        waitFor("Meera hosting") { meera.hosts }
        assertFalse("offline, Ravi has nothing to take over", ravi.hosts)
        assertTrue(onThread { meera.player.playWhenReady.value })
    }

    /** Coming out of a tunnel, it's this phone that was away, not the host. */
    @Test fun aGuestBackOnlineDoesNotTakeTheRoom() = runBlocking {
        val (asha, ravi, meera) = three()
        ravi.link.up = false
        delay(5_000)
        assertFalse(ravi.hosts)
        ravi.link.up = true
        waitFor("Ravi back in step") { ravi.room.phase == Together.Phase.Live && ravi.room.members.size == 3 }
        delay(1_000)
        assertEquals(listOf(true, false, false), listOf(asha, ravi, meera).map { it.hosts })
        assertEquals("Asha", ravi.room.hostName)
    }

    @Test fun twoTakingOverAtOnceSettleOnOne() = runBlocking {
        val (asha, ravi, meera) = three()
        // Everyone online, but none hearing the others: both guests see the host gone.
        ravi.link.side = 1
        meera.link.side = 2
        waitFor("two new hosts") { ravi.hosts && meera.hosts }
        listOf(asha, ravi, meera).forEach { it.link.side = 0 }
        waitFor("one host, the first in line") { listOf(asha, ravi, meera).map { it.hosts } == listOf(false, true, false) }
        waitFor("everyone with Ravi") { listOf(asha, meera).all { it.room.hostName == "Ravi" && it.room.phase == Together.Phase.Live } }
        waitFor("all three listed") { listOf(asha, ravi, meera).all { it.room.members.size == 3 } }
        delay(2_500)
        assertEquals(listOf(false, true, false), listOf(asha, ravi, meera).map { it.hosts })
    }

    /** Only Ravi couldn't hear Asha: the room is still hers when he can again. */
    @Test fun aHostWhoNeverLeftKeepsTheRoom() = runBlocking {
        val timing = HandoverTiming(hostTimeoutMs = 3_000, turnMs = 1_000, acceptMs = 2_500, settledMs = 4_000, linkQuietMs = 800, clockMs = 1_000)
        val (asha, ravi, meera) = three(timing)
        ravi.link.side = 1
        waitFor("Ravi thinks he hosts") { ravi.hosts }
        delay(1_500)
        ravi.link.side = 0
        waitFor("Ravi a guest again") { !ravi.hosts && ravi.room.hostName == "Asha" && ravi.room.phase == Together.Phase.Live }
        delay(1_000)
        assertEquals(listOf(true, false, false), listOf(asha, ravi, meera).map { it.hosts })
        assertEquals("Meera never noticed", "Asha", meera.room.hostName)
        assertTrue(meera.notices.isEmpty())
    }

    @Test fun endingTheRoomEndsItForEveryone() = runBlocking {
        val (asha, ravi, meera) = three()
        onThread { asha.session.stop(saying = true, end = true) }
        waitFor("over for both") { listOf(ravi, meera).all { it.room.phase == Together.Phase.Ended } }
        assertFalse(ravi.hosts || meera.hosts)
    }

    @Test fun theNewHostLetsPeopleInAndPutsThemOut() = runBlocking {
        val asha = phone("Asha", hosting = true, ask = true)
        val ravi = phone("Ravi")
        waitFor("Ravi knocks") { asha.room.requests.size == 1 }
        onThread { asha.session.approve(asha.room.requests.single().id) }
        waitFor("Ravi in, and in line") { heirs(ravi.room.members, asha.id).size == 1 }
        onThread { asha.session.stop(saying = true) }
        waitFor("Ravi hosting") { ravi.hosts }

        // Asha asked people to knock, and so does Ravi.
        val meera = phone("Meera")
        waitFor("Meera knocks") { ravi.room.requests.map { it.name } == listOf("Meera") }
        assertTrue(ravi.room.askToJoin)
        assertEquals(Together.Phase.Waiting, meera.room.phase)
        onThread { ravi.session.approve(ravi.room.requests.single().id) }
        waitFor("Meera in step with Ravi") { meera.song == ravi.song && abs(meera.at - ravi.at) < DRIFT_MS }
        onThread { ravi.session.remove(meera.id!!) }
        waitFor("Meera out") { meera.room.phase == Together.Phase.Ended }
        assertEquals(1, ravi.room.members.size)
    }

    /** Knocking when the host leaves, someone is answered by the next one. */
    @Test fun someoneStillWaitingIsAnsweredByTheNewHost() = runBlocking {
        val asha = phone("Asha", hosting = true, ask = true)
        val ravi = phone("Ravi")
        waitFor("Ravi knocks") { asha.room.requests.size == 1 }
        onThread { asha.session.approve(asha.room.requests.single().id) }
        waitFor("Ravi in line") { heirs(ravi.room.members, asha.id).size == 1 }
        val meera = phone("Meera")
        waitFor("Meera waiting for Asha") { meera.room.phase == Together.Phase.Waiting && meera.room.hostName == "Asha" }
        onThread { asha.session.stop(saying = true) }
        waitFor("Meera waiting for Ravi") { ravi.room.requests.map { it.name } == listOf("Meera") && meera.room.hostName == "Ravi" }
        onThread { ravi.session.approve(ravi.room.requests.single().id) }
        waitFor("Meera in step with Ravi") { meera.room.phase == Together.Phase.Live && meera.song == ravi.song }
    }

    /** Someone who paused for themselves would leave the room silent. */
    @Test fun someonePausedForThemselvesIsPassedOver() = runBlocking {
        val (asha, ravi, meera) = three()
        onThread { ravi.session.intercept(Together.Control.PlayPause) }
        waitFor("Ravi last in line") { heirs(asha.room.members, asha.id).map { it.name } == listOf("Meera", "Ravi") }
        onThread { asha.session.stop(saying = true) }
        waitFor("Meera hosting") { meera.hosts }
        waitFor("Ravi with Meera, still paused") { ravi.room.hostName == "Meera" && ravi.room.holding }
        assertFalse(onThread { ravi.player.playWhenReady.value })
    }

    // ---- the rules, on their own ----

    @Test fun theLineIsInTheOrderPeopleCame() {
        val host = Member("h", "Asha", host = true, heir = Member.CAN_HOST)
        val old = Member("o", "Old app")
        val held = Member("p", "Paused", heir = Member.HOST_LAST)
        val a = Member("z", "First", heir = Member.CAN_HOST)
        val b = Member("a", "Second", heir = Member.CAN_HOST)
        assertEquals(listOf(a, b, held), heirs(listOf(host, old, held, a, b), "h"))
        assertTrue("no one to have it", heirs(listOf(host, old), "h").isEmpty())
        // An app from before this says nothing about hosting, so it's never asked to.
        assertEquals(Member.CANT_HOST, (Msg.decode("""{"t":"hello","name":"Old"}""") as Msg.Hello).heir)
    }

    @Test fun everyoneRanksTwoHostsTheSame() {
        val c = Claim(term = 1, rank = 1, since = 100, id = "m")
        assertTrue("later", c.copy(term = 2, rank = 5, since = 900) outranks c)
        assertTrue("nearer the front", c.copy(rank = 0, since = 900) outranks c)
        assertTrue("hosting longer", c.copy(since = 50, id = "z") outranks c)
        assertTrue("then the id", c.copy(id = "a") outranks c)
        listOf(c.copy(term = 2), c.copy(rank = 0), c.copy(since = 50), c.copy(id = "a")).forEach { assertFalse(c outranks it) }
        assertFalse("not itself", c outranks c)
    }

    @Test fun theQueueIsPickedUpFromTheSongPlaying() {
        val t = (0..30).map { Track("t$it", "T$it", "A") }
        val state = Msg.State(1, "h", track = t[1], next = t.subList(2, 12))
        // The longer queue was sent a song ago.
        val queue = Msg.Queue("t0", t.drop(1))
        assertEquals(t.drop(2), upcomingAfter("t1", state, queue))
        // This phone went on to the next song by itself while the host was silent.
        assertEquals(t.drop(5), upcomingAfter("t4", state, queue))
        assertEquals("without it, the songs the state had", t.subList(2, 12), upcomingAfter("t1", state, null))
        // A short queue is all in the state; a longer one from before is out of date.
        assertEquals(listOf(t[2]), upcomingAfter("t1", state.copy(next = listOf(t[2])), queue))
        assertNull(upcomingAfter("other", state, queue))
        assertNull(upcomingAfter(null, state, queue))
    }
}
