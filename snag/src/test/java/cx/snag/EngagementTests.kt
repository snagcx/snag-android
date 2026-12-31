package cx.snag

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class EngagementTests {
    private val env = TestEnv(options = SnagOptions(flushAt = 1, flushIntervalSeconds = 3600))
    private val shown = CopyOnWriteArrayList<Pair<SnagInAppMessage, (InAppOutcome) -> Unit>>()
    private val opened = CopyOnWriteArrayList<String>()

    @Before fun setUp() {
        env.core.inApp.presenter = InAppPresenter { m, finish -> shown += m to finish; true }
        env.core.inApp.gapMillis = 50
        env.core.openUrl = { opened += it }
    }

    @After fun tearDown() {
        env.close()
        Snag.inAppMessagesPaused = false; Snag.shouldShowInAppMessage = null; Snag.onPaywallRequested = null
        Snag.onDeepLink = null; Snag.purchaseHandler = null
    }

    private fun parse(s: String) = SnagInAppMessage.parse(SnagJson.parseToJsonElement(s) as JsonObject)!!

    @Test fun parsesButtonsOffersLegacyPaywallAndSurvey() {
        val modal = parse("""{"id":"iam_1","format":"modal","content":{"title":"Hi","buttons":[{"label":"Go","action":"Deep link","link":"stillwater://session"},{"label":"Not now","action":"Dismiss"}]}}""")
        assertEquals(SnagInAppMessage.Action.DeepLink("stillwater://session"), modal.buttons[0].action)
        assertEquals(SnagInAppMessage.Action.Dismiss, modal.buttons[1].action)
        val offer = parse("""{"id":"iam_2","format":"offer","content":{"offer_id":"ofr_1","price":"$34.99/yr","ios_offer_id":"sw","android_base_plan_id":"annual"}}""")
        assertEquals("$34.99/yr", offer.offer!!.price)
        assertEquals("annual", offer.offer!!.androidBasePlanId)
        val legacy = parse("""{"id":"iam_3","format":"card","content":{"paywall":"annual_v3","buttons":[{"label":"See plans","action":"Open paywall"}]}}""")
        assertEquals(SnagInAppMessage.Action.Paywall("annual_v3"), legacy.buttons[0].action)
        val survey = parse("""{"id":"iam_4","format":"survey","content":{"question_type":"nps","question":"Recommend?"}}""")
        assertEquals(SnagInAppMessage.Survey.Kind.NPS, survey.survey!!.kind)
        assertEquals("Not likely", survey.survey!!.lowLabel)
        assertNull(SnagInAppMessage.parse(SnagJson.parseToJsonElement("""{"format":"modal"}""") as JsonObject))
    }

    @Test fun parsesImageFormatWithSize() {
        val m = parse("""{"id":"iam_img","format":"image","content":{"title":"Cyber Monday: 50% off yearly","body":"ignored",
            "image_url":"https://api.snag.cx/v1/media/med_abc.png","image_width":1080,"image_height":1600,
            "buttons":[{"label":"Close","action":"Dismiss","link":""},{"label":"Shop now","action":"Deep link","link":"myapp://sale"}]}}""")
        assertEquals(SnagInAppMessage.Format.IMAGE, m.format)
        assertEquals("image", SnagInAppMessage.Format.IMAGE.wire)
        assertEquals("Cyber Monday: 50% off yearly", m.title)
        assertEquals("https://api.snag.cx/v1/media/med_abc.png", m.imageUrl)
        assertEquals(1080, m.imageWidth)
        assertEquals(1600, m.imageHeight)
        assertEquals(listOf(SnagInAppMessage.Action.Dismiss, SnagInAppMessage.Action.DeepLink("myapp://sale")), m.buttons.map { it.action })
        // Size is optional; nonsense values are ignored. Size also parses on other formats.
        val bare = parse("""{"id":"iam_img2","format":"image","content":{"title":"T","image_url":"https://x/y.png","image_width":0}}""")
        assertNull(bare.imageWidth); assertNull(bare.imageHeight)
        val modal = parse("""{"id":"iam_m","format":"modal","content":{"title":"T","image_url":"https://x/y.png","image_width":600,"image_height":300}}""")
        assertEquals(600, modal.imageWidth)
        assertEquals(2f, imageAspect(modal.imageWidth, modal.imageHeight), 0.0001f)
        assertEquals(0.5f, imageAspect(null, null, 100, 200), 0.0001f)
        assertEquals(0.8f, imageAspect(null, null), 0.0001f)
    }

    private fun btn(label: String, action: SnagInAppMessage.Action) = SnagInAppMessage.Button(label, action)
    private val dismiss = SnagInAppMessage.Action.Dismiss
    private val link = SnagInAppMessage.Action.DeepLink("app://x")

    @Test fun imageTapRunsFirstNonDismissButton() {
        assertEquals(1, imageTapButtonIndex(listOf(btn("Close", dismiss), btn("Shop", link), btn("Chat", SnagInAppMessage.Action.OpenChat))))
        assertEquals(0, imageTapButtonIndex(listOf(btn("Plans", SnagInAppMessage.Action.Paywall(null)), btn("Close", dismiss))))
        assertNull(imageTapButtonIndex(listOf(btn("Close", dismiss), btn("Later", dismiss))))
        assertNull(imageTapButtonIndex(emptyList()))
        // Label colour: the last non-dismiss button is primary.
        assertEquals(2, imagePrimaryButtonIndex(listOf(btn("A", link), btn("Close", dismiss), btn("B", link), btn("Later", dismiss))))
        assertNull(imagePrimaryButtonIndex(listOf(btn("Close", dismiss))))
    }

    @Test fun imageCloseXOnlyWithoutDismissButton() {
        assertTrue(imageShowsCloseButton(emptyList()))
        assertTrue(imageShowsCloseButton(listOf(btn("Shop", link))))
        assertFalse(imageShowsCloseButton(listOf(btn("Close", dismiss), btn("Shop", link))))
        assertFalse(imageShowsCloseButton(listOf(btn("Not now", dismiss))))
    }

    /** A message for the user who just signed out comes off the screen, and nothing more is reported for it. */
    @Test fun theMessageOnScreenIsTakenDownWhenTheUserChanges() {
        val dismissed = CopyOnWriteArrayList<String>()
        env.core.inApp.presenter = object : InAppPresenter {
            override fun present(message: SnagInAppMessage, finish: (InAppOutcome) -> Unit): Boolean { shown += message to finish; return true }
            override fun dismiss(message: SnagInAppMessage) { dismissed += message.id }
        }
        block { env.core.openSession() }
        env.core.inApp.receive(listOf(
            parse("""{"id":"a","format":"modal","content":{"title":"A"}}"""),
            parse("""{"id":"b","format":"modal","content":{"title":"B"}}"""),
        ))
        eventually { assertEquals(1, shown.size) }
        eventually { assertEquals(1, env.api.calls("POST /v1/sdk/inapp/a/events").size) } // shown
        env.core.retireIdentity()
        assertEquals(listOf("a"), dismissed)
        assertNull(env.core.inApp.current)
        shown[0].second(InAppOutcome.Clicked(0)) // a late tap on the way out
        Thread.sleep(300)
        assertEquals(1, env.api.calls("POST /v1/sdk/inapp/a/events").size)
        assertEquals(1, shown.size) // "b" was the previous user's too
        assertTrue(env.api.calls("POST /v1/sdk/inapp/b/events").isEmpty())
    }

    /** With no screen to show it on, a message is neither reported nor lost: it is shown on the next screen. */
    @Test fun aMessageWithNoScreenToShowOnWaitsForTheNextOne() {
        var screen = false
        env.core.inApp.presenter = InAppPresenter { m, finish -> if (screen) { shown += m to finish; true } else false }
        block { env.core.openSession() }
        env.core.inApp.receive(listOf(
            parse("""{"id":"a","format":"modal","content":{"title":"A"}}"""),
            parse("""{"id":"b","format":"modal","content":{"title":"B"}}"""),
        ))
        Thread.sleep(300)
        assertTrue(shown.isEmpty())
        assertNull(env.core.inApp.current)
        assertTrue(env.api.calls("POST /v1/sdk/inapp/a/events").isEmpty())
        // The same message arriving again (the next fetch) is not queued twice.
        env.core.inApp.receive(listOf(parse("""{"id":"a","format":"modal","content":{"title":"A"}}""")))
        screen = true
        env.core.inApp.showNext() // what a screen coming to the front does
        eventually { assertEquals(1, shown.size) }
        assertEquals("a", shown[0].first.id) // still first in line
        eventually { assertEquals(1, env.api.calls("POST /v1/sdk/inapp/a/events").size) }
        shown[0].second(InAppOutcome.Dismissed)
        eventually { assertEquals(2, shown.size) }
        assertEquals("b", shown[1].first.id)
        shown[1].second(InAppOutcome.Dismissed)
        eventually { assertEquals(2, env.api.calls("POST /v1/sdk/inapp/b/events").size) }
        Thread.sleep(200)
        assertEquals(2, shown.size)
        assertEquals(2, env.api.calls("POST /v1/sdk/inapp/a/events").size) // shown, dismissed: once each
    }

    /** A waiting message belongs to the user it arrived for. */
    @Test fun aWaitingMessageIsDroppedWhenTheUserChanges() {
        var screen = false
        env.core.inApp.presenter = InAppPresenter { m, finish -> if (screen) { shown += m to finish; true } else false }
        block { env.core.openSession() }
        env.core.inApp.receive(listOf(parse("""{"id":"a","format":"modal","content":{"title":"A"}}""")))
        Thread.sleep(200)
        env.core.retireIdentity()
        screen = true
        env.core.inApp.showNext()
        Thread.sleep(300)
        assertTrue(shown.isEmpty())
        assertTrue(env.api.calls("POST /v1/sdk/inapp/a/events").isEmpty())
    }

    /** A presenter that throws doesn't stop the line or crash the app. */
    @Test fun aPresenterThatFailsOnOneMessageStillShowsTheNext() {
        env.core.inApp.presenter = InAppPresenter { m, finish -> if (m.id == "a") throw IllegalStateException("boom"); shown += m to finish; true }
        block { env.core.openSession() }
        env.core.inApp.receive(listOf(
            parse("""{"id":"a","format":"modal","content":{"title":"A"}}"""),
            parse("""{"id":"b","format":"modal","content":{"title":"B"}}"""),
        ))
        eventually { assertEquals(1, shown.size) }
        assertEquals("b", shown[0].first.id)
        assertTrue(env.api.calls("POST /v1/sdk/inapp/a/events").isEmpty())
    }

    @Test fun imageMessageIsPrefetchedOnArrivalAndReportsLikeModal() {
        val prefetched = CopyOnWriteArrayList<String>()
        env.core.inApp.presenter = object : InAppPresenter {
            override fun present(message: SnagInAppMessage, finish: (InAppOutcome) -> Unit): Boolean { shown += message to finish; return true }
            override fun prefetch(message: SnagInAppMessage) { prefetched += message.id }
        }
        block { env.core.openSession() }
        env.core.inApp.receive(listOf(
            parse("""{"id":"a","format":"modal","content":{"title":"A"}}"""),
            parse("""{"id":"img","format":"image","content":{"title":"Sale","image_url":"https://x/y.png","buttons":[{"label":"Shop","action":"Deep link","link":"app://sale"}]}}"""),
        ))
        eventually { assertEquals(listOf("a", "img"), prefetched) } // both on arrival, before the second is shown
        eventually { assertEquals(1, shown.size) }
        shown[0].second(InAppOutcome.Dismissed)
        eventually { assertEquals(2, shown.size) }
        val img = shown[1].first
        shown[1].second(InAppOutcome.Clicked(imageTapButtonIndex(img.buttons)!!))
        eventually { assertEquals(listOf("app://sale"), opened) }
        eventually {
            val types = env.api.calls("POST /v1/sdk/inapp/img/events").map { it.json!!["type"]!!.jsonPrimitive.content }
            assertEquals(listOf("shown", "clicked"), types)
        }
    }

    @Test fun showsOneAtATimeAndReportsOutcomes() {
        env.api.always("GET /v1/sdk/inapp", env.api.json(200, """{"data":[
            {"id":"iam_1","format":"modal","content":{"title":"A","buttons":[{"label":"Go","action":"deep_link","link":"stillwater://x"}]}},
            {"id":"iam_2","format":"banner","content":{"title":"B"}}]}"""))
        block { env.core.openSession() }
        eventually { assertEquals(1, shown.size) }
        assertEquals("iam_1", shown[0].first.id)
        Thread.sleep(100)
        assertEquals(1, shown.size) // never two at once
        eventually { assertEquals("shown", env.api.calls("POST /v1/sdk/inapp/iam_1/events").first().json!!["type"]!!.jsonPrimitive.content) }
        shown[0].second(InAppOutcome.Clicked(0))
        eventually { assertEquals(listOf("stillwater://x"), opened) }
        eventually {
            val clicked = env.api.calls("POST /v1/sdk/inapp/iam_1/events").map { it.json!! }.first { it["type"]!!.jsonPrimitive.content == "clicked" }
            assertEquals("0", clicked["button_index"]!!.jsonPrimitive.content)
        }
        eventually { assertEquals(2, shown.size) }
        assertEquals(SnagInAppMessage.Format.BANNER, shown[1].first.format)
    }

    @Test fun pausedAndShouldShowHooks() {
        Snag.inAppMessagesPaused = true
        env.core.inApp.receive(listOf(parse("""{"id":"p1","format":"modal","content":{"title":"A"}}""")))
        Thread.sleep(100)
        assertEquals(0, shown.size)
        Snag.inAppMessagesPaused = false
        eventually { assertEquals(1, shown.size) }
        shown[0].second(InAppOutcome.Dismissed)
        Snag.shouldShowInAppMessage = { it.id != "skip" }
        env.core.inApp.receive(listOf(parse("""{"id":"skip","format":"modal","content":{}}"""), parse("""{"id":"show","format":"modal","content":{}}""")))
        eventually { assertEquals(2, shown.size) }
        assertEquals("show", shown[1].first.id)
    }

    @Test fun actionsRouteToHooks() {
        var placement: String? = "unset"
        Snag.onPaywallRequested = { placement = it }
        env.core.perform(SnagInAppMessage.Action.Paywall("annual_v3"))
        eventually { assertEquals("annual_v3", placement) }
        var messenger = false
        env.core.showMessenger = { _, _ -> messenger = true }
        env.core.perform(SnagInAppMessage.Action.OpenChat)
        eventually { assertTrue(messenger) }
        Snag.onDeepLink = { true }
        env.core.perform(SnagInAppMessage.Action.DeepLink("app://handled"))
        Thread.sleep(50)
        assertTrue(opened.isEmpty())
    }

    @Test fun surveyAnswerTracksEventAndClick() {
        block { env.core.openSession() }
        env.core.inApp.receive(listOf(parse("""{"id":"s1","format":"survey","content":{"question_type":"nps","question":"Recommend?"}}""")))
        eventually { assertEquals(1, shown.size) }
        shown[0].second(InAppOutcome.Answered(9, "9", "Great app"))
        eventually {
            val ev = env.api.calls("POST /v1/sdk/events").flatMap { (it.json!!["events"] as kotlinx.serialization.json.JsonArray).map { e -> e as JsonObject } }
                .first { it["name"]!!.jsonPrimitive.content == "survey_answered" }
            val p = ev["properties"] as JsonObject
            assertEquals("9", p["score"]!!.jsonPrimitive.content)
            assertEquals("Great app", p["comment"]!!.jsonPrimitive.content)
            assertEquals("nps", p["question_type"]!!.jsonPrimitive.content)
        }
        eventually {
            val clicked = env.api.calls("POST /v1/sdk/inapp/s1/events").map { it.json!! }.first { it["type"]!!.jsonPrimitive.content == "clicked" }
            assertEquals("9", clicked["button_index"]!!.jsonPrimitive.content)
        }
    }

    @Test fun cancelFlowAndOfferRedemptionViaPurchaseHandler() {
        block { env.core.openSession() }
        env.api.always("GET /v1/sdk/cancel-flow", env.api.json(200, """{"enabled":true,"title":"Before you go","subtitle":"","reasons":[{"key":"too_expensive","label":"Too expensive"},{"key":"other","label":"Other"}]}"""))
        env.api.always("POST /v1/sdk/cancel-flow/responses", env.api.json(200, """{"response_id":7,"response":{"kind":"offer","offer":{"offer_id":"off_1","key":"annual_save50","product_id":"stillwater.annual","price":"$34.99/yr"}}}"""))
        val flow = block { env.core.cancelFlow() }
        assertEquals(listOf("too_expensive", "other"), flow.reasons.map { it.key })
        val (id, response) = block { env.core.submitCancelReason("too_expensive", "") }
        assertEquals(7, id)
        val offer = (response as SnagCancelResponse.Offer).offer
        var handed: SnagOfferPurchase? = null
        Snag.purchaseHandler = { handed = it; true }
        assertTrue(block { Snag.redeem(null, offer) })
        assertEquals("stillwater.annual", handed!!.offer.productId)
        eventually { assertEquals(1, env.api.calls("POST /v1/sdk/offers/off_1/redeemed").size) }
    }

    @Test fun helpHomeDecodes() {
        block { env.core.openSession() }
        env.api.always("GET /v1/sdk/help", env.api.json(200, """{"collections":[{"id":"col_1","name":"Billing","icon":null,"position":0,"article_count":4}],"popular":[{"id":"art_1","collection_id":"col_1","title":"Cancel your plan","excerpt":"How to"}]}"""))
        val home = block { env.core.helpHome() }
        assertEquals(4, home.collections.single().articleCount)
        assertEquals("Cancel your plan", home.popular.single().title)
        assertNotNull(home)
    }
}
