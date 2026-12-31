package cx.snag

import android.app.Activity
import android.content.Intent
import android.net.Uri
import cx.snag.internal.Identity
import cx.snag.internal.Log
import cx.snag.internal.SnagCore
import cx.snag.ui.ActivityTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.startCoroutine

// Referrals (backend docs/REFERRALS.md). Public models decode §7 JSON leniently: unknown fields are ignored and
// unknown enum values are kept as raw strings.

/** A reward as the program describes it (`invitee_reward` / `referrer_reward`). */
data class SnagReferralRewardSummary(
    /** `none`, `offer_code`, `offer` or `custom`. */
    val kind: String,
    /** E.g. "1 month free". Empty when the program has no reward for this side. */
    val label: String,
) {
    companion object {
        internal val NONE = SnagReferralRewardSummary("none", "")
        internal fun from(o: JsonObject?): SnagReferralRewardSummary =
            o?.let { SnagReferralRewardSummary(it.nonEmpty("kind") ?: "none", it.strOrEmpty("label")) } ?: NONE
    }
}

/** A reward this user earned, as an invitee or a referrer. */
data class SnagReferralReward(
    val id: String,
    /** `invitee` or `referrer`. */
    val role: String,
    /** `offer_code`, `offer` or `custom`. */
    val kind: String,
    val label: String,
    /** `waiting_for_code`, `ready`, `delivered` or `redeemed`. */
    val status: String,
    /** The store offer code (kind `offer_code`). */
    val code: String?,
    /** Google Play's redeem page with [code] filled in (kind `offer_code`). */
    val redeemUrl: String?,
    /** The Snag offer to redeem (kind `offer`). */
    val offerId: String?,
    /** The program's value for the app to grant (kind `custom`). */
    val value: String?,
    val createdAt: Instant,
) {
    /** Can be redeemed now (the sheet shows a Redeem button). */
    val isRedeemable: Boolean get() = status == "ready" || status == "delivered"

    companion object {
        internal fun from(o: JsonObject): SnagReferralReward? {
            val id = o.nonEmpty("id") ?: return null
            val p = o.objAt("payload") ?: JsonObject(emptyMap())
            return SnagReferralReward(
                id = id, role = o.strOrEmpty("role"), kind = o.strOrEmpty("kind"), label = o.strOrEmpty("label"),
                status = o.strOrEmpty("status"), code = p.nonEmpty("code"), redeemUrl = p.nonEmpty("redeem_url"),
                offerId = p.nonEmpty("offer_id"),
                // Custom values are passed as is; non-string JSON is handed over as its JSON text.
                value = p["value"]?.let { v -> (v as? JsonPrimitive)?.takeIf { it.isString }?.content ?: v.takeUnless { it is kotlinx.serialization.json.JsonNull }?.toString() },
                createdAt = o.instant("created_at") ?: Instant.EPOCH,
            )
        }
    }
}

/** This user's referral link, counts and rewards (`GET /v1/sdk/referrals`). */
data class SnagReferralInfo(
    /** False when the app has no referral program or it's switched off. */
    val enabled: Boolean,
    /** The user's invite code. Null when the program is off. */
    val code: String?,
    /** `https://snag.cx/r/{code}`. Null when the program is off. */
    val url: String?,
    /** The program's share message, with the link and code filled in. */
    val shareText: String,
    val inviteeReward: SnagReferralRewardSummary,
    val referrerReward: SnagReferralRewardSummary,
    /** Friends who used this user's code. */
    val invited: Int,
    /** Friends who went on to subscribe (the referrer's reward was earned). */
    val qualified: Int,
    /** The code this user was invited with, if any. */
    val referredBy: String?,
    val rewards: List<SnagReferralReward>,
) {
    companion object {
        internal fun from(o: JsonObject) = SnagReferralInfo(
            enabled = o.bool("enabled") ?: false, code = o.nonEmpty("code"), url = o.nonEmpty("url"),
            shareText = o.strOrEmpty("share_text"),
            inviteeReward = SnagReferralRewardSummary.from(o.objAt("invitee_reward")),
            referrerReward = SnagReferralRewardSummary.from(o.objAt("referrer_reward")),
            invited = o.int("invited") ?: 0, qualified = o.int("qualified") ?: 0, referredBy = o.nonEmpty("referred_by"),
            rewards = o.arrAt("rewards")?.mapNotNull { it.obj()?.let(SnagReferralReward::from) } ?: emptyList(),
        )
    }
}

