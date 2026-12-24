package cx.snag.internal

import cx.snag.SnagError
import cx.snag.SnagJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A store purchase, decoupled from Play Billing types so the reporting logic is testable without Play. */
internal data class StorePurchase(
    val purchaseToken: String,
    val productId: String,
    val orderId: String?,
    /** Purchase.PurchaseState.PURCHASED (pending and unspecified purchases aren't reported). */
    val purchased: Boolean,
)

/** Reads the purchases the store currently knows about (Play Billing on device, a fake in tests). */
internal fun interface PurchaseSource {
    suspend fun purchases(): List<StorePurchase>
}

/**
 * Reports store purchases to `POST sdk/purchases`, at most once per (Snag user, purchase token).
 * Reported keys are persisted (capped, oldest dropped). Failures are logged, never thrown.
 */
internal class PurchaseReporter(
    private val api: ApiClient,
    private val kv: KeyValueStore,
    namespace: String,
    /** The current Snag user id (`eu_…`), or null before a session has been applied. */
    private val currentUserId: () -> String?,
) {
    @Volatile var source: PurchaseSource? = null
    private val storeKey = "$namespace.reported_purchases"
    private val lock = Mutex()

    companion object {
        const val MAX_KEYS = 200
        private const val QUERY_TIMEOUT_MS = 60_000L
        private val keysSerializer = ListSerializer(String.serializer())
    }

    /** Query the store and report everything new for the current user. [explicit]: a restore the user asked for. */
    suspend fun sync(explicit: Boolean = false) {
        val src = source ?: return Log.d { "Purchase sync skipped: Google Play Billing isn't in this app" }
        val userId = currentUserId() ?: return Log.d { "Purchase sync skipped: no Snag session yet" }
        val list = try {
            withTimeout(QUERY_TIMEOUT_MS) { src.purchases() }
        } catch (e: CancellationException) {
            if (e is kotlinx.coroutines.TimeoutCancellationException) { Log.w { "Google Play purchase query timed out" }; return }
            throw e
        } catch (e: Throwable) {
            Log.w { "Couldn't read Google Play purchases: ${e.javaClass.simpleName}: ${e.message}" }
            return
        }
        report(userId, list, explicit)
    }

    /** Report [purchases] for [userId] (purchases not in PURCHASED state and already-reported ones are skipped). */
    suspend fun report(userId: String, purchases: List<StorePurchase>, explicit: Boolean = false) = lock.withLock {
        for (p in purchases) {
            if (!p.purchased || p.purchaseToken.isEmpty() || p.productId.isEmpty()) continue
            if (currentUserId() != userId) { Log.d { "Purchase sync stopped: the Snag user changed" }; return@withLock }
            val key = "$userId:${p.purchaseToken}"
            if (!explicit && key in reported()) continue
            val body = buildJsonObject {
                put("store", "google_play")
                put("purchase_token", p.purchaseToken)
                put("product_id", p.productId)
                p.orderId?.takeIf { it.isNotEmpty() }?.let { put("order_id", it) }
                // Backend: only an explicit report may move a subscription away from an identified owner.
                if (explicit) put("explicit", true)
            }
            try {
                api.request("POST", "sdk/purchases", body)
                markReported(key)
                Log.d { "Reported purchase of ${p.productId} to Snag" }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SnagError.Api) {
                if (e.status in 400..499 && e.status != 408 && e.status != 429) {
                    // Rejected (invalid_payload, wrong_app, …): retrying won't help, so don't loop on it.
                    markReported(key)
                    Log.w { "Snag rejected the purchase of ${p.productId} (${e.status} ${e.code}): ${e.message}" }
                } else {
                    Log.w { "Couldn't report the purchase of ${p.productId} (${e.status}); will retry on the next sync" }
                    return@withLock
                }
            } catch (e: Exception) {
                Log.w { "Couldn't report the purchase of ${p.productId}: ${e.message}; will retry on the next sync" }
                return@withLock
            }
        }
    }

    internal fun reported(): List<String> = kv.get(storeKey)?.let {
        try { SnagJson.decodeFromString(keysSerializer, it) } catch (_: Exception) { null }
    } ?: emptyList()

    private fun markReported(key: String) {
        val keys = (reported() - key + key).takeLast(MAX_KEYS)
        kv.put(storeKey, SnagJson.encodeToString(keysSerializer, keys))
    }
}
