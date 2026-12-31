package cx.snag

import cx.snag.internal.AttributionReporter
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class AttributionTests {
    private var env: TestEnv? = null
    private val route = "POST /v1/sdk/attribution"
    private val conversion = mapOf<String, Any?>(
        "af_status" to "Non-organic", "media_source" to "Facebook Ads", "campaign" to "Spring", "campaign_id" to "123",
        "is_first_launch" to true, "af_adset" to null,
    )

    private fun env(): TestEnv = TestEnv(options = SnagOptions(flushIntervalSeconds = 3600, observePurchases = false)).also { env = it }
    private fun TestEnv.posts() = api.calls(route)
    private fun accepted() = env!!.api.json(202, """{"channel":"meta","saved":true}""")

    @After fun tearDown() { env?.close() }

    @Test fun postsProviderAndDataWithTheSessionToken() {
        val e = env()
        e.api.always(route, accepted())
        Snag.setAttribution(conversion + mapOf("install_time" to Date(0), "nested" to mapOf("b" to 2, "a" to listOf(1, "x"))),
            SnagAttributionProvider.APPSFLYER)
        eventually { assertEquals(1, e.posts().size) }
        val req = e.posts().single()
        assertEquals("tok_1", req.token)
        val body = req.json!!
        assertEquals(setOf("provider", "data"), body.keys)
        assertEquals("appsflyer", body["provider"]!!.jsonPrimitive.content)
        val data = body["data"]!!.jsonObject
        assertEquals("Facebook Ads", data["media_source"]!!.jsonPrimitive.content)
        assertEquals(true, data["is_first_launch"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(JsonNull, data["af_adset"])
        assertEquals("1970-01-01T00:00:00Z", data["install_time"]!!.jsonPrimitive.content)
        assertEquals("x", data["nested"]!!.jsonObject["a"]!!.jsonArray[1].jsonPrimitive.content)
        eventually { assertEquals(1, e.core.attribution.sent().size) }
        assertTrue(e.core.attribution.pending().isEmpty())
    }

    @Test fun identicalPayloadIsSentOnceEvenAfterRestart() {
        val e = env()
        e.api.always(route, accepted())
        Snag.setAttribution(conversion, SnagAttributionProvider.APPSFLYER)
        eventually { assertEquals(1, e.core.attribution.sent().size) }
        // Same data in another key order, on this launch and the next: skipped.
        Snag.setAttribution(conversion.entries.reversed().associate { it.toPair() }, SnagAttributionProvider.APPSFLYER)
        e.core.shutdown()
        val again = e.make(SnagOptions(flushIntervalSeconds = 3600, observePurchases = false))
        block { again.openSession() }
        Snag.setAttribution(conversion, SnagAttributionProvider.APPSFLYER)
        Thread.sleep(300)
        assertEquals(1, e.posts().size)
        // Different data, or the same data from another provider, is sent.
        Snag.setAttribution(conversion + ("campaign" to "Summer"), SnagAttributionProvider.APPSFLYER)
        Snag.setAttribution(mapOf("network" to "meta"), SnagAttributionProvider.CUSTOM)
        eventually { assertEquals(3, e.posts().size) }
        assertEquals(setOf("appsflyer", "custom"), e.posts().drop(1).map { it.json!!["provider"]!!.jsonPrimitive.content }.toSet())
        again.shutdown()
    }

    @Test fun serverErrorKeepsItPendingForTheNextLaunch() {
        val e = env()
        e.api.enqueue(route, e.api.error(500, "server_error"))
        Snag.setAttribution(mapOf("network" to "Facebook Installs", "campaign" to "Spring (123)"), SnagAttributionProvider.ADJUST)
        eventually { assertEquals(1, e.posts().size) }
        eventually { assertEquals(setOf("adjust"), e.core.attribution.pending().keys) }
        assertTrue(e.core.attribution.sent().isEmpty())
        // Next launch: the session start sends the persisted payload.
        e.core.shutdown()
        e.api.always(route, accepted())
        val again = e.make(SnagOptions(flushIntervalSeconds = 3600, observePurchases = false))
        block { again.openSession() }
        eventually { assertEquals(2, e.posts().size) }
        assertEquals(e.posts()[0].body, e.posts()[1].body)
        eventually { assertTrue(again.attribution.pending().isEmpty()) }
        assertEquals(1, again.attribution.sent().size)
        again.shutdown()
    }

    /** One provider's payload failing doesn't hold back another's. */
    @Test fun aFailingProviderDoesNotHoldBackTheOthers() {
        val e = env()
        e.api.handler = { r ->
            if (r.method == "POST" && r.path.substringBefore('?') == "/v1/sdk/attribution")
                if (r.json!!["provider"]!!.jsonPrimitive.content == "adjust") e.api.error(500, "server_error") else accepted()
            else null
        }
        Snag.setAttribution(mapOf("network" to "Facebook Installs"), SnagAttributionProvider.ADJUST)
        eventually { assertEquals(setOf("adjust"), e.core.attribution.pending().keys) }
        Snag.setAttribution(mapOf("network" to "meta"), SnagAttributionProvider.CUSTOM)
        eventually { assertEquals(1, e.core.attribution.sent().size) }
        assertEquals(setOf("adjust"), e.core.attribution.pending().keys) // still waiting for its retry
        assertEquals(1, e.posts().count { it.json!!["provider"]!!.jsonPrimitive.content == "custom" })
    }

    @Test fun networkErrorKeepsItPending() {
        val e = env()
        block { e.core.openSession() }
        e.api.server.shutdown()
        Snag.setAttribution(mapOf("~channel" to "tiktok"), SnagAttributionProvider.BRANCH)
        eventually { assertEquals(setOf("branch"), e.core.attribution.pending().keys) }
        Thread.sleep(300)
        assertEquals(setOf("branch"), e.core.attribution.pending().keys)
        assertTrue(e.core.attribution.sent().isEmpty())
    }

    @Test fun clientErrorDropsIt() {
        val e = env()
        e.api.enqueue(route, e.api.error(400, "invalid_payload"))
        Snag.setAttribution(mapOf("campaign_id" to "1"), SnagAttributionProvider.CUSTOM)
        eventually { assertEquals(1, e.posts().size) }
        Thread.sleep(200)
        assertTrue(e.core.attribution.pending().isEmpty())
        assertTrue(e.core.attribution.sent().isEmpty())
        block { e.core.openSession() }
        Thread.sleep(200)
        assertEquals(1, e.posts().size)
    }

    @Test fun oversizedPayloadIsDropped() {
        val e = env()
        e.api.always(route, accepted())
        Snag.setAttribution(mapOf("blob" to "x".repeat(AttributionReporter.MAX_BYTES)), SnagAttributionProvider.CUSTOM)
        block { e.core.openSession() }
        Thread.sleep(300)
        assertTrue(e.posts().isEmpty())
        assertTrue(e.core.attribution.pending().isEmpty())
    }

    @Test fun callsBeforeConfigureAreHeldUntilItStarts() {
        val e = env()
        e.api.always(route, accepted())
        val c = Snag.core!!
        Snag.core = null
        Snag.setAttribution(conversion, SnagAttributionProvider.APPSFLYER)
        Thread.sleep(100)
        assertTrue(e.posts().isEmpty())
        Snag.core = c
        Snag.releaseHeldAttribution(c)
        eventually { assertEquals(1, e.posts().size) }
        assertEquals("appsflyer", e.posts().single().json!!["provider"]!!.jsonPrimitive.content)
    }

    @Test fun normalizationAndHashAreStable() {
        val a = AttributionReporter.body("adjust", AttributionReporter.normalize(mapOf("b" to 1, "a" to mapOf("y" to 2, "x" to Double.NaN))))
        val b = AttributionReporter.body("adjust", AttributionReporter.normalize(mapOf("a" to mapOf("x" to Double.NaN, "y" to 2), "b" to 1)))
        assertEquals("""{"data":{"a":{"x":"NaN","y":2},"b":1},"provider":"adjust"}""", AttributionReporter.encode(a))
        assertEquals(AttributionReporter.hash(a), AttributionReporter.hash(b))
        val other = AttributionReporter.body("branch", (a["data"] as JsonObject))
        assertTrue(AttributionReporter.hash(a) != AttributionReporter.hash(other))
        assertEquals(SnagAttributionProvider.APPSFLYER, SnagAttributionProvider.fromWireValue("appsflyer"))
        assertNull(SnagAttributionProvider.fromWireValue("kochava"))
    }
}
