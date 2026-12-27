package cx.snag.ads

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.Locale

/** What Google Play services reported for the advertising ID. */
internal data class AdvertisingId(val id: String?, val limitAdTracking: Boolean)

/** App and device details, read only when tracking is allowed (they're never in the status-only body). */
internal data class DeviceDetails(
    val bundleId: String,
    val appVersion: String,
    val appBuild: String,
    val installerPackage: String?,
    val osVersion: String,
    val deviceModel: String,
    val locale: String,
    val tzAbbrev: String,
    val deviceTz: String,
    val screenW: Int?,
    val screenH: Int?,
    val screenScale: Double?,
    val cpuCores: Int,
)

/** Raw readings; [AdContext.build] applies the rules. */
internal data class AdInputs(
    val installId: String,
    val trackingAllowed: Boolean,
    /** Null when Play services couldn't be read (missing, failed, timed out). */
    val advertisingId: AdvertisingId?,
    /** Raw Play Install Referrer, "" when unknown. Only read when tracking is allowed. */
    val installReferrer: String = "",
    /** Null when tracking isn't allowed. */
    val device: DeviceDetails? = null,
)

/**
 * Body of `POST /v1/sdk/ad-context` from Android (backend docs/AD_ATTRIBUTION.md §9.1). Never carries carrier,
 * storage, Android ID or IP (the server takes it from the request).
 */
internal object AdContext {
    const val ZERO_GAID = "00000000-0000-0000-0000-000000000000"

    /** The GAID to send: null when tracking isn't allowed, ad tracking is limited, or it's missing or all zeros. */
    fun gaid(i: AdInputs): String? {
        if (!i.trackingAllowed) return null
        val a = i.advertisingId ?: return null
        if (a.limitAdTracking) return null
        val id = a.id?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        return id.takeUnless { it == ZERO_GAID }
    }

    /** Play's flag, or an all-zeros ID (the user deleted it, Android 12+). False when Play services is unavailable. */
    fun limitAdTracking(i: AdInputs): Boolean {
        val a = i.advertisingId ?: return false
        return a.limitAdTracking || a.id?.trim() == ZERO_GAID
    }

    /** The full body when tracking is allowed; otherwise only platform, install_id, tracking_allowed, limit_ad_tracking. */
    fun build(i: AdInputs): JsonObject = buildJsonObject {
        put("platform", "android")
        put("install_id", i.installId)
        val d = i.device
        if (!i.trackingAllowed || d == null) {
            put("tracking_allowed", i.trackingAllowed)
            put("limit_ad_tracking", limitAdTracking(i))
            return@buildJsonObject
        }
        put("gaid", gaid(i))
        put("limit_ad_tracking", limitAdTracking(i))
        put("tracking_allowed", true)
        put("install_referrer", i.installReferrer)
        put("installer_package", d.installerPackage ?: "") // null for sideloaded/debug installs
        put("bundle_id", d.bundleId)
        put("app_version", d.appVersion)
        put("app_build", d.appBuild)
        put("os_version", d.osVersion)
        put("device_model", d.deviceModel)
        put("locale", d.locale)
        put("tz_abbrev", d.tzAbbrev)
        put("device_tz", d.deviceTz)
        put("screen_w", d.screenW)
        put("screen_h", d.screenH)
        put("screen_scale", d.screenScale)
        put("cpu_cores", d.cpuCores)
    }

    /** Stable fingerprint of [body] as sent for [deviceId] (a new Snag device, e.g. after logout, needs it again). */
    fun dedupeKey(body: JsonObject, deviceId: String?): String {
        val canonical = canonical(body).toString()
        val md = MessageDigest.getInstance("SHA-256")
        md.update((deviceId ?: "").toByteArray(Charsets.UTF_8))
        md.update(0)
        md.update(canonical.toByteArray(Charsets.UTF_8))
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun canonical(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.toSortedMap().mapValues { canonical(it.value) })
        else -> e
    }

    /** "en_US"; just the language when there's no country. */
    fun localeId(l: Locale): String = if (l.country.isNullOrEmpty()) l.language else "${l.language}_${l.country}"
}

