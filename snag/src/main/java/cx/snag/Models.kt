package cx.snag

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class SnagLogLevel { DEBUG, INFO, WARNING, ERROR, NONE }

data class SnagOptions(
    /** API base URL. Local emulator development: `http://10.0.2.2:8010`. */
    val apiUrl: String = "https://api.snag.cx",
    /** Seconds between automatic event flushes. */
    val flushIntervalSeconds: Long = 15,
    /** Flush as soon as this many events are queued. */
    val flushAt: Int = 20,
    /** Disk queue cap; the oldest events are dropped beyond it. */
    val maxQueuedEvents: Int = 1000,
    val logLevel: SnagLogLevel = SnagLogLevel.WARNING,
    /**
     * Report Google Play purchases (subscriptions and one-time products) to Snag after each session start and
     * identify, so Snag can link them to this user. Needs Play Billing in your app; does nothing without it.
     */
    val observePurchases: Boolean = true,
    /**
     * Record an `app_opened` event at each session start (launch, or return after 30+ minutes), for retention,
     * funnels and churn risk. Screens, onboarding and paywalls are only recorded when you call their methods.
     */
    val autoCapture: Boolean = true,
    /**
     * Whether analytics and ads data is collected before the app has called [Snag.setAnalyticsEnabled]. Set false to
     * collect nothing until the user consents. Once `setAnalyticsEnabled` has been called, its value is remembered
     * and this is ignored.
     */
    val analyticsEnabled: Boolean = true,
)

/** How a paywall was closed (`paywall_closed` `outcome`). */
enum class SnagPaywallOutcome(val value: String) { PURCHASED("purchased"), DISMISSED("dismissed"), RESTORED("restored") }

/**
 * How exact an ad impression's revenue is ([Snag.trackAdRevenue]). [wireValue] is the `precision` sent to Snag.
 * Mirrors AdMob's `AdValue.PrecisionType`.
 */
enum class AdRevenuePrecision(val wireValue: String) {
    /** Estimated from aggregate data. */
    ESTIMATED("estimated"),
    /** The publisher's own value, e.g. a CPM floor set in mediation. */
    PUBLISHER_PROVIDED("publisher_provided"),
    /** The exact amount paid for this impression. */
    PRECISE("precise"),
    /** Not known. */
    UNKNOWN("unknown");

    companion object {
        /**
         * Maps AdMob's `AdValue.getPrecisionType()` (`AdValue.PrecisionType`: 0 unknown, 1 estimated, 2 publisher
         * provided, 3 precise). Other values map to [UNKNOWN].
         */
        @JvmStatic
        fun fromAdMob(precisionType: Int): AdRevenuePrecision = when (precisionType) {
            1 -> ESTIMATED
            2 -> PUBLISHER_PROVIDED
            3 -> PRECISE
            else -> UNKNOWN
        }
    }
}

/** Where a [Snag.setAttribution] payload comes from. [wireValue] is the `provider` sent to Snag. */
enum class SnagAttributionProvider(val wireValue: String) {
    /** AppsFlyer's `onConversionDataSuccess` conversion data. */
    APPSFLYER("appsflyer"),
    /** Adjust's `AdjustAttribution` (network, campaign, adgroup, …). */
    ADJUST("adjust"),
    /** Branch's session init params (`~channel`, `~campaign`, …). */
    BRANCH("branch"),
    /** Your own: `network` (required), `campaign_id`, `campaign_name`, `ad_group_id`, `ad_group_name`, `ad_id`, `ad_name`, `country`. */
    CUSTOM("custom");

    companion object {
        /** The provider for a wire value (`"appsflyer"`, `"adjust"`, `"branch"`, `"custom"`; case-insensitive), or null. */
        @JvmStatic
        fun fromWireValue(value: String): SnagAttributionProvider? = entries.firstOrNull { it.wireValue.equals(value.trim(), ignoreCase = true) }
    }
}

data class SnagTraits(
    val email: String? = null,
    val name: String? = null,
    val phone: String? = null,
    val avatarUrl: String? = null,
    /** Custom attributes. A null value deletes the attribute. */
    val attributes: Map<String, Any?>? = null,
) {
    val isEmpty: Boolean
        get() = email.isNullOrEmpty() && name.isNullOrEmpty() && phone.isNullOrEmpty() && avatarUrl.isNullOrEmpty() &&
            attributes.isNullOrEmpty()

    internal fun toJson(): JsonObject = buildJsonObject {
        email?.let { put("email", it) }
        name?.let { put("name", it) }
        phone?.let { put("phone", it) }
        avatarUrl?.let { put("avatar_url", it) }
        attributes?.let { put("attributes", jsonObjectOf(it)) }
    }
}

data class SnagUser(
    val id: String,
    val userId: String?,
    val anonymous: Boolean,
    val email: String?,
    val name: String?,
    val avatarUrl: String?,
    val attributes: JsonObject,
    /** Stable per-user UUID for `BillingFlowParams.Builder.setObfuscatedAccountId`; links store purchases to this user. */
    val appAccountToken: String? = null,
) {
    companion object {
        internal fun from(o: JsonObject): SnagUser {
            val userId = o.nonEmpty("user_id")
            return SnagUser(
                id = o.strOrEmpty("id"), userId = userId, anonymous = o.bool("anonymous") ?: (userId == null),
                email = o.nonEmpty("email"), name = o.nonEmpty("name"), avatarUrl = o.nonEmpty("avatar_url"),
                attributes = o.objAt("attributes") ?: JsonObject(emptyMap()),
                appAccountToken = o.nonEmpty("app_account_token"),
            )
        }
    }
}

/** Settings from the dashboard, delivered with each session. */
data class SnagRemoteSettings(
    val raw: JsonObject,
    val greeting: String?,
    val teamName: String?,
    val replyTime: String?,
    val requireEmailForAnonymous: Boolean,
    val primaryColor: String?,
    val appearance: String?,
) {
    companion object {
        val EMPTY = from(JsonObject(emptyMap()))
        internal fun from(o: JsonObject): SnagRemoteSettings {
            val theme = o.objAt("theme")
            return SnagRemoteSettings(
                raw = o, greeting = o.nonEmpty("greeting"), teamName = o.nonEmpty("team_name"),
                replyTime = o.nonEmpty("reply_time"),
                requireEmailForAnonymous = o.bool("require_email_for_anonymous") ?: false,
                primaryColor = theme?.nonEmpty("primary_color"), appearance = theme?.nonEmpty("appearance"),
            )
        }
    }
}

sealed class SnagError(message: String) : Exception(message) {
    class NotConfigured : SnagError("Snag isn't configured. Call Snag.configure(context, appKey) first.")
    class InvalidEventName(val name: String) : SnagError("Invalid event name '$name'")
    class Api(val status: Int, val code: String, override val message: String) : SnagError(message)
    class Network(message: String) : SnagError(message)
    class Decoding(message: String) : SnagError(message)
}

internal fun JsonObject.withoutNulls(): JsonObject = JsonObject(filterValues { it !is kotlinx.serialization.json.JsonNull })

internal fun jsonStr(s: String) = JsonPrimitive(s)
