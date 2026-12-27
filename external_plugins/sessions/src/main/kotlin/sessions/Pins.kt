package sessions

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.File
import java.io.RandomAccessFile
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.FileChannel
import java.nio.channels.SocketChannel
import java.time.Instant
import java.time.ZoneId

/** A "session" entry of telegram-topics.json: a permanent side session bound to that topic. */
data class Pin(val name: String, val chatId: String, val threadId: Long, val model: String? = null, val effort: String? = null)

/**
 * [held] are the "chatId:threadId" keys whose entry is broken: skipped, but whatever is
 * pinned there stays, so a typo doesn't count as removing the pin.
 */
data class PinConfig(val pins: List<Pin>, val held: Set<String> = emptySet(), val problems: List<String> = emptyList())

/** What the supervisor remembers about one pin between ticks. */
data class PinState(
    val createdAt: Long? = null,
    val strikes: Int = 0,
    /** When the failure relaunches of the last hour happened. */
    val restarts: List<Long> = emptyList(),
    val alerted: Boolean = false,
)

enum class PinAction { NONE, LAUNCH, RESTART, NIGHTLY, ALERT }

data class PinPlan(
    /** Registered pins that left the config. */
    val remove: List<NamedSession>,
    val manage: List<Pin>,
    val skipped: List<String>,
)

/**
 * Keeps every pinned session running. Unlike other side sessions they are never checked
 * in through .alive: that is written at the first delivered message, so a quiet pin would
 * look dead. Health is whether the session's telegram server accepts a connection.
 */
object Pins {
    const val TICK_MS = 60_000L
    const val GRACE_MS = 3 * 60_000L
    const val MAX_STRIKES = 3
    const val MAX_RESTARTS = 4
    const val HOUR_MS = 3_600_000L
    const val IDLE_MS = 10 * 60_000L
    private const val NIGHT_HOUR = 4

    private fun key(chatId: String, threadId: Long) = "$chatId:$threadId"

    // ── Config ───────────────────────────────────────────────────────────────

    /** Null when [text] isn't a JSON object: nothing is known then, not even that pins are gone. */
    internal fun parse(text: String): PinConfig? {
        val root = try { Json.parseToJsonElement(text) as? JsonObject } catch (_: Exception) { null } ?: return null
        val pins = mutableListOf<Pin>()
        val held = mutableSetOf<String>()
        val problems = mutableListOf<String>()
        for ((k, v) in root) {
            val raw = (v as? JsonObject)?.get("session") ?: continue
            fun bad(why: String) { held += k; problems += "pin in \"$k\" skipped: $why" }
            val o = raw as? JsonObject ?: run { bad("\"session\" isn't an object"); null } ?: continue
            val chatId = k.substringBeforeLast(':', "")
            val threadId = k.substringAfterLast(':').toLongOrNull()
            val name = o.str("name")
            val model = o.str("model")
            val effort = o.str("effort")
            when {
                chatId.isEmpty() || threadId == null -> bad("the key isn't chatId:threadId")
                name == null || !Sessions.NAME_RE.matches(name) || name == Sessions.MAIN -> bad("bad name")
                "model" in o && (model == null || !Sessions.MODEL_RE.matches(model)) -> bad("bad model")
                "effort" in o && effort !in Sessions.EFFORTS -> bad("bad effort")
                pins.any { it.name == name } -> bad("name \"$name\" is pinned twice")
                else -> pins += Pin(name, chatId, threadId, model, effort)
            }
        }
        return PinConfig(pins, held, problems)
    }

    /** Null when the file is missing or unparsable. */
    fun configured(): PinConfig? = try { parse(Config.topicsFile.readText()) } catch (_: Exception) { null }

    fun byName(name: String): Pin? = configured()?.pins?.firstOrNull { it.name == name }

    // ── Decisions ────────────────────────────────────────────────────────────

    /** An ordinary session with the pin's name and topic is the pin itself (the flag was lost in a rewrite). */
    internal fun isSameBinding(s: NamedSession, p: Pin) =
        s.name == p.name && s.chatId == p.chatId && s.threadId == p.threadId && s.parent == null

