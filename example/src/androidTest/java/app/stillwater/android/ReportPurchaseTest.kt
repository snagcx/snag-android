package app.stillwater.android

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cx.snag.Snag
import cx.snag.SnagError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * `Snag.reportPurchase` against a real Snag API. The token is made up, so run it against an app with no Google Play
 * connection: the API then keeps the report until Play is connected, and nothing is sent to Google.
 *   ./gradlew :example:connectedDebugAndroidTest -PsnagAppKey=pk_… \
 *     -Pandroid.testInstrumentationRunnerArguments.class=app.stillwater.android.ReportPurchaseTest
 */
@RunWith(AndroidJUnit4::class)
class ReportPurchaseTest {
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before fun setUp() {
        assumeTrue("needs -PsnagAppKey", BuildConfig.SNAG_APP_KEY.isNotEmpty())
        scenario = ActivityScenario.launch(MainActivity::class.java)
        val deadline = System.currentTimeMillis() + 20_000
        while (Snag.currentUser == null && System.currentTimeMillis() < deadline) Thread.sleep(200)
        assertTrue("a Snag session opened", Snag.currentUser != null)
    }

    @After fun tearDown() { scenario?.close() }

    private fun report(token: String, productId: String, orderId: String?): Result<Unit> = runBlocking {
        val done = CompletableDeferred<Result<Unit>>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            Snag.reportPurchase(token, productId, orderId) { done.complete(it) }
        }
        withTimeout(30_000) { done.await() }
    }

    @Test fun aPurchaseTheAppMadeIsReported() {
        val token = "e2e-token-${System.currentTimeMillis()}"
        val result = report(token, "stillwater.premium.monthly", "GPA.0000-E2E")
        assertTrue("reported: ${result.exceptionOrNull()}", result.isSuccess)
        println("E2E_REPORT_TOKEN=$token USER=${Snag.currentUser?.id}")
        android.util.Log.i("SnagE2E", "E2E_REPORT_TOKEN=$token USER=${Snag.currentUser?.id}")
    }

    @Test fun aBlankTokenIsRefusedWithoutARequest() {
        val error = report(" ", "stillwater.premium.monthly", null).exceptionOrNull()
        assertTrue("an API error: $error", error is SnagError.Api)
        assertEquals("invalid_purchase", (error as SnagError.Api).code)
    }
}
