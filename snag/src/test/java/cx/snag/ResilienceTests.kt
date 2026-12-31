package cx.snag

import cx.snag.internal.ApiClient
import cx.snag.internal.SdkConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/** sdk-resilience.md §4: outages, Retry-After, kill switch, mid-session sdk_disabled, jitter. */
class ResilienceTests {
    private var env: TestEnv? = null
    private val extra = mutableListOf<() -> Unit>()
    // These count exact events: no app_opened.
    private fun env(options: SnagOptions = SnagOptions(flushAt = 100, flushIntervalSeconds = 3600, autoCapture = false)) = TestEnv(options = options).also { env = it }

    @After fun tearDown() { extra.forEach { runCatching { it() } }; env?.close() }

    private fun config(enabled: Boolean, checkAgain: Int = 3600, minFlush: Int = 0) =
        """{"enabled":$enabled,"check_again_in":$checkAgain,"min_flush_interval_seconds":$minFlush}"""

    private fun eventNames(api: FakeApi): List<String> = api.calls("POST /v1/sdk/events").flatMap { r ->
        (r.json!!["events"] as JsonArray).map { (it as JsonObject)["name"]!!.jsonPrimitive.content }
    }

    private fun apiError(r: Result<*>): SnagError.Api? = r.exceptionOrNull() as? SnagError.Api

    /** Calls every public method; returns each completion's result by name. Nothing may throw. */
    private fun callEverything(e: TestEnv): Map<String, Result<*>> {
        val results = ConcurrentHashMap<String, Result<*>>()
        val expected = listOf("identify", "setTraits", "setAttributes", "flush", "logout", "syncPurchases",
            "offer", "helpHome", "searchArticles", "article", "messenger")
        try {
            Snag.identify("usr_1", null, SnagTraits(email = "a@b.co")) { results["identify"] = it }
            Snag.setTraits(SnagTraits(name = "A")) { results["setTraits"] = it }
            Snag.setAttributes(mapOf("plan" to "pro")) { results["setAttributes"] = it }
            Snag.track("outage_a", mapOf("n" to 1))
            Snag.track("outage_b")
            eventually { assertEquals(2, e.core.queue.size) } // track() writes to disk asynchronously
            Snag.flush { results["flush"] = it }
            Snag.setPushToken("fcm-outage")
            Snag.syncPurchases { results["syncPurchases"] = it }
            Snag.checkForInAppMessages()
            e.core.refreshUnread()
            Snag.unreadCount
            results["offer"] = runCatching { block { e.core.offer("winback") } }
            results["helpHome"] = runCatching { block { e.core.helpHome() } }
            results["searchArticles"] = runCatching { block { e.core.searchArticles("billing") } }
            results["article"] = runCatching { block { e.core.article("art_1") } }
            val store = MessengerStore.make()!!
            store.refresh()
            Snag.logout { results["logout"] = it }
            eventually(8000) { assertNotNull(store.state.value.error) }
            results["messenger"] = Result.failure<Unit>(Exception(store.state.value.error))
            store.close()
        } catch (t: Throwable) {
            fail("A public call threw: $t")
        }
        eventually(8000) { assertTrue("missing ${expected - results.keys}", results.keys.containsAll(expected)) }
        return results
    }

    private fun assertOutageResults(results: Map<String, Result<*>>) {
        for (name in listOf("identify", "setTraits", "setAttributes", "offer", "helpHome", "searchArticles", "article", "messenger")) {
            assertTrue("$name should fail", results[name]!!.isFailure)
        }
        // Logout takes effect locally even during an outage (0.2.2).
        assertTrue("logout should succeed locally", results["logout"]!!.isSuccess)
        assertEquals(false, results["flush"]!!.getOrNull()) // flush completes with "not empty"
    }

    // 1a. Server down (connection refused), then back.
    @Test fun serverDownThenBackDeliversEventsExactlyOnce() {
        val e = env()
        val port = e.api.server.port
        e.api.close()
        e.core.start()
        assertOutageResults(callEverything(e))
        eventually { assertEquals(2, e.core.queue.size) }
        val file = e.dir.listFiles()!!.single { it.name.startsWith("events-") }
        assertTrue(file.readText().contains("outage_a") && file.readText().contains("outage_b"))

        val back = FakeApi(port).also { extra += { it.close() } }
        e.core.queue.clock = { System.currentTimeMillis() + 3_600_000 } // past any backoff
        assertTrue(block { e.core.queue.flush() })
        assertTrue(block { e.core.queue.flush() })
        assertEquals(listOf("outage_a", "outage_b"), eventNames(back).sorted())
    }

