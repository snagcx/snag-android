package cx.snag.internal

import android.content.Context
import android.os.Build
import androidx.core.os.LocaleListCompat
import cx.snag.BuildConfig
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale
import java.util.TimeZone

internal object DeviceInfo {
    val sdkVersion: String = BuildConfig.SDK_VERSION

    /** `versionName` only (no build number): the `app_version` sent as event context. */
    fun appVersionName(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
    } catch (_: Exception) { "" }

    fun collect(context: Context, deviceId: String?): JsonObject {
        val locale = LocaleListCompat.getAdjustedDefault()[0] ?: Locale.getDefault()
        val appVersion = try {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
            listOfNotNull(pi.versionName, "($code)").joinToString(" ")
        } catch (_: Exception) { "" }
        val country = locale.country.takeIf { it.length == 2 }?.uppercase() ?: ""
        return buildJsonObject {
            put("platform", "android")
            deviceId?.takeIf { it.isNotEmpty() }?.let { put("device_id", it) }
            put("model", "${Build.MANUFACTURER} ${Build.MODEL}".trim().take(100))
            put("os_version", "Android ${Build.VERSION.RELEASE}".take(50))
            put("app_version", appVersion.take(50))
            put("sdk_version", sdkVersion)
            put("locale", locale.toLanguageTag().take(20))
            put("timezone", TimeZone.getDefault().id.take(60))
            put("country", country)
        }
    }
}
