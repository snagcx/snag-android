package cx.snag

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import cx.snag.internal.DeviceInfo
import cx.snag.internal.FlagStore
import cx.snag.internal.KeystoreSecretStore
import cx.snag.internal.Log
import cx.snag.internal.PrefsStore
import cx.snag.internal.SnagCore
import cx.snag.ui.ActivityTracker
import cx.snag.ui.OverlayPresenter
import cx.snag.ui.SnagActivity
import cx.snag.ui.SnagNotifications
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File
import java.math.BigDecimal
import java.util.concurrent.CopyOnWriteArrayList

/**
 * In-app support and engagement for Android subscription apps.
 *
 * ```
 * Snag.configure(this, "pk_live_…")
 * Snag.identify(user.id, userHash = user.snagHash, traits = SnagTraits(email = user.email))
 * Snag.track("session_completed", mapOf("minutes" to 10))
 * Snag.presentMessenger(activity)
 * ```
 */
@SuppressLint("StaticFieldLeak")
object Snag {
    const val SDK_VERSION: String = BuildConfig.SDK_VERSION

    @Volatile internal var core: SnagCore? = null
    private var app: Context? = null
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var lifecycleObserver: DefaultLifecycleObserver? = null

    val isConfigured: Boolean get() = core != null

    /** Call once from Application.onCreate with your public SDK key (Settings → SDK keys). */
    @JvmStatic @JvmOverloads
    fun configure(context: Context, appKey: String, options: SnagOptions = SnagOptions()) {
        if (!appKey.startsWith("pk_")) {
            Log.e { "Snag.configure needs a public key (pk_…). Never ship a secret key (sk_…) in an app." }
            return
        }
        Log.level = options.logLevel
        val ctx = context.applicationContext
        app = ctx
        core?.shutdown()
        val c = SnagCore(appKey, options, PrefsStore(ctx), KeystoreSecretStore(ctx), File(ctx.filesDir, "snag"),
            { deviceId -> DeviceInfo.collect(ctx, deviceId) }, { r -> if (Looper.myLooper() == Looper.getMainLooper()) r.run() else mainHandler.post(r) },
            appVersion = DeviceInfo.appVersionName(ctx), appUpdatedSinceInstall = DeviceInfo.updatedSinceInstall(ctx))
        c.openUrl = { url -> ActivityTracker.openUrl(ctx, url) }
        c.openNotificationUrl = { url -> ActivityTracker.openUrl(ctx, url, exportedOnly = true) }
        c.showMessenger = { id, startNew -> presentMessenger(null, id, startNew) }
        c.showReferrals = { presentReferrals(null) }
        if (PlayInstallReferrer.available) c.referrals.installReferrer = PlayInstallReferrer(ctx)
        c.inApp.presenter = OverlayPresenter
        if (PlayBilling.available) c.purchases.source = PlayPurchaseSource(ctx)
        core = c
        // A message that arrived with no screen to show it on is shown on the next one.
        ActivityTracker.onResumed = { core?.inApp?.showNext() }
        (ctx as? Application)?.let { ActivityTracker.install(it) }
        (context as? Activity)?.let { ActivityTracker.seed(it) }
        // On screen when configured from an activity (always the case for React Native and Flutter) or once any
        // activity has started. Otherwise the first screen opens the session (SnagCore.start).
        val onScreen = context is Activity || ActivityTracker.current != null ||
            runCatching { ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) }.getOrDefault(false)
        c.start(foreground = onScreen)
        releaseHeldAttribution(c)
        mainHandler.post {
            lifecycleObserver?.let { ProcessLifecycleOwner.get().lifecycle.removeObserver(it) }
            val obs = object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) { core?.onForeground() }
                override fun onStop(owner: LifecycleOwner) { core?.onBackground() }
            }
            lifecycleObserver = obs
            ProcessLifecycleOwner.get().lifecycle.addObserver(obs)
        }
    }

    private fun <T> notConfigured(callback: ((Result<T>) -> Unit)?) {
        Log.e { "Snag isn't configured" }
        callback?.invoke(Result.failure(SnagError.NotConfigured()))
    }

    private fun <T> run(callback: ((Result<T>) -> Unit)?, block: suspend SnagCore.() -> T) {
        val c = core ?: run { Log.e { "Snag isn't configured" }; callback?.invoke(Result.failure(SnagError.NotConfigured())); return }
        c.scope.launch {
            val r = runCatching { c.block() }
            r.exceptionOrNull()?.let { Log.w { it.message ?: "Snag call failed" } }
            callback?.let { cb -> c.main { cb(r) } }
        }
    }

    // --- identity ---------------------------------------------------------------------------------------------

    /** Link this device to your user. `userHash` = HMAC-SHA256(identity secret, userId), computed on your server. */
    @JvmStatic @JvmOverloads
    fun identify(userId: String, userHash: String? = null, traits: SnagTraits? = null, completion: ((Result<SnagUser>) -> Unit)? = null) {
        val c = core ?: return notConfigured(completion)
        c.identify(userId, userHash, traits, completion)
    }

    @JvmStatic @JvmOverloads
    fun setTraits(traits: SnagTraits, completion: ((Result<SnagUser>) -> Unit)? = null) {
        val c = core ?: return notConfigured(completion)
        c.setTraits(traits, completion)
    }

    @JvmStatic @JvmOverloads
    fun setAttributes(attributes: Map<String, Any?>, completion: ((Result<SnagUser>) -> Unit)? = null) =
        setTraits(SnagTraits(attributes = attributes), completion)

    /**
     * Sign out: unregisters push for this user and starts a fresh anonymous session. The local identity changes at
     * once, even offline: [currentUser], the unread count and flags reset, and events tracked after this call belong
     * to the new anonymous user. Events the old user queued are still sent as them.
     */
    @JvmStatic @JvmOverloads
    fun logout(completion: ((Result<Unit>) -> Unit)? = null) {
        val c = core ?: return notConfigured(completion)
        c.logout(completion)
    }

    /** Erase this user's data in Snag (GDPR), then start a fresh anonymous session. */
    @JvmStatic @JvmOverloads
    fun deleteUser(completion: ((Result<Unit>) -> Unit)? = null) {
        val c = core ?: return notConfigured(completion)
        c.deleteUser(completion)
    }

    val currentUser: SnagUser? get() = core?.session?.user

    /**
     * Stable per-user id for Google Play: pass it to `BillingFlowParams.Builder.setObfuscatedAccountId(...)` so Snag
     * links the purchase to this user. Null until a session has been opened.
     */
    @JvmStatic val appAccountToken: String? get() = core?.session?.user?.appAccountToken
    @JvmStatic var onUserChange: ((SnagUser) -> Unit)? = null

    // --- consent ----------------------------------------------------------------------------------------------

    /**
     * Turns analytics and ads data on or off for this user, for your consent screen. The choice is remembered across
     * launches (per install; logout doesn't reset it).
     *
     * Off stops events (`track`, screens, onboarding, paywalls, levels, `app_opened`), ad revenue, attribution
     * (`setAttribution`) and the `snag-ads` ad context, and deletes events that were still waiting to be sent.
     * Support chat, the help center, in-app messages, offers, the cancel flow, referrals, feature flags, push and
     * purchase status keep working, so a session is still opened. It doesn't delete what Snag already has: use
     * [deleteUser] for that.
     *
     * To collect nothing until the user agrees, configure with `SnagOptions(analyticsEnabled = false)` and call
     * `setAnalyticsEnabled(true)` when they do.
     */
    @JvmStatic
    fun setAnalyticsEnabled(enabled: Boolean) {
        core?.setAnalyticsEnabled(enabled) ?: Log.e { "Snag isn't configured; setAnalyticsEnabled ignored" }
    }

    /** Whether analytics and ads data is being collected. False before `configure`. */
    @JvmStatic val isAnalyticsEnabled: Boolean get() = core?.analyticsOn ?: false

    // --- events -----------------------------------------------------------------------------------------------

    @JvmStatic @JvmOverloads
    fun track(name: String, properties: Map<String, Any?> = emptyMap()) {
        core?.track(name, properties) ?: Log.e { "Snag isn't configured; dropped event $name" }
    }

    @JvmStatic @JvmOverloads
    fun flush(completion: ((Result<Boolean>) -> Unit)? = null) = run(completion) { queue.flush(force = true) }

    // --- attribution ------------------------------------------------------------------------------------------

    /** Payloads passed to [setAttribution] before [configure], by provider (latest wins). */
    private val heldAttribution = LinkedHashMap<SnagAttributionProvider, Map<*, *>>()

    /**
     * Tells Snag which ad network brought this user, as decided by your attribution provider: pass AppsFlyer's
     * `onConversionDataSuccess` map, Adjust's attribution fields, Branch's session params, or your own
     * ([SnagAttributionProvider.CUSTOM]: `network`, `campaign_id`, `campaign_name`, …). The dashboard's channel report
     * uses it.
     *
     * Safe to call on every launch (AppsFlyer and Adjust call back each time): each distinct payload is sent once per
     * install. Sending happens in the background once there's a session; network and server errors are retried on a
     * later session start. Values that aren't JSON (dates, objects) are sent as strings; a payload over 16 KB encoded
     * is dropped with a warning. Never throws. May be called before [configure]: it's sent once the SDK starts.
     */
    @JvmStatic
    fun setAttribution(data: Map<String, Any?>, provider: SnagAttributionProvider) {
        try {
            val c = core
            if (c != null) { c.setAttribution(provider, data); return }
            synchronized(heldAttribution) { heldAttribution[provider] = LinkedHashMap(data) }
            Log.i { "Snag isn't configured yet; the ${provider.wireValue} attribution will be sent once it is" }
        } catch (e: Throwable) {
            Log.w { "Snag.setAttribution failed (ignored): ${e.javaClass.simpleName}: ${e.message}" }
        }
    }

    internal fun releaseHeldAttribution(c: SnagCore) {
        val held = synchronized(heldAttribution) { heldAttribution.toMap().also { heldAttribution.clear() } }
        held.forEach { (provider, data) -> c.setAttribution(provider, data) }
    }

    // --- product analytics ------------------------------------------------------------------------------------
    // Screens, onboarding and paywalls (event names and properties: backend docs/PRODUCT_ANALYTICS.md). Each call is
    // a track() with a fixed name, so these events also work in segments and workflow triggers.

    /** Records a screen view (`screen_viewed`). */
    @JvmStatic @JvmOverloads
    fun screen(name: String, properties: Map<String, Any?> = emptyMap()) {
        core?.screen(name, properties) ?: Log.e { "Snag isn't configured; dropped screen $name" }
    }

    /** Records reaching an onboarding step (`onboarding_step`). `index` orders the steps in reports (1 = first). */
    @JvmStatic
    fun onboardingStep(step: String, index: Int) {
        core?.onboardingStep(step, index) ?: Log.e { "Snag isn't configured; dropped onboarding step $step" }
    }

    /** Records finishing onboarding (`onboarding_completed`). The funnel's "onboarding done" step. */
    @JvmStatic
    fun onboardingCompleted() {
        core?.onboardingCompleted() ?: Log.e { "Snag isn't configured; dropped onboarding_completed" }
    }

    /** Records a paywall being shown (`paywall_viewed`). `paywall` names the design, `placement` where it was shown. */
    @JvmStatic @JvmOverloads
    fun paywallViewed(paywall: String, placement: String? = null) {
        core?.paywallViewed(paywall, placement) ?: Log.e { "Snag isn't configured; dropped paywall_viewed" }
    }

    /** Records a paywall closing (`paywall_closed`), with the seconds since [paywallViewed] for the same paywall. */
    @JvmStatic @JvmOverloads
    fun paywallClosed(paywall: String, outcome: SnagPaywallOutcome, productId: String? = null, placement: String? = null) {
        core?.paywallClosed(paywall, outcome, productId, placement) ?: Log.e { "Snag isn't configured; dropped paywall_closed" }
    }

    /** Records a successful "Restore purchases" (`purchase_restored`). Purchases themselves come from Google Play. */
    @JvmStatic @JvmOverloads
    fun purchaseRestored(productId: String? = null) {
        core?.purchaseRestored(productId) ?: Log.e { "Snag isn't configured; dropped purchase_restored" }
    }

    // --- games ------------------------------------------------------------------------------------------------
    // Levels and the tutorial (event names and properties: backend docs/GAME_REPORTS.md). Snag counts the attempts
    // and measures the time, so a game only says what happened: `attempt` goes up each time the same level is
    // started and survives a relaunch; each start gets at most one ending; `duration_s` leaves out the background
    // and time between levelPaused() and levelResumed(). Going to the background isn't a quit: if the app is killed
    // mid-level, `level_quit` is sent on the next launch.

    /** Records starting a level (`level_started`). Call it again for each retry. Levels are numbered from 1. */
    @JvmStatic
    fun levelStarted(level: Int) {
        core?.levels?.start(level) ?: Log.e { "Snag isn't configured; dropped level_started" }
    }

    /** Records finishing the level (`level_completed`). Ignored, with a warning, unless that level was started. */
    @JvmStatic @JvmOverloads
    fun levelCompleted(level: Int, score: Int? = null) {
        core?.levels?.end(level, "level_completed", score?.let { mapOf("score" to it) } ?: emptyMap())
            ?: Log.e { "Snag isn't configured; dropped level_completed" }
    }

    /** Records losing the level (`level_failed`). `reason` is a short name such as `time_up`. */
    @JvmStatic @JvmOverloads
    fun levelFailed(level: Int, reason: String? = null) {
        core?.levels?.end(level, "level_failed", reason?.takeIf { it.isNotEmpty() }?.let { mapOf("reason" to it.take(100)) } ?: emptyMap())
            ?: Log.e { "Snag isn't configured; dropped level_failed" }
    }

    /** Records leaving the level before it ended (`level_quit`), for example from a pause menu. */
    @JvmStatic
    fun levelQuit(level: Int) {
        core?.levels?.end(level, "level_quit") ?: Log.e { "Snag isn't configured; dropped level_quit" }
    }

    /** Stops the level's clock (a pause menu, an ad). Backgrounding the app does this on its own. */
    @JvmStatic
    fun levelPaused() { core?.levels?.pause(cx.snag.internal.LevelTracker.Pause.GAME) }

    /** Starts the level's clock again. */
    @JvmStatic
    fun levelResumed() { core?.levels?.resume(cx.snag.internal.LevelTracker.Pause.GAME) }

    /** Records finishing the tutorial (`tutorial_completed`), with how long it took if you measured it. */
    @JvmStatic @JvmOverloads
    fun tutorialCompleted(seconds: Double? = null) {
        core?.tutorialCompleted(seconds) ?: Log.e { "Snag isn't configured; dropped tutorial_completed" }
    }

    // --- ad revenue -------------------------------------------------------------------------------------------

    /**
     * Records what one ad impression earned (reserved event `snag_ad_revenue`), so the dashboard shows ad revenue
     * next to subscriptions and in-app purchases. Call it from your ad SDK's paid event; for AdMob's `AdValue` use the
     * `valueMicros` overload. `value` is in major units of [currency] (e.g. `0.000123` USD); Snag converts to USD.
     * `format` is `rewarded`, `interstitial`, `banner`, `app_open`, `native`, `rewarded_interstitial` or your own.
     * Ignored, with a warning, unless value > 0 and [currency] is set.
     */
    @JvmStatic @JvmOverloads
    fun trackAdRevenue(
        value: BigDecimal,
        currency: String,
        precision: AdRevenuePrecision = AdRevenuePrecision.UNKNOWN,
        network: String = "admob",
        format: String,
        adUnitId: String? = null,
        placement: String? = null,
    ) {
        core?.trackAdRevenue(value, currency, precision, network, format, adUnitId, placement)
            ?: Log.e { "Snag isn't configured; dropped ad revenue" }
    }

    /**
     * [trackAdRevenue] from AdMob's raw `AdValue` fields, without depending on Google Mobile Ads:
     *
     * ```
     * rewardedAd.onPaidEventListener = OnPaidEventListener { adValue ->
     *     Snag.trackAdRevenue(adValue.valueMicros, adValue.currencyCode, adValue.precisionType,
     *         format = "rewarded", adUnitId = rewardedAd.adUnitId)
     * }
     * ```
     *
     * [valueMicros] is converted exactly (1234 micros = `0.001234`); [precisionType] is `AdValue.PrecisionType`.
     */
    @JvmStatic @JvmOverloads
    fun trackAdRevenue(
        valueMicros: Long,
        currency: String,
        precisionType: Int,
        format: String,
        adUnitId: String? = null,
        placement: String? = null,
        network: String = "admob",
    ) = trackAdRevenue(BigDecimal.valueOf(valueMicros).movePointLeft(6), currency, AdRevenuePrecision.fromAdMob(precisionType),
        network, format, adUnitId, placement)

    // --- feature flags and remote config ----------------------------------------------------------------------
    // Values come from the last `GET /v1/sdk/flags` response, cached on the device (backend docs/FEATURE_FLAGS.md).
    // Reads never block or throw: before the first fetch ever completes, for unknown keys, or when the cached value's
    // JSON type doesn't match the default's, they return the default. The first read of each key per session records
    // `snag_flag_exposed` so experiments can group by variant.

    /** A feature flag (a `bool` flag): the cached value, or [default]. */
    @JvmStatic @JvmOverloads
    fun flag(key: String, default: Boolean = false): Boolean = readFlag(key, default) { FlagStore.boolOf(it) }

    /** A `string` remote config value, or [default]. */
    @JvmStatic
    fun config(key: String, default: String): String = readFlag(key, default) { FlagStore.stringOf(it) }

    /** A `number` remote config value that is integral and fits in an Int, or [default]. */
    @JvmStatic
    fun config(key: String, default: Int): Int = readFlag(key, default) { FlagStore.intOf(it) }

    /** A `number` remote config value that is integral and fits in a Long, or [default]. */
    @JvmStatic
    fun config(key: String, default: Long): Long = readFlag(key, default) { FlagStore.longOf(it) }

    /** A `number` remote config value (any number), or [default]. */
    @JvmStatic
    fun config(key: String, default: Double): Double = readFlag(key, default) { FlagStore.doubleOf(it) }

    /** A `bool` value read as config (same as [flag]), or [default]. */
    @JvmStatic
    fun config(key: String, default: Boolean): Boolean = readFlag(key, default) { FlagStore.boolOf(it) }

    /** A `json` remote config value: a new `JSONObject` or `JSONArray` on each call, or null. */
    @JvmStatic
    fun configJson(key: String): Any? = readFlag(key, null) { FlagStore.jsonOf(it) }

    /** The variant served for [key] (`on`, `off`, `v2`, `override`, `default`, …), or null when it isn't cached. */
    @JvmStatic
    fun flagVariant(key: String): String? = try { core?.flags?.read(key) { it.variant } } catch (e: Throwable) {
        Log.w { "Snag.flagVariant failed (ignored): ${e.javaClass.simpleName}" }; null
    }

    /**
     * Every cached value by key: String, Boolean, Int/Long/Double, `JSONObject`/`JSONArray` or null. Doesn't record
     * exposures. Empty before the first fetch.
     */
    @JvmStatic
    fun flags(): Map<String, Any?> = try { core?.flags?.all() ?: emptyMap() } catch (e: Throwable) {
        Log.w { "Snag.flags failed (ignored): ${e.javaClass.simpleName}" }; emptyMap()
    }

    /**
     * Fetch the flags now (Snag also fetches at session start, after identify/logout, and on foreground once the
     * server's `check_again_in` has passed). Completion gets the values after the fetch, or the error (cache kept).
     */
    @JvmStatic @JvmOverloads
    fun refreshFlags(completion: ((Result<Map<String, Any?>>) -> Unit)? = null) = run(completion) { flags.refresh() }

    /**
     * Called on the main thread with every value (as [flags]) when a fetch brings different values. Not called for
     * the values loaded from the device at launch. Close the returned handle to stop listening.
     */
    @JvmStatic
    fun addFlagsListener(listener: (Map<String, Any?>) -> Unit): Closeable {
        val entry = FlagsListener(listener)
        flagsListeners += entry
        return Closeable { flagsListeners.remove(entry) }
    }

    private class FlagsListener(val block: (Map<String, Any?>) -> Unit)
    private val flagsListeners = CopyOnWriteArrayList<FlagsListener>()

    internal fun notifyFlagsChanged(values: Map<String, Any?>) {
        flagsListeners.forEach { l ->
            try { l.block(values) } catch (e: Throwable) { Log.e { "A Snag flags listener threw (ignored): ${e.javaClass.simpleName}: ${e.message}" } }
        }
    }

    private inline fun <T> readFlag(key: String, default: T, crossinline convert: (JSONValue) -> T?): T = try {
        core?.flags?.read(key) { convert(it.value) } ?: default
    } catch (e: Throwable) {
        Log.w { "Snag couldn't read flag $key (ignored): ${e.javaClass.simpleName}" }; default
    }

    // --- push -------------------------------------------------------------------------------------------------

    /** Pass the FCM registration token (FirebaseMessagingService.onNewToken, and once at startup). */
    @JvmStatic
    fun setPushToken(token: String) { core?.setPushToken(token) ?: Log.e { "Snag isn't configured" } }

    @JvmStatic fun isSnagNotification(data: Map<String, String>): Boolean = data.containsKey("snag")

    /**
     * Call from FirebaseMessagingService.onMessageReceived. Shows the notification while the app is open (the system
     * shows it in the background). Returns false for notifications that aren't Snag's.
     */
    @JvmStatic @JvmOverloads
    fun handleRemoteMessage(context: Context, data: Map<String, String>, title: String?, body: String?, imageUrl: String? = null): Boolean {
        val raw = data["snag"] ?: return false
        // A reply to the conversation that is on screen right now appears in the thread; no banner on top of it.
        val n = SnagNotifications.parse(raw)
        if (n != null && core?.showsInOpenConversation(n) == true) return true
        SnagNotifications.show(context, raw, title, body, imageUrl)
        return true
    }

    /** Call when a notification is tapped (with the launch intent). Returns true if it was Snag's. */
    @JvmStatic
    fun handleNotificationIntent(intent: Intent?): Boolean {
        val raw = intent?.getStringExtra("snag") ?: return false
        val proof = intent.getStringExtra(SnagNotifications.PROOF_EXTRA)
        val signature = intent.getStringExtra(SnagNotifications.SIGNATURE_EXTRA)
        intent.removeExtra("snag")
        intent.removeExtra(SnagNotifications.PROOF_EXTRA)
        intent.removeExtra(SnagNotifications.SIGNATURE_EXTRA)
        val n = SnagNotifications.parse(raw) ?: return false
        // Any app can send the bare extra. A notification this install posted carries its own proof, and a push the
        // system showed carries Snag's signature.
        core?.let { it.handleNotification(n, trusted = it.isOwnTap(raw, proof) || it.isServerSigned(raw, signature)) }
        return true
    }

    /** Report an opened notification and route it (messenger for replies, deep link, or onNotificationOpened). */
    @JvmStatic
    fun handleNotification(data: Map<String, String>): Boolean {
        val raw = data["snag"] ?: return false
        val n = SnagNotifications.parse(raw) ?: return false
        core?.let { it.handleNotification(n, trusted = it.isServerSigned(raw, data[SnagNotifications.SIGNATURE_EXTRA])) }
        return true
    }

    @JvmStatic var onNotificationOpened: ((SnagNotification) -> Unit)? = null
    @JvmStatic var opensMessengerForReplies: Boolean = true

    // --- messenger --------------------------------------------------------------------------------------------

    val unreadCount: Int get() = core?.unread ?: 0
    @JvmStatic var onUnreadCountChange: ((Int) -> Unit)? = null
    @JvmStatic var theme: SnagTheme = SnagTheme()

    @JvmStatic @JvmOverloads
    fun presentMessenger(context: Context? = null, conversationId: String? = null, startNewConversation: Boolean = false) {
        // One messenger at a time: when it is already open, go to the conversation inside it.
        val open = SnagActivity.openMessenger
        val base = context ?: ActivityTracker.current
        if (open != null && (open.isInFront || base === open)) { open.show(conversationId, startNewConversation); return }
        // Open but under other screens, where Android can't be asked to bring this one forward: it is closed and a
        // new one opens on top, so there is still only one.
        open?.let { it.runOnUiThread { it.finish() } }
        launch(context, SnagActivity.messenger(conversationId, startNewConversation))
    }

    @JvmStatic @JvmOverloads
    fun presentHelpCenter(context: Context? = null) = launch(context, SnagActivity.help())

    @JvmStatic @JvmOverloads
    fun presentArticle(id: String, context: Context? = null) = launch(context, SnagActivity.article(id))

    /** [single]: asked for twice in a row (a double tap), the screen opens once. */
    private fun launch(context: Context?, route: Intent.() -> Unit, single: Boolean = true) {
        val base = context ?: ActivityTracker.current ?: app ?: return Log.e { "Snag isn't configured" }
        val i = Intent(base, SnagActivity::class.java).apply(route)
        if (single) i.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (base !is Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        base.startActivity(i)
    }

    /**
     * Shows the Feedback screen, where the user can suggest a feature (others vote on it) or report a problem
     * (private: your team answers in the messenger). It lists the ideas to vote on and the issues you already know
     * about. Turn feedback on per app in the dashboard: while it is off this logs and shows nothing. The screen opens
     * after a short fetch, and only once however often it is asked for.
     */
    @JvmStatic @JvmOverloads
    fun presentFeedback(context: Context? = null) {
        val c = core ?: return Log.e { "Snag isn't configured" }
        if (feedbackInFront(context)) return
        c.feedback.present {
            if (core !== c || feedbackInFront(context)) return@present
            // Open but under other screens: closed, and a new one opens on top, so there is still only one.
            SnagActivity.openFeedback?.finish()
            launch(context.takeUnless { it is Activity && (it.isFinishing || it.isDestroyed) }, SnagActivity.feedback())
        }
    }

    /** Feedback is already what the user is looking at: on its own, or inside the open messenger. */
    private fun feedbackInFront(context: Context?): Boolean {
        val base = context ?: ActivityTracker.current
        return listOfNotNull(SnagActivity.openFeedback, SnagActivity.openMessenger?.takeIf { it.showsFeedback })
            .any { it.isInFront || base === it }
    }

    // --- in-app messages --------------------------------------------------------------------------------------

    @JvmStatic var inAppMessagesPaused: Boolean = false
        set(value) { field = value; if (!value) core?.inApp?.showNext() }
    @JvmStatic var shouldShowInAppMessage: ((SnagInAppMessage) -> Boolean)? = null
    /** Return true if you handled the link; otherwise Snag opens it. */
    @JvmStatic var onDeepLink: ((String) -> Boolean)? = null
    /** Open your paywall for the dashboard's placement (Superwall, RevenueCat Paywalls, your own). */
    @JvmStatic var onPaywallRequested: ((String?) -> Unit)? = null

    @JvmStatic fun checkForInAppMessages() { core?.let { c -> c.scope.launch { c.inApp.refresh() } } }

    // --- referrals --------------------------------------------------------------------------------------------

    /** Referral links, invite codes and rewards (backend docs/REFERRALS.md). */
    @JvmStatic val referrals: SnagReferrals get() = SnagReferrals

    internal fun presentReferrals(context: Context?) = launch(context, SnagActivity.referrals())

    // --- retention --------------------------------------------------------------------------------------------

    /** Cancel-intent flow for your "Cancel subscription" button. */
    @JvmStatic @JvmOverloads
    fun presentCancelFlow(context: Context? = null, completion: ((SnagCancelFlowResult) -> Unit)? = null) {
        if (core == null) { completion?.invoke(SnagCancelFlowResult.DISMISSED); return }
        SnagActivity.cancelCompletion = completion
        launch(context, SnagActivity.cancelFlow(), single = false)
    }

    /**
     * Report this user's current Google Play purchases to Snag now (already-reported ones are skipped). Snag also does
     * this after every session start and identify unless [SnagOptions.observePurchases] is off. Failures are only logged.
     *
     * Automatic syncs never move a subscription that already belongs to a signed-in user to an anonymous one (a
     * logged-out device still holds the purchase). Pass `restore = true` from your "Restore purchases" button: the
     * user asked for it, so Snag moves the subscriptions to them.
     */
    @JvmStatic @JvmOverloads
    fun syncPurchases(completion: ((Result<Unit>) -> Unit)? = null) = run(completion) { syncPurchases(explicit = false) }

    /**
     * [syncPurchases] for a restore the user asked for when [restore] is true. A restore fails when some purchases
     * couldn't be reported (they're tried again on the next sync), so the button can say so.
     */
    @JvmStatic @JvmOverloads
    fun syncPurchases(restore: Boolean, completion: ((Result<Unit>) -> Unit)? = null) =
        run(completion) { syncPurchases(explicit = restore) }

    /**
     * Reports a purchase your app just made with Google Play Billing, so Snag links it to the current user right
     * away instead of at the next session start:
     *
     * ```
     * override fun onPurchasesUpdated(result: BillingResult, purchases: List<Purchase>?) {
     *     purchases?.filter { it.purchaseState == Purchase.PurchaseState.PURCHASED }?.forEach { p ->
     *         Snag.reportPurchase(p.purchaseToken, p.products.first(), p.orderId)
     *     }
     * }
     * ```
     *
     * Report purchases in the `PURCHASED` state only, not pending ones. Snag never acknowledges or consumes a
     * purchase: your app does. The completion fails if it couldn't be reported yet; the next sync tries again
     * (unless [SnagOptions.observePurchases] is off).
     */
    @JvmStatic @JvmOverloads
    fun reportPurchase(purchaseToken: String, productId: String, orderId: String? = null, completion: ((Result<Unit>) -> Unit)? = null) =
        run(completion) { reportPurchase(purchaseToken, productId, orderId) }

    /** Buy through your own stack (RevenueCat, …). Return true when the purchase completed. */
    @JvmStatic var purchaseHandler: (suspend (SnagOfferPurchase) -> Boolean)? = null

    /**
     * Redeem an offer by id or key: Google Play Billing by default, or [purchaseHandler]. Result: bought or not.
     * `obfuscatedAccountId` defaults to [appAccountToken].
     */
    @JvmStatic @JvmOverloads
    fun redeemOffer(activity: Activity, idOrKey: String, obfuscatedAccountId: String? = null, completion: ((Result<Boolean>) -> Unit)? = null) =
        run(completion) { redeem(activity, offer(idOrKey), obfuscatedAccountId) }

    internal suspend fun redeem(activity: Activity?, offer: SnagOffer, obfuscatedAccountId: String? = null): Boolean {
        val c = core ?: throw SnagError.NotConfigured()
        if (offer.productId.isEmpty()) throw SnagError.Api(400, "offer_incomplete", "The offer has no product id")
        val accountId = obfuscatedAccountId ?: c.session.user?.appAccountToken
        val handler = purchaseHandler
        val bought: Boolean
        if (handler != null) {
            bought = handler(SnagOfferPurchase(offer, accountId))
            // Bought through the app's own stack: pick the purchase up from Play (if present).
            if (bought) c.observePurchases()
        } else {
            val purchases = PlayBilling.purchase(activity ?: ActivityTracker.current ?: throw SnagError.Api(400, "no_activity", "No activity to show Google Play"), offer, accountId)
            val userId = c.session.user?.id
            val outcome = purchases
            bought = outcome.bought.isNotEmpty()
            // A pending payment, or an acknowledgement that didn't go through: finished when a later session opens.
            if (outcome.unfinished.isNotEmpty()) c.purchases.noteUnfinished(userId ?: "", outcome.unfinished)
            // The user just bought it here, so it is theirs: reported whether or not automatic syncs are on.
            if (bought && userId != null) c.scope.launch { c.purchases.report(userId, outcome.bought, explicit = true) }
        }
        if (bought) c.offerRedeemed(offer)
        return bought
    }

    /** Open the Play Store subscription page (cancel flow's last step). */
    internal fun manageSubscriptionUri(context: Context, productId: String?): Uri =
        Uri.parse("https://play.google.com/store/account/subscriptions" +
            (productId?.takeIf { it.isNotEmpty() }?.let { "?sku=$it&package=${context.packageName}" } ?: ""))
}