    // 1b. Server erroring: every request 503 without Retry-After, then back.
    @Test fun serverErroringThenBackDeliversEventsExactlyOnce() {
        val e = env()
        e.api.all = e.api.error(503, "unavailable")
        e.core.start()
        assertOutageResults(callEverything(e))
        assertFalse(e.core.api.dormant)
        assertEquals(0L, e.core.api.pauseRemainingMs())
        eventually { assertEquals(2, e.core.queue.size) }

        e.api.all = null
        e.core.queue.clock = { System.currentTimeMillis() + 3_600_000 }
        assertTrue(block { e.core.queue.flush() })
        assertTrue(block { e.core.queue.flush() })
        assertEquals(listOf("outage_a", "outage_b"), eventNames(e.api).sorted())
    }

    // 2. Retry-After pauses every request except sdk/config.
    @Test fun retryAfterPausesRequestsUntilItPasses() {
        val e = env()
        var now = System.currentTimeMillis()
        e.core.api.clock = { now }
        block { e.core.openSession() }
        e.core.track("a", emptyMap())
        eventually { assertEquals(1, e.core.queue.size) }
        e.api.enqueue("GET /v1/sdk/help", e.api.error(429, "rate_limited").setHeader("Retry-After", "120"))
        val first = runCatching { block { e.core.helpHome() } }
        assertEquals(429, apiError(first)!!.status)
        assertEquals("rate_limited", apiError(first)!!.code)
        assertEquals(120_000L, e.core.api.pauseRemainingMs())

        val before = e.api.requests.size
        val paused = runCatching { block { e.core.helpHome() } }
        assertEquals(429, apiError(paused)!!.status)
        assertEquals("paused", apiError(paused)!!.code)
        val pausedIdentify = runCatching { block { e.core.identify("usr_1", null, null) } }
        assertEquals("paused", apiError(pausedIdentify)!!.code)
        assertFalse(block { e.core.queue.flush() })
        assertTrue(e.core.queue.nextRetryAt >= System.currentTimeMillis() + 110_000)
        assertEquals(before, e.api.requests.size) // no network
        // sdk/config is exempt.
        block { e.core.refreshConfig() }
        assertEquals(1, e.api.calls("GET /v1/sdk/config").size)

        now += 121_000
        assertTrue(runCatching { block { e.core.helpHome() } }.isSuccess)
        e.core.queue.clock = { System.currentTimeMillis() + 121_000 }
        assertTrue(block { e.core.queue.flush() })
        assertEquals(listOf("a"), eventNames(e.api))
    }

    @Test fun retryAfterParsing() {
        val now = 1_445_412_480_000L // Wed, 21 Oct 2015 07:28:00 GMT
        assertEquals(120L, ApiClient.parseRetryAfter("120", now))
        assertEquals(3600L, ApiClient.parseRetryAfter("86400", now))
        assertEquals(90L, ApiClient.parseRetryAfter("Wed, 21 Oct 2015 07:29:30 GMT", now))
        assertEquals(3600L, ApiClient.parseRetryAfter("Thu, 22 Oct 2015 07:28:00 GMT", now))
        assertEquals(0L, ApiClient.parseRetryAfter("Tue, 20 Oct 2015 07:28:00 GMT", now))
        assertNull(ApiClient.parseRetryAfter("soon", now))
        assertNull(ApiClient.parseRetryAfter(null, now))
    }

