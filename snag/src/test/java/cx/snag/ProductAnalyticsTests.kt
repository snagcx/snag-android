package cx.snag

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** backend docs/PRODUCT_ANALYTICS.md: app_opened, screens, onboarding, paywalls, and the context on every event. */
class ProductAnalyticsTests {
    private var env: TestEnv? = null
    private fun env(autoCapture: Boolean = true) =
        TestEnv(options = SnagOptions(flushAt = 100, flushIntervalSeconds = 3600, autoCapture = autoCapture)).also { env = it }

    @After fun tearDown() { env?.close() }

    /** Every event sent so far, in order. */
    private fun sent(e: TestEnv): List<JsonObject> =
        e.api.calls("POST /v1/sdk/events").flatMap { r -> (r.json!!["events"] as JsonArray).map { it as JsonObject } }

    private fun JsonObject.name() = this["name"]!!.jsonPrimitive.content
    private fun JsonObject.props() = this["properties"] as JsonObject
    private fun JsonObject.ctx() = this["context"] as JsonObject?

    /** Flushes until [n] events have been sent (start() also flushes, from its session open); returns them. */
    private fun flushed(e: TestEnv, n: Int, core: cx.snag.internal.SnagCore = e.core): List<JsonObject> {
        eventually { block { core.queue.flush() }; assertEquals(n, sent(e).size) }
        return sent(e)
    }

    @Test fun appOpenedOnFirstLaunchOnly() {
        val e = env()
        e.core.start()
        val first = flushed(e, 1)
        val open = first.single { it.name() == "app_opened" }
        assertTrue(open.props()["first_open"]!!.jsonPrimitive.boolean)
        val ctx = open.ctx()!!
        assertEquals("2.4.0", ctx["app_version"]!!.jsonPrimitive.content)
        val session = ctx["session_id"]!!.jsonPrimitive.content
        assertTrue(e.core.identity.appOpenedBefore)

        // Next launch.
        e.core.shutdown()
        val again = e.make(SnagOptions(flushAt = 100, flushIntervalSeconds = 3600))
        again.start()
        val open2 = flushed(e, 2, again).last { it.name() == "app_opened" }
        assertFalse(open2.props()["first_open"]!!.jsonPrimitive.boolean)
        assertNotEquals(session, open2.ctx()!!["session_id"]!!.jsonPrimitive.content)
        again.shutdown()
    }

    @Test fun processStartedWithNoScreenOpensNothing() {
        val e = env()
        e.core.start(foreground = false) // a push, a job or a receiver woke the process
        Snag.track("background_work")
        val events = flushed(e, 1)
        assertEquals(listOf("background_work"), events.map { it.name() })
        assertNotNull(events[0].ctx()!!["session_id"])
        assertFalse(e.core.identity.appOpenedBefore)
    }

    @Test fun firstScreenAfterAScreenlessStartIsTheSameLaunch() {
        val e = env()
        e.core.start(foreground = false) // Application.onCreate
        Snag.track("early")
        e.core.onForeground() // the first activity, moments later
        val events = flushed(e, 2)
        assertEquals(setOf("early", "app_opened"), events.map { it.name() }.toSet())
        val open = events.single { it.name() == "app_opened" }
        assertTrue(open.props()["first_open"]!!.jsonPrimitive.boolean)
        // One session, and the open is timed at the process start, so it doesn't land after the early event.
        assertEquals(open.ctx(), events.single { it.name() == "early" }.ctx())
        assertTrue(open["timestamp"]!!.jsonPrimitive.content <= events.single { it.name() == "early" }["timestamp"]!!.jsonPrimitive.content)
        eventually { assertEquals(1, e.api.calls("POST /v1/sdk/session").size) }
        // Coming back within the session gap doesn't open again.
        e.core.onBackground(); e.core.onForeground()
        Snag.track("later")
        assertEquals(1, flushed(e, 3).count { it.name() == "app_opened" })
    }

    @Test fun appInUseBeforeSnagIsNotAFirstOpen() {
        val e = env()
        e.core.shutdown()
        val core = e.make(SnagOptions(flushAt = 100, flushIntervalSeconds = 3600), appUpdatedSinceInstall = true)
        core.start()
        val open = flushed(e, 1, core).single { it.name() == "app_opened" }
        assertFalse(open.props()["first_open"]!!.jsonPrimitive.boolean)
        core.shutdown()
    }

    @Test fun autoCaptureOff() {
        val e = env(autoCapture = false)
        e.core.start()
        Snag.screen("Home")
        Snag.track("custom", mapOf("n" to 1))
        val events = flushed(e, 2)
        assertEquals(listOf("screen_viewed", "custom"), events.map { it.name() })
        // Session context is still attached, to plain track() too.
        assertNotNull(events[0].ctx()!!["session_id"])
        assertEquals(events[0].ctx(), events[1].ctx())
    }

