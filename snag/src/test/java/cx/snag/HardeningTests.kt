package cx.snag

import cx.snag.internal.PurchaseSource
import cx.snag.internal.StorePurchase
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Event delivery, URLs, messenger, in-app and purchase fixes from the 0.2.2 review. */
class HardeningTests {
    private var env: TestEnv? = null
    private fun env(options: SnagOptions = SnagOptions(flushAt = 100, flushIntervalSeconds = 3600, autoCapture = false)) =
        TestEnv(options = options).also { env = it }

    @After fun tearDown() { env?.close(); Snag.inAppMessagesPaused = false }

    private fun names(r: FakeApi.Req) = (r.json!!["events"] as JsonArray).map { (it as JsonObject)["name"]!!.jsonPrimitive.content }

    // --- event delivery --------------------------------------------------------------------------------------

    @Test fun nonFiniteNumbersBecomeNull() {
        assertEquals(JsonNull, jsonOf(Double.NaN))
        assertEquals(JsonNull, jsonOf(Double.POSITIVE_INFINITY))
        assertEquals(JsonNull, jsonOf(Float.NEGATIVE_INFINITY))
        val e = env()
        block { e.core.openSession() }
        e.core.track("scored", mapOf("score" to Double.NaN, "ok" to 1.5))
        eventually { assertEquals(1, e.core.queue.size) }
        assertTrue(block { e.core.queue.flush() })
        val props = ((e.api.calls("POST /v1/sdk/events").last().json!!["events"] as JsonArray)[0] as JsonObject)["properties"] as JsonObject
        assertEquals(JsonNull, props["score"])
        assertEquals("1.5", props["ok"]!!.jsonPrimitive.content)
    }

    @Test fun oneInvalidEventDoesNotDropItsNeighbours() {
        val e = env()
        block { e.core.openSession() }
        e.api.handler = { r ->
            if (r.method == "POST" && r.path == "/v1/sdk/events") {
                if ("bad" in names(r)) e.api.error(400, "validation_error") else e.api.json(202, "{}")
            } else null
        }
        listOf("a", "b", "bad", "c", "d").forEach { e.core.track(it, emptyMap()) }
        eventually { assertEquals(5, e.core.queue.size) }
        assertTrue(block { e.core.queue.flush() })
        val accepted = e.api.calls("POST /v1/sdk/events").filter { "bad" !in names(it) }.flatMap { names(it) }
        assertEquals(listOf("a", "b", "c", "d"), accepted.sorted())
        assertEquals(0, e.core.queue.size)
    }

    @Test fun oversizedBatchIsSplit() {
        val e = env()
        block { e.core.openSession() }
        e.api.handler = { r ->
            if (r.method == "POST" && r.path == "/v1/sdk/events") {
                if (names(r).size > 2) e.api.error(413, "too_large") else e.api.json(202, "{}")
            } else null
        }
        (1..6).forEach { e.core.track("e$it", emptyMap()) }
        eventually { assertEquals(6, e.core.queue.size) }
        assertTrue(block { e.core.queue.flush() })
        val accepted = e.api.calls("POST /v1/sdk/events").filter { names(it).size <= 2 }.flatMap { names(it) }
        assertEquals((1..6).map { "e$it" }.sorted(), accepted.sorted())
    }

    @Test fun timeoutIsRetriedNotDropped() {
        val e = env()
        block { e.core.openSession() }
        // OkHttp itself retries a 408 once; two in a row reach the queue.
        e.api.enqueue("POST /v1/sdk/events", e.api.error(408, "timeout"), e.api.error(408, "timeout"))
        e.core.track("a", emptyMap())
        eventually { assertEquals(1, e.core.queue.size) }
        assertFalse(block { e.core.queue.flush() })
        assertEquals(1, e.core.queue.size)
        // An explicit flush skips the SDK's own backoff.
        assertTrue(block { e.core.queue.flush(force = true) })
    }

    @Test fun savedQueueIsReadOnFirstUseNotInTheConstructor() {
        val e = env()
        e.core.shutdown()
        val file = java.io.File(e.dir, "events-abcdefghijkl.json")
        file.writeText("""[{"id":"a","name":"x","properties":{},"timestamp":"2026-01-01T00:00:00Z"}]""")
        val again = e.make(SnagOptions(flushAt = 100, flushIntervalSeconds = 3600, autoCapture = false))
        file.writeText("""[{"id":"a","name":"x","properties":{},"timestamp":"2026-01-01T00:00:00Z"},{"id":"b","name":"y","properties":{},"timestamp":"2026-01-01T00:00:01Z"}]""")
        assertEquals(2, again.queue.size) // read now, so it sees the file as it is now
        again.shutdown()
    }

    // --- URLs ------------------------------------------------------------------------------------------------

