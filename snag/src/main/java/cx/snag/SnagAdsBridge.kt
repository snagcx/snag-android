package cx.snag

import cx.snag.internal.Log
import kotlinx.serialization.json.JsonObject
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Marks the parts of the core that exist only for Snag's own modules (`cx.snag:snag-ads`). Not app API: it can change
 * in any release. Using it needs an explicit `@OptIn(SnagInternalApi::class)`.
 */
@RequiresOptIn(
    message = "Internal to the Snag SDK modules (snag-ads); not for apps. It can change in any release.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY)
annotation class SnagInternalApi

/**
 * What the `snag-ads` module may use from the core (backend docs/AD_ATTRIBUTION.md §9.1). Not public API: it needs
 * `@OptIn(SnagInternalApi::class)`.
 */
@SnagInternalApi
object SnagAdsBridge {
    /** Listeners live for the process (across re-configures), as on iOS. */
    private val listeners = CopyOnWriteArrayList<(String?) -> Unit>()

    /** True after `Snag.configure`. */
    @JvmStatic val isConfigured: Boolean get() = Snag.core != null

    /** False while the user has analytics and ads data switched off (`Snag.setAnalyticsEnabled`): send no ad context. */
    @JvmStatic val isAnalyticsEnabled: Boolean get() = Snag.core?.analyticsOn ?: false

    /** True while the current identity has a session token (false until the first session opens, and right after a
     *  logout until the anonymous session reopens). */
    @JvmStatic val isSessionOpen: Boolean get() = Snag.core?.session?.token != null

    /** Snag's device id for the current session (changes on logout). Null before the first session. */
    @JvmStatic val deviceId: String? get() = Snag.core?.identity?.deviceId

    /**
     * Calls [listener] with the device id after every session opens or changes: launch, foreground re-open, re-auth,
     * identify, and the anonymous session opened after logout or deleteUser. Called on a background thread; keep it
     * short (hand work to a coroutine). `close()` removes it.
     */
    @JvmStatic
    fun addSessionListener(listener: (deviceId: String?) -> Unit): Closeable {
        listeners.add(listener)
        return Closeable { listeners.remove(listener) }
    }

    /** `POST /v1/sdk/ad-context` as the current user. Throws [SnagError] when not configured or on a non-2xx. */
    suspend fun sendAdContext(body: JsonObject) {
        val c = Snag.core ?: throw SnagError.NotConfigured()
        if (!c.analyticsOn) return
        c.api.request("POST", "sdk/ad-context", body)
    }

    internal fun sessionOpened(deviceId: String?) {
        for (l in listeners) {
            try { l(deviceId) } catch (e: Throwable) {
                Log.e { "A Snag session listener failed (ignored): ${e.javaClass.simpleName}: ${e.message}" }
            }
        }
    }
}