/** The outcome of [SnagReferrals.claim]. */
data class SnagReferralClaimResult(
    /** `claimed`, `qualified` or `rejected`. */
    val status: String,
    /** When rejected: `program_off`, `unknown_code`, `self`, `already_referred` or `not_new`. */
    val rejectReason: String?,
    /** The invitee's reward, if the program gives one. Nothing is shown for it: call [SnagReferrals.redeem]. */
    val reward: SnagReferralReward?,
) {
    val isRejected: Boolean get() = status == "rejected"

    companion object {
        internal fun from(o: JsonObject) = SnagReferralClaimResult(
            status = o.nonEmpty("status") ?: "rejected", rejectReason = o.nonEmpty("reject_reason"),
            reward = o.objAt("reward")?.let(SnagReferralReward::from),
        )
    }
}

/** Where an invite code came from. */
enum class SnagReferralSource(val wireValue: String) {
    /** The user typed it. */
    MANUAL("manual"),
    /** A deep link carried it ([SnagReferrals.handle]). */
    LINK("link"),
    /** The Play Install Referrer carried it (claimed automatically on first launch). */
    INSTALL_REFERRER("install_referrer"),
}

/**
 * Referrals: the user's invite link, invite codes and rewards. Reached through [Snag.referrals].
 *
 * ```
 * Snag.referrals.presentSheet(activity)             // link, code, rewards and a "Have an invite code?" field
 * Snag.referrals.handle(intent.data)                // in your deep-link handler
 * Snag.referrals.onCustomReward = { reward -> grant(reward.value); true }
 * ```
 */
object SnagReferrals {
    /**
     * Grants a `custom` reward. Return true when it was granted (it's then reported as redeemed). Runs on the main thread.
     *
     * Snag reserves the reward on its servers before calling this, so it runs once per reward however often Redeem is
     * tapped and on however many devices. If your app is killed mid-grant the reward can be tried again a couple of
     * minutes later, so key what you grant on `reward.id`.
     */
    @JvmStatic var onCustomReward: ((SnagReferralReward) -> Boolean)? = null

    /**
     * [onCustomReward] for a grant that has to wait on something (your server, usually). Used instead of
     * [onCustomReward] when both are set. Called on the main thread.
     */
    @JvmStatic var onCustomRewardAsync: (suspend (SnagReferralReward) -> Boolean)? = null

    private fun core(): SnagCore = Snag.core ?: throw SnagError.NotConfigured()

    /** This user's link, counts and rewards. Creates the link on first call while the program is on. */
    suspend fun info(): SnagReferralInfo = core().referrals.info()

    /**
     * Claims an invite code for this user. The code is trimmed and uppercased. A result with a reward shows nothing
     * by itself: call [redeem] (or show the sheet).
     */
    suspend fun claim(code: String, source: SnagReferralSource = SnagReferralSource.MANUAL): SnagReferralClaimResult =
        core().referrals.claim(code, source)

    /**
     * Call from your deep-link / App Links handler. Returns true when [url] is a Snag referral link, and then claims
     * its code (`https://snag.cx/r/{code}`, any URL with `snag_ref={code}`, `snag://referrals?code={code}`) or opens
     * the referral sheet (`snag://referrals`). Claims run in the background; failures are logged, not thrown.
     */
    @JvmStatic
    fun handle(url: String): Boolean {
        val link = ReferralLinks.parse(url) ?: return false
        val c = Snag.core ?: run { Log.e { "Snag isn't configured; ignored referral link $url" }; return true }
        when (link) {
            ReferralLinks.Link.Sheet -> c.main { c.showReferrals() }
            is ReferralLinks.Link.Claim -> c.scope.launch { c.referrals.claimInBackground(link.code, SnagReferralSource.LINK) }
        }
        return true
    }

    /** [handle] for an intent's data. */
    @JvmStatic
    fun handle(uri: Uri): Boolean = uri.toString().let { handle(it) }

    /** Opens the system share sheet with the user's share text (or link). Logs and does nothing when the program is off. */
    @JvmStatic
    fun share(activity: Activity) {
        val c = Snag.core ?: return Log.e { "Snag isn't configured" }
        c.scope.launch {
            val info = try { c.referrals.info() } catch (e: CancellationException) { throw e } catch (e: Exception) {
                Log.w { "Couldn't load the referral link: ${e.message}" }; return@launch
            }
            val text = shareText(info) ?: return@launch Log.i { "Referrals are off for this app; nothing to share" }
            c.main { shareText(activity, text) }
        }
    }

