package cx.snag.ads

import android.content.Context
import cx.snag.SnagAdsBridge
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.Closeable

/**
 * Ad context for forwarding events to Meta server-side (backend docs/AD_ATTRIBUTION.md §9.1).
 *
 * A separate artifact (`cx.snag:snag-ads`), so apps that don't forward to ad networks don't get the `AD_ID`
 * permission or the Play services dependency. Once enabled, it sends the advertising ID, install referrer and basic
 * device details after each Snag session opens, skipping a body identical to the last one sent within 24 hours.
 * With `setTrackingAllowed(false)` only the status is sent (no identifier or device detail), which stops forwarding
 * for this device. When the user limited ad tracking or deleted the advertising ID, no ID is sent.
 *
 * ```kotlin
 * Snag.configure(this, "pk_live_…")
 * SnagAds.enable(this)
 * // In-app "don't track me" setting:
 * SnagAds.setTrackingAllowed(false)
 * ```
 */
object SnagAds {
    @Volatile private var engine: AdsEngine? = null
    private var listener: Closeable? = null
    /** setTrackingAllowed before enable: applied (and persisted) by enable. */
    @Volatile private var pendingTrackingAllowed: Boolean? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e ->
        AdsLog.i("Unexpected error in SnagAds (ignored): ${e.javaClass.simpleName}: ${e.message}")
    })

    /**
     * Starts sending the ad context: after each session opens (launch, foreground re-open, identify, logout), now if
     * a session is already open, and after [setTrackingAllowed]. Call after `Snag.configure`. Idempotent.
     */
    @JvmStatic
    fun enable(context: Context) {
        val e = synchronized(this) {
            engine ?: create(context.applicationContext).also { created ->
                pendingTrackingAllowed?.let { created.store.trackingAllowed = it }
                pendingTrackingAllowed = null
                engine = created
                listener = SnagAdsBridge.addSessionListener { _ -> engine?.reportInBackground() }
            }
        }
        if (!SnagAdsBridge.isConfigured) {
            AdsLog.i("SnagAds.enable() was called before Snag.configure; the ad context goes out once a session opens")
        } else if (SnagAdsBridge.isSessionOpen) {
            e.reportInBackground()
        }
    }

    /**
     * The in-app tracking opt-out (Meta `application_tracking_enabled`). Persisted; default true. When false, only
     * the status is sent and Snag stops forwarding this device's events to ad networks.
     */
    @JvmStatic
    fun setTrackingAllowed(allowed: Boolean) {
        val e = engine
        if (e == null) {
            pendingTrackingAllowed = allowed
            AdsLog.i("SnagAds.setTrackingAllowed() before enable(); it's saved when enable() is called")
            return
        }
        e.store.trackingAllowed = allowed
        if (SnagAdsBridge.isConfigured) e.reportInBackground()
    }

    /** The value set with [setTrackingAllowed] (default true). */
    @JvmStatic
    val isTrackingAllowed: Boolean
        get() = engine?.store?.trackingAllowed ?: pendingTrackingAllowed ?: true

    private fun create(context: Context): AdsEngine {
        val store = PrefsAdsStore(context.getSharedPreferences(PrefsAdsStore.NAME, Context.MODE_PRIVATE))
        try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            store.bindToInstall(info.firstInstallTime, info.lastUpdateTime)
        } catch (e: Exception) { AdsLog.d("Couldn't read the install time: ${e.javaClass.simpleName}") }
        return AdsEngine(
            store = store,
            advertisingId = PlayAdvertisingIdReader(context),
            referrer = InstallReferrerCache(store, PlayInstallReferrerSource(context)),
            device = { AndroidDevice.collect(context) },
            deviceId = { SnagAdsBridge.deviceId },
            send = { SnagAdsBridge.sendAdContext(it) },
            scope = scope,
            analyticsEnabled = { SnagAdsBridge.isAnalyticsEnabled },
        )
    }
}
