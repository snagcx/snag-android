package cx.snag.internal

import cx.snag.SnagJson
import cx.snag.bool
import cx.snag.long
import cx.snag.obj
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Remote SDK config (`GET /v1/sdk/config`) as cached on device. No cache = enabled. */
internal data class SdkConfig(
    val enabled: Boolean = true,
    val minFlushIntervalSeconds: Long = 0,
    /** Epoch ms after which the config should be fetched again (on the next foreground). */
    val nextCheckAt: Long = 0,
) {
    fun encode(): String = buildJsonObject {
        put("enabled", enabled); put("min_flush_interval_seconds", minFlushIntervalSeconds); put("next_check_at", nextCheckAt)
    }.toString()

    companion object {
        const val ENABLED_CHECK_SECONDS = 21_600L
        const val DISABLED_CHECK_SECONDS = 3_600L
        const val MIN_CHECK_SECONDS = 60L

        fun decode(s: String?): SdkConfig? = try {
            s?.let { SnagJson.parseToJsonElement(it).obj() }?.let { o ->
                SdkConfig(o.bool("enabled") ?: true, maxOf(0L, o.long("min_flush_interval_seconds") ?: 0L), o.long("next_check_at") ?: 0L)
            }
        } catch (_: Exception) { null }

        /** From a server response; missing fields fall back to the documented defaults. */
        fun fromResponse(o: JsonObject, now: Long): SdkConfig {
            val enabled = o.bool("enabled") ?: true
            // Never sooner than a minute, whatever the response says.
            val checkAgain = o.long("check_again_in")?.takeIf { it > 0 }?.coerceAtLeast(MIN_CHECK_SECONDS)
                ?: if (enabled) ENABLED_CHECK_SECONDS else DISABLED_CHECK_SECONDS
            return SdkConfig(enabled, maxOf(0L, o.long("min_flush_interval_seconds") ?: 0L), now + checkAgain * 1000)
        }
    }
}
