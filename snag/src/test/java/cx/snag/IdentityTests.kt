package cx.snag

import cx.snag.internal.IdentityChanged
import cx.snag.internal.RetiredIdentity
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Identity lifecycle (docs/IDENTITY_LIFECYCLE.md): events, sessions and calls stay with the right user. */
class IdentityTests {
    private var env: TestEnv? = null
    private fun env(options: SnagOptions = SnagOptions(flushAt = 100, flushIntervalSeconds = 3600, autoCapture = false)) =
        TestEnv(options = options).also { env = it }

    @After fun tearDown() { env?.close() }

    /** Accepted event uploads: (token, event names). */
    private fun uploads(e: TestEnv) = e.api.calls("POST /v1/sdk/events").map { r ->
        r.token to (r.json!!["events"] as JsonArray).map { (it as JsonObject)["name"]!!.jsonPrimitive.content }
    }

    @Test fun eventsTrackedBeforeASwitchAreSentAsTheUserWhoTrackedThem() {
        val e = env()
        block { e.core.openSession() }
        block { e.core.identify("usr_a", null, null) }
        val tokenA = e.core.session.token
        e.api.all = e.api.error(503, "down") // offline while A tracks, then switches
        e.core.track("a_event", emptyMap())
        eventually { assertEquals(1, e.core.queue.size) }
        Snag.identify("usr_b") // the switch happens now, even offline
        e.core.track("b_event", emptyMap())
        eventually { assertEquals(2, e.core.queue.size) }
        e.api.all = null
        e.api.always("POST /v1/sdk/events", e.api.json(202, "{}"))
        eventually { assertEquals("usr_b", e.core.session.user?.let { e.core.identity.userId }) }
        eventually { block { e.core.queue.flush(force = true) }; assertEquals(0, e.core.queue.size) }
        val sent = uploads(e)
        assertEquals(tokenA, sent.single { "a_event" in it.second }.first)
        assertNotEquals(tokenA, sent.single { "b_event" in it.second }.first)
    }

    /** ready() during a logout gives the new identity's session, not an error and never the previous user's token. */
    @Test fun readyOpensForTheNewIdentityWhenLogoutLandsWhileTheSessionIsOpening() {
        val e = env()
        e.api.enqueue("POST /v1/sdk/session", e.api.session().setBodyDelay(400, TimeUnit.MILLISECONDS)) // tok_1, slow
        var token: String? = null
        val t = Thread { token = block { e.core.session.ready() } }.also { it.start() }
        eventually { assertEquals(1, e.api.calls("POST /v1/sdk/session").size) }
        val before = e.core.identity.anonymousId!!
        e.core.session.retire() // logout lands while tok_1 is on its way
        t.join(4000)
        val opens = e.api.calls("POST /v1/sdk/session")
        assertEquals(2, opens.size)
        val after = opens[1].json!!["anonymous_id"]!!.jsonPrimitive.content
        assertNotEquals(before, after)
        assertEquals("tok_2", token)
        assertEquals("tok_2", e.core.session.token)
        assertNull(e.core.identity.token(before)) // the late response wasn't saved for anyone
        assertEquals(after, e.core.identity.anonymousId)
    }

    /** deleteUser() erases the user who was current when it was called, whatever identity call comes next. */
    @Test fun deleteUserFollowedByLogoutErasesTheUserWhoAsked() {
        val e = env()
        block { e.core.openSession() }
        block { e.core.identify("usr_a", null, null) }
        val tokenA = e.core.session.token
        val anonA = e.core.identity.anonymousId
        // An earlier identity call is still on the network, so deleteUser waits behind it while logout runs at once.
        e.api.enqueue("PATCH /v1/sdk/user", e.api.session(identified = true, userId = "usr_a").setBodyDelay(400, TimeUnit.MILLISECONDS))
        Snag.setTraits(SnagTraits(name = "A"))
        val done = java.util.concurrent.CountDownLatch(1)
        var result: Result<Unit>? = null
        Snag.deleteUser { result = it; done.countDown() }
        Snag.logout()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertTrue(result!!.isSuccess)
        val deletes = e.api.calls("DELETE /v1/sdk/user/delete")
        assertEquals(1, deletes.size)
        assertEquals(tokenA, deletes.single().token)
        // The erased user leaves nothing behind to send, and the logout still stands.
        assertTrue(e.core.identity.retiredIdentities.none { it.anonymousId == anonA })
        assertNull(e.core.identity.userId)
    }

