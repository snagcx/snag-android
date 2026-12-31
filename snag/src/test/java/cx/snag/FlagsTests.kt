package cx.snag

import cx.snag.internal.SdkConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.util.concurrent.TimeUnit

/** Feature flags and remote config (backend docs/FEATURE_FLAGS.md, "SDK public API"). */
class FlagsTests {
    private var env: TestEnv? = null
    private val handles = mutableListOf<Closeable>()
    private fun env() = TestEnv(options = SnagOptions(flushAt = 100, flushIntervalSeconds = 3600, autoCapture = false)).also { env = it }

    @After fun tearDown() { handles.forEach { it.close() }; env?.close() }

    private val values = """
        "b": {"value": true, "variant": "on"},
        "s": {"value": "Start your free week", "variant": "v2"},
        "sb": {"value": "true", "variant": "v1"},
        "i": {"value": 42, "variant": "v1"},
        "big": {"value": 10000000000, "variant": "v1"},
        "d": {"value": 1.5, "variant": "v1"},
        "whole": {"value": 3.0, "variant": "v1"},
        "obj": {"value": {"title": "Hi", "items": [1, 2]}, "variant": "v1"},
        "arr": {"value": ["a", "b"], "variant": "v1"},
        "nul": {"value": null, "variant": "default"}
    """

    private fun flagsResponse(e: TestEnv, etag: String, body: String = values, checkAgainIn: Int = 300) =
        e.api.json(200, """{"flags": {$body}, "check_again_in": $checkAgainIn, "etag": "$etag"}""")

    private fun fetch(e: TestEnv, etag: String = "e1", body: String = values) {
        e.api.enqueue("GET /v1/sdk/flags", flagsResponse(e, etag, body))
        block { e.core.flags.refresh() }
    }

    private fun flagCalls(e: TestEnv) = e.api.calls("GET /v1/sdk/flags").size

    private fun sent(e: TestEnv): List<JsonObject> =
        e.api.calls("POST /v1/sdk/events").flatMap { r -> (r.json!!["events"] as JsonArray).map { it as JsonObject } }

    private fun exposures(e: TestEnv, n: Int): List<Pair<String, String?>> {
        eventually {
            block { e.core.queue.flush() }
            assertEquals(n, sent(e).count { it["name"]!!.jsonPrimitive.content == "snag_flag_exposed" })
        }
        return sent(e).filter { it["name"]!!.jsonPrimitive.content == "snag_flag_exposed" }.map {
            val p = it["properties"] as JsonObject
            p["flag"]!!.jsonPrimitive.content to (p["variant"]?.takeUnless { v -> v is JsonNull }?.jsonPrimitive?.content)
        }
    }

    @Test fun readsReturnDefaultsBeforeAnyFetchAndWhenNotConfigured() {
        val e = env()
        assertFalse(Snag.flag("b"))
        assertTrue(Snag.flag("b", true))
        assertEquals("x", Snag.config("s", "x"))
        assertNull(Snag.configJson("obj"))
        assertNull(Snag.flagVariant("b"))
        assertTrue(Snag.flags().isEmpty())
        assertEquals(0, flagCalls(e))
        Snag.core = null
        assertEquals(7, Snag.config("i", 7))
        assertTrue(Snag.flags().isEmpty())
    }

