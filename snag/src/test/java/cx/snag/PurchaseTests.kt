package cx.snag

import cx.snag.internal.PurchaseReporter
import cx.snag.internal.PurchaseSource
import cx.snag.internal.StorePurchase
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class PurchaseTests {
    private var env: TestEnv? = null
    private val TOKEN = "6f1c2a0e-4b7d-5c3e-9a1f-0d2e3c4b5a69"

    private class FakeSource(vararg initial: StorePurchase) : PurchaseSource {
        val items = CopyOnWriteArrayList(initial.toList())
        val queries = AtomicInteger()
        override suspend fun purchases(): List<StorePurchase> { queries.incrementAndGet(); return items.toList() }
        val acknowledged = CopyOnWriteArrayList<String>()
        @Volatile var acknowledges = true
        override suspend fun acknowledge(purchaseToken: String): Boolean {
            acknowledged += purchaseToken
            if (acknowledges) items.replaceAll { if (it.purchaseToken == purchaseToken) it.copy(acknowledged = true) else it }
            return acknowledges
        }
    }

    private fun sub(token: String, product: String = "stillwater.annual", order: String? = "GPA.1234-5678-9012-34567", purchased: Boolean = true) =
        StorePurchase(token, product, order, purchased)

    private fun env(source: PurchaseSource?, options: SnagOptions = SnagOptions(flushIntervalSeconds = 3600)): TestEnv {
        val e = TestEnv(options = options).also { env = it }
        e.core.purchases.source = source
        return e
    }

    private fun TestEnv.posts() = api.calls("POST /v1/sdk/purchases")

    @After fun tearDown() { env?.close(); Snag.purchaseHandler = null }

    @Test fun appAccountTokenIsDecodedAndExposed() {
        val e = env(null)
        assertNull(Snag.appAccountToken)
        e.api.enqueue("POST /v1/sdk/session", e.api.session(appAccountToken = TOKEN))
        block { e.core.openSession() }
        assertEquals(TOKEN, e.core.session.user!!.appAccountToken)
        assertEquals(TOKEN, Snag.appAccountToken)
        // A traits update whose response omits the token keeps it.
        e.api.enqueue("PATCH /v1/sdk/user", e.api.json(200, """{"id":"eu_1","anonymous":true,"name":"Ana"}"""))
        block { e.core.session.setTraits(SnagTraits(name = "Ana")) }
        assertEquals(TOKEN, Snag.appAccountToken)
        // Empty string decodes as null.
        e.api.enqueue("POST /v1/sdk/identify", e.api.json(200, """{"token":"t","user":{"id":"eu_2","user_id":"u","app_account_token":""}}"""))
        block { e.core.identify("u", null, null) }
        assertNull(Snag.appAccountToken)
    }

    @Test fun sessionStartPostsEachPurchasedItemOnce() {
        val src = FakeSource(sub("tok_a"), sub("tok_b", product = "coins_100", order = null), sub("tok_pending", purchased = false))
        val e = env(src)
        block { e.core.openSession() }
        eventually { assertEquals(2, e.posts().size) }
        val a = e.posts().first { it.json!!["purchase_token"]!!.jsonPrimitive.content == "tok_a" }.json!!
        assertEquals("google_play", a["store"]!!.jsonPrimitive.content)
        assertEquals("stillwater.annual", a["product_id"]!!.jsonPrimitive.content)
        assertEquals("GPA.1234-5678-9012-34567", a["order_id"]!!.jsonPrimitive.content)
        val b = e.posts().first { it.json!!["purchase_token"]!!.jsonPrimitive.content == "tok_b" }
        assertFalse(b.json!!.containsKey("order_id"))
        assertEquals("coins_100", b.json!!["product_id"]!!.jsonPrimitive.content)
        assertEquals("tok_1", b.token)
        assertTrue(e.posts().none { it.body.contains("tok_pending") })
        // Later syncs (manual, identify of the same user) don't re-post.
        block { e.core.syncPurchases() }
        block { e.core.syncPurchases() }
        assertEquals(2, e.posts().size)
        // A pending purchase that completes is reported on the next sync.
        src.items[2] = sub("tok_pending")
        block { e.core.syncPurchases() }
        assertEquals(3, e.posts().size)
    }

    @Test fun dedupePersistsAcrossRestarts() {
        val src = FakeSource(sub("tok_a"))
        val e = env(src)
        block { e.core.openSession() }
        eventually { assertEquals(1, e.posts().size) }
        e.core.shutdown()
        val again = e.make(SnagOptions(flushIntervalSeconds = 3600))
        again.purchases.source = src
        block { again.openSession() }
        eventually { assertTrue(src.queries.get() >= 2) }
        block { again.syncPurchases() }
        assertEquals(1, e.posts().size)
        again.shutdown()
    }

    @Test fun userSwitchRepostsForTheNewUser() {
        val src = FakeSource(sub("tok_a"))
        val e = env(src)
        block { e.core.openSession() }
        eventually { assertEquals(1, e.posts().size) }
        // Switching users: reset opens a new anonymous session, then identify returns a different Snag user.
        e.api.enqueue("POST /v1/sdk/session", e.api.session(euId = "eu_anon2"))
        e.api.enqueue("POST /v1/sdk/identify", e.api.session(identified = true, userId = "usr_2", euId = "eu_2"))
        block { e.core.identify("usr_1", null, null) } // first identify is still eu_1 (default) → no new post
        block { e.core.identify("usr_2", null, null) }
        eventually { assertEquals(2, e.posts().size) }
        assertEquals("tok_a", e.posts().last().json!!["purchase_token"]!!.jsonPrimitive.content)
        assertTrue(e.core.purchases.reported().containsAll(listOf("eu_1:tok_a", "eu_2:tok_a")))
    }

    @Test fun clientErrorsAreNotRetriedServerErrorsAre() {
        val src = FakeSource(sub("tok_bad"), sub("tok_ok"))
        val e = env(src, SnagOptions(flushIntervalSeconds = 3600, observePurchases = false))
        block { e.core.openSession() }
        assertEquals(0, e.posts().size) // observePurchases = false: no automatic sync
        e.api.enqueue("POST /v1/sdk/purchases", e.api.error(400, "wrong_app"), e.api.error(503, "unavailable"))
        block { e.core.syncPurchases() }
        assertEquals(2, e.posts().size)
        assertEquals(listOf("eu_1:tok_bad"), e.core.purchases.reported())
        // Next sync: the 4xx one isn't sent again, the 5xx one is.
        block { e.core.syncPurchases() }
        assertEquals(3, e.posts().size)
        assertEquals("tok_ok", e.posts().last().json!!["purchase_token"]!!.jsonPrimitive.content)
        assertEquals(listOf("eu_1:tok_bad", "eu_1:tok_ok"), e.core.purchases.reported())
        block { e.core.syncPurchases() }
        assertEquals(3, e.posts().size)
    }

    /** One purchase the server can't take yet doesn't stop the ones after it. */
    @Test fun aPurchaseThatFailsDoesNotHoldBackTheOthers() {
        val src = FakeSource(sub("tok_later"), sub("tok_ok"))
        val e = env(src, SnagOptions(flushIntervalSeconds = 3600, observePurchases = false))
        block { e.core.openSession() }
        e.api.enqueue("POST /v1/sdk/purchases", e.api.error(503, "unavailable"))
        block { e.core.syncPurchases() }
        assertEquals(listOf("tok_later", "tok_ok"), e.posts().map { it.json!!["purchase_token"]!!.jsonPrimitive.content })
        assertEquals(listOf("eu_1:tok_ok"), e.core.purchases.reported())
    }

    /** A session the server won't renew is a temporary problem, not a rejected purchase. */
    @Test fun aPurchaseRefusedForAnExpiredSessionIsTriedAgain() {
        val e = env(FakeSource(sub("tok_a")), SnagOptions(flushIntervalSeconds = 3600, observePurchases = false))
        block { e.core.openSession() }
        e.api.enqueue("POST /v1/sdk/purchases", e.api.error(401, "not_authenticated"), e.api.error(401, "not_authenticated"))
        block { e.core.syncPurchases() }
        assertTrue(e.core.purchases.reported().isEmpty())
        block { e.core.syncPurchases() }
        assertEquals(listOf("eu_1:tok_a"), e.core.purchases.reported())
    }

    @Test fun restoreFailsWhenAPurchaseCouldNotBeReported() {
        val e = env(FakeSource(sub("tok_a")), SnagOptions(flushIntervalSeconds = 3600, observePurchases = false))
        e.api.enqueue("POST /v1/sdk/purchases", e.api.error(503, "unavailable"))
        val failed = runCatching { block { e.core.syncPurchases(explicit = true) } } // opens the session itself
        assertTrue(failed.exceptionOrNull() is SnagError.Network)
        block { e.core.syncPurchases(explicit = true) } // the server is back
        assertEquals(listOf("eu_1:tok_a"), e.core.purchases.reported())
        e.core.purchases.source = PurchaseSource { throw IllegalStateException("Play went away") }
        assertTrue(runCatching { block { e.core.syncPurchases(explicit = true) } }.isFailure)
        e.core.purchases.source = null
        assertEquals("billing_unavailable", (runCatching { block { e.core.syncPurchases(explicit = true) } }.exceptionOrNull() as SnagError.Api).code)
    }

    /** A purchase the app made itself: sent at once as the current user's, without Play Billing in Snag's hands. */
    @Test fun reportPurchaseSendsItAsTheCurrentUsers() {
        val e = env(null, SnagOptions(flushIntervalSeconds = 3600, observePurchases = false))
        var result: Result<Unit>? = null
        Snag.reportPurchase("tok_mine", "stillwater.annual", "GPA.1") { result = it }
        eventually { assertTrue(result!!.isSuccess) }
        val body = e.posts().single().json!!
        assertEquals("google_play", body["store"]!!.jsonPrimitive.content)
        assertEquals("tok_mine", body["purchase_token"]!!.jsonPrimitive.content)
        assertEquals("stillwater.annual", body["product_id"]!!.jsonPrimitive.content)
        assertEquals("GPA.1", body["order_id"]!!.jsonPrimitive.content)
        assertEquals("true", body["explicit"]!!.jsonPrimitive.content)
        assertEquals(listOf("eu_1:tok_mine"), e.core.purchases.reported())
        // Not delivered: the caller is told, and nothing is marked as reported.
        e.api.enqueue("POST /v1/sdk/purchases", e.api.error(503, "unavailable"))
        result = null
        Snag.reportPurchase("tok_two", "stillwater.annual") { result = it }
        eventually { assertTrue(result!!.isFailure) }
        assertEquals(listOf("eu_1:tok_mine"), e.core.purchases.reported())
        result = null
        Snag.reportPurchase(" ", "stillwater.annual") { result = it }
        eventually { assertEquals("invalid_purchase", (result!!.exceptionOrNull() as SnagError.Api).code) }
        assertEquals(2, e.posts().size)
    }

    @Test fun networkFailureAndBrokenSourceAreSilent() {
        val e = env(PurchaseSource { throw IllegalStateException("Play went away") })
        block { e.core.openSession() }
        block { e.core.syncPurchases() } // doesn't throw
        assertEquals(0, e.posts().size)
        e.core.purchases.source = FakeSource(sub("tok_a"))
        e.api.server.shutdown()
        block { e.core.syncPurchases() } // network error: logged, not marked
        assertTrue(e.core.purchases.reported().isEmpty())
    }

    @Test fun reportedKeysAreCapped() {
        val items = (1..PurchaseReporter.MAX_KEYS + 5).map { sub("t$it") }
        val e = env(FakeSource(*items.toTypedArray()), SnagOptions(flushIntervalSeconds = 3600, observePurchases = false))
        block { e.core.openSession() }
        block { e.core.syncPurchases() }
        val keys = e.core.purchases.reported()
        assertEquals(PurchaseReporter.MAX_KEYS, keys.size)
        assertEquals("eu_1:t6", keys.first())
        assertEquals("eu_1:t${PurchaseReporter.MAX_KEYS + 5}", keys.last())
    }

    @Test fun redeemDefaultsObfuscatedAccountIdToTokenAndSyncs() {
        val src = FakeSource()
        val e = env(src)
        e.api.enqueue("POST /v1/sdk/session", e.api.session(appAccountToken = TOKEN))
        block { e.core.openSession() }
        eventually { assertEquals(1, src.queries.get()) }
        val offer = SnagOffer.from(SnagJson.parseToJsonElement("""{"offer_id":"off_1","product_id":"stillwater.annual"}""") as kotlinx.serialization.json.JsonObject)
        val handed = CopyOnWriteArrayList<SnagOfferPurchase>()
        Snag.purchaseHandler = { p -> handed += p; src.items += sub("tok_new"); true }
        assertTrue(block { Snag.redeem(null, offer) })
        assertEquals(TOKEN, handed.single().obfuscatedAccountId)
        eventually { assertEquals(1, e.posts().size) }
        assertEquals("tok_new", e.posts().single().json!!["purchase_token"]!!.jsonPrimitive.content)
        // An explicit id wins.
        assertTrue(block { Snag.redeem(null, offer, "acct_custom") })
        assertEquals("acct_custom", handed.last().obfuscatedAccountId)
    }

    private val quiet = SnagOptions(flushIntervalSeconds = 3600, observePurchases = false)

    /** An offer paid for later (cash, a slow card): once Play completes it, Snag reports and acknowledges it. */
    @Test fun aPendingOfferPurchaseIsFinishedOnceGooglePlayCompletesIt() {
        val src = FakeSource(sub("tok_p", purchased = false).copy(acknowledged = false), sub("tok_app").copy(acknowledged = false))
        val e = env(src, quiet)
        block { e.core.openSession() }
        Thread.sleep(200)
        assertEquals(0, src.queries.get()) // nothing to finish: Play isn't even asked
        e.core.purchases.noteUnfinished("eu_1", listOf("tok_p"))
        block { e.core.purchases.finishUnfinished() }
        assertEquals(1, src.queries.get())
        assertTrue(e.posts().isEmpty()) // still pending
        assertTrue(src.acknowledged.isEmpty())
        assertEquals(1, e.core.purchases.unfinished().size)

        src.items.replaceAll { if (it.purchaseToken == "tok_p") it.copy(purchased = true) else it }
        e.core.observePurchases() // what a session opening does, with observePurchases off
        eventually { assertEquals(listOf("tok_p"), src.acknowledged.toList()) }
        val body = e.posts().single().json!!
        assertEquals("tok_p", body["purchase_token"]!!.jsonPrimitive.content)
        assertEquals("true", body["explicit"]!!.jsonPrimitive.content)
        eventually { assertTrue(e.core.purchases.unfinished().isEmpty()) }
        // The app's own unacknowledged purchase is never touched, and there is nothing left to ask Play about.
        val asked = src.queries.get()
        block { e.core.purchases.finishUnfinished() }
        assertEquals(asked, src.queries.get())
        assertEquals(listOf("tok_p"), src.acknowledged.toList())
    }

    @Test fun anAcknowledgementThatFailsIsTriedAgain() {
        val src = FakeSource(sub("tok_a").copy(acknowledged = false))
        src.acknowledges = false
        val e = env(src, quiet)
        block { e.core.openSession() }
        e.core.purchases.noteUnfinished("eu_1", listOf("tok_a"))
        block { e.core.purchases.finishUnfinished() }
        assertEquals(1, src.acknowledged.size)
        assertEquals(1, e.core.purchases.unfinished().size)
        src.acknowledges = true
        block { e.core.purchases.finishUnfinished() }
        assertEquals(2, src.acknowledged.size)
        assertTrue(e.core.purchases.unfinished().isEmpty())
    }

    /** Bought by a user who has since signed out: acknowledged (they paid), but not reported as the next user's. */
    @Test fun aPurchaseFinishedUnderAnotherUserIsNotReportedAsTheirs() {
        val src = FakeSource(sub("tok_p").copy(acknowledged = false))
        val e = env(src, quiet)
        block { e.core.openSession() }
        e.core.purchases.noteUnfinished("eu_someone_else", listOf("tok_p"))
        block { e.core.purchases.finishUnfinished() }
        assertTrue(e.posts().isEmpty())
        assertEquals(listOf("tok_p"), src.acknowledged.toList())
    }

    @Test fun unfinishedPurchasesAreForgottenAfterAMonthAndCapped() {
        val src = FakeSource()
        val e = env(src, quiet)
        val r = e.core.purchases
        r.noteUnfinished("eu_1", listOf("tok_old"), now = 1_000)
        r.noteUnfinished("eu_1", listOf("tok_new", "", "bad|token"), now = 40L * 24 * 3600_000)
        assertEquals(2, r.unfinished().size)
        block { r.finishUnfinished(now = 40L * 24 * 3600_000 + 5) }
        assertEquals(listOf("tok_new"), r.unfinished().map { it.substringAfterLast('|') })
        r.noteUnfinished("eu_1", (1..40).map { "tok_$it" })
        assertEquals(PurchaseReporter.MAX_UNFINISHED, r.unfinished().size)
        r.noteUnfinished("eu_1", listOf("tok_40")) // the same token again: once
        assertEquals(1, r.unfinished().count { it.endsWith("|tok_40") })
    }
}
