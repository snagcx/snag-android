package cx.snag

import cx.snag.ui.ReferralModel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class ReferralTests {
    private val env = TestEnv(options = SnagOptions(flushIntervalSeconds = 3600))

    @After fun tearDown() {
        env.close()
        SnagReferrals.onCustomReward = null; SnagReferrals.onCustomRewardAsync = null; Snag.onDeepLink = null; Snag.purchaseHandler = null
    }

    private fun obj(s: String) = SnagJson.parseToJsonElement(s) as JsonObject

    private val INFO = """{"enabled":true,"code":"ABCD2345","url":"https://snag.cx/r/ABCD2345",
        "share_text":"Try Stillwater: https://snag.cx/r/ABCD2345","invitee_reward":{"kind":"offer_code","label":"1 month free","extra":1},
        "referrer_reward":{"kind":"custom","label":"100 coins"},"invited":3,"qualified":1,"referred_by":null,"new_field":{"x":[1]},
        "rewards":[
          {"id":"rwd_1","role":"referrer","kind":"offer_code","label":"1 month free","status":"ready","platform":"android",
           "payload":{"code":"PLAYCODE1","redeem_url":"https://play.google.com/redeem?code=PLAYCODE1"},
           "created_at":"2026-12-01T10:00:00.123456Z","delivered_at":null,"redeemed_at":null,"surprise":true},
          {"id":"rwd_2","role":"invitee","kind":"offer","label":"50% off","status":"delivered",
           "payload":{"offer_id":"ofr_9","key":"half","title":"Half off","product_id":"stillwater.annual"},"created_at":"2026-12-02T10:00:00Z"},
          {"id":"rwd_3","role":"referrer","kind":"custom","label":"100 coins","status":"waiting_for_code","payload":{"value":"coins:100"},"created_at":"2026-12-03T10:00:00Z"},
          {"id":"rwd_4","role":"referrer","kind":"custom","label":"Badge","status":"some_new_status","payload":{"value":{"badge":"gold"}}},
          {"role":"referrer","kind":"custom"}
        ]}"""

    // --- parsing ---------------------------------------------------------------------------------------------

    @Test fun infoParsesAndIgnoresUnknownFields() {
        val i = SnagReferralInfo.from(obj(INFO))
        assertTrue(i.enabled)
        assertEquals("ABCD2345", i.code)
        assertEquals("https://snag.cx/r/ABCD2345", i.url)
        assertEquals("Try Stillwater: https://snag.cx/r/ABCD2345", i.shareText)
        assertEquals(SnagReferralRewardSummary("offer_code", "1 month free"), i.inviteeReward)
        assertEquals(SnagReferralRewardSummary("custom", "100 coins"), i.referrerReward)
        assertEquals(3, i.invited); assertEquals(1, i.qualified); assertNull(i.referredBy)
        assertEquals(listOf("rwd_1", "rwd_2", "rwd_3", "rwd_4"), i.rewards.map { it.id }) // no id → dropped

        val code = i.rewards[0]
        assertEquals("referrer", code.role); assertEquals("offer_code", code.kind); assertEquals("ready", code.status)
        assertEquals("PLAYCODE1", code.code)
        assertEquals("https://play.google.com/redeem?code=PLAYCODE1", code.redeemUrl)
        assertEquals(Instant.parse("2026-12-01T10:00:00.123456Z"), code.createdAt)
        assertTrue(code.isRedeemable)
        assertEquals("ofr_9", i.rewards[1].offerId)
        assertTrue(i.rewards[1].isRedeemable)
        assertEquals("coins:100", i.rewards[2].value)
        assertFalse(i.rewards[2].isRedeemable)
        assertEquals("some_new_status", i.rewards[3].status) // unknown values kept as is
        assertEquals("""{"badge":"gold"}""", i.rewards[3].value)
        assertEquals(Instant.EPOCH, i.rewards[3].createdAt)
    }

    @Test fun programOffParses() {
        val i = SnagReferralInfo.from(obj("""{"enabled":false,"code":null,"url":null,"share_text":"","invitee_reward":{"kind":"none","label":""},
            "referrer_reward":{"kind":"none","label":""},"invited":0,"qualified":0,"referred_by":"WXYZ2345","rewards":[]}"""))
        assertFalse(i.enabled); assertNull(i.code); assertNull(i.url); assertEquals("WXYZ2345", i.referredBy)
        assertNull(SnagReferrals.shareText(i))
        // Missing summaries default to none.
        assertEquals(SnagReferralRewardSummary("none", ""), SnagReferralInfo.from(obj("{}")).inviteeReward)
        // Share text falls back to the url.
        val on = SnagReferralInfo.from(obj(INFO))
        assertEquals(on.shareText, SnagReferrals.shareText(on))
        assertEquals("https://snag.cx/r/ABCD2345", SnagReferrals.shareText(on.copy(shareText = "")))
    }

    @Test fun claimResultParses() {
        val ok = SnagReferralClaimResult.from(obj("""{"status":"claimed","reject_reason":"","reward":{"id":"rwd_5","role":"invitee",
            "kind":"offer_code","label":"1 month free","status":"waiting_for_code","payload":{},"created_at":"2026-12-04T10:00:00Z"},"x":1}"""))
        assertEquals("claimed", ok.status); assertNull(ok.rejectReason); assertFalse(ok.isRejected)
        assertEquals("rwd_5", ok.reward!!.id); assertNull(ok.reward!!.code)
        val no = SnagReferralClaimResult.from(obj("""{"status":"rejected","reject_reason":"self","reward":null}"""))
        assertTrue(no.isRejected); assertEquals("self", no.rejectReason); assertNull(no.reward)
        assertEquals("You can’t use your own code.", ReferralModel.claimMessage(no))
        assertEquals("Code applied. You get 1 month free.", ReferralModel.claimMessage(ok))
    }

    // --- links ---------------------------------------------------------------------------------------------

    @Test fun parsesReferralLinks() {
        val claim = { c: String -> ReferralLinks.Link.Claim(c) }
        assertEquals(claim("ABCD2345"), ReferralLinks.parse("https://snag.cx/r/ABCD2345"))
        assertEquals(claim("ABCD2345"), ReferralLinks.parse("https://snag.cx/r/abcd2345/"))
        assertEquals(claim("ABCD2345"), ReferralLinks.parse("https://www.snag.cx/r/ABCD2345?utm_source=x"))
        assertEquals(claim("ABCD2345"), ReferralLinks.parse("https://myapp.com/invite?snag_ref=abcd2345&x=1"))
        assertEquals(claim("ABCD2345"), ReferralLinks.parse("myapp://open?snag_ref=ABCD2345"))
        assertEquals(ReferralLinks.Link.Sheet, ReferralLinks.parse("snag://referrals"))
        assertEquals(ReferralLinks.Link.Sheet, ReferralLinks.parse("snag://referrals/"))
        assertEquals(ReferralLinks.Link.Sheet, ReferralLinks.parse("snag://referrals?code="))
        assertEquals(claim("ABCD2345"), ReferralLinks.parse("snag://referrals?code=%20abcd2345%20"))
        assertNull(ReferralLinks.parse("https://snag.cx/pricing"))
        assertNull(ReferralLinks.parse("https://snag.cx/r/"))
        assertNull(ReferralLinks.parse("https://example.com/r/ABCD2345"))
        assertNull(ReferralLinks.parse("https://myapp.com/invite?snag_ref="))
        assertNull(ReferralLinks.parse("snag://messenger"))
        assertNull(ReferralLinks.parse("not a url"))
        // A file, content, intent or script URL is never an invite link, whatever its query says.
        assertNull(ReferralLinks.parse("content://media/external/1?snag_ref=ABCD2345"))
        assertNull(ReferralLinks.parse("file:///sdcard/invite.html?snag_ref=ABCD2345"))
        assertNull(ReferralLinks.parse("intent://open?snag_ref=ABCD2345#Intent;scheme=myapp;end"))
        assertNull(ReferralLinks.parse("javascript://x?snag_ref=ABCD2345"))
        assertTrue(ReferralLinks.isSnagReferralsUrl("snag://referrals"))
        assertTrue(ReferralLinks.isSnagReferralsUrl("SNAG://referrals?code=X"))
        assertFalse(ReferralLinks.isSnagReferralsUrl("snag://referralsfoo"))
        assertFalse(ReferralLinks.isSnagReferralsUrl("https://snag.cx/r/X"))
    }

    @Test fun parsesInstallReferrer() {
        assertEquals("ABCD2345", ReferralLinks.installReferrerCode("snag_ref=ABCD2345"))
        assertEquals("ABCD2345", ReferralLinks.installReferrerCode("utm_source=google-play&utm_medium=organic&snag_ref=abcd2345"))
        assertEquals("ABCD2345", ReferralLinks.installReferrerCode("snag_ref%3DABCD2345"))
        assertEquals("ABCD2345", ReferralLinks.installReferrerCode("utm_source%3Dx%26snag_ref%3DABCD2345"))
        assertNull(ReferralLinks.installReferrerCode("utm_source=google-play&utm_medium=organic"))
        assertNull(ReferralLinks.installReferrerCode("snag_ref="))
        assertNull(ReferralLinks.installReferrerCode(""))
        assertNull(ReferralLinks.installReferrerCode(null))
    }

    @Test fun normalizesCodesAndBuildsClaimBody() {
        assertEquals("ABCD2345", ReferralLinks.normalize("  abcd2345\n"))
        assertEquals("ABCD2345", ReferralLinks.normalize("abcd-2345 ")) // as typed from a message
        assertEquals("ABCD2345ABCD2345", ReferralLinks.normalize("abcd2345abcd2345xyz")) // 16 at most, like the server
        assertEquals("", ReferralLinks.normalize("—!?"))
        val body = ReferralManager.claimBody(" abcd2345 ", SnagReferralSource.INSTALL_REFERRER)
        assertEquals("ABCD2345", body["code"]!!.jsonPrimitive.content)
        assertEquals("install_referrer", body["source"]!!.jsonPrimitive.content)
        assertEquals(2, body.size)
    }

    // --- API -----------------------------------------------------------------------------------------------

    @Test fun claimPostsNormalizedCode() {
        block { env.core.openSession() }
        env.api.always("POST /v1/sdk/referrals/claim", env.api.json(200, """{"status":"claimed","reject_reason":"","reward":null}"""))
        val r = block { SnagReferrals.claim(" wxyz2345 ") }
        assertEquals("claimed", r.status)
        val sent = env.api.calls("POST /v1/sdk/referrals/claim").single().json!!
        assertEquals("WXYZ2345", sent["code"]!!.jsonPrimitive.content)
        assertEquals("manual", sent["source"]!!.jsonPrimitive.content)
        val err = runCatching { block { SnagReferrals.claim("   ") } }.exceptionOrNull()
        assertTrue(err is SnagError.Api)
    }

    @Test fun handleClaimsLinksAndOpensSheet() {
        block { env.core.openSession() }
        env.api.always("POST /v1/sdk/referrals/claim", env.api.json(200, """{"status":"rejected","reject_reason":"unknown_code","reward":null}"""))
        var sheets = 0
        env.core.showReferrals = { sheets++ }
        assertTrue(SnagReferrals.handle("https://snag.cx/r/abcd2345"))
        assertTrue(SnagReferrals.handle("myapp://x?snag_ref=EFGH2345"))
        assertTrue(SnagReferrals.handle("snag://referrals?code=JKMN2345"))
        assertTrue(SnagReferrals.handle("snag://referrals"))
        assertFalse(SnagReferrals.handle("myapp://settings"))
        eventually {
            val calls = env.api.calls("POST /v1/sdk/referrals/claim").map { it.json!! }
            assertEquals(setOf("ABCD2345", "EFGH2345", "JKMN2345"), calls.map { it["code"]!!.jsonPrimitive.content }.toSet())
            assertTrue(calls.all { it["source"]!!.jsonPrimitive.content == "link" })
        }
        assertEquals(1, sheets)
    }

    @Test fun inAppReferralLinksBypassOnDeepLink() {
        var sheets = 0
        env.core.showReferrals = { sheets++ }
        val seen = CopyOnWriteArrayList<String>()
        Snag.onDeepLink = { seen += it; true }
        env.core.perform(SnagInAppMessage.Action.DeepLink("snag://referrals"))
        env.core.perform(SnagInAppMessage.Action.DeepLink("myapp://other"))
        eventually { assertEquals(1, sheets); assertEquals(listOf("myapp://other"), seen.toList()) }
    }

    @Test fun infoAndRewardReports() {
        block { env.core.openSession() }
        env.api.always("GET /v1/sdk/referrals", env.api.json(200, INFO))
        val info = block { SnagReferrals.info() }
        assertEquals(4, info.rewards.size)
        SnagReferrals.markShown(info.rewards[0])  // ready → delivered
        SnagReferrals.markShown(info.rewards[1])  // already delivered → nothing
        eventually { assertEquals(1, env.api.calls("POST /v1/sdk/referrals/rewards/rwd_1/delivered").size) }
        Thread.sleep(50)
        assertTrue(env.api.calls("POST /v1/sdk/referrals/rewards/rwd_2/delivered").isEmpty())
    }

    @Test fun redeemByKind() {
        block { env.core.openSession() }
        val info = SnagReferralInfo.from(obj(INFO))
        val opened = CopyOnWriteArrayList<String>()
        env.core.openUrl = { opened += it }

        // offer_code: opens Play's redeem page, reports redeemed.
        assertTrue(block { SnagReferrals.redeem(info.rewards[0]) })
        assertEquals(listOf("https://play.google.com/redeem?code=PLAYCODE1"), opened.toList())
        assertEquals(1, env.api.calls("POST /v1/sdk/referrals/rewards/rwd_1/redeemed").size)

        // offer: the offer flow (purchase handler here).
        env.api.always("GET /v1/sdk/offers/ofr_9", env.api.json(200, """{"offer_id":"ofr_9","key":"half","product_id":"stillwater.annual"}"""))
        var bought: SnagOfferPurchase? = null
        Snag.purchaseHandler = { bought = it; true }
        assertTrue(block { SnagReferrals.redeem(info.rewards[1]) })
        assertEquals("stillwater.annual", bought!!.offer.productId)
        assertEquals(1, env.api.calls("POST /v1/sdk/referrals/rewards/rwd_2/redeemed").size)

        // waiting_for_code: nothing.
        assertFalse(block { SnagReferrals.redeem(info.rewards[2]) })
        assertTrue(env.api.calls("POST /v1/sdk/referrals/rewards/rwd_3/redeemed").isEmpty())

        // Already redeemed (or a status this version doesn't know): nothing happens a second time.
        assertFalse(block { SnagReferrals.redeem(info.rewards[0].copy(status = "redeemed")) })
        assertFalse(block { SnagReferrals.redeem(info.rewards[3]) })
        assertEquals(1, opened.size)
        assertEquals(1, env.api.calls("POST /v1/sdk/referrals/rewards/rwd_1/redeemed").size)

        // custom: the app's handler decides.
        val custom = info.rewards[3].copy(status = "ready")
        val claim = "POST /v1/sdk/referrals/rewards/rwd_4/claim"
        assertFalse(block { SnagReferrals.redeem(custom) }) // no handler
        assertEquals(0, env.api.calls(claim).size)

        // The reward is claimed on the server first. Held elsewhere (a second tap, another device) or already
        // redeemed: the handler isn't run.
        var grants = 0
        SnagReferrals.onCustomReward = { grants += 1; true }
        env.api.always(claim, env.api.json(200, """{"claimed":false,"status":"ready"}"""))
        assertFalse(block { SnagReferrals.redeem(custom) })
        env.api.always(claim, env.api.json(200, """{"claimed":false,"status":"redeemed"}"""))
        assertFalse(block { SnagReferrals.redeem(custom) })
        assertEquals(0, grants)
        assertEquals(0, env.api.calls("POST /v1/sdk/referrals/rewards/rwd_4/redeemed").size)

        // Ours, but the app says no: the claim is given back.
        env.api.always(claim, env.api.json(200, """{"claimed":true,"status":"ready"}"""))
        SnagReferrals.onCustomReward = { false }
        assertFalse(block { SnagReferrals.redeem(custom) })
        assertEquals(1, env.api.calls("POST /v1/sdk/referrals/rewards/rwd_4/release").size)

        SnagReferrals.onCustomReward = { it.value == """{"badge":"gold"}""" }
        assertTrue(block { SnagReferrals.redeem(custom) })
        assertEquals(1, env.api.calls("POST /v1/sdk/referrals/rewards/rwd_4/redeemed").size)

        // A suspending handler is used when set.
        SnagReferrals.onCustomRewardAsync = { kotlinx.coroutines.delay(20); it.id == "rwd_4" }
        SnagReferrals.onCustomReward = { false }
        assertTrue(block { SnagReferrals.redeem(custom) })
        assertEquals(2, env.api.calls("POST /v1/sdk/referrals/rewards/rwd_4/redeemed").size)
    }

    // --- Install Referrer ----------------------------------------------------------------------------------

    private class FakeReader(vararg results: InstallReferrerRead) : InstallReferrerReader {
        val queue = ArrayDeque(results.toList())
        val reads = AtomicInteger()
        override suspend fun read(): InstallReferrerRead { reads.incrementAndGet(); return queue.removeFirstOrNull() ?: InstallReferrerRead.Unavailable }
    }

    @Test fun installReferrerClaimsOnceAfterSessionStart() {
        val reader = FakeReader(InstallReferrerRead.Value("utm_source=google-play&snag_ref=abcd2345"))
        env.core.referrals.installReferrer = reader
        env.api.always("POST /v1/sdk/referrals/claim", env.api.json(200, """{"status":"claimed","reject_reason":"","reward":null}"""))
        block { env.core.openSession() }
        eventually { assertEquals(ReferralManager.INSTALL_REFERRER_DONE, env.core.identity.installReferrer) }
        val sent = env.api.calls("POST /v1/sdk/referrals/claim").single().json!!
        assertEquals("ABCD2345", sent["code"]!!.jsonPrimitive.content)
        assertEquals("install_referrer", sent["source"]!!.jsonPrimitive.content)
        // Later launches don't read it again.
        block { env.core.openSession() }
        block { env.core.referrals.claimInstallReferrerOnce() }
        assertEquals(1, reader.reads.get())
        assertEquals(1, env.api.calls("POST /v1/sdk/referrals/claim").size)
    }

    @Test fun installReferrerWithoutCodeOrLibraryIsDone() {
        block { env.core.referrals.claimInstallReferrerOnce() } // no library
        assertEquals(ReferralManager.INSTALL_REFERRER_DONE, env.core.identity.installReferrer)

        env.core.identity.installReferrer = null
        env.core.referrals.installReferrer = FakeReader(InstallReferrerRead.Value("utm_source=google-play"))
        block { env.core.referrals.claimInstallReferrerOnce() }
        assertEquals(ReferralManager.INSTALL_REFERRER_DONE, env.core.identity.installReferrer)

        env.core.identity.installReferrer = null
        env.core.referrals.installReferrer = FakeReader(InstallReferrerRead.Unsupported)
        block { env.core.referrals.claimInstallReferrerOnce() }
        assertEquals(ReferralManager.INSTALL_REFERRER_DONE, env.core.identity.installReferrer)
        assertTrue(env.api.calls("POST /v1/sdk/referrals/claim").isEmpty())
    }

    @Test fun installReferrerRetriesTransientFailuresThenGivesUp() {
        val reader = FakeReader(InstallReferrerRead.Unavailable, InstallReferrerRead.Unavailable, InstallReferrerRead.Unavailable)
        env.core.referrals.installReferrer = reader
        block { env.core.referrals.claimInstallReferrerOnce() }
        assertEquals("1", env.core.identity.installReferrer)
        block { env.core.referrals.claimInstallReferrerOnce() }
        assertEquals("2", env.core.identity.installReferrer)
        block { env.core.referrals.claimInstallReferrerOnce() }
        assertEquals(ReferralManager.INSTALL_REFERRER_DONE, env.core.identity.installReferrer)
        block { env.core.referrals.claimInstallReferrerOnce() }
        assertEquals(3, reader.reads.get())

        // A server error on the claim is retried; a 4xx is final.
        env.core.identity.installReferrer = null
        env.core.referrals.installReferrer = FakeReader(InstallReferrerRead.Value("snag_ref=ABCD2345"), InstallReferrerRead.Value("snag_ref=ABCD2345"))
        env.api.enqueue("POST /v1/sdk/referrals/claim", env.api.error(500, "server_error"), env.api.error(400, "validation_error"))
        block { env.core.referrals.claimInstallReferrerOnce() }
        assertEquals("1", env.core.identity.installReferrer)
        block { env.core.referrals.claimInstallReferrerOnce() }
        assertEquals(ReferralManager.INSTALL_REFERRER_DONE, env.core.identity.installReferrer)
    }

    @Test fun installReferrerWaitsWhileDisabled() {
        val reader = FakeReader(InstallReferrerRead.Value("snag_ref=ABCD2345"))
        env.core.referrals.installReferrer = reader
        env.core.api.dormant = true
        block { env.core.referrals.claimInstallReferrerOnce() }
        assertNull(env.core.identity.installReferrer)
        assertEquals(0, reader.reads.get())
    }
}