    @Test fun typeMatching() {
        val e = env()
        fetch(e)
        val req = e.api.calls("GET /v1/sdk/flags").single()
        assertEquals("pk_test_abcdefghijkl", req.headers["X-Snag-App-Key"])
        assertEquals("tok_1", req.token)

        // Booleans: only a JSON bool (not the string "true").
        assertTrue(Snag.flag("b", false))
        assertTrue(Snag.config("b", false))
        assertFalse(Snag.flag("sb", false))
        assertFalse(Snag.flag("s", false))
        assertFalse(Snag.flag("missing"))
        // Strings: only a JSON string.
        assertEquals("Start your free week", Snag.config("s", "x"))
        assertEquals("true", Snag.config("sb", "x"))
        assertEquals("x", Snag.config("i", "x"))
        assertEquals("x", Snag.config("b", "x"))
        assertEquals("x", Snag.config("nul", "x"))
        // Numbers: integral → Int/Long (in range), any number → Double.
        assertEquals(42, Snag.config("i", 0))
        assertEquals(42L, Snag.config("i", 0L))
        assertEquals(42.0, Snag.config("i", 0.0), 0.0)
        assertEquals(3, Snag.config("whole", 0))
        assertEquals(-1, Snag.config("big", -1))
        assertEquals(10_000_000_000L, Snag.config("big", 0L))
        assertEquals(-1, Snag.config("d", -1))
        assertEquals(-1L, Snag.config("d", -1L))
        assertEquals(1.5, Snag.config("d", 0.0), 0.0)
        assertEquals(7, Snag.config("s", 7))
        assertEquals(7, Snag.config("b", 7))
        assertEquals(7, Snag.config("missing", 7))
        // JSON: objects and arrays only.
        val obj = Snag.configJson("obj") as JSONObject
        assertEquals("Hi", obj.getString("title"))
        assertEquals(2, obj.getJSONArray("items").length())
        assertEquals(listOf("a", "b"), (Snag.configJson("arr") as JSONArray).let { a -> (0 until a.length()).map { a.getString(it) } })
        assertNull(Snag.configJson("s"))
        assertNull(Snag.configJson("nul"))
        assertNull(Snag.configJson("missing"))
        assertEquals("v1", Snag.flagVariant("obj"))
        assertEquals("on", Snag.flagVariant("b"))
        assertNull(Snag.flagVariant("missing"))

        val all = Snag.flags()
        assertEquals(10, all.size)
        assertEquals(true, all["b"]); assertEquals("true", all["sb"]); assertEquals(42, all["i"])
        assertEquals(10_000_000_000L, all["big"]); assertEquals(1.5, all["d"]); assertEquals(3, all["whole"])
        assertTrue(all["obj"] is JSONObject); assertTrue(all["arr"] is JSONArray)
        assertTrue(all.containsKey("nul")); assertNull(all["nul"])
    }

    @Test fun cachePersistsAcrossAFreshCore() {
        val e = env()
        fetch(e)
        var calls = 0
        handles += Snag.addFlagsListener { calls++ }
        assertEquals(0, calls)
        e.core.shutdown()
        val again = e.make(SnagOptions(flushAt = 100, flushIntervalSeconds = 3600, autoCapture = false))
        assertTrue(Snag.flag("b"))
        assertEquals("Start your free week", Snag.config("s", ""))
        assertEquals("e1", again.flags.snapshot.etag)
        assertEquals(1, flagCalls(e))
        assertEquals(0, calls) // the load from disk doesn't notify
        // Same etag from the network: still no notification.
        e.api.enqueue("GET /v1/sdk/flags", flagsResponse(e, "e1"))
        block { again.flags.refresh() }
        assertEquals(0, calls)
        again.shutdown()
    }

    @Test fun cacheForAnotherUserIsNotLoaded() {
        val e = env()
        fetch(e)
        e.core.shutdown()
        e.core.identity.retire() // signed out, then in as another user, since the fetch
        e.core.identity.userId = "someone_else"
        val again = e.make()
        assertFalse(Snag.flag("b"))
        assertTrue(Snag.flags().isEmpty())
        again.shutdown()
    }

    /** The anonymous profile merges into the user at the first identify, so its values are still theirs. */
    @Test fun anonymousCacheIsKeptAfterIdentifyAcrossARelaunch() {
        val e = env()
        fetch(e)
        e.api.always("GET /v1/sdk/flags", e.api.error(500, "server_error")) // the refetch after identify fails
        block { e.core.identify("u1", null, null) }
        eventually { assertEquals(2, flagCalls(e)) }
        e.core.shutdown()
        val again = e.make(SnagOptions(flushAt = 100, flushIntervalSeconds = 3600, autoCapture = false))
        assertTrue(Snag.flag("b"))
        assertEquals("e1", again.flags.snapshot.etag)
        again.shutdown()
    }

    @Test fun cacheWrittenByAnOlderVersionForAnAnonymousUserIsLoaded() {
        val e = env()
        e.core.shutdown()
        e.kv.put("${e.core.identity.ns}.flags", """{"flags": {"b": {"value": true, "variant": "on"}}, "etag": "old", "fetched_at": 1, "check_again_in": 300}""")
        val again = e.make()
        assertTrue(Snag.flag("b"))
        again.shutdown()
        e.core.identity.userId = "u1" // an older version saved signed-in users by id: no owner means it wasn't theirs
        val signedIn = e.make()
        assertFalse(Snag.flag("b"))
        signedIn.shutdown()
    }

