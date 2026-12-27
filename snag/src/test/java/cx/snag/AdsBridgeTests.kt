package cx.snag

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** The core side of snag-ads (backend docs/AD_ATTRIBUTION.md §9.1). */
@OptIn(SnagInternalApi::class)
class AdsBridgeTests {
    private var env: TestEnv? = null
    private fun env() = TestEnv(options = SnagOptions(flushAt = 100, flushIntervalSeconds = 3600, autoCapture = false)).also { env = it }

    @After fun tearDown() { env?.close() }

    @Test fun listenerFiresAfterEverySessionOpen() {
        val e = env()
        val opened = CopyOnWriteArrayList<String?>()
        val sub = SnagAdsBridge.addSessionListener { opened += it }
        try {
            assertTrue(SnagAdsBridge.isConfigured)
            assertFalse(SnagAdsBridge.isSessionOpen)
            block { e.core.openSession() }
            assertTrue(SnagAdsBridge.isSessionOpen)
            assertEquals(listOf<String?>("dev_1"), opened.toList())
            assertEquals("dev_1", SnagAdsBridge.deviceId)
            block { e.core.identify("usr_a", null, null) }
            assertEquals(2, opened.size)
            block { e.core.logout() }
            assertEquals(3, opened.size)
            block { e.core.deleteUser() }
            assertEquals(4, opened.size)
        } finally { sub.close() }
        block { e.core.identify("usr_b", null, null) }
        assertEquals("closed listener isn't called", 4, opened.size)
    }

    @Test fun aThrowingListenerDoesntBreakTheSession() {
        val e = env()
        val sub = SnagAdsBridge.addSessionListener { throw IllegalStateException("boom") }
        try {
            block { e.core.openSession() }
            assertTrue(SnagAdsBridge.isSessionOpen)
        } finally { sub.close() }
    }

    @Test fun sendAdContextPostsWithTheUserToken() {
        val e = env()
        block { e.core.openSession() }
        block { SnagAdsBridge.sendAdContext(buildJsonObject { put("platform", "android"); put("install_id", "i1") }) }
        val call = e.api.calls("POST /v1/sdk/ad-context").single()
        assertEquals(e.core.session.token, call.token)
        assertEquals("i1", call.json!!["install_id"]!!.jsonPrimitive.content)
    }

    @Test fun sendAdContextThrowsOnErrorsAndWhenNotConfigured() {
        val e = env()
        e.api.always("POST /v1/sdk/ad-context", e.api.error(400, "invalid"))
        try { block { SnagAdsBridge.sendAdContext(buildJsonObject { }) }; fail("expected an error") }
        catch (err: SnagError.Api) { assertEquals(400, err.status) }
        e.close(); env = null
        assertFalse(SnagAdsBridge.isConfigured)
        try { block { SnagAdsBridge.sendAdContext(buildJsonObject { }) }; fail("expected an error") }
        catch (_: SnagError.NotConfigured) { }
    }
}