    @Test fun deleteUserFollowedByIdentifyNeverErasesTheNextUser() {
        val e = env()
        block { e.core.openSession() }
        block { e.core.identify("usr_a", null, null) }
        val tokenA = e.core.session.token
        e.api.enqueue("PATCH /v1/sdk/user", e.api.session(identified = true, userId = "usr_a").setBodyDelay(400, TimeUnit.MILLISECONDS))
        Snag.setTraits(SnagTraits(name = "A"))
        val done = java.util.concurrent.CountDownLatch(1)
        Snag.deleteUser { done.countDown() }
        Snag.identify("usr_b")
        assertTrue(done.await(5, TimeUnit.SECONDS))
        eventually { assertEquals("usr_b", e.core.identity.userId) }
        val deletes = e.api.calls("DELETE /v1/sdk/user/delete")
        assertEquals(listOf(tokenA), deletes.map { it.token })
    }

    @Test fun logoutIsImmediateEvenOffline() {
        val e = env()
        block { e.core.openSession() }
        block { e.core.identify("usr_a", null, null) }
        e.core.setUnread(3)
        e.api.all = e.api.error(503, "down")
        Snag.logout()
        // Synchronously: no user, no unread count, no identity.
        assertNull(Snag.currentUser)
        assertEquals(0, e.core.unread)
        assertNull(e.core.identity.userId)
        assertNull(e.core.identity.anonymousId)
        assertEquals(1, e.core.identity.retiredIdentities.size)
    }

    @Test fun offlineIdentifyCompletesOnTheNextLaunch() {
        val e = env()
        e.api.all = e.api.error(503, "down")
        val result = CopyOnWriteArrayList<Result<SnagUser>>()
        Snag.identify("usr_offline", "hash_1") { result += it }
        eventually { assertEquals(1, result.size) }
        assertTrue(result.single().isFailure)
        assertEquals("usr_offline", e.core.identity.userId)
        assertEquals("usr_offline", e.core.identity.pendingIdentify?.userId)
        e.core.shutdown()
        e.api.all = null
        val again = e.make(SnagOptions(flushAt = 100, flushIntervalSeconds = 3600, autoCapture = false))
        block { again.openSession() }
        val open = e.api.calls("POST /v1/sdk/session").last().json!!
        assertEquals("usr_offline", open["user_id"]!!.jsonPrimitive.content)
        assertEquals("hash_1", open["user_hash"]!!.jsonPrimitive.content)
        assertNull(again.identity.pendingIdentify)
        again.shutdown()
    }

    @Test fun aLateIdentifyResponseCannotBringBackTheOldUser() {
        val e = env()
        block { e.core.openSession() }
        e.api.enqueue("POST /v1/sdk/identify",
            e.api.session(identified = true, userId = "usr_a", euId = "eu_a").setBodyDelay(400, TimeUnit.MILLISECONDS))
        val identified = CopyOnWriteArrayList<Result<SnagUser>>()
        Snag.identify("usr_a") { identified += it }
        eventually { assertEquals(1, e.api.calls("POST /v1/sdk/identify").size) } // in flight
        val loggedOut = CopyOnWriteArrayList<Result<Unit>>()
        Snag.logout { loggedOut += it }
        eventually(6000) { assertEquals(1, loggedOut.size) }
        assertTrue(identified.single().isFailure) // its response arrived after the logout: discarded
        assertNull(e.core.identity.userId)
        assertNotEquals("eu_a", Snag.currentUser?.id)
    }

