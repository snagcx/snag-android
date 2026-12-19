package app.stillwater.android

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cx.snag.Snag
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Drives the example app and the SDK's screens against a real Snag API, with the server key playing the agent.
 *   ./gradlew :example:connectedDebugAndroidTest -PsnagAppKey=pk_… -PsnagSecretKey=sk_… -PsnagAppId=app_…
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class EndToEndTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val args = InstrumentationRegistry.getArguments()
    private val apiUrl = args.getString("snagApiUrl") ?: "http://10.0.2.2:8010"
    private val secret = args.getString("snagSecretKey").orEmpty()
    private val appId = args.getString("snagAppId").orEmpty()
    private val http = OkHttpClient()
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before fun setUp() {
        assumeTrue("needs -PsnagAppKey, -PsnagSecretKey and -PsnagAppId", BuildConfig.SNAG_APP_KEY.isNotEmpty() && secret.isNotEmpty() && appId.isNotEmpty())
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitFor { Snag.currentUser != null }
    }

    @After fun tearDown() {
        if (Snag.isConfigured) {
            val done = CompletableDeferred<Unit>()
            InstrumentationRegistry.getInstrumentation().runOnMainSync { Snag.deleteUser { done.complete(Unit) } }
            runBlocking { withTimeout(15_000) { done.await() } }
        }
        scenario?.close()
    }

    private fun waitFor(timeoutMs: Long = 15_000, check: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!check()) { assertTrue("timed out", System.currentTimeMillis() < end); Thread.sleep(100) }
    }

    private fun server(method: String, path: String, body: Any? = null): String {
        val req = Request.Builder().url("$apiUrl/v1/$path").header("Authorization", "Bearer $secret")
            .method(method, body?.let { (if (it is Map<*, *>) JSONObject(it) else it).toString().toRequestBody("application/json".toMediaType()) }).build()
        http.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            assertTrue("$method $path → ${r.code}: $text", r.isSuccessful)
            return text
        }
    }

    @Test fun chatThroughTheMessengerWithAnAgentReply() {
        compose.onNodeWithTag("example.messenger").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("snag.messenger.new"), 15_000)
        compose.onNodeWithTag("snag.messenger.new").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("snag.composer"), 10_000)
        val hello = "Hi from the Android UI test " + System.currentTimeMillis()
        compose.onNodeWithTag("snag.composer").performTextInput(hello)
        compose.onNodeWithTag("snag.send").performClick()
        compose.waitUntilAtLeastOneExists(hasText(hello), 15_000)

        // Find the conversation server-side and reply as the "agent".
        val userId = Snag.currentUser!!.id
        var convId: String? = null
        waitFor {
            val list = JSONObject(server("GET", "apps/$appId/conversations?user_id=$userId")).optJSONArray("data") ?: JSONArray()
            convId = if (list.length() > 0) list.getJSONObject(0).getString("id") else null // filtered to this user
            convId != null
        }
        val reply = "Happy to help! " + System.currentTimeMillis()
        server("POST", "apps/$appId/conversations/$convId/messages", mapOf("body" to reply))
        compose.waitUntilAtLeastOneExists(hasText(reply), 15_000) // arrives over the WebSocket
    }

    @Test fun surveyInAppMessageIsAnsweredAndRecorded() {
        val tpl = JSONObject(server("POST", "apps/$appId/message-templates", mapOf("kind" to "inapp", "name" to "Android E2E NPS",
            "content" to mapOf("format" to "survey", "question_type" to "nps", "question" to "How likely are you to recommend Stillwater?"))))
        val tplId = tpl.getString("id")
        try {
            server("POST", "apps/$appId/message-templates/$tplId/test", mapOf("user_id" to Snag.currentUser!!.id))
            compose.waitUntilAtLeastOneExists(hasTestTag("snag.inapp"), 20_000)
            compose.waitUntilAtLeastOneExists(hasText("How likely are you to recommend Stillwater?"), 5_000)
            compose.onNodeWithTag("snag.survey.option.9").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("snag.survey.submit"), 5_000)
            compose.onNodeWithTag("snag.survey.submit").performClick()
            compose.waitUntilDoesNotExist(hasTestTag("snag.inapp"), 10_000)
            InstrumentationRegistry.getInstrumentation().runOnMainSync { Snag.flush() }
            // The answer reaches the backend's survey results.
            waitFor(20_000) {
                val detail = runCatching { JSONObject(server("GET", "apps/$appId/surveys/$tplId")) }.getOrNull()
                detail != null && detail.optInt("responses") >= 1
            }
            val detail = JSONObject(server("GET", "apps/$appId/surveys/$tplId"))
            assertEquals(9, detail.getJSONArray("answers").getJSONObject(0).getInt("score"))
        } finally {
            server("DELETE", "apps/$appId/message-templates/$tplId")
        }
    }

    @Test fun cancelFlowNeverMind() {
        compose.onNodeWithTag("example.cancel").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("snag.cancel.close"), 15_000)
        compose.onNodeWithTag("snag.cancel.close").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Cancel flow: DISMISSED", substring = true), 10_000)
    }
}
