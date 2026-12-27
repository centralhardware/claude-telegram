package sessions

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PinsTest {
    private val zone = ZoneOffset.UTC
    private fun at(day: Int, hour: Int, minute: Int = 0) = LocalDateTime.of(2026, 5, day, hour, minute).toInstant(zone).toEpochMilli()

    private val min = 60_000L
    private val now = at(10, 12)
    private val pin = Pin("coffee", "1", 7, "sonnet", "low")
    private fun session(createdAt: Long = now - 30 * min, pinned: Boolean = true, name: String = "coffee", thread: Long = 7) =
        NamedSession(name, "1", thread, "tg-$name", createdAt, pinned = pinned)

    private fun decide(
        s: NamedSession?, state: PinState = PinState(), tmux: Boolean = true, healthy: Boolean = true,
        idle: Boolean = true, time: Long = now,
    ) = Pins.decide(pin, s, tmux, healthy, { idle }, state, time, zone)

    @Test fun parsesPins() {
        val c = Pins.parse("""{
            "1:7": {"name": "Coffee", "session": {"name": "coffee", "model": "sonnet", "effort": "low"}},
            "-100:8": {"session": {"name": "meals"}},
            "1:9": {"name": "Main"}
        }""")!!
        assertEquals(listOf(pin, Pin("meals", "-100", 8)), c.pins)
        assertTrue(c.held.isEmpty())
    }

    @Test fun skipsBrokenEntries() {
        val c = Pins.parse("""{
            "1:1": {"session": {"name": "main"}},
            "1:2": {"session": {"name": "Bad Name"}},
            "1:3": {"session": {"name": "a", "effort": "huge"}},
            "1:4": {"session": {"name": "b", "model": "x y"}},
            "1:5": {"session": "c"},
            "nothread": {"session": {"name": "d"}},
            "1:6": {"session": {"name": "e"}},
            "1:7": {"session": {"name": "e"}}
        }""")!!
        assertEquals(listOf("e"), c.pins.map { it.name })
        assertEquals(setOf("1:1", "1:2", "1:3", "1:4", "1:5", "nothread", "1:7"), c.held)
        assertEquals(7, c.problems.size)
    }

    @Test fun unparsableConfigIsUnknownNotEmpty() {
        for (text in listOf("", "{", "[]", "{\"1:7\": ")) assertNull(Pins.parse(text))
        assertEquals(emptyList(), Pins.parse("{}")!!.pins)
    }

    @Test fun removesOnlyPinsThatLeftTheConfig() {
        val registry = listOf(session(), session(name = "other", pinned = false, thread = 8))
        assertEquals(listOf("coffee"), Pins.plan(PinConfig(emptyList()), registry).remove.map { it.name })
        assertTrue(Pins.plan(PinConfig(listOf(pin)), registry).remove.isEmpty())
        assertTrue(Pins.plan(PinConfig(emptyList(), held = setOf("1:7")), registry).remove.isEmpty())
    }

    @Test fun leavesOrdinarySessionsAlone() {
        val config = PinConfig(listOf(pin))
        assertTrue(Pins.plan(config, listOf(session(pinned = false, thread = 99))).manage.isEmpty())
        assertTrue(Pins.plan(config, listOf(session(pinned = false, name = "other"))).manage.isEmpty())
        // Same name and topic: the pin itself, with the flag lost.
        assertEquals(listOf(pin), Pins.plan(config, listOf(session(pinned = false))).manage)
    }

    @Test fun launchesAMissingPin() {
        assertEquals(PinAction.LAUNCH, decide(null, tmux = false, healthy = false).first)
        assertTrue(decide(null, tmux = false).second.restarts.isEmpty())
        assertEquals(PinAction.RESTART, decide(session(), tmux = false, healthy = false).first)
        assertEquals(PinAction.LAUNCH, decide(session(thread = 8)).first)
    }

    @Test fun restartsAfterThreeStrikes() {
        var state = PinState()
        val s = session()
        repeat(2) {
            val (action, next) = decide(s, state, healthy = false)
            assertEquals(PinAction.NONE, action)
            state = next
        }
        assertEquals(PinAction.RESTART, decide(s, state, healthy = false).first)
        // A healthy tick starts the count again, and so does a new launch.
        assertEquals(0, decide(s, state).second.strikes)
        assertEquals(PinAction.NONE, decide(session(createdAt = now - 20 * min), state, healthy = false).first)
    }

    @Test fun waitsOutTheGrace() {
        val s = session(createdAt = now - 2 * min)
        val state = PinState(createdAt = s.createdAt, strikes = 5)
        assertEquals(PinAction.NONE, decide(s, state, healthy = false).first)
        assertEquals(PinAction.RESTART, decide(s, state, healthy = false, time = now + min).first)
    }

    @Test fun limitsRestartsAndAlertsOnce() {
        val s = session()
        var state = PinState()
        repeat(4) {
            val (action, next) = decide(s, state, tmux = false, healthy = false, time = now + it * min)
            assertEquals(PinAction.RESTART, action)
            state = next
        }
        val (first, alerted) = decide(s, state, tmux = false, healthy = false, time = now + 5 * min)
        assertEquals(PinAction.ALERT, first)
        assertEquals(PinAction.NONE, decide(s, alerted, tmux = false, healthy = false, time = now + 6 * min).first)
        assertEquals(PinAction.RESTART, decide(s, alerted, tmux = false, healthy = false, time = now + 61 * min).first)
        assertFalse(decide(s, alerted, time = now + 6 * min).second.alerted)
    }

    @Test fun startsAfreshAfterFourWhenIdle() {
        val old = session(createdAt = at(10, 3))
        assertEquals(PinAction.NIGHTLY, decide(old).first)
        assertTrue(decide(old).second.restarts.isEmpty())
        assertEquals(PinAction.NONE, decide(old, idle = false).first)
        assertEquals(PinAction.NONE, decide(session(createdAt = at(10, 5))).first)
        // Before 04:00 the latest one is yesterday's.
        assertEquals(PinAction.NONE, decide(session(createdAt = at(9, 5)), time = at(10, 3)).first)
        assertEquals(PinAction.NIGHTLY, decide(session(createdAt = at(9, 3)), time = at(10, 3)).first)
    }

    @Test fun idleNeedsAQuietSession() {
        assertTrue(Pins.isIdle(0, 0, null, now))
        assertTrue(Pins.isIdle(0, 0, now - 10 * min, now))
        assertFalse(Pins.isIdle(0, 0, now - 9 * min, now))
        assertFalse(Pins.isIdle(1, 0, null, now))
        assertFalse(Pins.isIdle(0, 1, null, now))
    }

    @Test fun neverDropsAPin() = runBlocking {
        assertFalse(Sessions.drop(session()))
    }

    @Test fun probeDeliversNothing() = runBlocking {
        val dir = Files.createTempDirectory("pins").toFile()
        try {
            val socket = dir.resolve("a.sock")
            assertFalse(Pins.accepts(socket))
            val got = Channel<String>(Channel.UNLIMITED)
            val listener = launch { Ipc.listen(socket) { got.trySend(it); Ipc.TAKEN } }
            withTimeout(5_000) { while (!Pins.accepts(socket)) delay(20) }
            assertTrue(withContext(Dispatchers.IO) { Ipc.send(socket, "real") })
            assertEquals("real", got.receive())
            assertTrue(got.tryReceive().isFailure)
            listener.cancelAndJoin()
            assertFalse(Pins.accepts(socket))
        } finally { dir.deleteRecursively() }
        Unit
    }
}
