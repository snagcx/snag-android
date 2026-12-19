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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Captures each SDK screen to the app's files dir (pull with adb) for a visual check. Opt-in: -Pandroid.testInstrumentationRunnerArguments.class=… */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ScreenshotTour {
    @get:Rule val compose = createEmptyComposeRule()
    private val args = InstrumentationRegistry.getArguments()
    private val apiUrl = args.getString("snagApiUrl") ?: "http://10.0.2.2:8010"
    private val secret = args.getString("snagSecretKey").orEmpty()
    private val appId = args.getString("snagAppId").orEmpty()

    private fun shot(name: String) {
        Thread.sleep(900)
        // Whole-screen capture (includes the in-app overlay window); /data/local/tmp survives the test APK uninstall.
        val ua = InstrumentationRegistry.getInstrumentation().uiAutomation
        ua.executeShellCommand("mkdir -p /data/local/tmp/snag-tour").close()
        val pfd = ua.executeShellCommand("screencap -p /data/local/tmp/snag-tour/$name.png")
        android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
    }

    private fun server(method: String, path: String, body: Map<String, Any?>? = null): JSONObject {
        val req = Request.Builder().url("$apiUrl/v1/$path").header("Authorization", "Bearer $secret")
            .method(method, body?.let { JSONObject(it).toString().toRequestBody("application/json".toMediaType()) }).build()
        OkHttpClient().newCall(req).execute().use { r -> return JSONObject(r.body?.string().takeUnless { it.isNullOrBlank() } ?: "{}") }
    }

    @Test fun tour() {
        assumeTrue(args.getString("tour") == "1" && secret.isNotEmpty())
        val s = ActivityScenario.launch(MainActivity::class.java)
        val end = System.currentTimeMillis() + 15_000
        while (Snag.currentUser == null && System.currentTimeMillis() < end) Thread.sleep(100)
        shot("0-example")
        compose.onNodeWithTag("example.messenger").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("snag.messenger.new"), 15_000)
        shot("1-messenger-home")
        compose.onNodeWithTag("snag.messenger.new").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("snag.composer"), 10_000)
        compose.onNodeWithTag("snag.composer").performTextInput("My streak reset after the update")
        compose.onNodeWithTag("snag.send").performClick()
        compose.waitUntilAtLeastOneExists(hasText("My streak reset after the update"), 15_000)
        val conv = server("GET", "apps/$appId/conversations?user_id=${Snag.currentUser!!.id}").getJSONArray("data").getJSONObject(0).getString("id")
        server("POST", "apps/$appId/conversations/$conv/messages", mapOf("body" to "Sorry about that! I've restored your 41-day streak. Anything else?"))
        compose.waitUntilAtLeastOneExists(hasText("restored", substring = true), 15_000)
        shot("2-conversation")
        InstrumentationRegistry.getInstrumentation().runOnMainSync { Snag.presentHelpCenter() }
        compose.waitUntilAtLeastOneExists(hasTestTag("snag.help.search"), 15_000)
        shot("3-help")
        val tpl = server("POST", "apps/$appId/message-templates", mapOf("kind" to "inapp", "name" to "Tour modal", "content" to mapOf(
            "format" to "modal", "title" to "Keep your streak going", "body" to "Your evening body scan is ready. Ten minutes, then sleep.",
            "buttons" to listOf(mapOf("label" to "Start session", "action" to "Deep link", "link" to "stillwater://session"), mapOf("label" to "Not now", "action" to "Dismiss")))))
        server("POST", "apps/$appId/message-templates/${tpl.getString("id")}/test", mapOf("user_id" to Snag.currentUser!!.id))
        compose.waitUntilAtLeastOneExists(hasTestTag("snag.inapp"), 20_000)
        shot("4-inapp-modal")
        compose.onNodeWithTag("snag.inapp.button.1").performClick()
        server("DELETE", "apps/$appId/message-templates/${tpl.getString("id")}")
        InstrumentationRegistry.getInstrumentation().runOnMainSync { Snag.presentCancelFlow() }
        compose.waitUntilAtLeastOneExists(hasTestTag("snag.cancel.continue"), 15_000)
        shot("5-cancel-flow")
        InstrumentationRegistry.getInstrumentation().runOnMainSync { Snag.deleteUser() }
        Thread.sleep(1500)
        s.close()
    }
}
