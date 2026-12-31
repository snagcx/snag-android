package cx.snag.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.google.android.play.core.review.ReviewManagerFactory
import cx.snag.InAppOutcome
import cx.snag.InAppPresenter
import cx.snag.Snag
import cx.snag.SnagInAppMessage
import cx.snag.SnagRemoteSettings
import cx.snag.internal.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/** Presents in-app messages in a transparent activity above whatever the app shows. */
internal object OverlayPresenter : InAppPresenter {
    /** The message being shown and its once-only finish callback. */
    @Volatile var pending: Pair<SnagInAppMessage, (InAppOutcome) -> Unit>? = null
    /** The message handed to [present] that is on screen or about to be; cleared by [dismiss]. */
    @Volatile private var active: SnagInAppMessage? = null
    /** The overlay on screen, if any. */
    @Volatile var overlay: java.lang.ref.WeakReference<SnagOverlayActivity>? = null

    /** Image format: present once the image has loaded or this long after it started loading, whichever is first. */
    private const val IMAGE_PRELOAD_CAP_MS = 3_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private class Preload(val startedAt: Long, val job: Deferred<Any?>)
    private val preloads = ConcurrentHashMap<String, Preload>()

    /** Starts (or joins) loading [url]; the bitmap lands in [SnagImageLoader]'s cache. */
    private fun preload(url: String): Preload = preloads.computeIfAbsent(url) {
        Preload(System.currentTimeMillis(), scope.async(Dispatchers.IO) { SnagImageLoader.load(url) }).also { p ->
            p.job.invokeOnCompletion { preloads.remove(url, p) }
        }
    }

    override fun prefetch(message: SnagInAppMessage) {
        if (message.format != SnagInAppMessage.Format.IMAGE) return
        val url = message.imageUrl ?: return
        if (SnagImageLoader.cached(url) == null) preload(url)
    }

    override fun present(message: SnagInAppMessage, finish: (InAppOutcome) -> Unit): Boolean {
        val host = ActivityTracker.current ?: return false
        active = message
        var done = false
        val once: (InAppOutcome) -> Unit = { outcome ->
            if (!done) {
                done = true
                if (active === message) active = null
                if (pending?.first === message) pending = null
                finish(outcome)
            }
        }
        if (message.format == SnagInAppMessage.Format.REVIEW_PROMPT) {
            requestReview(host, once)
            return true
        }
        val url = message.imageUrl
        if (message.format == SnagInAppMessage.Format.IMAGE && url != null && SnagImageLoader.cached(url) == null) {
            val p = preload(url)
            scope.launch {
                val left = IMAGE_PRELOAD_CAP_MS - (System.currentTimeMillis() - p.startedAt)
                if (left > 0) withTimeoutOrNull(left) { p.job.await() }
                // The app may have moved on while we waited.
                val now = ActivityTracker.current
                if (active !== message) Unit // dismissed while the image loaded (the user changed)
                else if (now == null) once(InAppOutcome.Dismissed) else showOverlay(now, message, once)
            }
            return true
        }
        showOverlay(host, message, once)
        return true
    }

    override fun dismiss(message: SnagInAppMessage) {
        if (active === message) active = null
        if (pending?.first !== message) return
        pending = null
        overlay?.get()?.takeIf { it.message === message }?.close()
    }

    private fun showOverlay(host: Activity, message: SnagInAppMessage, finish: (InAppOutcome) -> Unit) {
        pending = message to finish
        host.startActivity(Intent(host, SnagOverlayActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION))
        @Suppress("DEPRECATION") host.overridePendingTransition(0, 0)
    }

    /** review_prompt: Play In-App Review, no Snag UI. Google decides whether the sheet actually shows. */
    private fun requestReview(host: Activity, finish: (InAppOutcome) -> Unit) {
        try {
            val manager = ReviewManagerFactory.create(host)
            manager.requestReviewFlow().addOnCompleteListener { task ->
                if (task.isSuccessful && !host.isFinishing && !host.isDestroyed) {
                    manager.launchReviewFlow(host, task.result).addOnCompleteListener { finish(InAppOutcome.ReviewRequested) }
                } else {
                    finish(InAppOutcome.ReviewRequested)
                }
            }
        } catch (e: Throwable) {
            Log.w { "In-app review unavailable: ${e.message}" }
            finish(InAppOutcome.ReviewRequested)
        }
    }
}

class SnagOverlayActivity : ComponentActivity() {
    private var finishCallback: ((InAppOutcome) -> Unit)? = null
    internal var message: SnagInAppMessage? = null; private set

    override fun onCreate(savedInstanceState: Bundle?) {
        val transparent = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(transparent, transparent)
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        val (message, finish) = OverlayPresenter.pending ?: run { finishQuietly(); return }
        finishCallback = finish
        this.message = message
        OverlayPresenter.overlay = java.lang.ref.WeakReference(this)
        if (message.format == SnagInAppMessage.Format.BANNER) {
            // Banner only: a top-anchored, wrap-content window so touches elsewhere reach the app underneath.
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            window.setGravity(Gravity.TOP)
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        }
        setContent {
            SnagThemed(Snag.core?.session?.settings ?: SnagRemoteSettings.EMPTY) {
                BackHandler { complete(InAppOutcome.Dismissed) }
                InAppHost(message) { complete(it) }
            }
        }
    }

    private fun complete(outcome: InAppOutcome) {
        val cb = finishCallback ?: return
        finishCallback = null
        cb(outcome)
        finishQuietly()
    }

    /** Closes without an outcome (the message was for a user who has signed out). */
    internal fun close() {
        finishCallback = null
        finishQuietly()
    }

    private fun finishQuietly() {
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }

    override fun onDestroy() {
        // Closed without a choice (task removed, finished by the system, …) → dismissed. Rotation keeps it pending.
        if (isFinishing) complete(InAppOutcome.Dismissed)
        if (OverlayPresenter.overlay?.get() === this) OverlayPresenter.overlay = null
        super.onDestroy()
    }
}
