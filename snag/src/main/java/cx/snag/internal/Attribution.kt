package cx.snag.internal

import cx.snag.SnagAttributionProvider
import cx.snag.SnagError
import cx.snag.SnagJson
import cx.snag.jsonOf
import cx.snag.obj
import cx.snag.str
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.TemporalAccessor
import java.util.Calendar
import java.util.Date

/**
 * Sends the app's attribution provider result (AppsFlyer, Adjust, Branch or custom) to `POST sdk/attribution`, once
 * per distinct payload per install (backend docs/AD_NETWORKS.md §3).
 *
 * Each call is persisted as the provider's pending payload before it's sent, so it survives a restart. After a 2xx the
 * payload's hash (provider + canonical JSON) is remembered and identical later calls are skipped (AppsFlyer and Adjust
 * call back on every launch). A network error, 408, 429 or 5xx leaves it pending for the next call or session start;
 * any other 4xx drops it. Per install, so logout doesn't touch this state. Failures are logged, never thrown.
 */
internal class AttributionReporter(
    private val api: ApiClient,
    private val kv: KeyValueStore,
    namespace: String,
    /** False while the user has analytics switched off: nothing is stored or sent. */
    private val allowed: () -> Boolean = { true },
) {
    private val sentKey = "$namespace.attribution_sent"
    private val pendingKey = "$namespace.attribution_pending"
    private val lock = Mutex()

    companion object {
        const val PATH = "sdk/attribution"
        const val MAX_BYTES = 16 * 1024
        /** Hashes of accepted payloads kept (oldest dropped). */
        const val MAX_SENT = 50
        private val hashesSerializer = ListSerializer(String.serializer())

        /** JSON body `{"provider": …, "data": {…}}` with object keys sorted at every level, so equal data encodes equally. */
        fun body(provider: String, data: JsonObject): JsonObject =
            canonical(buildJsonObject { put("provider", provider); put("data", data) }) as JsonObject

        fun encode(body: JsonObject): String = SnagJson.encodeToString(JsonElement.serializer(), body)

        /** Dedupe key: SHA-256 (hex) of the canonical body, which holds both the provider and the data. */
        fun hash(body: JsonObject): String =
            MessageDigest.getInstance("SHA-256").digest(encode(body).toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        private fun canonical(e: JsonElement): JsonElement = when (e) {
            is JsonObject -> JsonObject(e.entries.sortedBy { it.key }.associateTo(LinkedHashMap()) { it.key to canonical(it.value) })
            is JsonArray -> JsonArray(e.map(::canonical))
            else -> e
        }

        /**
         * The provider's payload as a JSON object. Nested maps, lists, arrays and org.json values are kept; dates
         * become ISO-8601 strings, `JSONObject.NULL` null, non-finite numbers and any other type their string form.
         */
        fun normalize(data: Map<*, *>): JsonObject =
            JsonObject(data.entries.associate { (k, v) -> k.toString() to value(v) })

        private fun value(v: Any?): JsonElement = when {
            v == null || v === org.json.JSONObject.NULL -> JsonNull
            v is JsonElement -> v
            v is Map<*, *> -> normalize(v)
            v is Iterable<*> -> JsonArray(v.map(::value))
            v is Array<*> -> JsonArray(v.map(::value))
            v is IntArray -> JsonArray(v.map(::value))
            v is LongArray -> JsonArray(v.map(::value))
            v is DoubleArray -> JsonArray(v.map(::value))
            v is FloatArray -> JsonArray(v.map(::value))
            v is BooleanArray -> JsonArray(v.map(::value))
            v is org.json.JSONObject -> JsonObject(v.keys().asSequence().associateWith { value(v.opt(it)) })
            v is org.json.JSONArray -> JsonArray((0 until v.length()).map { value(v.opt(it)) })
            v is Double && !v.isFinite() -> JsonPrimitive(v.toString())
            v is Float && !v.isFinite() -> JsonPrimitive(v.toString())
            v is Date -> JsonPrimitive(Instant.ofEpochMilli(v.time).toString())
            v is Calendar -> JsonPrimitive(Instant.ofEpochMilli(v.timeInMillis).toString())
            v is TemporalAccessor -> JsonPrimitive(v.toString())
            v is CharSequence -> JsonPrimitive(v.toString())
            else -> jsonOf(v) // String, Number, Boolean, URL/URI; anything else becomes toString()
        }
    }

    /** Record [data] as [provider]'s pending payload (unless it was already accepted or is too big), then send. */
    suspend fun submit(provider: SnagAttributionProvider, data: JsonObject) {
        if (!allowed()) {
            Log.i { "Snag.setAttribution ignored: analytics is switched off (Snag.setAnalyticsEnabled)" }
            return
        }
        val body = body(provider.wireValue, data)
        val encoded = encode(body)
        val size = encoded.toByteArray(Charsets.UTF_8).size
        if (size > MAX_BYTES) {
            Log.w { "Snag.setAttribution: the ${provider.wireValue} payload is $size bytes encoded (limit $MAX_BYTES); not sent" }
            return
        }
        lock.withLock {
            if (hash(body) in sent()) {
                Log.d { "Attribution from ${provider.wireValue} already sent; skipped" }
                return
            }
            savePending(pending().apply { put(provider.wireValue, body) })
        }
        flush()
    }

    /** Send every pending payload. Called after each [submit] and each successful session start. */
    suspend fun flush() = lock.withLock {
        if (!allowed()) return@withLock
        val pending = pending()
        if (pending.isEmpty()) return@withLock
        for ((provider, body) in pending.entries.toList()) {
            val key = hash(body)
            if (key in sent()) { pending.remove(provider); continue }
            try {
                api.request("POST", PATH, body)
                markSent(key)
                pending.remove(provider)
                Log.d { "Sent attribution from $provider to Snag" }
            } catch (e: CancellationException) {
                savePending(pending)
                throw e
            } catch (e: SnagError.Api) {
                if (e.status in 400..499 && e.status != 408 && e.status != 429) {
                    pending.remove(provider)
                    Log.w { "Snag rejected the attribution from $provider (${e.status} ${e.code}): ${e.message}" }
                } else {
                    Log.i { "Couldn't send the attribution from $provider (${e.status}); will retry on the next session" }
                    continue // the other providers' payloads are still tried
                }
            } catch (e: Exception) {
                Log.i { "Couldn't send the attribution from $provider: ${e.message}; will retry on the next session" }
                break
            }
        }
        savePending(pending)
    }

    internal fun sent(): List<String> = kv.get(sentKey)?.let {
        try { SnagJson.decodeFromString(hashesSerializer, it) } catch (_: Exception) { null }
    } ?: emptyList()

    /** Pending bodies by provider wire value. */
    internal fun pending(): MutableMap<String, JsonObject> {
        val o = kv.get(pendingKey)?.let { runCatching { SnagJson.parseToJsonElement(it).obj() }.getOrNull() }
            ?: return LinkedHashMap()
        return o.entries.mapNotNull { (k, v) -> (v as? JsonObject)?.takeIf { it.str("provider") != null }?.let { k to it } }
            .toMap(LinkedHashMap())
    }

    private fun savePending(p: Map<String, JsonObject>) =
        kv.put(pendingKey, if (p.isEmpty()) null else encode(JsonObject(p)))

    private fun markSent(key: String) {
        val keys = (sent() - key + key).takeLast(MAX_SENT)
        kv.put(sentKey, SnagJson.encodeToString(hashesSerializer, keys))
    }
}