    @Test fun identityCallsRunInTheOrderTheyWereMade() {
        val e = env()
        block { e.core.openSession() }
        val done = CopyOnWriteArrayList<String>()
        Snag.identify("usr_1") { done += "identify1" }
        Snag.setTraits(SnagTraits(name = "One")) { done += "traits" }
        Snag.logout { done += "logout" }
        Snag.identify("usr_2") { done += "identify2" }
        eventually { assertEquals(listOf("identify1", "traits", "logout", "identify2"), done.toList()) }
        assertEquals("usr_2", e.core.identity.userId)
        val ids = e.api.calls("POST /v1/sdk/identify").map { it.json!!["user_id"]!!.jsonPrimitive.content }
        assertEquals(listOf("usr_1", "usr_2"), ids)
    }

    @Test fun aSavedLoginWithARejectedHashContinuesAnonymously() {
        val e = env()
        e.core.identity.userId = "usr_bad"
        e.core.identity.userHash = "wrong"
        e.api.enqueue("POST /v1/sdk/session", e.api.error(401, "identity_verification_failed"))
        block { e.core.openSession() }
        val opens = e.api.calls("POST /v1/sdk/session")
        assertEquals(2, opens.size)
        assertNull(opens.last().json!!["user_id"])
        assertNull(e.core.identity.userId)
        assertTrue(e.core.session.token != null)
    }

    @Test fun eventsOfAUserWhoNeverGotASessionAreStillSentAsThem() {
        val e = env()
        e.api.all = e.api.error(503, "down")
        Snag.identify("usr_never")
        e.core.track("lonely", emptyMap())
        eventually { assertEquals(1, e.core.queue.size) }
        val owner = e.core.queue.snapshot().single().owner
        Snag.logout()
        e.api.all = null
        e.api.always("POST /v1/sdk/events", e.api.json(202, "{}"))
        eventually { block { e.core.queue.flush(force = true) }; assertEquals(0, e.core.queue.size) }
        // A session was opened as that identity, only to send its events.
        val asThem = e.api.calls("POST /v1/sdk/session").filter { it.json!!["anonymous_id"]?.jsonPrimitive?.content == owner }
        assertEquals("usr_never", asThem.last().json!!["user_id"]!!.jsonPrimitive.content)
        assertTrue(uploads(e).any { "lonely" in it.second })
        eventually { assertTrue(e.core.identity.retiredIdentities.none { it.anonymousId == owner }) }
    }

    @Test fun retiredIdentitiesExpireAfterSevenDays() {
        val e = env()
        block { e.core.openSession() }
        e.api.always("POST /v1/sdk/events", e.api.error(503, "down"))
        e.core.track("old", emptyMap())
        eventually { assertEquals(1, e.core.queue.size) }
        val owner = e.core.queue.snapshot().single().owner!!
        Snag.logout()
        e.core.identity.retiredIdentities = listOf(RetiredIdentity(owner, System.currentTimeMillis() - 8 * 24 * 3600_000L))
        block { e.core.queue.flush(force = true) }
        assertEquals(0, e.core.queue.snapshot().count { it.owner == owner })
        assertNull(e.core.identity.token(owner))
        assertTrue(e.core.identity.retiredIdentities.isEmpty())
    }

    @Test fun userHashMovesFromPlainPrefsToTheSecretStore() {
        val e = env()
        e.kv.put("snag.abcdefghijkl.user_hash", "legacy_hash")
        assertEquals("legacy_hash", e.core.identity.userHash)
        assertEquals("legacy_hash", e.secrets.get("snag.abcdefghijkl.user_hash"))
        assertNull(e.kv.get("snag.abcdefghijkl.user_hash"))
    }