    @Test fun screenOnboardingAndPaywall() {
        val e = env()
        e.core.start()
        Snag.screen("Home", mapOf("tab" to "today"))
        Snag.onboardingStep("pick_goal", index = 2)
        Snag.onboardingCompleted()
        Snag.paywallViewed("main", placement = "onboarding")
        Thread.sleep(150)
        Snag.paywallClosed("main", SnagPaywallOutcome.PURCHASED, productId = "pro_annual", placement = "onboarding")
        Snag.purchaseRestored(productId = "pro_annual")
        val events = flushed(e, 7)
        fun props(n: String) = events.single { it.name() == n }.props()
        assertEquals("Home", props("screen_viewed")["screen"]!!.jsonPrimitive.content)
        assertEquals("today", props("screen_viewed")["tab"]!!.jsonPrimitive.content)
        assertEquals("pick_goal", props("onboarding_step")["step"]!!.jsonPrimitive.content)
        assertEquals(2, props("onboarding_step")["index"]!!.jsonPrimitive.int)
        assertEquals(0, props("onboarding_completed").size)
        assertEquals("main", props("paywall_viewed")["paywall"]!!.jsonPrimitive.content)
        assertEquals("onboarding", props("paywall_viewed")["placement"]!!.jsonPrimitive.content)
        val closed = props("paywall_closed")
        assertEquals("purchased", closed["outcome"]!!.jsonPrimitive.content)
        assertEquals("pro_annual", closed["product_id"]!!.jsonPrimitive.content)
        assertEquals("onboarding", closed["placement"]!!.jsonPrimitive.content)
        val seconds = closed["seconds"]!!.jsonPrimitive.double
        assertTrue("seconds = $seconds", seconds >= 0.1 && seconds < 5)
        assertEquals(seconds, Math.round(seconds * 10) / 10.0, 0.0) // rounded to 0.1s
        assertEquals("pro_annual", props("purchase_restored")["product_id"]!!.jsonPrimitive.content)
        // All in one session, including the app_opened recorded at start().
        assertEquals(1, events.map { it.ctx()!!["session_id"]!!.jsonPrimitive.content }.toSet().size)
    }

    @Test fun paywallClosedWithoutViewHasNoSeconds() {
        val e = env(autoCapture = false)
        Snag.paywallClosed("other", SnagPaywallOutcome.DISMISSED)
        Snag.purchaseRestored()
        val events = flushed(e, 2)
        val p = events.single { it.name() == "paywall_closed" }.props()
        assertNull(p["seconds"])
        assertNull(p["product_id"])
        assertEquals("dismissed", p["outcome"]!!.jsonPrimitive.content)
        assertEquals(0, events.single { it.name() == "purchase_restored" }.props().size)
    }

    @Test fun emptyNamesAreIgnored() {
        val e = env(autoCapture = false)
        Snag.screen(""); Snag.onboardingStep("", 1); Snag.paywallViewed(""); Snag.paywallClosed("", SnagPaywallOutcome.DISMISSED)
        Thread.sleep(100)
        assertEquals(0, e.core.queue.size)
    }

    @Test fun foregroundAfterThirtyMinutesStartsANewSession() {
        val e = env()
        e.core.start()
        val launch = e.core.sessionId
        // ProcessLifecycleOwner reports the launch as a foreground too: same session, no second app_opened.
        e.core.onForeground()
        assertEquals(launch, e.core.sessionId)
        e.core.onBackground()
        // Back within 30 minutes: same session.
        e.core.lastOpen = System.currentTimeMillis() - 10 * 60_000L
        e.core.onForeground()
        assertEquals(launch, e.core.sessionId)
        e.core.onBackground()
        // Back after 30+ minutes: new session and app_opened.
        e.core.lastOpen = System.currentTimeMillis() - 31 * 60_000L
        e.core.analyticsStartedAt = System.currentTimeMillis() - 31 * 60_000L
        e.core.onForeground()
        assertNotEquals(launch, e.core.sessionId)
        e.core.onBackground()
        val opens = flushed(e, 2).filter { it.name() == "app_opened" }
        assertEquals(2, opens.size)
        assertEquals(listOf(launch, e.core.sessionId), opens.map { it.ctx()!!["session_id"]!!.jsonPrimitive.content })
        assertFalse(opens[1].props()["first_open"]!!.jsonPrimitive.boolean)
    }

    @Test fun reEnabledAfterKillSwitchStartsANewSession() {
        val e = env()
        e.core.applyConfig(e.core.sdkConfig.copy(enabled = false))
        val before = e.core.sessionId
        e.core.applyConfig(e.core.sdkConfig.copy(enabled = true))
        assertNotNull(e.core.sessionId)
        assertNotEquals(before, e.core.sessionId)
        // Queued, or already sent by the session the re-enable opens.
        eventually { assertEquals(1, e.core.queue.snapshot().count { it.name == "app_opened" } + sent(e).count { it.name() == "app_opened" }) }
    }

    @Test fun oldQueuedEventsWithoutContextStillLoadAndSend() {
        val e = env(autoCapture = false)
        e.core.shutdown()
        val file = java.io.File(e.dir, "events-abcdefghijkl.json")
        file.writeText("""[{"id":"a","name":"x","properties":{},"timestamp":"2026-01-01T00:00:00Z"}]""")
        val again = e.make(SnagOptions(flushAt = 100, flushIntervalSeconds = 3600, autoCapture = false))
        assertEquals(1, again.queue.size)
        assertNull(again.queue.snapshot().single().context)
        assertTrue(block { again.queue.flush() })
        val ev = sent(e).single()
        assertEquals("x", ev.name())
        assertFalse(ev.containsKey("context"))
        again.shutdown()
    }
}
