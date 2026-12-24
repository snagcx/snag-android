package cx.snag

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.net.URI
import java.net.URL
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Date

/** Any JSON value (properties, attributes, raw content). */
typealias JSONValue = JsonElement

internal val SnagJson = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = false }

/** Bridges plain Kotlin values (String, Number, Boolean, Map, List, Date, …) to JSON. Unknown types use toString(). */
fun jsonOf(value: Any?): JSONValue = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Int, is Long, is Short, is Byte -> JsonPrimitive((value as Number).toLong())
    // NaN and infinity aren't JSON: they'd make the server reject the whole batch.
    is Number -> value.toDouble().let { if (it.isFinite()) JsonPrimitive(it) else JsonNull }
    is Date -> JsonPrimitive(Instant.ofEpochMilli(value.time).toString())
    is Instant -> JsonPrimitive(value.toString())
    is URL, is URI, is android.net.Uri -> JsonPrimitive(value.toString())
    is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> k.toString() to jsonOf(v) })
    is Iterable<*> -> JsonArray(value.map { jsonOf(it) })
    is Array<*> -> JsonArray(value.map { jsonOf(it) })
    else -> JsonPrimitive(value.toString())
}

/** One URL path segment: everything but unreserved characters percent-encoded (so `/`, `?`, `#` and spaces stay inside). */
internal fun String.pathSegment(): String = java.net.URLEncoder.encode(this, "UTF-8").replace("+", "%20")
    .replace("*", "%2A").replace("%7E", "~")

/** A query-string value, encoded the same way. */
internal fun String.queryValue(): String = pathSegment()

fun jsonObjectOf(map: Map<String, Any?>): JsonObject = JsonObject(map.mapValues { jsonOf(it.value) })

// --- lenient readers used by model decoding ---
internal fun JsonElement?.obj(): JsonObject? = this as? JsonObject
internal fun JsonElement?.arr(): JsonArray? = this as? JsonArray
internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
internal fun JsonObject.strOrEmpty(key: String): String = str(key) ?: ""
internal fun JsonObject.nonEmpty(key: String): String? = str(key)?.takeIf { it.isNotEmpty() }
internal fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }
internal fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
internal fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
internal fun JsonObject.objAt(key: String): JsonObject? = this[key] as? JsonObject
internal fun JsonObject.arrAt(key: String): JsonArray? = this[key] as? JsonArray
internal fun JsonObject.instant(key: String): Instant? = str(key)?.let { parseInstant(it) }

internal fun parseInstant(s: String): Instant? = try {
    Instant.parse(s)
} catch (_: Exception) {
    try { OffsetDateTime.parse(s).toInstant() } catch (_: Exception) { null }
}

internal fun isoNow(): String = isoAt(System.currentTimeMillis())
internal fun isoAt(epochMs: Long): String = Instant.ofEpochMilli(epochMs).toString()
