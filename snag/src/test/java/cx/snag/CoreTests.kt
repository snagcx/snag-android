package cx.snag

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreTests {
    private var env: TestEnv? = null
    private fun env(options: SnagOptions = SnagOptions()) = TestEnv(options = options).also { env = it }

    @After fun tearDown() { env?.close(); Snag.onNotificationOpened = null }

    @Test fun sessionOpensWithAppKeyAndPersistsIdentity() {
        val e = env()
        block { e.core.openSession() }
        val s = e.api.calls("POST /v1/sdk/session").single()
        assertEquals("pk_test_abcdefghijkl", s.headers["X-Snag-App-Key"])
        assertNull(s.token)
        val anon = s.json!!["anonymous_id"]!!.jsonPrimitive.content
        assertTrue(anon.startsWith("anon_"))
        assertEquals("android", (s.json!!["device"] as JsonObject)["platform"]!!.jsonPrimitive.content)
        assertEquals(anon, e.core.identity.anonymousId)
        assertEquals("tok_1", e.core.identity.token(anon))
        assertEquals("dev_1", e.core.identity.deviceId)
        assertEquals("Stillwater", e.core.session.settings.teamName)
        // A second core with the same storage resumes from the stored token without a network call.
        val again = e.make()
        assertEquals("tok_1", block { again.session.ready() })
        assertEquals(1, e.api.calls("POST /v1/sdk/session").size)
        again.shutdown()
    }

    @Test fun eventsBatchAtFlushAtWithIdsAndOrder() {
        val e = env(SnagOptions(flushAt = 3, flushIntervalSeconds = 3600))
        block { e.core.openSession() }
        e.core.track("a", mapOf("n" to 1)); e.core.track("b", emptyMap()); e.core.track("c", mapOf("ok" to true))
        eventually { assertEquals(1, e.api.calls("POST /v1/sdk/events").size) }
        val req = e.api.calls("POST /v1/sdk/events").single()
        assertEquals("tok_1", req.token)
        val events = req.json!!["events"] as JsonArray
        assertEquals(listOf("a", "b", "c"), events.map { (it as JsonObject)["name"]!!.jsonPrimitive.content })
        assertEquals(3, events.map { (it as JsonObject)["id"]!!.jsonPrimitive.content }.toSet().size)
        assertEquals("1", ((events[0] as JsonObject)["properties"] as JsonObject)["n"]!!.jsonPrimitive.content)
        eventually { assertEquals(0, e.core.queue.size) }
    }

    /** A timestamp on a whole second has no fraction, and as text it would sort after later ones in that second. */
    @Test fun eventsAreOrderedByTimeNotByTheirText() {
        val e = env(SnagOptions(flushAt = 100, flushIntervalSeconds = 3600, autoCapture = false))
        val none = JsonObject(emptyMap())
        e.core.queue.add("half_past", none, "2026-12-24T10:00:00.500Z")
        e.core.queue.add("on_the_second", none, "2026-12-24T10:00:00Z")
        e.core.queue.add("earlier", none, "2026-12-24T09:59:59.900Z")
        e.core.queue.add("later", none, "2026-12-24T10:00:01Z")
        assertEquals(listOf("earlier", "on_the_second", "half_past", "later"), e.core.queue.snapshot().map { it.name })
    }

    /** Options of zero don't stop events: both are treated as 1. */
    @Test fun zeroFlushAtAndQueueSizeStillDeliver() {
        val e = env(SnagOptions(flushAt = 0, maxQueuedEvents = 0, flushIntervalSeconds = 3600, autoCapture = false))
        block { e.core.openSession() }
        e.core.track("only", emptyMap())
        eventually {
            val names = e.api.calls("POST /v1/sdk/events").flatMap { r -> (r.json!!["events"] as JsonArray).map { (it as JsonObject)["name"]!!.jsonPrimitive.content } }
            assertEquals(listOf("only"), names)
        }
    }

    /** After a second configure(), the instance it replaced sends nothing more. */
    @Test fun anInstanceThatWasShutDownSendsNothingMore() {
        val e = env()
        block { e.core.openSession() }
        e.core.shutdown()
        val before = e.api.requests.size
        val r = runCatching { block { e.core.api.request("GET", "sdk/help") } }
        assertTrue(r.exceptionOrNull() is SnagError.NotConfigured)
        assertEquals(before, e.api.requests.size)
    }

    @Test fun invalidAndReservedEventNamesAreDropped() {
        val e = env()
        e.core.track("snag_internal", emptyMap()); e.core.track("bad/name", emptyMap())
        Thread.sleep(100)
        assertEquals(0, e.core.queue.size)
    }

    @Test fun offlineEventsPersistAndAreDeliveredAfterRestart() {
        val e = env(SnagOptions(flushAt = 100, flushIntervalSeconds = 3600))
        block { e.core.openSession() }
        e.api.always("POST /v1/sdk/events", e.api.error(503, "unavailable"))
        e.core.track("a", emptyMap()); e.core.track("b", emptyMap())
        eventually { assertEquals(2, e.core.queue.size) }
        assertFalse(block { e.core.queue.flush() })
        val file = e.dir.listFiles()!!.single { it.name.startsWith("events-") }
        assertTrue(file.readText().contains("\"a\"") && file.readText().contains("\"b\""))
        e.core.shutdown()
        e.api.always("POST /v1/sdk/events", e.api.json(202, """{"accepted":2}"""))
        val again = e.make(SnagOptions(flushAt = 100, flushIntervalSeconds = 3600))
        assertEquals(2, again.queue.size)
        assertTrue(block { again.queue.flush() })
        val last = e.api.calls("POST /v1/sdk/events").last().json!!["events"] as JsonArray
        assertEquals(listOf("a", "b"), last.map { (it as JsonObject)["name"]!!.jsonPrimitive.content })
        again.shutdown()
    }

    @Test fun rejectedBatchIsDropped() {
        val e = env(SnagOptions(flushAt = 100, flushIntervalSeconds = 3600))
        block { e.core.openSession() }
        e.api.enqueue("POST /v1/sdk/events", e.api.error(400, "validation_error"))
        e.core.track("a", emptyMap())
        eventually { assertEquals(1, e.core.queue.size) }
        assertTrue(block { e.core.queue.flush() })
        assertEquals(0, e.core.queue.size)
    }

    @Test fun unauthorizedReopensSessionOnceAndRetries() {
        val e = env(SnagOptions(flushAt = 100, flushIntervalSeconds = 3600))
        block { e.core.openSession() }
        e.api.enqueue("POST /v1/sdk/events", e.api.error(401, "unauthorized"))
        e.core.track("a", emptyMap())
        eventually { assertEquals(1, e.core.queue.size) }
        assertTrue(block { e.core.queue.flush() })
        val calls = e.api.calls("POST /v1/sdk/events")
        assertEquals(listOf("tok_1", "tok_2"), calls.map { it.token })
        assertEquals(2, e.api.calls("POST /v1/sdk/session").size)
    }

    @Test fun identifySendsUserAndStoresIt() {
        val e = env()
        block { e.core.openSession() }
        val u = block { e.core.identify("usr_42", "hash42", SnagTraits(email = "u@x.co")) }
        val req = e.api.calls("POST /v1/sdk/identify").single()
        assertEquals("usr_42", req.json!!["user_id"]!!.jsonPrimitive.content)
        assertEquals("hash42", req.json!!["user_hash"]!!.jsonPrimitive.content)
        assertEquals("u@x.co", (req.json!!["traits"] as JsonObject)["email"]!!.jsonPrimitive.content)
        assertEquals("usr_42", e.core.identity.userId)
        assertEquals("tok_2", e.core.session.token)
        assertEquals("u@x.co", u.email)
    }

    @Test fun switchingUsersResetsIdentityAndMovesPushToken() {
        val e = env()
        block { e.core.openSession() }
        e.core.setPushToken("fcm-token-1")
        block { e.core.identify("usr_1", null, null) }
        val anon1 = e.core.identity.anonymousId
        val pushesBefore = e.api.calls("PUT /v1/sdk/push-token").size
        block { e.core.identify("usr_2", null, null) }
        assertNotEquals(anon1, e.core.identity.anonymousId)
        assertEquals("usr_2", e.core.identity.userId)
        eventually { assertTrue(e.api.calls("PUT /v1/sdk/push-token").size > pushesBefore) }
    }

    @Test fun pushTokenRegistersAsFcm() {
        val e = env()
        block { e.core.openSession() }
        e.core.setPushToken("fcm-abc")
        eventually { assertEquals(1, e.api.calls("PUT /v1/sdk/push-token").size) }
        val body = e.api.calls("PUT /v1/sdk/push-token").single().json!!
        assertEquals("fcm-abc", body["push_token"]!!.jsonPrimitive.content)
        assertEquals("fcm", body["provider"]!!.jsonPrimitive.content)
        assertNull(body["apns_sandbox"])
    }

    @Test fun logoutUnregistersPushAndStartsAnonymousSession() {
        val e = env(SnagOptions(flushIntervalSeconds = 3600))
        block { e.core.openSession() }
        e.core.setPushToken("fcm-abc")
        block { e.core.identify("usr_1", null, null) }
        val anon = e.core.identity.anonymousId
        block { e.core.logout() }
        val pushCalls = e.api.requests.filter { it.path == "/v1/sdk/push-token" }
        assertEquals("DELETE", pushCalls[pushCalls.size - 2].method)
        assertEquals("PUT", pushCalls.last().method)
        assertNull(e.core.identity.userId)
        assertNotEquals(anon, e.core.identity.anonymousId)
        assertNull(e.api.calls("POST /v1/sdk/session").last().json!!["user_id"])
    }

    @Test fun deleteUserErasesAndClearsLocalQueue() {
        val e = env(SnagOptions(flushAt = 100, flushIntervalSeconds = 3600))
        block { e.core.openSession() }
        e.api.always("POST /v1/sdk/events", e.api.error(503, "down"))
        e.core.track("a", emptyMap())
        eventually { assertEquals(1, e.core.queue.size) }
        val anon = e.core.identity.anonymousId
        block { e.core.deleteUser() }
        assertEquals(1, e.api.calls("DELETE /v1/sdk/user/delete").size)
        assertEquals(0, e.core.queue.size)
        assertNotEquals(anon, e.core.identity.anonymousId)
    }

    @Test fun notificationsParseReportOpenAndRoute() {
        val e = env()
        block { e.core.openSession() }
        assertNull(cx.snag.ui.SnagNotifications.parse("not json"))
        var opened: SnagNotification? = null
        Snag.onNotificationOpened = { opened = it }
        val raw = """{"type":"reply","delivery_id":"dlv_9","conversation_id":"conv_1","message_id":"msg_1"}"""
        assertTrue(Snag.handleNotification(mapOf("snag" to raw)))
        assertFalse(Snag.handleNotification(mapOf("other" to "x")))
        assertTrue(Snag.isSnagNotification(mapOf("snag" to raw)))
        eventually { assertNotNull(opened) }
        assertEquals(SnagNotification.Kind.REPLY, opened!!.kind)
        assertEquals("conv_1", opened!!.conversationId)
        eventually { assertEquals(1, e.api.calls("POST /v1/sdk/deliveries/dlv_9/opened").size) }
    }

    /** A tap's payload is a plain intent extra that any app can send, so an unproven tap gets no risky routing. */
    @Test fun unprovenNotificationTapsAreRoutedWithCare() {
        val e = env()
        block { e.core.openSession() }
        Snag.onNotificationOpened = null
        val routed = java.util.concurrent.CopyOnWriteArrayList<String>()
        val opened = java.util.concurrent.CopyOnWriteArrayList<String>()
        var sheets = 0
        Snag.onDeepLink = { routed += it; false }
        e.core.openNotificationUrl = { opened += it }
        e.core.showReferrals = { sheets += 1 }
        fun tap(id: String, link: String) = """{"type":"campaign","delivery_id":"$id","link":"$link"}"""
        try {
            // An invite code is never claimed from a tap the SDK can't prove it posted.
            assertTrue(Snag.handleNotification(mapOf("snag" to tap("d1", "snag://referrals?code=EVIL"))))
            eventually { assertEquals(1, sheets) }
            assertEquals(0, e.api.calls("POST /v1/sdk/referrals/claim").size)
            // Schemes that carry an intent, read local data or run script go nowhere.
            for ((i, link) in listOf("intent://x#Intent;component=a/.B;end", "file:///data/data/app/secret", "content://app.provider/x",
                "javascript:alert(1)").withIndex()) Snag.handleNotification(mapOf("snag" to tap("b$i", link)))
            // Ordinary links still reach the app's handler, then the checked opener.
            Snag.handleNotification(mapOf("snag" to tap("d2", "https://example.com/offer")))
            Snag.handleNotification(mapOf("snag" to tap("d3", "myapp://paywall")))
            Snag.handleNotification(mapOf("snag" to tap("d4", "/settings")))
            eventually { assertEquals(listOf("https://example.com/offer", "myapp://paywall", "/settings"), routed.toList()) }
            assertEquals(listOf("https://example.com/offer", "myapp://paywall"), opened.toList())
            // A proven tap (the proof this install attached when it posted the notification) may claim.
            val own = tap("d5", "snag://referrals?code=FRIEND")
            val proof = e.core.tapProof(own)
            assertTrue(e.core.isOwnTap(own, proof))
            assertFalse(e.core.isOwnTap(tap("d5", "snag://referrals?code=EVIL"), proof))
            assertFalse(e.core.isOwnTap(own, null))
            assertFalse(e.core.isOwnTap(own, "00"))
            e.core.handleNotification(cx.snag.ui.SnagNotifications.parse(own)!!, trusted = true)
            eventually { assertEquals(1, e.api.calls("POST /v1/sdk/referrals/claim").size) }
        } finally { Snag.onDeepLink = null }
    }

    @Test fun aPushSignedByTheServerIsTrustedOnTap() {
        val e = env()
        e.api.always("PUT /v1/sdk/push-token", e.api.json(200, """{"tap_key":"3f1c9a7e"}"""))
        block { e.core.openSession() }
        Snag.onNotificationOpened = null
        Snag.onDeepLink = null
        var sheets = 0
        e.core.showReferrals = { sheets += 1 }
        val raw = """{"type":"campaign","delivery_id":"d9","link":"snag://referrals?code=FRIEND"}"""
        // What the backend sends as `snag_sig` for this payload under this key (HMAC-SHA256, hex).
        val sig = "8eb0851d0708f6b1161971292f1a0829f2134045ae136c11c39300eee346fc03"
        // Before the device has its key, nothing is trusted.
        assertFalse(e.core.isServerSigned(raw, sig))
        e.core.setPushToken("fcm-abc")
        eventually { assertTrue(e.core.isServerSigned(raw, sig)) }
        assertFalse(e.core.isServerSigned(raw.replace("FRIEND", "EVIL"), sig))
        assertFalse(e.core.isServerSigned(raw, null))
        assertFalse(e.core.isServerSigned(raw, ""))
        assertFalse(e.core.isServerSigned(raw, "00"))
        // A forged tap with the same link opens the sheet; the signed one claims the code.
        assertTrue(Snag.handleNotification(mapOf("snag" to raw.replace("d9", "d8"), "snag_sig" to sig)))
        eventually { assertEquals(1, sheets) }
        assertEquals(0, e.api.calls("POST /v1/sdk/referrals/claim").size)
        assertTrue(Snag.handleNotification(mapOf("snag" to raw, "snag_sig" to sig)))
        eventually { assertEquals(1, e.api.calls("POST /v1/sdk/referrals/claim").size) }
    }

    @Test fun jsonBridge() {
        val o = jsonObjectOf(mapOf("s" to "x", "i" to 3, "d" to 1.5, "b" to true, "n" to null, "l" to listOf(1, "a"), "m" to mapOf("k" to "v")))
        assertEquals(JsonPrimitive("x"), o["s"])
        assertEquals(JsonPrimitive(3L), o["i"])
        assertEquals(JsonPrimitive(1.5), o["d"])
        assertEquals(JsonPrimitive(true), o["b"])
        assertEquals(kotlinx.serialization.json.JsonNull, o["n"])
        assertEquals(2, (o["l"] as JsonArray).size)
        assertEquals("v", (o["m"] as JsonObject)["k"]!!.jsonPrimitive.content)
    }

    @Test fun socketUrls() {
        assertEquals("wss://api.snag.cx/v1/realtime?app_key=pk_1&user_token=t",
            cx.snag.internal.RealtimeClient.socketUrl("https://api.snag.cx", "pk_1", "t"))
        assertEquals("ws://127.0.0.1:8010/v1/realtime?app_key=pk_1&user_token=t",
            cx.snag.internal.RealtimeClient.socketUrl("http://127.0.0.1:8010/", "pk_1", "t"))
    }

    @Test fun themeHexParsing() {
        assertEquals(androidx.compose.ui.graphics.Color(0xFF112233), SnagTheme.parseHex("#112233"))
        assertNull(SnagTheme.parseHex("12345"))
        assertNull(SnagTheme.parseHex("#zzzzzz"))
    }
}
