package cx.snag.ads

import android.content.SharedPreferences
import java.util.UUID

/** snag-ads' own persisted state (`SharedPreferences("cx.snag.ads")`). */
internal interface AdsStore {
    /** Made at first run, kept for this install (not across reinstalls). */
    var installId: String?
    /** `SnagAds.setTrackingAllowed`; default true. */
    var trackingAllowed: Boolean
    /** Dedupe key and time (epoch ms, 0 = never) of the last body the server accepted. */
    var lastBodyHash: String?
    var lastSentAt: Long
    /** Raw Play Install Referrer once read ("" = read, none); null until read. */
    var installReferrer: String?
    /** Launches that tried to read the referrer. */
    var referrerAttempts: Int
    /** When the install this state was written on happened (the system's first-install time); 0 = not recorded yet. */
    var installedAt: Long
}

/**
 * Keeps the state to the install that wrote it. The prefs file can come back from an Android backup or a
 * device-to-device transfer, and the install id and referrer in it would then describe another install. The
 * tracking opt-out is the user's choice and is kept.
 *
 * [firstInstallTime] and [lastUpdateTime] are the system's for this app. State saved before this was recorded is
 * kept when the app has been updated since it was installed (it was written here by an earlier version), and
 * dropped on an install that was never updated (it can only have been restored).
 */
internal fun AdsStore.bindToInstall(firstInstallTime: Long, lastUpdateTime: Long) {
    if (firstInstallTime <= 0) return // the system couldn't say: leave it alone
    val saved = installedAt
    if (saved == firstInstallTime) return
    val restored = if (saved != 0L) true else installId != null && lastUpdateTime <= firstInstallTime
    if (restored) {
        AdsLog.i("The saved ad context came from another install (a backup or device transfer); starting fresh")
        installId = null; installReferrer = null; referrerAttempts = 0; lastBodyHash = null; lastSentAt = 0
    }
    installedAt = firstInstallTime
}

internal fun AdsStore.ensureInstallId(): String =
    installId ?: UUID.randomUUID().toString().also { installId = it }

internal class PrefsAdsStore(private val prefs: SharedPreferences) : AdsStore {
    companion object { const val NAME = "cx.snag.ads" }

    override var installId: String?
        get() = prefs.getString("install_id", null)
        set(v) { prefs.edit().putString("install_id", v).apply() }
    override var trackingAllowed: Boolean
        get() = prefs.getBoolean("tracking_allowed", true)
        set(v) { prefs.edit().putBoolean("tracking_allowed", v).apply() }
    override var lastBodyHash: String?
        get() = prefs.getString("last_body_hash", null)
        set(v) { prefs.edit().putString("last_body_hash", v).apply() }
    override var lastSentAt: Long
        get() = prefs.getLong("last_sent_at", 0L)
        set(v) { prefs.edit().putLong("last_sent_at", v).apply() }
    override var installReferrer: String?
        get() = prefs.getString("install_referrer", null)
        set(v) { prefs.edit().putString("install_referrer", v).apply() }
    override var referrerAttempts: Int
        get() = prefs.getInt("install_referrer_attempts", 0)
        set(v) { prefs.edit().putInt("install_referrer_attempts", v).apply() }
    override var installedAt: Long
        get() = prefs.getLong("installed_at", 0L)
        set(v) { prefs.edit().putLong("installed_at", v).apply() }
}
