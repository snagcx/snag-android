package cx.snag.internal

import cx.snag.SnagJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Saved between launches: how often each level was started, and the level being played. */
@Serializable
internal data class LevelState(val attempts: Map<Int, Int> = emptyMap(), val open: Open? = null) {
    /** `seconds`: active time up to the last pause, background or save. `savedAt`: when that was (epoch ms). */
    @Serializable
    data class Open(val level: Int, val attempt: Int, val seconds: Double, @SerialName("saved_at") val savedAt: Long)
}

/**
 * Levels (backend docs/GAME_REPORTS.md): counts attempts per level (they survive a relaunch), measures play time
 * without pauses and background, and gives each start at most one ending. Same rules as the iOS SDK's LevelTracker.
 */
internal class LevelTracker(
    private val kv: KeyValueStore,
    ns: String,
    private val now: () -> Long = System::currentTimeMillis,
    /** Milliseconds on a clock that wall-clock changes can't move. */
    private val uptime: () -> Long = { System.nanoTime() / 1_000_000 },
    private val record: (String, Map<String, Any?>, Long) -> Unit,
) {
    enum class Pause { GAME, BACKGROUND }

    private val key = "$ns.levels"
    private var state = kv.get(key)?.let {
        try { SnagJson.decodeFromString(LevelState.serializer(), it) } catch (_: Exception) { null }
    } ?: LevelState()
    /** When the clock last started running (null while paused or with no level open). */
    private var runningSince: Long? = null
    private val pauses = mutableSetOf<Pause>()

    /** At launch: a level still open belongs to a process that was killed mid-level. */
    @Synchronized fun recoverKilled() {
        val o = state.open ?: return
        if (runningSince != null || pauses.isNotEmpty()) return
        save(state.copy(open = null))
        // Killed before anything was saved (a crash in the first run of play): how long it lasted isn't known.
        send("level_quit", o, emptyMap(), o.savedAt, duration = o.seconds > 0)
    }

    @Synchronized fun start(level: Int) {
        if (level < 0) { Log.w { "Snag.levelStarted ignored: a level number can't be negative" }; return }
        val at = now()
        state.open?.let { send("level_quit", closed(it), emptyMap(), at) }
        val attempt = (state.attempts[level] ?: 0) + 1
        pauses.remove(Pause.GAME)
        runningSince = if (pauses.isEmpty()) uptime() else null
        save(LevelState(state.attempts + (level to attempt), LevelState.Open(level, attempt, 0.0, at)))
        record("level_started", mapOf("level" to level, "attempt" to attempt), at)
    }

    @Synchronized fun end(level: Int, name: String, extra: Map<String, Any?> = emptyMap()) {
        val o = state.open?.takeIf { it.level == level } ?: run {
            Log.w { "$name for level $level ignored: call Snag.levelStarted($level) first, and end each start once" }
            return
        }
        val done = closed(o)
        runningSince = null
        pauses.remove(Pause.GAME)
        save(state.copy(open = null))
        send(name, done, extra, now())
    }

    @Synchronized fun pause(why: Pause) {
        // A pause with no level open says nothing about the next one; being in the background does.
        if (state.open == null && why != Pause.BACKGROUND) return
        pauses += why
        val o = state.open ?: return
        val saved = closed(o).copy(savedAt = now())
        runningSince = null
        save(state.copy(open = saved))
    }

    @Synchronized fun resume(why: Pause) {
        pauses -= why
        if (state.open != null && pauses.isEmpty() && runningSince == null) runningSince = uptime()
    }

    /** Logout, a user switch or an erased user: the next player starts from attempt 1. */
    @Synchronized fun reset() {
        state = LevelState()
        runningSince = null
        pauses.remove(Pause.GAME)
        kv.put(key, null)
    }

    private fun save(s: LevelState) {
        state = s
        kv.put(key, SnagJson.encodeToString(LevelState.serializer(), s))
    }

    /** [o] with the running time added. */
    private fun closed(o: LevelState.Open) =
        runningSince?.let { o.copy(seconds = o.seconds + maxOf(0L, uptime() - it) / 1000.0) } ?: o

    private fun send(name: String, o: LevelState.Open, extra: Map<String, Any?>, at: Long, duration: Boolean = true) {
        val p = extra + mapOf("level" to o.level, "attempt" to o.attempt)
        record(name, if (duration) p + ("duration_s" to rounded(o.seconds)) else p, at)
    }

    companion object {
        fun rounded(seconds: Double) = Math.round(seconds * 10) / 10.0
    }
}
