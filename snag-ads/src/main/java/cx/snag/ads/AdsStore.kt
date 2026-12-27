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
}