    /** A response that comes back after the user changed was the previous user's: fetch again instead of applying it. */
    @Test fun aResponseForThePreviousUserIsDroppedAndFetchedAgain() {
        val e = env()
        block { e.core.openSession() }
        eventually { assertEquals(1, flagCalls(e)) }
        var calls = 0
        handles += Snag.addFlagsListener { calls++ }
        e.api.enqueue("GET /v1/sdk/flags", flagsResponse(e, "e_old").setBodyDelay(400, TimeUnit.MILLISECONDS))
        e.api.always("GET /v1/sdk/flags", flagsResponse(e, "e_new", """"b": {"value": false, "variant": "off"}"""))
        var result: Map<String, Any?>? = null
        val t = Thread { result = block { e.core.flags.refresh() } }.also { it.start() }
        eventually { assertEquals(2, flagCalls(e)) }
        e.core.flags.invalidateFetches() // what identify() does while that request is out
        t.join(4000)
        assertEquals("e_new", e.core.flags.snapshot.etag)
        assertEquals(false, result!!["b"])
        assertEquals(3, flagCalls(e))
        assertEquals(1, calls) // the listeners never saw the dropped response
    }

    /** Between logout() and the new user's session, nothing is fetched or applied. */
    @Test fun nothingIsFetchedInTheMiddleOfAUserChange() {
        val e = env()
        fetch(e)
        e.api.enqueue("POST /v1/sdk/session", e.api.session().setBodyDelay(400, TimeUnit.MILLISECONDS))
        e.api.always("GET /v1/sdk/flags", flagsResponse(e, "e2", """"b": {"value": false, "variant": "off"}"""))
        Snag.logout() // returns at once; the anonymous session is still opening
        assertTrue(block { e.core.flags.refresh() }.isEmpty())
        assertEquals(1, flagCalls(e))
        assertFalse(Snag.flag("b"))
        eventually { assertEquals("e2", e.core.flags.snapshot.etag) } // logout's own fetch, once the session is in place
        assertEquals(2, flagCalls(e))
    }

    @Test fun exposureOncePerKeyPerSessionOnlyWhenTheCachedValueIsUsed() {
        val e = env()
        e.core.beginAnalyticsSession()
        fetch(e, body = values + """, "nv": {"value": 5}""")
        Snag.flags() // never an exposure
        // Type mismatches fall back to the default and record nothing; nor do misses or empty variant/JSON reads.
        assertEquals("x", Snag.config("i", "x")); assertFalse(Snag.flag("s")); assertEquals(0, Snag.config("d", 0))
        assertNull(Snag.configJson("s")); assertNull(Snag.configJson("nul")); assertNull(Snag.flagVariant("nv"))
        Snag.config("missing", "x"); Snag.configJson("missing"); Snag.flagVariant("missing")
        Snag.track("marker")
        eventually { block { e.core.queue.flush() }; assertTrue(sent(e).any { it["name"]!!.jsonPrimitive.content == "marker" }) }
        assertEquals(emptyList<Pair<String, String?>>(), exposures(e, 0))
        // Reads that return the cached value: once per key.
        assertTrue(Snag.flag("b"))
        Snag.flag("b"); Snag.config("b", false); Snag.flagVariant("b")
        Snag.config("s", "x"); Snag.config("s", "x")
        assertTrue(Snag.configJson("obj") is JSONObject)
        assertEquals(5, Snag.config("nv", 0)) // no variant: sent as null
        assertEquals(listOf("b" to "on", "s" to "v2", "obj" to "v1", "nv" to null), exposures(e, 4))
        // A new analytics session: each key is exposed again, once.
        e.core.beginAnalyticsSession()
        Snag.flag("b"); Snag.flag("b")
        assertEquals(listOf("b" to "on", "s" to "v2", "obj" to "v1", "nv" to null, "b" to "on"), exposures(e, 5))
    }

    @Test fun exposuresResetWhenTheUserChanges() {
        val e = env()
        e.core.beginAnalyticsSession()
        fetch(e)
        Snag.flag("b")
        assertEquals(1, exposures(e, 1).size)
        // Logout in the same analytics session: the new user's first read is recorded.
        e.api.enqueue("GET /v1/sdk/flags", flagsResponse(e, "e2"))
        block { e.core.logout() }
        eventually { assertEquals("e2", e.core.flags.snapshot.etag) }
        Snag.flag("b"); Snag.flag("b")
        assertEquals(2, exposures(e, 2).size)
        // Identify as u1 (merges the anonymous user: no reset), then as u2 (a different user: reset).
        e.api.enqueue("GET /v1/sdk/flags", flagsResponse(e, "e3"))
        block { e.core.identify("u1", null, null) }
        eventually { assertEquals("e3", e.core.flags.snapshot.etag) }
        Snag.flag("b")
        e.api.enqueue("GET /v1/sdk/flags", flagsResponse(e, "e4"))
        block { e.core.identify("u2", null, null) }
        eventually { assertEquals("e4", e.core.flags.snapshot.etag) }
        Snag.flag("b"); Snag.flag("b")
        assertEquals(List(3) { "b" to "on" }, exposures(e, 3))
    }

