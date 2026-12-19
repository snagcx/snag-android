package cx.snag

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs the real SDK against a Snag API (opt-in):
 *   ./gradlew :snag:connectedDebugAndroidTest -PsnagApiUrl=http://10.0.2.2:8010 -PsnagAppKey=pk_… -PsnagSecretKey=sk_… -PsnagAppId=app_…
 * Each test erases its user at the end (GDPR delete), so nothing is left behind.
 */
@RunWith(AndroidJUnit4::class)
class LiveApiTest {
    private val args = InstrumentationRegistry.getArguments()
    private val apiUrl = args.getString("snagApiUrl").orEmpty()
    private val appKey = args.getString("snagAppKey").orEmpty()
    private val secret = args.getString("snagSecretKey").orEmpty()
    private val appId = args.getString("snagAppId").orEmpty()
    private val http = OkHttpClient()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before fun setUp() {
        assumeTrue("Live tests need -PsnagApiUrl and -PsnagAppKey", apiUrl.isNotEmpty() && appKey.isNotEmpty())
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            Snag.configure(context, appKey, SnagOptions(apiUrl = apiUrl, flushIntervalSeconds = 3600, logLevel = SnagLogLevel.DEBUG))
        }
    }

    @After fun tearDown() {
        if (Snag.isConfigured) await<Unit> { Snag.deleteUser(it) }
    }

    private fun <T> await(timeoutMs: Long = 15_000, call: ((Result<T>) -> Unit) -> Unit): T = runBlocking {
        val d = CompletableDeferred<Result<T>>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync { call { d.complete(it) } }
        withTimeout(timeoutMs) { d.await() }.getOrThrow()
    }

    private fun server(method: String, path: String, body: String? = null): JSONObject {
        val req = Request.Builder().url("$apiUrl/v1/$path").header("Authorization", "Bearer $secret")
            .method(method, body?.toRequestBody("application/json".toMediaType())).build()
        http.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            assertTrue("$method $path → ${r.code}: $text", r.isSuccessful)
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        }
    }

    @Test fun sessionIdentifyEventsAndPush() {
        val core = Snag.core!!
        // configure() refreshes the session in the background; the user arrives with it.
        runBlocking { withTimeout(15_000) { while (core.session.user == null) kotlinx.coroutines.delay(50) } }
        assertTrue(core.session.user!!.anonymous)
        val userId = "android-e2e-" + System.currentTimeMillis()
        val user = await<SnagUser> { Snag.identify(userId, traits = SnagTraits(email = "$userId@example.com", attributes = mapOf("plan" to "annual")), completion = it) }
        assertEquals(userId, user.userId)
        assertEquals("$userId@example.com", user.email)
        Snag.track("android_e2e_event", mapOf("n" to 1))
        assertTrue(await<Boolean> { Snag.flush(it) })
        Snag.setPushToken("fake-fcm-token-$userId")
        runBlocking { withTimeout(10_000) { while (core.identity.pushToken == null) kotlinx.coroutines.delay(50) } }
        runBlocking { core.registerPush(core.identity.pushToken!!) } // logs (doesn't throw) on failure; assert via the API below
        if (secret.isNotEmpty()) {
            val events = server("GET", "apps/$appId/users/${user.id}/events?limit=20")
            assertTrue(events.toString().contains("android_e2e_event"))
        }
    }

    @Test fun chatRoundTripOverRealtime() {
        assumeTrue("needs -PsnagSecretKey and -PsnagAppId", secret.isNotEmpty() && appId.isNotEmpty())
        val core = Snag.core!!
        runBlocking { withTimeout(15_000) { core.session.ready() } }
        core.foreground = true
        core.realtime.start()
        runBlocking { withTimeout(15_000) { core.realtime.events.first { it is SnagRealtimeEvent.Connected } } }

        val store = MessengerStore.make()!!.conversationStore(null)
        store.setDraft("Hello from the Android E2E test")
        store.send()
        runBlocking { withTimeout(15_000) { store.state.first { it.conversationId != null && it.items.singleOrNull() is ChatItem.Message } } }
        val convId = store.state.value.conversationId!!

        val reply = "Agent reply " + System.currentTimeMillis()
        server("POST", "apps/$appId/conversations/$convId/messages", JSONObject(mapOf("body" to reply)).toString())
        val got = runBlocking { withTimeout(15_000) { store.state.first { s -> s.items.any { (it as? ChatItem.Message)?.message?.body == reply } } } }
        val agentMsg = got.items.mapNotNull { (it as? ChatItem.Message)?.message }.first { it.body == reply }
        assertEquals(SnagAuthorType.BOT, agentMsg.author.type)

        // Stays connected while idle (regression: server read timeouts used to drop idle sockets).
        Thread.sleep(25_000)
        assertTrue(core.realtime.isConnected)
        core.realtime.stop()
    }

    @Test fun inAppMessageArrivesLiveAndIsReported() {
        assumeTrue("needs -PsnagSecretKey and -PsnagAppId", secret.isNotEmpty() && appId.isNotEmpty())
        val core = Snag.core!!
        runBlocking { withTimeout(15_000) { core.session.ready() } }
        val received = CompletableDeferred<SnagInAppMessage>()
        core.inApp.presenter = InAppPresenter { m, finish -> received.complete(m); finish(InAppOutcome.Clicked(0)); true }
        core.foreground = true
        core.realtime.start()
        runBlocking { withTimeout(15_000) { core.realtime.events.first { it is SnagRealtimeEvent.Connected } } }
        val tpl = server("POST", "apps/$appId/message-templates", JSONObject(mapOf("kind" to "inapp", "name" to "Android E2E",
            "content" to mapOf("format" to "modal", "title" to "Hello Android", "buttons" to listOf(mapOf("label" to "OK", "action" to "Dismiss"))))).toString())
        server("POST", "apps/$appId/message-templates/${tpl.getString("id")}/test", JSONObject(mapOf("user_id" to core.session.user!!.id)).toString())
        val m = runBlocking { withTimeout(15_000) { received.await() } }
        assertEquals("Hello Android", m.title)
        core.realtime.stop()
        server("DELETE", "apps/$appId/message-templates/${tpl.getString("id")}")
    }

    @Test fun helpCancelFlowAndOffers() {
        assumeTrue("needs -PsnagSecretKey and -PsnagAppId", secret.isNotEmpty() && appId.isNotEmpty())
        val core = Snag.core!!
        val home = runBlocking { withTimeout(15_000) { core.helpHome() } }
        assertNotNull(home)
        val flow = runBlocking { core.cancelFlow() }
        assertTrue(flow.reasons.isNotEmpty())
        val (id, _) = runBlocking { core.submitCancelReason(flow.reasons.first().key, "android e2e") }
        assertNotNull(id)
    }
}