    @Test fun legacyQueuedEventsBelongToTheIdentityStoredAtLaunch() {
        val e = env()
        block { e.core.openSession() }
        val anon = e.core.identity.anonymousId!!
        e.core.shutdown()
        java.io.File(e.dir, "events-abcdefghijkl.json")
            .writeText("""[{"id":"a","name":"legacy","properties":{},"timestamp":"2026-01-01T00:00:00Z"}]""")
        val again = e.make(SnagOptions(flushAt = 100, flushIntervalSeconds = 3600, autoCapture = false))
        assertEquals(anon, again.queue.snapshot().single().owner)
        again.shutdown()
    }

    @Test fun deleteUserLeavesNoHashOrTokenOfTheErasedUser() {
        val e = env()
        block { e.core.openSession() }
        block { e.core.identify("usr_a", "hash_a", null) }
        val anon = e.core.identity.anonymousId!!
        block { e.core.deleteUser() }
        assertNull(e.core.identity.retiredHash(anon))
        assertNull(e.core.identity.token(anon))
        assertNull(e.core.identity.userHash)
    }

    /** A request made for one user fails after a logout instead of going out with the next user's token. */
    @Test fun aRequestMadeForOneUserIsNeverSentAsTheNext() {
        val e = env()
        block { e.core.openSession() }
        val g = e.core.session.generation
        block { e.core.api.request("PATCH", "sdk/user", generation = g) } // still that user: sent
        assertEquals(1, e.api.calls("PATCH /v1/sdk/user").size)
        e.core.session.retire() // logout: the next request would open the new anonymous session
        var refused = false
        try { block { e.core.api.request("PATCH", "sdk/user", generation = g) } } catch (_: IdentityChanged) { refused = true }
        assertTrue(refused)
        assertEquals(1, e.api.calls("PATCH /v1/sdk/user").size)
    }

    @Test fun aLateUnreadCountOfThePreviousUserIsDropped() {
        val e = env()
        block { e.core.openSession() }
        val conv = """{"id":"conv_1","subject":"","status":"open","last_message_at":"2026-11-23T10:00:00Z","last_message_preview":"hi","last_message_author":"agent","unread_count":3,"csat_rating":null,"created_at":"2026-11-23T09:00:00Z"}"""
        e.api.enqueue("GET /v1/sdk/conversations", e.api.json(200, """{"data":[$conv]}""").setBodyDelay(300, TimeUnit.MILLISECONDS))
        e.core.refreshUnread()
        eventually { assertEquals(1, e.api.calls("GET /v1/sdk/conversations").size) }
        e.core.retireIdentity()
        Thread.sleep(700) // the count lands
        assertEquals(0, e.core.unread)
    }

    // --- push detach at logout ---------------------------------------------------------------------------------

    @Test fun aPushDetachThatFailedAtLogoutIsSentBeforeTheNextRegistration() {
        val e = env()
        block { e.core.openSession() }
        e.core.identity.pushToken = "fcm_1"
        val tokenA = e.core.session.token
        e.api.all = e.api.error(503, "down") // signed out while offline
        block { e.core.logout() }
        assertEquals(listOf(tokenA), e.core.identity.pendingPushDetach.map { it.token })
        e.api.all = null
        e.api.requests.clear()
        block { e.core.openSession() }
        val push = e.api.requests.filter { it.path == "/v1/sdk/push-token" }
        assertEquals(listOf("DELETE", "PUT"), push.map { it.method })
        assertEquals(tokenA, push[0].token) // as the user who signed out
        assertNotEquals(tokenA, push[1].token)
        assertTrue(e.core.identity.pendingPushDetach.isEmpty())
    }

    @Test fun aPushDetachTheServerRefusesIsNotKept() {
        val e = env()
        block { e.core.openSession() }
        e.api.enqueue("DELETE /v1/sdk/push-token", e.api.error(401, "not_authenticated"))
        block { e.core.logout() }
        assertEquals(1, e.api.calls("DELETE /v1/sdk/push-token").size)
        assertTrue(e.core.identity.pendingPushDetach.isEmpty())
    }
}
