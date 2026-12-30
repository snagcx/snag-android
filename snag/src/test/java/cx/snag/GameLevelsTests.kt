package cx.snag

import cx.snag.internal.LevelTracker
import cx.snag.internal.LevelTracker.Pause
import cx.snag.internal.MemoryStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Attempts, durations and "one ending per start" (backend docs/GAME_REPORTS.md). Mirrors the iOS GameLevelsTests. */
class GameLevelsTests {
    private data class Sent(val name: String, val props: Map<String, Any?>, val at: Long)

    private val kv = MemoryStore()
    private val sent = mutableListOf<Sent>()
    private var wall = 1_800_000_000_000L
    private var clock = 1_000_000L

    /** A tracker as a fresh process would make it. */
    private fun launch() = LevelTracker(kv, "snag.test", { wall }, { clock }) { n, p, at -> sent += Sent(n, p, at) }
    private fun pass(seconds: Double) { val ms = Math.round(seconds * 1000); wall += ms; clock += ms }
    private val names get() = sent.map { it.name }

    @Test fun attemptsCountPerLevelAndSurviveARelaunch() {
        var t = launch()
        t.start(1); t.end(1, "level_failed")
        t.start(1); t.end(1, "level_completed", mapOf("score" to 900))
        assertEquals(2, sent.last().props["attempt"]); assertEquals(900, sent.last().props["score"])
        t.start(2)
        assertEquals(1, sent.last().props["attempt"])
        t.end(2, "level_failed")
        t = launch(); t.recoverKilled()
        assertEquals(6, sent.size) // nothing was open, so nothing is sent at launch
        t.start(2)
        assertEquals(2, sent.last().props["attempt"])
    }

    @Test fun oneEndingPerStart() {
        val t = launch()
        t.end(1, "level_completed") // never started
        t.start(1)
        t.end(2, "level_completed") // another level
        t.end(1, "level_completed"); t.end(1, "level_failed"); t.end(1, "level_quit")
        assertEquals(listOf("level_started", "level_completed"), names)
    }

    @Test fun startingAnotherLevelQuitsTheOpenOne() {
        val t = launch()
        t.start(1); pass(12.0); t.start(1)
        assertEquals(listOf("level_started", "level_quit", "level_started"), names)
        assertEquals(mapOf("level" to 1, "attempt" to 1, "duration_s" to 12.0), sent[1].props)
        assertEquals(2, sent[2].props["attempt"])
    }

    @Test fun durationLeavesOutPausesAndBackground() {
        val t = launch()
        t.start(3); pass(10.0)
        t.pause(Pause.GAME); pass(100.0)
        t.pause(Pause.BACKGROUND); pass(1000.0) // backgrounded from the pause menu
        t.resume(Pause.BACKGROUND); pass(50.0) // still paused
        t.resume(Pause.GAME); pass(5.26)
        t.end(3, "level_completed")
        assertEquals(15.3, sent.last().props["duration_s"])
        assertEquals(listOf("level_started", "level_completed"), names) // going to the background isn't a quit
        t.start(4); pass(2.0); t.end(4, "level_failed")
        assertEquals(2.0, sent.last().props["duration_s"])
    }

    @Test fun killedMidLevelSendsQuitOnNextLaunch() {
        var t = launch()
        t.start(5); pass(20.0); t.pause(Pause.BACKGROUND)
        val left = wall
        pass(86_400.0)
        t = launch(); t.recoverKilled()
        assertEquals(Sent("level_quit", mapOf("level" to 5, "attempt" to 1, "duration_s" to 20.0), left), sent.last())
        t.recoverKilled(); t.end(5, "level_completed")
        assertEquals(listOf("level_started", "level_quit"), names)
        // A crash before anything was saved: the time played isn't known, so none is claimed.
        t.start(5); pass(8.0)
        t = launch(); t.recoverKilled()
        assertEquals(mapOf("level" to 5, "attempt" to 2), sent.last().props)
    }

    @Test fun resetStartsTheNextPlayerFromAttemptOne() {
        val t = launch()
        t.start(1); t.reset()
        assertNull(kv.get("snag.test.levels"))
        t.start(1)
        assertEquals(listOf("level_started", "level_started"), names)
        assertEquals(1, sent.last().props["attempt"])
        t.start(-1)
        assertEquals(2, names.size)
    }

    @Test fun publicCallsReachTheServer() {
        val e = TestEnv(options = SnagOptions(flushAt = 100, flushIntervalSeconds = 3600, autoCapture = false))
        try {
            Snag.tutorialCompleted(41.26)
            Snag.levelStarted(1); Snag.levelPaused(); Snag.levelResumed(); Snag.levelFailed(1, reason = "time_up")
            Snag.levelStarted(1); Snag.levelCompleted(1, score = 1200)
            Snag.levelStarted(2); Snag.levelQuit(2)
            fun got() = e.api.calls("POST /v1/sdk/events").flatMap { r -> (r.json!!["events"] as JsonArray).map { it as JsonObject } }
            eventually { block { e.core.queue.flush() }; assertEquals(7, got().size) }
            assertEquals(listOf("tutorial_completed", "level_started", "level_failed", "level_started", "level_completed",
                "level_started", "level_quit"), got().map { it["name"]!!.jsonPrimitive.content })
            val p = got().map { it["properties"] as JsonObject }
            assertEquals(41.3, p[0]["duration_s"]!!.jsonPrimitive.double, 0.0)
            assertEquals("time_up", p[2]["reason"]!!.jsonPrimitive.content)
            assertEquals(2, p[4]["attempt"]!!.jsonPrimitive.int)
            assertEquals(1200, p[4]["score"]!!.jsonPrimitive.int)
            // Logging out starts the next player afresh.
            Snag.levelStarted(1); e.core.retireIdentity(); Snag.levelStarted(1)
            assertEquals(1, e.core.levels.let { SnagJson.decodeFromString(cx.snag.internal.LevelState.serializer(),
                e.kv.get("${e.core.identity.ns}.levels")!!).attempts[1] })
        } finally { e.close() }
    }
}