    internal fun shareText(info: SnagReferralInfo): String? =
        if (!info.enabled) null else info.shareText.ifBlank { info.url ?: "" }.ifBlank { null }

    internal fun shareText(activity: Activity, text: String) {
        try {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
            activity.startActivity(Intent.createChooser(send, null))
        } catch (e: Exception) { Log.w { "Couldn't open the share sheet: ${e.message}" } }
    }

    /**
     * Gives the user [reward]: `offer_code` opens Google Play's redeem page with the code filled in; `offer` runs the
     * offer purchase (Play Billing or [Snag.purchaseHandler]); `custom` calls [onCustomReward]. Reports it as redeemed
     * when that worked and returns true. Rewards still waiting for a code do nothing (false).
     */
    suspend fun redeem(reward: SnagReferralReward, activity: Activity? = null): Boolean = core().referrals.redeem(reward, activity)

    /** Reports that [reward] was shown to the user (the sheet does this). Only `ready` rewards are reported. */
    @JvmStatic
    fun markShown(reward: SnagReferralReward) {
        val c = Snag.core ?: return
        if (reward.status != "ready") return
        c.scope.launch { c.referrals.mark(reward.id, "delivered") }
    }

    /** Shows the referral sheet ([cx.snag.ui.SnagReferralScreen]) in its own activity. */
    @JvmStatic @JvmOverloads
    fun presentSheet(activity: Activity? = null) = Snag.presentReferrals(activity)
}

/** Recognizes Snag referral links. Pure (java.net.URI), so it's testable on the JVM. */
internal object ReferralLinks {
    sealed class Link {
        data object Sheet : Link()
        data class Claim(val code: String) : Link()
    }

    private val SNAG_HOSTS = setOf("snag.cx", "www.snag.cx")

    /** `snag://referrals…`: routed to [SnagReferrals.handle] before `Snag.onDeepLink`. */
    fun isSnagReferralsUrl(url: String): Boolean {
        val u = url.trim()
        return u.regionMatches(0, "snag://referrals", 0, 16, ignoreCase = true) &&
            (u.length == 16 || u[16] in "/?#")
    }

    fun parse(url: String): Link? {
        val uri = try { URI(url.trim()) } catch (_: Exception) { return null }
        val scheme = uri.scheme?.lowercase() ?: return null
        val query = queryParams(uri.rawQuery)
        if (scheme == "snag") {
            // snag://referrals, snag://referrals/, snag://referrals?code=…
            val host = (uri.host ?: uri.rawSchemeSpecificPart?.removePrefix("//")?.substringBefore('?')?.substringBefore('/'))?.lowercase()
            if (host != "referrals") return null
            val code = normalize(query["code"] ?: query["snag_ref"] ?: "")
            return if (code.isEmpty()) Link.Sheet else Link.Claim(code)
        }
        // An invite link is a web link or the app's own deep link: never a file, content, intent or script URL.
        if (cx.snag.internal.NotificationLinks.check(url) != cx.snag.internal.NotificationLinks.Kind.OPEN) return null
        query["snag_ref"]?.let { normalize(it) }?.takeIf { it.isNotEmpty() }?.let { return Link.Claim(it) }
        if ((scheme == "https" || scheme == "http") && uri.host?.lowercase() in SNAG_HOSTS) {
            val parts = (uri.path ?: "").split('/').filter { it.isNotEmpty() }
            if (parts.size == 2 && parts[0] == "r") normalize(parts[1]).takeIf { it.isNotEmpty() }?.let { return Link.Claim(it) }
        }
        return null
    }

    /** Trimmed and uppercased (the server also drops anything that isn't a letter or digit). */
    /** Codes are uppercase letters and digits (as on the server: spaces and dashes are dropped, 16 characters at most). */
    fun normalize(code: String): String =
        code.trim().uppercase(java.util.Locale.ROOT).filter { it in 'A'..'Z' || it in '0'..'9' }.take(16)

    /**
     * The `snag_ref` code in a Play Install Referrer string (URL-encoded query params, e.g.
     * `utm_source=google-play&snag_ref=ABCD2345`). Also accepts a string that is itself URL-encoded once
     * (`snag_ref%3DABCD2345`). Null when there's none.
     */
    fun installReferrerCode(referrer: String?): String? {
        if (referrer.isNullOrBlank()) return null
        fun find(s: String) = queryParams(s)["snag_ref"]?.let { normalize(it) }?.takeIf { it.isNotEmpty() }
        return find(referrer) ?: decode(referrer)?.takeIf { it != referrer }?.let(::find)
    }

