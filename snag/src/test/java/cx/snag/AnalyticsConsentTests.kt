package cx.snag

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `Snag.setAnalyticsEnabled` and `SnagOptions.analyticsEnabled`: the user's analytics and ads choice. */
class AnalyticsConsentTests {
    private var env: TestEnv? = null
    private fun env(analyticsEnabled: Boolean = true) =
        TestEnv(options = SnagOptions(flushAt = 100, flushIntervalSeconds = 3600, analyticsEnabled = analyticsEnabled)).also { env = it }

    @After fun tearDown() { env?.close() }

    private fun sent(e: TestEnv): List<String> =
        e.api.calls("POST /v1/sdk/events").flatMap { r -> (r.json!!["events"] as JsonArray).map { (it as JsonObject)["name"]!!.jsonPrimitive.content } }

    /** Lets background work finish, then flushes. */
    private fun settle(e: TestEnv) {
        eventually { assertTrue(e.core.session.token != null) }
        Thread.sleep(200)
        block { e.core.queue.flush() }
        Thread.sleep(100)
    }

    @Test fun nothingIsCollectedUntilTheUserAgrees() {
        val e = env(analyticsEnabled = false)
        e.core.start()
        assertFalse(Snag.isAnalyticsEnabled)
        Snag.track("before_consent")
        Snag.screen("Home")
        Snag.setAttribution(mapOf("network" to "meta"), SnagAttributionProvider.CUSTOM)
        settle(e)
        assertEquals(emptyList<String>(), sent(e))
        assertEquals(0, e.api.calls("POST /v1/sdk/attribution").size)
        // The session still opens: support, messages and flags keep working.
        assertEquals(1, e.api.calls("POST /v1/sdk/session").size)
        assertFalse(e.core.identity.appOpenedBefore)

        Snag.setAnalyticsEnabled(true)
        assertTrue(Snag.isAnalyticsEnabled)
        Snag.track("after_consent")
        eventually { block { e.core.queue.flush() }; assertEquals(setOf("app_opened", "after_consent"), sent(e).toSet()) }
        assertEquals(2, sent(e).size)
        assertEquals(true, e.core.identity.analyticsChoice)
    }

    @Test fun optingOutStopsEventsAndDeletesWhatWasWaiting() {
        val e = env()
        e.core.start()
        assertTrue(Snag.isAnalyticsEnabled)
        eventually { block { e.core.queue.flush() }; assertEquals(listOf("app_opened"), sent(e)) }
        Snag.track("queued_then_withdrawn")
        Snag.setAnalyticsEnabled(false)
        Snag.track("after_opt_out")
        Snag.trackAdRevenue(java.math.BigDecimal("0.01"), "USD", format = "banner")
        settle(e)
        assertEquals(listOf("app_opened"), sent(e))
        assertEquals(false, e.core.identity.analyticsChoice)
    }

    /** A flush asked for right after opting out must not send what was queued just before it. */
    @Test fun aFlushRightAfterOptingOutSendsNothing() {
        val e = env()
        e.core.start()
        eventually { block { e.core.queue.flush() }; assertEquals(listOf("app_opened"), sent(e)) }
        repeat(20) { i ->
            Snag.track("queued_$i")
            Snag.setAnalyticsEnabled(false)
            block { e.core.queue.flush(force = true) }
            Snag.flush()
            Snag.setAnalyticsEnabled(true)
        }
        Snag.setAnalyticsEnabled(false)
        settle(e)
        assertEquals(emptyList<String>(), sent(e).filter { it.startsWith("queued_") })
    }

    /** Off and back on in the same session: events resume, and the session keeps its one `app_opened`. */
    @Test fun offThenOnAddsNoSecondAppOpened() {
        val e = env()
        e.core.start()
        eventually { assertTrue(e.core.session.token != null) }
        // The first app_opened has to be sent before the switch: switching off discards what is still waiting.
        eventually { block { e.core.queue.flush() }; assertTrue("app_opened" in sent(e)) }
        Snag.setAnalyticsEnabled(false)
        Snag.setAnalyticsEnabled(true)
        Snag.track("after_back_on")
        eventually { block { e.core.queue.flush() }; assertTrue("after_back_on" in sent(e)) }
        assertEquals(1, sent(e).count { it == "app_opened" })
    }

    @Test fun theChoiceIsRememberedAndBeatsTheOption() {
        val e = env()
        assertNull(e.core.identity.analyticsChoice)
        Snag.setAnalyticsEnabled(false)
        e.core.shutdown()
        val next = e.make(SnagOptions(flushAt = 100, flushIntervalSeconds = 3600, analyticsEnabled = true)) // next launch
        next.start()
        assertFalse(Snag.isAnalyticsEnabled)
        Snag.track("still_off")
        eventually { assertTrue(next.session.token != null) }
        Thread.sleep(200)
        block { next.queue.flush() }
        assertEquals(emptyList<String>(), sent(e))
        next.shutdown()
    }

    @OptIn(SnagInternalApi::class)
    @Test fun noAdContextWhileOff() {
        val e = env(analyticsEnabled = false)
        e.core.start()
        eventually { assertTrue(e.core.session.token != null) }
        assertFalse(SnagAdsBridge.isAnalyticsEnabled)
        block { SnagAdsBridge.sendAdContext(JsonObject(emptyMap())) }
        assertEquals(0, e.api.calls("POST /v1/sdk/ad-context").size)
    }
}
