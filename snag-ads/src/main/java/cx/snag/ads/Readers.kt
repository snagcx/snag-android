package cx.snag.ads

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import com.android.installreferrer.api.InstallReferrerClient
import com.android.installreferrer.api.InstallReferrerStateListener
import com.google.android.gms.ads.identifier.AdvertisingIdClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.resume

// --- advertising ID ---------------------------------------------------------------------------------------------

/** Reads the advertising ID. Blocking; never called on the main thread. Null or a throw = unavailable. */
internal fun interface AdvertisingIdReader {
    fun read(): AdvertisingId?
}

internal class PlayAdvertisingIdReader(context: Context) : AdvertisingIdReader {
    private val context = context.applicationContext
    override fun read(): AdvertisingId? {
        val info = AdvertisingIdClient.getAdvertisingIdInfo(context)
        return AdvertisingId(info.id, info.isLimitAdTrackingEnabled)
    }
}

/**
 * [reader] on a background thread, giving up after [timeoutMs] (the blocked call finishes on its own). Any failure
 * (no Play services, timeout) → null.
 */
internal suspend fun readAdvertisingId(reader: AdvertisingIdReader, timeoutMs: Long = 5_000): AdvertisingId? {
    val read = CoroutineScope(Dispatchers.IO).async {
        try { reader.read() } catch (e: Throwable) { AdsLog.d("Couldn't read the advertising ID: ${e.javaClass.simpleName}"); null }
    }
    return withTimeoutOrNull(timeoutMs) { read.await() } ?: run { read.cancel(); null }
}

// --- install referrer -------------------------------------------------------------------------------------------

internal sealed interface ReferrerResult {
    data class Value(val referrer: String) : ReferrerResult
    /** Try again on a later launch (service unavailable or disconnected). */
    data object Unavailable : ReferrerResult
    /** Never available here (no Play Store, developer error): don't try again. */
    data object Unsupported : ReferrerResult
}

internal fun interface InstallReferrerSource {
    suspend fun read(): ReferrerResult
}

internal class PlayInstallReferrerSource(context: Context) : InstallReferrerSource {
    private val context = context.applicationContext
    override suspend fun read(): ReferrerResult {
        val client = InstallReferrerClient.newBuilder(context).build()
        try {
            return suspendCancellableCoroutine { c ->
                client.startConnection(object : InstallReferrerStateListener {
                    override fun onInstallReferrerSetupFinished(responseCode: Int) {
                        if (!c.isActive) return
                        c.resume(when (responseCode) {
                            InstallReferrerClient.InstallReferrerResponse.OK ->
                                try { ReferrerResult.Value(client.installReferrer.installReferrer ?: "") }
                                catch (_: Exception) { ReferrerResult.Unavailable }
                            InstallReferrerClient.InstallReferrerResponse.FEATURE_NOT_SUPPORTED,
                            InstallReferrerClient.InstallReferrerResponse.DEVELOPER_ERROR -> ReferrerResult.Unsupported
                            else -> ReferrerResult.Unavailable
                        })
                    }
                    override fun onInstallReferrerServiceDisconnected() {
                        if (c.isActive) c.resume(ReferrerResult.Unavailable)
                    }
                })
            }
        } finally {
            try { client.endConnection() } catch (_: Exception) { }
        }
    }
}

/**
 * The install referrer, read once per install and kept in [store]. A failed read is retried on the next launch (not
 * within the same one), at most [maxAttempts] launches in all.
 */
internal class InstallReferrerCache(
    private val store: AdsStore,
    private val source: InstallReferrerSource,
    private val maxAttempts: Int = MAX_ATTEMPTS,
    private val timeoutMs: Long = 10_000,
) {
    companion object { const val MAX_ATTEMPTS = 3 }

    private val lock = Mutex()
    private var triedThisLaunch = false

    /** The stored referrer, or "" while unknown. */
    suspend fun referrer(): String = lock.withLock {
        store.installReferrer?.let { return it }
        if (triedThisLaunch || store.referrerAttempts >= maxAttempts) return ""
        triedThisLaunch = true
        store.referrerAttempts += 1
        val r = try { withTimeoutOrNull(timeoutMs) { source.read() } } catch (e: Exception) {
            AdsLog.d("Couldn't read the install referrer: ${e.javaClass.simpleName}"); null
        } ?: ReferrerResult.Unavailable
        when (r) {
            is ReferrerResult.Value -> { store.installReferrer = r.referrer; r.referrer }
            ReferrerResult.Unsupported -> { store.referrerAttempts = maxAttempts; "" }
            ReferrerResult.Unavailable -> ""
        }
    }
}

// --- device -----------------------------------------------------------------------------------------------------

internal object AndroidDevice {
    /** App and device details for the full body. Never reads carrier, storage or Android ID. */
    fun collect(context: Context): DeviceDetails {
        val pm = context.packageManager
        val pkg = context.packageName
        val info = try {
            if (Build.VERSION.SDK_INT >= 33) pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            else @Suppress("DEPRECATION") pm.getPackageInfo(pkg, 0)
        } catch (_: Exception) { null }
        val build = info?.let {
            if (Build.VERSION.SDK_INT >= 28) it.longVersionCode.toString() else @Suppress("DEPRECATION") it.versionCode.toString()
        } ?: ""
        val installer = try {
            if (Build.VERSION.SDK_INT >= 30) pm.getInstallSourceInfo(pkg).installingPackageName
            else @Suppress("DEPRECATION") pm.getInstallerPackageName(pkg)
        } catch (_: Exception) { null }
        val metrics = context.resources.displayMetrics
        val (w, h) = realSize(context) ?: (metrics.widthPixels to metrics.heightPixels)
        val tz = TimeZone.getDefault()
        return DeviceDetails(
            bundleId = pkg,
            appVersion = info?.versionName ?: "",
            appBuild = build,
            installerPackage = installer?.takeIf { it.isNotEmpty() },
            osVersion = Build.VERSION.RELEASE ?: "",
            deviceModel = Build.MODEL ?: "",
            locale = AdContext.localeId(Locale.getDefault()),
            tzAbbrev = tzAbbrev(tz),
            deviceTz = tz.id,
            // Portrait pixels, so rotating doesn't change the body.
            screenW = minOf(w, h).takeIf { it > 0 },
            screenH = maxOf(w, h).takeIf { it > 0 },
            screenScale = metrics.density.takeIf { it > 0f }?.let { Math.round(it * 1000.0) / 1000.0 },
            cpuCores = Runtime.getRuntime().availableProcessors(),
        )
    }

    /** "CST" / "GMT+05:30": the short name at the current time. */
    fun tzAbbrev(tz: TimeZone, now: Date = Date()): String = tz.getDisplayName(tz.inDaylightTime(now), TimeZone.SHORT, Locale.US)

    /** Full display size in pixels (with system bars). DisplayManager works from the application context. */
    private fun realSize(context: Context): Pair<Int, Int>? = try {
        context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?.let { d ->
            val m = DisplayMetrics()
            @Suppress("DEPRECATION") d.getRealMetrics(m)
            (m.widthPixels to m.heightPixels).takeIf { it.first > 0 && it.second > 0 }
        }
    } catch (_: Exception) { null }
}

internal object AdsLog {
    private const val TAG = "SnagAds"
    fun d(message: String) { try { android.util.Log.d(TAG, message) } catch (_: Throwable) { } }
    fun i(message: String) { try { android.util.Log.i(TAG, message) } catch (_: Throwable) { } }
}