    /** `a=1&b=2` → map (URL-decoded; first value wins). */
    fun queryParams(raw: String?): Map<String, String> {
        if (raw.isNullOrEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in raw.split('&')) {
            if (pair.isEmpty()) continue
            val k = decode(pair.substringBefore('=')) ?: continue
            val v = if ('=' in pair) decode(pair.substringAfter('=')) ?: continue else ""
            out.putIfAbsent(k, v)
        }
        return out
    }

    private fun decode(s: String): String? = try { URLDecoder.decode(s, "UTF-8") } catch (_: Exception) { null }
}

/** Reads the Play Install Referrer string. The Android layer installs one when the library is in the app. */
internal fun interface InstallReferrerReader {
    suspend fun read(): InstallReferrerRead
}

internal sealed class InstallReferrerRead {
    /** Read (the string may be empty). */
    data class Value(val referrer: String?) : InstallReferrerRead()
    /** Not supported on this device (no Play Store, …): won't change, don't ask again. */
    data object Unsupported : InstallReferrerRead()
    /** The Play service didn't answer (busy, disconnected, timed out): try again on a later launch. */
    data object Unavailable : InstallReferrerRead()
}

/** The SDK side of §7: info, claim, reward reports, redemption and the one-time Install Referrer claim. */
internal class ReferralManager(private val core: SnagCore, private val identity: Identity) {
    /** Set by the Android layer when `com.android.installreferrer` is on the classpath. */
    @Volatile var installReferrer: InstallReferrerReader? = null
    private val installReferrerRunning = AtomicBoolean(false)

    companion object {
        const val INSTALL_REFERRER_DONE = "done"
        /** Transient failures (Play didn't answer, network) are retried on this many session starts. */
        const val INSTALL_REFERRER_ATTEMPTS = 3
        private const val INSTALL_REFERRER_TIMEOUT_MS = 15_000L

        fun claimBody(code: String, source: SnagReferralSource): JsonObject =
            buildJsonObject { put("code", ReferralLinks.normalize(code)); put("source", source.wireValue) }
    }

    suspend fun info(): SnagReferralInfo =
        SnagReferralInfo.from(core.api.request("GET", "sdk/referrals")?.obj() ?: throw SnagError.Decoding("Empty referral info"))

    suspend fun claim(code: String, source: SnagReferralSource): SnagReferralClaimResult {
        val normalized = ReferralLinks.normalize(code)
        if (normalized.isEmpty()) throw SnagError.Api(400, "invalid_code", "Enter an invite code")
        val res = core.api.request("POST", "sdk/referrals/claim", claimBody(normalized, source))?.obj()
            ?: throw SnagError.Decoding("Empty claim response")
        return SnagReferralClaimResult.from(res).also { r ->
            if (r.isRejected) Log.i { "Invite code $normalized was not applied (${r.rejectReason})" }
            else Log.d { "Invite code $normalized applied (${source.wireValue})" }
        }
    }

    /** For links: never throws. */
    suspend fun claimInBackground(code: String, source: SnagReferralSource) {
        try { claim(code, source) } catch (e: CancellationException) { throw e } catch (e: Exception) {
            Log.w { "Couldn't apply invite code $code: ${e.message}" }
        }
    }

    /** POST …/delivered or …/redeemed. Failures are logged. */
    suspend fun mark(rewardId: String, status: String) {
        try {
            core.api.request("POST", "sdk/referrals/rewards/${rewardId.pathSegment()}/$status")
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            Log.w { "Couldn't report referral reward $rewardId as $status: ${e.message}" }
        }
    }