    @Test fun retryAfterHttpDateAndServiceUnavailablePause() {
        val e = env()
        block { e.core.openSession() }
        val date = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
            .format(java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).plusSeconds(60))
        e.api.enqueue("GET /v1/sdk/help", e.api.error(503, "unavailable").setHeader("Retry-After", date))
        runCatching { block { e.core.helpHome() } }
        assertTrue(e.core.api.pauseRemainingMs() in 55_000L..61_000L)
        val paused = runCatching { block { e.core.helpHome() } }
        assertEquals(503, apiError(paused)!!.status)
        assertEquals("paused", apiError(paused)!!.code)
    }

    // 3. Kill switch via /sdk/config.
    @Test fun killSwitchMakesSdkDormantUntilReEnabled() {
        val e = env()
        e.api.enqueue("GET /v1/sdk/config", e.api.json(200, config(enabled = false)))
        block { e.core.refreshConfig() }
        assertTrue(e.core.api.dormant)
        assertFalse(e.core.sdkConfig.enabled)
        assertFalse(SdkConfig.decode(e.kv.get("snag.abcdefghijkl.sdk_config"))!!.enabled)
        val config = e.api.calls("GET /v1/sdk/config").single()
        assertEquals("pk_test_abcdefghijkl", config.headers["X-Snag-App-Key"])
        assertNull(config.token)
        assertTrue(config.headers["X-Snag-SDK"]!!.startsWith("snag-android/"))

        val before = e.api.requests.size
        block { e.core.openSession() }
        e.core.realtime.start()
        assertFalse(e.core.realtime.isRunning)
        val results = callEverything(e)
        assertEquals(503, apiError(results["identify"]!!)!!.status)
        assertEquals("sdk_disabled", apiError(results["identify"]!!)!!.code)
        assertEquals("sdk_disabled", apiError(results["helpHome"]!!)!!.code)
        assertEquals(false, results["flush"]!!.getOrNull())
        eventually { assertEquals(2, e.core.queue.size) }
        assertTrue(e.core.queue.nextRetryAt <= System.currentTimeMillis()) // backoff didn't grow
        Thread.sleep(150)
        assertEquals(before, e.api.requests.size) // nothing but sdk/config, and no config fetch was due

        // A new instance starts dormant from the cache, before any fetch.
        val cached = e.make().also { extra += { it.shutdown() } }
        assertTrue(cached.api.dormant)
        Snag.core = e.core

        // Foreground before check_again_in: no fetch. After it: fetch, and re-enabled -> events flush.
        e.core.onForeground()
        Thread.sleep(100)
        assertEquals(1, e.api.calls("GET /v1/sdk/config").size)
        e.core.applyConfig(e.core.sdkConfig.copy(nextCheckAt = 0))
        e.api.enqueue("GET /v1/sdk/config", e.api.json(200, config(enabled = true, checkAgain = 21600)))
        e.core.onBackground()
        e.core.onForeground()
        eventually { assertEquals(2, e.api.calls("GET /v1/sdk/config").size) }
        eventually { assertFalse(e.core.api.dormant) }
        eventually { assertEquals(listOf("outage_a", "outage_b"), eventNames(e.api).sorted()) }
        eventually { assertEquals(0, e.core.queue.size) }
        e.core.onBackground()
    }

    /** The socket is closed with 4503 when the kill switch is on: go dormant and stop reconnecting. */
    @Test fun realtimeClosedAsDisabledGoesDormantAndStopsReconnecting() {
        val e = env()
        block { e.core.openSession() }
        e.api.handler = { r ->
            if (r.path.startsWith("/v1/realtime")) okhttp3.mockwebserver.MockResponse().withWebSocketUpgrade(object : okhttp3.WebSocketListener() {
                override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) { webSocket.close(4503, "sdk_disabled") }
            }) else null
        }
        e.core.realtime.start()
        eventually { assertTrue(e.core.api.dormant) }
        assertFalse(e.core.sdkConfig.enabled)
        eventually { assertFalse(e.core.realtime.isRunning) }
        Thread.sleep(300)
        assertEquals(1, e.api.requests.count { it.path.startsWith("/v1/realtime") })
        // It checks the config again within the hour, as after a 503 sdk_disabled.
        assertTrue(e.core.sdkConfig.nextCheckAt - System.currentTimeMillis() in 1..3_600_000L)
    }

    @Test fun configCheckIsNeverSoonerThanAMinute() {
        fun parse(s: String) = SnagJson.parseToJsonElement(s) as JsonObject
        assertEquals(60_000L, SdkConfig.fromResponse(parse("""{"enabled":true,"check_again_in":5}"""), 0).nextCheckAt)
        assertEquals(600_000L, SdkConfig.fromResponse(parse("""{"enabled":true,"check_again_in":600}"""), 0).nextCheckAt)
        assertEquals(21_600_000L, SdkConfig.fromResponse(parse("""{"enabled":true}"""), 0).nextCheckAt)
        assertEquals(3_600_000L, SdkConfig.fromResponse(parse("""{"enabled":false,"check_again_in":0}"""), 0).nextCheckAt)
    }

    @Test fun failedConfigFetchKeepsCachedValue() {
        val e = env()
        e.api.enqueue("GET /v1/sdk/config", e.api.json(200, config(enabled = false)))
        block { e.core.refreshConfig() }
        val cached = e.core.sdkConfig
        e.api.enqueue("GET /v1/sdk/config", e.api.error(500, "boom"))
        block { e.core.refreshConfig() }
        assertEquals(cached, e.core.sdkConfig)
        assertTrue(e.core.api.dormant)
    }

    @Test fun minFlushIntervalSpacesUploads() {
        val e = env()
        e.api.enqueue("GET /v1/sdk/config", e.api.json(200, config(enabled = true, checkAgain = 21600, minFlush = 60)))
        block { e.core.refreshConfig() }
        block { e.core.openSession() }
        var now = System.currentTimeMillis()
        e.core.queue.clock = { now }
        e.core.track("a", emptyMap())
        eventually { assertEquals(1, e.core.queue.size) }
        assertTrue(block { e.core.queue.flush() })
        e.core.track("b", emptyMap())
        eventually { assertEquals(1, e.core.queue.size) }
        assertFalse(block { e.core.queue.flush() }) // explicit flush within 60s: skipped
        assertEquals(listOf("a"), eventNames(e.api))
        now += 61_000
        assertTrue(block { e.core.queue.flush() })
        assertEquals(listOf("a", "b"), eventNames(e.api))
    }

    // 4. Mid-session 503 sdk_disabled.
    @Test fun midSessionSdkDisabledGoesDormant() {
        val e = env()
        block { e.core.openSession() }
        e.core.realtime.start()
        assertTrue(e.core.realtime.isRunning)
        e.api.enqueue("POST /v1/sdk/events", e.api.error(503, "sdk_disabled").setHeader("Retry-After", "1800"))
        e.core.track("a", emptyMap())
        eventually { assertEquals(1, e.core.queue.size) }
        val start = System.currentTimeMillis()
        assertFalse(block { e.core.queue.flush() })
        assertTrue(e.core.api.dormant)
        assertFalse(e.core.sdkConfig.enabled)
        assertTrue(e.core.sdkConfig.nextCheckAt in (start + 1_799_000)..(System.currentTimeMillis() + 1_800_000))
        assertFalse(e.core.realtime.isRunning)
        assertEquals(1, e.core.queue.size)
        assertTrue(e.core.queue.nextRetryAt <= System.currentTimeMillis()) // no backoff growth

        val before = e.api.requests.size
        val r = runCatching { block { e.core.helpHome() } }
        assertEquals(503, apiError(r)!!.status)
        assertEquals("sdk_disabled", apiError(r)!!.code)
        e.core.realtime.start()
        assertFalse(e.core.realtime.isRunning)
        assertEquals(before, e.api.requests.size)
    }

    @Test fun sdkDisabledWithoutRetryAfterChecksAgainInAnHour() {
        val e = env()
        block { e.core.openSession() }
        e.api.enqueue("GET /v1/sdk/help", e.api.error(503, "sdk_disabled"))
        val start = System.currentTimeMillis()
        runCatching { block { e.core.helpHome() } }
        assertTrue(e.core.api.dormant)
        assertTrue(e.core.sdkConfig.nextCheckAt >= start + 3_600_000)
    }

    // 5. Jitter.
    @Test fun backoffJitterStaysWithinBounds() {
        val e = env()
        val q = e.core.queue
        q.jitter = { 0.5 }
        assertEquals(5_000L, q.backoffMs(1))
        q.jitter = { 1.0 }
        assertEquals(10_000L, q.backoffMs(1))
        assertEquals(600_000L, q.backoffMs(12))
        q.jitter = { 7.0 }
        assertEquals(10_000L, q.backoffMs(1)) // clamped
        q.jitter = { kotlin.random.Random.nextDouble(0.5, 1.0) }
        repeat(1000) {
            val failures = 1 + it % 10
            val base = minOf(5_000.0 * Math.pow(2.0, failures.toDouble()), 600_000.0)
            val d = q.backoffMs(failures)
            assertTrue("$d not in [0.5, 1.0] x $base", d >= (base * 0.5).toLong() && d <= base.toLong())
        }
        // A real failed flush schedules the retry within the jittered window.
        block { e.core.openSession() }
        e.api.always("POST /v1/sdk/events", e.api.error(500, "boom"))
        q.jitter = { 0.75 }
        e.core.track("a", emptyMap())
        eventually { assertEquals(1, q.size) }
        val t0 = System.currentTimeMillis()
        assertFalse(block { q.flush() })
        assertTrue(q.nextRetryAt in (t0 + 7_500)..(System.currentTimeMillis() + 7_500))
    }
}
