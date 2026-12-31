package cx.snag.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import cx.snag.internal.Log
import java.lang.ref.WeakReference

/** Tracks the resumed activity so the SDK can present screens and in-app messages over it. */
internal object ActivityTracker : Application.ActivityLifecycleCallbacks {
    private var installed = false
    private var ref: WeakReference<Activity>? = null
    val current: Activity? get() = ref?.get()?.takeUnless { it.isFinishing || it.isDestroyed }
    /** Called when a non-Snag activity resumes (in-app messages may be waiting for one). */
    var onResumed: (() -> Unit)? = null

    fun install(app: Application) {
        if (installed) return
        installed = true
        app.registerActivityLifecycleCallbacks(this)
    }

    /**
     * Start from an activity that resumed before [install] (configure called from an already-running screen, e.g. a
     * Flutter or React Native host activity).
     */
    fun seed(activity: Activity) {
        if (activity is SnagOverlayActivity || current != null) return
        ref = WeakReference(activity)
        onResumed?.invoke()
    }

    /**
     * [exportedOnly] is for links that didn't come from the API (a notification tap): started from inside the app,
     * ACTION_VIEW could otherwise reach this app's own activities that aren't exported to other apps.
     */
    fun openUrl(context: Context, url: String, exportedOnly: Boolean = false) {
        // Whatever the source (a message button, a reward, a notification): no scheme that reads local data, runs
        // script or carries a whole intent, and nothing without a scheme.
        if (cx.snag.internal.NotificationLinks.check(url) != cx.snag.internal.NotificationLinks.Kind.OPEN) {
            Log.w { "Didn't open a link with a scheme Snag doesn't open" }
            return
        }
        try {
            val base = current ?: context
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            if (exportedOnly) {
                val own = base.packageManager.queryIntentActivities(i, 0).mapNotNull { it.activityInfo }
                    .filter { it.packageName == base.packageName }
                if (own.any { !it.exported }) { Log.w { "Didn't open a notification link that leads to a private screen of this app" }; return }
            }
            if (base !is Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            base.startActivity(i)
        } catch (e: Exception) { Log.w { "Couldn't open $url: ${e.message}" } }
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity is SnagOverlayActivity) return
        ref = WeakReference(activity)
        onResumed?.invoke()
    }
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) { if (ref?.get() === activity) ref = null }
}