    suspend fun redeem(reward: SnagReferralReward, activity: Activity?): Boolean {
        if (!reward.isRedeemable) {
            Log.i { "Referral reward ${reward.id} is ${reward.status}; nothing to redeem" }
            return false
        }
        val done = when (reward.kind) {
            "offer_code" -> {
                // The redeem page is a web page: anything else in redeem_url is ignored in favour of Play's own.
                val url = reward.redeemUrl?.takeIf { it.trim().startsWith("https://", ignoreCase = true) } ?: reward.code?.let { "https://play.google.com/redeem?code=${URLEncoder.encode(it, "UTF-8")}" }
                    ?: run { Log.w { "Referral reward ${reward.id} has no code yet" }; return false }
                onMain { if (activity != null) ActivityTracker.openUrl(activity, url) else core.openUrl(url) }
                true
            }
            "offer" -> {
                val id = reward.offerId ?: run { Log.w { "Referral reward ${reward.id} has no offer" }; return false }
                Snag.redeem(activity, core.offer(id))
            }
            "custom" -> {
                val waiting = SnagReferrals.onCustomRewardAsync
                val handler = SnagReferrals.onCustomReward
                if (waiting == null && handler == null) { Log.w { "A custom referral reward needs Snag.referrals.onCustomReward" }; return false }
                // Reserved on the server first: a second tap, call or device gets "not yours" and grants nothing.
                val claim = core.api.request("POST", "sdk/referrals/rewards/${reward.id.pathSegment()}/claim") as? JsonObject
                if (claim?.bool("claimed") != true) {
                    Log.i { "Referral reward ${reward.id} is ${if (claim?.str("status") == "redeemed") "already redeemed" else "being granted elsewhere"}; nothing to redeem" }
                    return false
                }
                val granted = try {
                    if (waiting != null) onMainSuspending { waiting(reward) } else onMain { handler!!(reward) }
                } catch (e: Throwable) {
                    mark(reward.id, "release")
                    throw e
                }
                if (!granted) mark(reward.id, "release")
                granted
            }
            else -> false
        }
        if (done && reward.status != "redeemed") mark(reward.id, "redeemed")
        return done
    }

    /** Starts [block] on the main thread and waits for it to finish. */
    private suspend fun <T> onMainSuspending(block: suspend () -> T): T = suspendCancellableCoroutine { c ->
        core.main { block.startCoroutine(Continuation(EmptyCoroutineContext) { c.resumeWith(it) }) }
    }

    private suspend fun <T> onMain(block: () -> T): T = suspendCancellableCoroutine { c ->
        core.main { try { c.resume(block()) } catch (e: Throwable) { c.resumeWith(Result.failure(e)) } }
    }

    /**
     * Once per install, after a session opens: reads the Play Install Referrer and claims its `snag_ref` code.
     * Skipped silently when the library isn't in the app. Transient failures are retried on the next few session
     * starts; then it's marked done for good.
     */
    suspend fun claimInstallReferrerOnce() {
        if (identity.installReferrer == INSTALL_REFERRER_DONE || core.api.dormant) return
        if (!installReferrerRunning.compareAndSet(false, true)) return
        try {
            val reader = installReferrer ?: return finishInstallReferrer("the Install Referrer library isn't in this app")
            val read = try {
                withTimeoutOrNull(INSTALL_REFERRER_TIMEOUT_MS) { reader.read() } ?: InstallReferrerRead.Unavailable
            } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                Log.d { "Install Referrer failed: ${e.javaClass.simpleName}: ${e.message}" }
                InstallReferrerRead.Unavailable
            }
            when (read) {
                InstallReferrerRead.Unsupported -> finishInstallReferrer("not supported on this device")
                InstallReferrerRead.Unavailable -> retryInstallReferrerLater()
                is InstallReferrerRead.Value -> {
                    val code = ReferralLinks.installReferrerCode(read.referrer)
                        ?: return finishInstallReferrer("no invite code in it")
                    try {
                        claim(code, SnagReferralSource.INSTALL_REFERRER)
                        finishInstallReferrer("claimed $code")
                    } catch (e: CancellationException) { throw e } catch (e: SnagError.Api) {
                        if (e.status in 400..499 && e.status != 408 && e.status != 429) finishInstallReferrer("rejected (${e.code})")
                        else retryInstallReferrerLater()
                    } catch (e: Exception) {
                        retryInstallReferrerLater()
                    }
                }
            }
        } finally {
            installReferrerRunning.set(false)
        }
    }

    private fun finishInstallReferrer(why: String) {
        identity.installReferrer = INSTALL_REFERRER_DONE
        Log.d { "Install Referrer checked: $why" }
    }

    private fun retryInstallReferrerLater() {
        val attempts = (identity.installReferrer?.toIntOrNull() ?: 0) + 1
        if (attempts >= INSTALL_REFERRER_ATTEMPTS) finishInstallReferrer("gave up after $attempts attempts")
        else { identity.installReferrer = attempts.toString(); Log.d { "Install Referrer unavailable; will retry on the next launch" } }
    }
}