    @Test fun idsStayOneSegment() {
        for (id in listOf("annual save", "a/b", "what?", "x#y", "café-ü", "100%", "a+b")) {
            val url = "https://api.test/v1/sdk/offers/${id.pathSegment()}/signature".toHttpUrl()
            assertEquals(id, url.pathSegments[3])
            assertEquals(5, url.pathSegments.size)
            assertNull(url.query)
        }
    }

    @Test fun notificationDeliveryIdIsEncoded() {
        val e = env()
        block { e.core.openSession() }
        e.core.handleNotification(SnagNotification(SnagNotification.Kind.BROADCAST, "d/1?x", null, null, null, null))
        eventually { assertTrue(e.api.requests.any { it.path == "/v1/sdk/deliveries/d%2F1%3Fx/opened" }) }
    }

    @Test fun aTapReportedTwiceCountsOnce() {
        val e = env()
        block { e.core.openSession() }
        var opened = 0
        Snag.onNotificationOpened = { opened++ }
        val n = SnagNotification(SnagNotification.Kind.BROADCAST, "dlv_twice", null, null, null, null)
        e.core.handleNotification(n) // from the launch intent
        e.core.handleNotification(n) // again from the app's push library
        eventually { assertEquals(1, e.api.calls("POST /v1/sdk/deliveries/dlv_twice/opened").size) }
        Thread.sleep(150)
        assertEquals(1, e.api.calls("POST /v1/sdk/deliveries/dlv_twice/opened").size)
        assertEquals(1, opened)
        Snag.onNotificationOpened = null
    }

    /** Play Billing 7 hands the listener a list; Billing 8 hands it a result object with `getProductDetailsList()`. */
    @Test fun productDetailsAreReadFromEitherBillingVersion() {
        class Billing8Result { @Suppress("unused") fun getProductDetailsList(): List<String> = listOf("p8") }
        assertEquals(listOf("p7"), PlayBilling.productDetailsIn(listOf("p7")))
        assertEquals(listOf("p8"), PlayBilling.productDetailsIn(Billing8Result()))
        assertEquals(emptyList<Any>(), PlayBilling.productDetailsIn(null))
        assertEquals(emptyList<Any>(), PlayBilling.productDetailsIn("unexpected"))
    }

    // --- messenger ---------------------------------------------------------------------------------------------

    private val conv = """{"id":"conv_1","subject":"","status":"open","last_message_at":"2026-11-23T10:00:00Z","last_message_preview":"hi","last_message_author":"agent","unread_count":0,"csat_rating":null,"created_at":"2026-11-23T09:00:00Z"}"""
    private fun msg(id: String, client: String) =
        """{"id":"$id","conversation_id":"conv_1","author":{"type":"user","id":null,"name":"Ana","avatar_url":""},"kind":"text","body":"hi","payload":{},"attachments":[],"client_id":"$client","read_by_user_at":null,"read_by_agent_at":null,"created_at":"2026-11-23T10:00:00Z"}"""

    @Test fun twoQuickFirstMessagesShareOneConversation() {
        val e = env()
        block { e.core.openSession() }
        e.api.handler = { r ->
            when {
                r.method == "POST" && r.path == "/v1/sdk/conversations" ->
                    e.api.json(201, "${conv.dropLast(1)},\"message\":${msg("m1", r.json!!["client_id"]!!.jsonPrimitive.content)}}")
                        .setBodyDelay(300, TimeUnit.MILLISECONDS)
                r.method == "POST" && r.path == "/v1/sdk/conversations/conv_1/messages" ->
                    e.api.json(201, msg("m2", r.json!!["client_id"]!!.jsonPrimitive.content))
                else -> null
            }
        }
        val store = ConversationStore(e.core, null)
        store.setDraft("first"); store.send()
        store.setDraft("second"); store.send()
        eventually { assertEquals(1, e.api.calls("POST /v1/sdk/conversations/conv_1/messages").size) }
        assertEquals(1, e.api.calls("POST /v1/sdk/conversations").size)
        store.close()
    }

    @Test fun messengerForgetsThePreviousUsersConversationsAtOnce() {
        val e = env()
        block { e.core.openSession() }
        e.api.always("GET /v1/sdk/conversations", e.api.json(200, """{"data":[$conv]}"""))
        val store = MessengerStore.make()!!
        store.refresh()
        eventually { assertEquals(1, store.state.value.conversations.size) }
        e.api.always("GET /v1/sdk/conversations", e.api.json(200, """{"data":[]}""").setBodyDelay(500, TimeUnit.MILLISECONDS))
        Snag.logout()
        eventually(1000) { assertTrue(store.state.value.conversations.isEmpty()) }
        store.close()
    }

