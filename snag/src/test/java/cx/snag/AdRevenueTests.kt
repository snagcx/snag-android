package cx.snag

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

/** `snag_ad_revenue`: one ad impression's revenue, with the value as an exact decimal string. */
class AdRevenueTests {
    private var env: TestEnv? = null
    private fun env() = TestEnv(options = SnagOptions(flushAt = 100, flushIntervalSeconds = 3600, autoCapture = false)).also { env = it }

    @After fun tearDown() { env?.close() }

    private fun sent(e: TestEnv): List<JsonObject> =
        e.api.calls("POST /v1/sdk/events").flatMap { r -> (r.json!!["events"] as JsonArray).map { it as JsonObject } }

    private fun JsonObject.name() = this["name"]!!.jsonPrimitive.content
    private fun JsonObject.props() = this["properties"] as JsonObject

    private fun flushed(e: TestEnv, n: Int): List<JsonObject> {
        eventually { block { e.core.queue.flush() }; assertEquals(n, sent(e).size) }
        return sent(e)
    }

    @Test fun adMobMicrosAreConvertedExactly() {
        val e = env()
        e.core.start()
        Snag.trackAdRevenue(1234L, "usd", 3, format = "rewarded", adUnitId = "ca-app-pub-1/2", placement = "extra_life")
        val ev = flushed(e, 1).single()
        assertEquals("snag_ad_revenue", ev.name())
        val p = ev.props()
        val value = p["value"] as JsonPrimitive
        assertTrue("value is sent as a string", value.isString)
        assertEquals("0.001234", value.content)
        assertEquals("USD", p["currency"]!!.jsonPrimitive.content)
        assertEquals("precise", p["precision"]!!.jsonPrimitive.content)
        assertEquals("admob", p["network"]!!.jsonPrimitive.content)
        assertEquals("rewarded", p["format"]!!.jsonPrimitive.content)
        assertEquals("ca-app-pub-1/2", p["ad_unit_id"]!!.jsonPrimitive.content)
        assertEquals("extra_life", p["placement"]!!.jsonPrimitive.content)
    }

    @Test fun decimalValueAndOptionalFieldsOmitted() {
        val e = env()
        e.core.start()
        Snag.trackAdRevenue(BigDecimal("0.000123000"), "EUR", AdRevenuePrecision.ESTIMATED, network = "applovin", format = "banner",
            adUnitId = "", placement = null)
        Snag.trackAdRevenue(2_500_000L, "USD", 1, format = "interstitial")
        val events = flushed(e, 2)
        val p = events[0].props()
        assertEquals("0.000123", p["value"]!!.jsonPrimitive.content)
        assertEquals("EUR", p["currency"]!!.jsonPrimitive.content)
        assertEquals("estimated", p["precision"]!!.jsonPrimitive.content)
        assertEquals("applovin", p["network"]!!.jsonPrimitive.content)
        assertFalse(p.containsKey("ad_unit_id"))
        assertFalse(p.containsKey("placement"))
        assertEquals("2.5", events[1].props()["value"]!!.jsonPrimitive.content)
    }

    @Test fun precisionMapping() {
        assertEquals(AdRevenuePrecision.UNKNOWN, AdRevenuePrecision.fromAdMob(0))
        assertEquals(AdRevenuePrecision.ESTIMATED, AdRevenuePrecision.fromAdMob(1))
        assertEquals(AdRevenuePrecision.PUBLISHER_PROVIDED, AdRevenuePrecision.fromAdMob(2))
        assertEquals(AdRevenuePrecision.PRECISE, AdRevenuePrecision.fromAdMob(3))
        assertEquals(AdRevenuePrecision.UNKNOWN, AdRevenuePrecision.fromAdMob(42))
        assertEquals("publisher_provided", AdRevenuePrecision.PUBLISHER_PROVIDED.wireValue)
    }

    @Test fun zeroValueOrBlankCurrencyIsIgnored() {
        val e = env()
        e.core.start()
        Snag.trackAdRevenue(0L, "USD", 3, format = "banner")
        Snag.trackAdRevenue(BigDecimal("-1"), "USD", format = "banner")
        Snag.trackAdRevenue(10L, "  ", 3, format = "banner")
        Snag.trackAdRevenue(10L, "US", 3, format = "banner") // not a 3-letter code
        Snag.trackAdRevenue(10L, "DOLLARS", 3, format = "banner")
        Snag.track("marker")
        assertEquals(listOf("marker"), flushed(e, 1).map { it.name() })
    }

    @Test fun valueIsRoundedToTenDecimalPlaces() {
        val e = env()
        e.core.start()
        Snag.trackAdRevenue(BigDecimal("0.123456789012345"), "usd", format = "banner")
        Snag.trackAdRevenue(BigDecimal("0.000123"), "usd", format = "banner")
        val values = flushed(e, 2).map { it.props()["value"]!!.jsonPrimitive.content }
        assertEquals(listOf("0.123456789", "0.000123"), values)
    }
}