    /** Without an etag on one side the values themselves are compared, so the same values don't notify. */
    @Test fun listenerDoesNotFireForTheSameValuesWhenAnEtagIsMissing() {
        val e = env()
        fetch(e)
        var calls = 0
        handles += Snag.addFlagsListener { calls++ }
        e.api.enqueue("GET /v1/sdk/flags", e.api.json(200, """{"flags": {$values}, "check_again_in": 0}"""))
        block { e.core.flags.refresh() }
        assertEquals(0, calls)
        assertEquals(0L, e.core.flags.snapshot.checkAgainInSeconds) // zero means "check on every foreground"
        e.api.enqueue("GET /v1/sdk/flags", e.api.json(200, """{"flags": {"b": {"value": false, "variant": "off"}}}"""))
        block { e.core.flags.refresh() }
        assertEquals(1, calls)
    }

    @Test fun identifyingAsAnotherUserClearsValuesBeforeFetching() {
        val e = env()
        fetch(e)
        e.api.always("GET /v1/sdk/flags", e.api.error(500, "server_error"))
        block { e.core.identify("u1", null, null) } // anonymous → identified: the same person, values kept
        eventually { assertEquals(2, flagCalls(e)) }
        assertTrue(Snag.flag("b"))
        block { e.core.identify("u2", null, null) } // a different user: cleared, and the failed fetch doesn't restore
        assertFalse(Snag.flag("b"))
        assertTrue(Snag.flags().isEmpty())
        eventually { assertEquals(3, flagCalls(e)) }
        assertFalse(Snag.flag("b"))
        assertNull(e.kv.get("${e.core.identity.ns}.flags"))
    }

    @Test fun logoutClearsValuesAndFetchesForTheNewUser() {
        val e = env()
        fetch(e)
        assertTrue(Snag.flag("b"))
        e.api.enqueue("GET /v1/sdk/flags", flagsResponse(e, "e2", """"b": {"value": false, "variant": "off"}"""))
        block { e.core.logout() }
        eventually { assertEquals("e2", e.core.flags.snapshot.etag) }
        assertEquals("off", Snag.flagVariant("b"))
        val calls = e.api.calls("GET /v1/sdk/flags")
        assertEquals(2, calls.size)
        assertTrue(calls[1].token != calls[0].token)
    }

    @Test fun killSwitchSkipsFetchButKeepsTheCache() {
        val e = env()
        fetch(e)
        e.core.applyConfig(SdkConfig(enabled = false))
        block { e.core.flags.refreshQuietly() }
        block { e.core.flags.refreshIfDue() }
        var result: Result<Map<String, Any?>>? = null
        Snag.refreshFlags { result = it }
        eventually { assertTrue(result != null) }
        assertTrue(result!!.isFailure)
        assertEquals(1, flagCalls(e))
        assertTrue(Snag.flag("b"))
    }

    @Test fun foregroundFetchesOnlyAfterCheckAgainIn() {
        val e = env()
        val now = System.currentTimeMillis()
        e.core.api.clock = { now }
        fetch(e)
        block { e.core.flags.refreshIfDue() }
        assertEquals(1, flagCalls(e))
        e.core.api.clock = { now + 301_000 }
        e.api.enqueue("GET /v1/sdk/flags", flagsResponse(e, "e1"))
        block { e.core.flags.refreshIfDue() }
        assertEquals(2, flagCalls(e))
    }

    @Test fun listenerFiresOnEtagChangeOnly() {
        val e = env()
        val seen = mutableListOf<Map<String, Any?>>()
        val handle = Snag.addFlagsListener { seen += it }
        handles += handle
        fetch(e, "e1") // first fetch: values changed from nothing
        assertEquals(1, seen.size)
        assertEquals(true, seen[0]["b"])
        fetch(e, "e1")
        assertEquals(1, seen.size)
        fetch(e, "e2", """"b": {"value": false, "variant": "off"}""")
        assertEquals(2, seen.size)
        assertEquals(false, seen[1]["b"])
        // A failed fetch changes nothing.
        e.api.enqueue("GET /v1/sdk/flags", e.api.error(500, "server_error"))
        block { e.core.flags.refreshQuietly() }
        assertEquals(2, seen.size)
        assertEquals("e2", e.core.flags.snapshot.etag)
        handle.close()
        fetch(e, "e3")
        assertEquals(2, seen.size)
    }
}
