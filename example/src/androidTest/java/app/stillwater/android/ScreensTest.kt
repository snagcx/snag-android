package app.stillwater.android

import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import android.os.Bundle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cx.snag.Snag
import cx.snag.SnagOptions
import cx.snag.ui.SnagActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Screens and notifications on a device, with no Snag API behind them (requests simply fail):
 *   ./gradlew :example:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=app.stillwater.android.ScreensTest
 */
@RunWith(AndroidJUnit4::class)
class ScreensTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as Application
    private var scenario: ActivityScenario<MainActivity>? = null
    private val created = CopyOnWriteArrayList<SnagActivity>()
    @Volatile private var resumed: Activity? = null

    private val watcher = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(a: Activity, s: Bundle?) { if (a is SnagActivity) created += a }
        override fun onActivityResumed(a: Activity) { resumed = a }
        override fun onActivityPaused(a: Activity) { if (resumed === a) resumed = null }
        override fun onActivityStarted(a: Activity) {}
        override fun onActivityStopped(a: Activity) {}
        override fun onActivitySaveInstanceState(a: Activity, o: Bundle) {}
        override fun onActivityDestroyed(a: Activity) {}
    }

    @Before fun setUp() {
        instrumentation.runOnMainSync {
            if (!Snag.isConfigured) Snag.configure(app, "pk_test_screens_only", SnagOptions(apiUrl = "http://127.0.0.1:9"))
        }
        app.registerActivityLifecycleCallbacks(watcher)
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    @After fun tearDown() {
        app.unregisterActivityLifecycleCallbacks(watcher)
        instrumentation.runOnMainSync { created.forEach { it.finish() } }
        scenario?.close()
    }

    private fun waitFor(what: String, timeoutMs: Long = 10_000, check: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (check()) return; Thread.sleep(100) }
        throw AssertionError("Timed out waiting for: $what")
    }

    /** Let anything that was going to open, open. */
    private fun settle() { instrumentation.waitForIdleSync(); Thread.sleep(1_500); instrumentation.waitForIdleSync() }

    @Test fun theMessengerOpensOnceHoweverOftenItIsAskedFor() {
        instrumentation.runOnMainSync { Snag.presentMessenger(); Snag.presentMessenger() } // a double tap
        waitFor("the messenger") { resumed is SnagActivity }
        settle()
        assertEquals(1, created.size)
        val messenger = created[0]

        // A reply notification tapped while it is open: the same messenger shows the conversation.
        instrumentation.runOnMainSync { Snag.presentMessenger(conversationId = "conv_from_a_push") }
        Snag.presentMessenger(app, "conv_from_another_thread") // not the main thread, not an activity
        settle()
        assertEquals(1, created.size)
        assertTrue(resumed === messenger)

        // The help center is its own screen, opened once.
        instrumentation.runOnMainSync { Snag.presentHelpCenter(); Snag.presentHelpCenter() }
        waitFor("the help center") { created.size == 2 && resumed === created[1] }
        settle()
        assertEquals(2, created.size)

        // The messenger is still there underneath. Asked for again, the buried one closes and one opens on top.
        instrumentation.runOnMainSync { Snag.presentMessenger(conversationId = "conv_again") }
        waitFor("a messenger in front") { created.size == 3 && resumed === created[2] }
        settle()
        assertEquals(3, created.size)
        assertTrue(messenger.isFinishing || messenger.isDestroyed)
    }

    @Test fun aPushShownInTheForegroundCarriesItsPicture() {
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, "android.permission.POST_NOTIFICATIONS")
        }
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val picture = "https://www.gstatic.com/webp/gallery/1.jpg"
        fun shown(tag: String) = nm.activeNotifications.firstOrNull { it.tag == tag }?.notification
        fun hasPicture(n: Notification?) = n?.extras?.get(Notification.EXTRA_PICTURE) != null

        // From a messaging service's thread: one notification, already with its picture.
        assertTrue(Snag.handleRemoteMessage(app, mapOf("snag" to """{"type":"broadcast","delivery_id":"d_worker"}"""), "Sale", "Half price today", picture))
        waitFor("the notification") { shown("d_worker") != null }
        assumeTrue("the device has no internet, so no picture to check", hasPicture(shown("d_worker")))

        // From the main thread: shown at once, the picture added when it has loaded.
        instrumentation.runOnMainSync {
            Snag.handleRemoteMessage(app, mapOf("snag" to """{"type":"broadcast","delivery_id":"d_main"}"""), "Sale", "Half price today", picture + "?again=1")
        }
        waitFor("the notification") { shown("d_main") != null }
        waitFor("its picture") { hasPicture(shown("d_main")) }

        // No picture, and an address that isn't https: a plain notification.
        Snag.handleRemoteMessage(app, mapOf("snag" to """{"type":"broadcast","delivery_id":"d_plain"}"""), "Hello", "No picture", "file:///sdcard/secret.png")
        waitFor("the notification") { shown("d_plain") != null }
        assertTrue(!hasPicture(shown("d_plain")))
        assertTrue(!Snag.handleRemoteMessage(app, mapOf("other" to "push"), "x", "y"))
        nm.cancelAll()
    }
}
