package cx.snag.ads

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

/** Sends the ad context, skipping a body identical to the last accepted one when that is less than 24 h old. */
internal class AdContextReporter(
    private val store: AdsStore,
    private val now: () -> Long,
    private val send: suspend (JsonObject) -> Unit,
) {
    companion object { const val RESEND_AFTER_MS = 24 * 3600_000L }

    private val lock = Mutex()

    /** True when [body] was sent and accepted. One at a time, so the same body isn't sent twice concurrently. */
    suspend fun report(body: JsonObject, deviceId: String?): Boolean = report(deviceId) { body }

    /**
     * As above, with the body made once this report holds the lock, so it's built from what is true when it's sent
     * (the readings behind it can take seconds). A null body sends nothing.
     */
    suspend fun report(deviceId: String?, body: () -> JsonObject?): Boolean = lock.withLock {
        val body = body() ?: return false
        val key = AdContext.dedupeKey(body, deviceId)
        val at = store.lastSentAt
        val t = now()
        if (key == store.lastBodyHash && at > 0 && t >= at && t - at < RESEND_AFTER_MS) return false
        try {
            send(body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AdsLog.i("Couldn't send the ad context (${e.message}); it's retried when the next session opens")
            return false
        }
        store.lastBodyHash = key
        store.lastSentAt = now()
        true
    }
}

/** Collects and reports the ad context. Everything Android or core-specific is injected, so it runs in JVM tests. */
internal class AdsEngine(
    val store: AdsStore,
    private val advertisingId: AdvertisingIdReader,
    private val referrer: InstallReferrerCache,
    /** App and device details; only called when tracking is allowed. */
    private val device: () -> DeviceDetails,
    private val deviceId: () -> String?,
    send: suspend (JsonObject) -> Unit,
    private val scope: CoroutineScope,
    now: () -> Long = System::currentTimeMillis,
    private val advertisingIdTimeoutMs: Long = 5_000,
    /** False while the user has analytics and ads data switched off in the core SDK. */
    private val analyticsEnabled: () -> Boolean = { true },
) {
    val reporter = AdContextReporter(store, now, send)

    fun reportInBackground() { scope.launch { report() } }

    suspend fun inputs(): AdInputs {
        val allowed = store.trackingAllowed
        val installId = store.ensureInstallId()
        // Read even when not allowed: the status-only body carries limit_ad_tracking (the ID itself is dropped).
        val adId = readAdvertisingId(advertisingId, advertisingIdTimeoutMs)
        if (!allowed) return AdInputs(installId, false, adId)
        return AdInputs(installId, true, adId, referrer.referrer(), device())
    }

    suspend fun report(): Boolean {
        if (!analyticsEnabled()) return false // off in Snag.setAnalyticsEnabled: nothing is read or sent
        val read = inputs()
        return reporter.report(deviceId()) {
            // The switch is read again here: the readings above take seconds, and the user may have opted out meanwhile.
            val allowed = store.trackingAllowed
            when {
                !analyticsEnabled() -> null
                allowed == read.trackingAllowed -> AdContext.build(read)
                // Opted out while reading: only the status goes out, never what was read for the full body.
                !allowed -> AdContext.build(AdInputs(read.installId, false, read.advertisingId))
                // Opted back in while reading: the report setTrackingAllowed(true) started carries the full body.
                else -> null
            }
        }
    }
}