    @Test fun anOpenThreadIsClearedWhenTheUserChanges() {
        val e = env()
        block { e.core.openSession() }
        val store = ConversationStore(e.core, "conv_1")
        // Sent until it lands: an event that arrives before the new store has started listening is not kept for it.
        eventually {
            e.core.realtime.inject(SnagRealtimeEvent.MessageCreated(SnagMessage.from(SnagJson.parseToJsonElement(msg("m1", "")) as JsonObject)))
            assertTrue(store.state.value.items.isNotEmpty())
        }
        Snag.logout()
        eventually { assertTrue(store.state.value.items.isEmpty()); assertNull(store.state.value.conversationId) }
        store.close()
    }

    // --- in-app ------------------------------------------------------------------------------------------------

    private fun inApp(id: String, expires: String? = null) = SnagInAppMessage.parse(SnagJson.parseToJsonElement(
        """{"id":"$id","format":"modal","content":{"title":"Hi"}${expires?.let { ",\"expires_at\":\"$it\"" } ?: ""}}""") as JsonObject)!!

    @Test fun expiredWhileQueuedIsNotShownAndUserChangeClearsTheQueue() {
        val e = env()
        val shown = CopyOnWriteArrayList<Pair<String, (InAppOutcome) -> Unit>>()
        e.core.inApp.presenter = InAppPresenter { m, finish -> shown += m.id to finish; true }
        e.core.inApp.gapMillis = 10
        var now = Instant.parse("2026-12-24T10:00:00Z")
        e.core.inApp.now = { now }
        e.core.inApp.receive(listOf(inApp("first"), inApp("soon", "2026-12-24T10:05:00Z"), inApp("later")))
        assertEquals(listOf("first"), shown.map { it.first })
        now = Instant.parse("2026-12-24T10:10:00Z") // "soon" expires while "first" is on screen
        shown.last().second(InAppOutcome.Dismissed)
        eventually { assertEquals(listOf("first", "later"), shown.map { it.first }) }
        // A late second outcome for the same showing is ignored.
        val reports = { e.api.requests.count { it.path.startsWith("/v1/sdk/inapp/first/") } }
        val before = reports()
        shown.first().second(InAppOutcome.Clicked(0))
        Thread.sleep(100)
        assertEquals(before, reports())
        // Another user: queued messages for the previous one are dropped.
        e.core.inApp.receive(listOf(inApp("queued_for_old_user")))
        e.core.retireIdentity()
        shown.last().second(InAppOutcome.Dismissed)
        Thread.sleep(100)
        assertTrue("queued_for_old_user" !in shown.map { it.first })
    }

    /** Messages on their way to the screen when the user signs out were for the previous user. */
    @Test fun inAppMessagesForThePreviousUserAreNotQueuedForTheNext() {
        val e = env()
        val shown = CopyOnWriteArrayList<String>()
        e.core.inApp.presenter = InAppPresenter { m, _ -> shown += m.id; true }
        val g = e.core.session.generation
        e.core.retireIdentity()
        e.core.inApp.receive(listOf(inApp("fetched_for_old_user")), g)
        assertTrue(shown.isEmpty())
        // Over realtime, a message arrives with the identity of its socket.
        e.core.realtime.inject(SnagRealtimeEvent.InAppMessage(SnagJson.parseToJsonElement(
            """{"id":"for_this_user","format":"modal","content":{"title":"Hi"}}""") as JsonObject))
        eventually { assertEquals(listOf("for_this_user"), shown.toList()) }
    }

    // --- links -------------------------------------------------------------------------------------------------

    @Test fun onlyWebAndMailLinksOpenFromContent() {
        val links = cx.snag.internal.NotificationLinks
        assertTrue(links.isContentLink("https://snag.cx/help"))
        assertTrue(links.isContentLink(" HTTP://example.com "))
        assertTrue(links.isContentLink("mailto:help@example.com"))
        for (u in listOf("tel:18005551234", "sms:123", "market://details?id=x", "myapp://settings", "intent://x#Intent;end",
            "file:///sdcard/a", "content://media/1", "javascript:alert(1)", "/relative", "", "https://a\nb")) {
            assertFalse(u, links.isContentLink(u))
        }
    }

    // --- purchases ---------------------------------------------------------------------------------------------

    @Test fun restoreSendsTheExplicitFlag() {
        val e = env()
        e.core.purchases.source = PurchaseSource { listOf(StorePurchase("tok_1", "annual", null, true)) }
        block { e.core.openSession() }
        block { e.core.syncPurchases() }
        assertNull(e.api.calls("POST /v1/sdk/purchases").last().json!!["explicit"])
        block { e.core.syncPurchases(explicit = true) } // already reported, but a restore sends it again
        assertEquals(true, e.api.calls("POST /v1/sdk/purchases").last().json!!["explicit"]!!.jsonPrimitive.booleanOrNull)
    }
}