    internal fun plan(config: PinConfig, registry: List<NamedSession>): PinPlan {
        val names = config.pins.map { it.name }.toSet()
        val remove = registry.filter { it.pinned && it.name !in names && key(it.chatId, it.threadId) !in config.held }
        val skipped = mutableListOf<String>()
        val manage = config.pins.filter { p ->
            val namesake = registry.firstOrNull { it.name == p.name }
            val tenant = registry.firstOrNull { !it.pinned && it.name != p.name && it.chatId == p.chatId && it.threadId == p.threadId }
            when {
                namesake != null && !namesake.pinned && !isSameBinding(namesake, p) ->
                    { skipped += "pin \"${p.name}\" skipped: a session has that name"; false }
                tenant != null -> { skipped += "pin \"${p.name}\" skipped: session \"${tenant.name}\" holds its topic"; false }
                else -> true
            }
        }
        return PinPlan(remove, manage, skipped)
    }

    /**
     * One tick for one pin. [registered] is its registry entry, [healthy] whether its socket
     * takes connections (only meaningful with [tmuxAlive]); [idle] is asked only when needed.
     */
    internal fun decide(
        pin: Pin, registered: NamedSession?, tmuxAlive: Boolean, healthy: Boolean, idle: () -> Boolean,
        state: PinState, now: Long, zone: ZoneId,
    ): Pair<PinAction, PinState> {
        // Never seen in this process and not registered: a first launch, not a failure.
        if (registered == null && state.createdAt == null) return PinAction.LAUNCH to state.copy(createdAt = now)
        // The config moved the pin to another topic.
        if (registered != null && (registered.chatId != pin.chatId || registered.threadId != pin.threadId))
            return PinAction.LAUNCH to state.copy(createdAt = now, strikes = 0)

        var s = state
        if (registered != null && registered.createdAt != s.createdAt) s = s.copy(createdAt = registered.createdAt, strikes = 0)
        if (registered != null && tmuxAlive) {
            if (healthy) {
                s = s.copy(strikes = 0, alerted = false)
                return if (registered.createdAt < lastNight(now, zone) && idle()) PinAction.NIGHTLY to s else PinAction.NONE to s
            }
            s = s.copy(strikes = s.strikes + 1)
            if (s.strikes < MAX_STRIKES || now - registered.createdAt < GRACE_MS) return PinAction.NONE to s
        }
        val recent = s.restarts.filter { now - it < HOUR_MS }
        if (recent.size >= MAX_RESTARTS)
            return (if (s.alerted) PinAction.NONE else PinAction.ALERT) to s.copy(restarts = recent, alerted = true)
        return PinAction.RESTART to s.copy(restarts = recent + now, strikes = 0)
    }

    /** The most recent 04:00 in [zone]. */
    internal fun lastNight(now: Long, zone: ZoneId): Long {
        val t = Instant.ofEpochMilli(now).atZone(zone)
        val today = t.toLocalDate().atTime(NIGHT_HOUR, 0).atZone(zone)
        val night = if (today.isAfter(t)) t.toLocalDate().minusDays(1).atTime(NIGHT_HOUR, 0).atZone(zone) else today
        return night.toInstant().toEpochMilli()
    }

    /** [transcriptModified] is null while the session has had no turns. */
    internal fun isIdle(spooled: Int, workers: Int, transcriptModified: Long?, now: Long) =
        spooled == 0 && workers == 0 && (transcriptModified == null || now - transcriptModified >= IDLE_MS)

    // ── Supervisor ───────────────────────────────────────────────────────────

    private var lockChannel: FileChannel? = null
    private val states = mutableMapOf<String, PinState>()
    private var reported = emptyList<String>()

    /** More than one server can be up for a while (plugin updates): only the lock's holder acts. */
    private fun holdLock(): Boolean {
        if (lockChannel != null) return true
        val file = File(Config.stateDir, "sessions/.pins.lock").apply { parentFile.mkdirs() }
        val channel = RandomAccessFile(file, "rw").channel
        if (try { channel.tryLock() } catch (_: Exception) { null } == null) { channel.close(); return false }
        lockChannel = channel
        return true
    }

    private fun releaseLock() {
        lockChannel?.close()
        lockChannel = null
    }

    /** Connects and hangs up: the listener drops a connection that sends no line, so nothing is delivered. */
    internal fun accepts(socket: File): Boolean = try {
        SocketChannel.open(StandardProtocolFamily.UNIX).use { it.connect(UnixDomainSocketAddress.of(socket.path)) }
    } catch (_: Exception) { false }

    suspend fun supervise(scope: CoroutineScope) {
        while (true) {
            try { tick(scope) } catch (e: CancellationException) { throw e } catch (e: Exception) { log("pins: ${e.describe()}") }
            delay(TICK_MS)
        }
    }

    private suspend fun tick(scope: CoroutineScope) {
        // Only Main's server: another Claude has no business launching sessions.
        if (!Config.besidePoller()) return releaseLock()
        if (!holdLock()) return
        val config = configured() ?: return
        val plan = plan(config, Sessions.load())
        val problems = config.problems + plan.skipped
        if (problems != reported) { problems.forEach(::log); reported = problems }

        for (s in plan.remove) {
            log("\"${s.name}\" is no longer pinned: stopping it")
            Sessions.end(s)
            states.remove(s.name)
        }
        for (pin in plan.manage) {
            // One launch per tick: several at once (04:00, a reboot) can be too slow for the startup dialogs' time limit.
            try { if (check(scope, pin)) break }
            catch (e: CancellationException) { throw e } catch (e: Exception) { log("pin \"${pin.name}\": ${e.describe()}") }
        }
    }

    /** True if it launched the session. */
    private suspend fun check(scope: CoroutineScope, pin: Pin): Boolean {
        var s = Sessions.byName(pin.name)
        if (s != null && !s.pinned) {
            if (!isSameBinding(s, pin)) return false
            Sessions.update { all -> all.map { if (it.name == pin.name) it.copy(pinned = true) else it } }
            s = s.copy(pinned = true)
        }
        val tmuxAlive = s != null && Sessions.alive(s)
        val healthy = tmuxAlive && accepts(Sessions.socketOf(pin.name))
        val now = System.currentTimeMillis()
        val (action, state) = decide(pin, s, tmuxAlive, healthy, { idle(s!!, now) }, states[pin.name] ?: PinState(), now, ZoneId.systemDefault())
        states[pin.name] = state
        when (action) {
            PinAction.NONE -> {}
            PinAction.LAUNCH, PinAction.RESTART, PinAction.NIGHTLY -> {
                log("pin \"${pin.name}\": ${action.name.lowercase()}")
                Sessions.startPin(scope, pin)
                return true
            }
            PinAction.ALERT -> alert(pin, s)
        }
        return false
    }

    private fun idle(s: NamedSession, now: Long) = isIdle(
        Sessions.spooled(s.name), Sessions.workersOf(s.name).size,
        s.sessionIds.lastOrNull()?.let { Sessions.transcript(it) }?.lastModified(), now,
    )

    private suspend fun alert(pin: Pin, s: NamedSession?) {
        val pane = s?.let { Sessions.paneText(it.tmux) }?.lines()?.filter { it.isNotBlank() }?.takeLast(8)?.joinToString("\n")
        log("pin \"${pin.name}\" keeps failing; pane:\n$pane")
        val esc = pane.orEmpty().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val screen = if (pane == null) "Its tmux session is gone." else "Last screen:\n<pre>$esc</pre>"
        try {
            Telegram.send(pin.chatId, "⚠️ Pinned session \"${pin.name}\" keeps failing: $MAX_RESTARTS restarts within an hour, pausing. $screen",
                Sessions.mainThread(pin.chatId), html = true)
        } catch (e: Exception) {
            log("pin failure post failed: ${e.describe()}")
            states[pin.name]?.let { states[pin.name] = it.copy(alerted = false) }
        }
    }
}
