package cx.snag.internal

import cx.snag.InAppCoordinator
import cx.snag.SnagArticle
import cx.snag.SnagCancelFlow
import cx.snag.SnagCancelResponse
import cx.snag.SnagConversation
import cx.snag.SnagHelpCollection
import cx.snag.SnagHelpHome
import cx.snag.SnagInAppMessage
import cx.snag.SnagNotification
import cx.snag.SnagOffer
import cx.snag.SnagOptions
import cx.snag.AdRevenuePrecision
import cx.snag.SnagPaywallOutcome
import cx.snag.SnagRealtimeEvent
import cx.snag.SnagUser
import cx.snag.articleSummary
import cx.snag.arrAt
import cx.snag.instant
import cx.snag.int
import cx.snag.isoAt
import cx.snag.jsonObjectOf
import cx.snag.nonEmpty
import cx.snag.obj
import cx.snag.objAt
import cx.snag.pathSegment
import cx.snag.str
import cx.snag.strOrEmpty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.math.BigDecimal
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Everything a configured SDK instance owns. Android specifics (context, lifecycle, UI) are injected. */
internal class SnagCore(
    val appKey: String,
    val options: SnagOptions,
    kv: KeyValueStore,
    secrets: SecretStore,
    queueDir: File,
    deviceInfo: (String?) -> JsonObject,
    val mainExecutor: (Runnable) -> Unit,
    /** `versionName` (no build number), sent as event context. */
    val appVersion: String = "",
    val api: ApiClient = ApiClient(options.apiUrl, appKey, DeviceInfo.sdkVersion),
    /** The app was updated since it was installed, so it was in use before this launch (it may predate Snag). */
    val appUpdatedSinceInstall: Boolean = false,
) {
    /** Nothing the SDK does in the background may crash the host app: unexpected errors are logged instead. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
        Log.e { "Unexpected error in Snag (ignored): ${e.javaClass.simpleName}: ${e.message}" }
    })
    /** Serial: events are queued in the order track() was called (disk writes stay off the caller's thread). */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val queueWriter = Dispatchers.IO.limitedParallelism(1)
    val identity = Identity(kv, secrets, appKey)
    private val secretStore = secrets
    val session = SessionManager(api, identity, deviceInfo)
    val queue = EventQueue(api, File(queueDir, "events-${identity.suffix}.json"), options.maxQueuedEvents, session, allowed = { analyticsOn })
    val realtime = RealtimeClient(options.apiUrl, appKey, session, api.http, scope)
    val inApp = InAppCoordinator(this)
    /** Google Play purchase reporting; `purchases.source` is set by the Android layer when Play Billing is present. */
    val purchases = PurchaseReporter(api, kv, identity.ns, { session.user?.id }, { session.generation })
    /** Attribution provider payloads ([cx.snag.Snag.setAttribution]). */
    /** The user's analytics and ads choice (see [setAnalyticsEnabled]). */
    @Volatile var analyticsOn: Boolean = identity.analyticsChoice ?: options.analyticsEnabled
        private set
    val attribution = AttributionReporter(api, kv, identity.ns) { analyticsOn }
    /** Referrals (`Snag.referrals`); `referrals.installReferrer` is set by the Android layer when the library is present. */
    val referrals = cx.snag.ReferralManager(this, identity)
    /** In-app feedback (`Snag.presentFeedback`): the board, ideas, votes and problem reports. */
    val feedback = cx.snag.FeedbackManager(this) { deviceInfo(null) }
    /** Feature flags and remote config (`Snag.flag`, `Snag.config`, …): last response cached per app key. */
    val flags = FlagStore(api, kv, identity.ns, { identity.userId }, { identity.anonymousId }, { sdkConfig.enabled }, { sessionId },
        { name, props -> record(name, props) }, { values -> main { cx.snag.Snag.notifyFlagsChanged(values) } })

    /** Levels: attempts, durations and one ending per start (games). */
    val levels = LevelTracker(kv, identity.ns) { name, props, at -> record(name, props, at) }

    private val _sessionChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    /** Emits after identify/logout finish (a different user may be signed in). */
    val sessionChanges: SharedFlow<Unit> = _sessionChanges

    @Volatile var unread = 0; private set
    @Volatile var lastOpen = 0L
    @Volatile var foreground = false
    /** Current analytics session (new at each [beginAnalyticsSession]), sent as event context. */
    @Volatile var sessionId: String? = null; private set
    /** When the current analytics session began. */
    @Volatile var analyticsStartedAt = 0L
    /** Set by a [start] with no screen on: when it ran. Cleared by the first [onForeground]. */
    @Volatile private var pendingOpenAt: Long? = null
    /** Notification taps already handled in this process (key to time), so a tap reported twice counts once. */
    private val handledTaps = ConcurrentHashMap<String, Long>()
    /** When each paywall was last shown (epoch ms), to measure time on it. */
    private val paywallShownAt = ConcurrentHashMap<String, Long>()
    /** The current analytics session already has its `app_opened` (so switching analytics off and on adds no second). */
    @Volatile private var openRecorded = false
    private var timer: Job? = null
    @Volatile private var unreadInFlight = false
    /** Current remote config (cached value until the background fetch completes). */
    @Volatile var sdkConfig: SdkConfig = SdkConfig.decode(identity.sdkConfig) ?: SdkConfig(); private set
    @Volatile private var configInFlight = false

    /** UI hooks (installed by the Android layer). */
    var openUrl: (String) -> Unit = {}
    /** Opens a notification's link: like [openUrl], but never into a component of this app that isn't exported. */
    var openNotificationUrl: (String) -> Unit = { openUrl(it) }
    var showMessenger: (conversationId: String?, startNew: Boolean) -> Unit = { _, _ -> }
    var showReferrals: () -> Unit = {}

    init {
        api.dormant = !sdkConfig.enabled
        queue.minFlushIntervalMs = sdkConfig.minFlushIntervalSeconds * 1000
        realtime.allowed = { !api.dormant }
        // The socket was closed with "SDK disabled": the same as a 503 sdk_disabled on a request.
        realtime.onDisabled = {
            if (sdkConfig.enabled) applyConfig(sdkConfig.copy(enabled = false, nextCheckAt = api.clock() + SdkConfig.DISABLED_CHECK_SECONDS * 1000))
        }
        // Mid-session 503 sdk_disabled: go dormant now, check the config again after Retry-After.
        api.onDisabled = { secs -> applyConfig(sdkConfig.copy(enabled = false, nextCheckAt = api.clock() + secs * 1000)) }
        session.onApplied = { user, changed, unreadCount ->
            if (changed) main { cx.snag.Snag.onUserChange?.invoke(user) }
            unreadCount?.let { setUnread(it) }
        }
        @OptIn(cx.snag.SnagInternalApi::class)
        session.onOpened = { deviceId -> cx.snag.SnagAdsBridge.sessionOpened(deviceId) }
        scope.launch {
            realtime.events.collect { e ->
                when (e) {
                    is SnagRealtimeEvent.Ready, is SnagRealtimeEvent.ConversationUpdated -> refreshUnread()
                    else -> Unit
                }
            }
        }
        // In-app messages come with the identity their socket was opened for: one still waiting here when the user
        // signs out is not shown to the next user.
        scope.launch {
            realtime.inAppMessages.collect { (generation, raw) ->
                SnagInAppMessage.parse(raw)?.let { inApp.receive(listOf(it), generation) }
            }
        }
    }

    fun main(block: () -> Unit) = mainExecutor(Runnable(block))

    /**
     * [foreground] false means configure() ran before any screen was on (Application.onCreate, or a process Android
     * started for a push, a job or a receiver). Nobody has opened the app then, so there is no `app_opened` and no
     * session yet: [onForeground] does both when a screen appears, and a process that never shows one records none.
     */
    fun start(foreground: Boolean = true) {
        // Snag's first run in an app people already use: they are not new, so their first open isn't a first_open.
        if (appUpdatedSinceInstall && identity.anonymousId == null) identity.appOpenedBefore = true
        if (foreground) {
            // Synchronously, so events tracked right after configure() already belong to this session.
            beginAnalyticsSession()
        } else {
            // Events tracked before the first screen still get a session id; the open itself waits for the screen.
            sessionId = UUID.randomUUID().toString()
            pendingOpenAt = System.currentTimeMillis()
        }
        levels.recoverKilled()
        timer = scope.launch {
            val every = maxOf(1, options.flushIntervalSeconds) * 1000
            while (isActive) {
                delay(every); refreshConfigIfDue(); queue.flush()
                // A push detach that failed at logout: again, then the registration that failed with it.
                if (!api.dormant && api.pauseRemainingMs() == 0L && identity.pendingPushDetach.isNotEmpty()) {
                    identity.pushToken?.let { registerPush(it) } ?: retryPushDetach()
                }
            }
        }
        scope.launch { refreshConfig() }
        if (foreground) scope.launch { openSession() }
    }

    // --- remote config / kill switch --------------------------------------------------------------------------
    /** After a failed fetch, wait this long before the timer tries again (don't poll a down server every tick). */
    @Volatile private var configRetryAt = 0L

    /** Called on the flush timer, so a long foreground session still notices `check_again_in` passing. */
    suspend fun refreshConfigIfDue() {
        val now = api.clock()
        if (now >= sdkConfig.nextCheckAt && now >= configRetryAt) refreshConfig()
    }

    /** GET sdk/config. A failure keeps the cached value and changes nothing. */
    suspend fun refreshConfig() {
        if (configInFlight) return
        configInFlight = true
        try {
            val o = api.request("GET", ApiClient.CONFIG_PATH, auth = false)?.obj() ?: return
            configRetryAt = 0
            applyConfig(SdkConfig.fromResponse(o, api.clock()))
        } catch (e: Exception) {
            configRetryAt = api.clock() + 5 * 60_000L
            Log.d { "Couldn't fetch the Snag SDK config: ${e.message}" }
        } finally {
            configInFlight = false
        }
    }

    fun applyConfig(c: SdkConfig) {
        val wasDormant = !sdkConfig.enabled
        sdkConfig = c
        identity.sdkConfig = c.encode()
        api.dormant = !c.enabled
        queue.minFlushIntervalMs = c.minFlushIntervalSeconds * 1000
        if (!c.enabled) {
            if (!wasDormant) Log.w { "Snag is disabled for this app; events are kept on the device until it's re-enabled" }
            realtime.stop()
        } else if (wasDormant) {
            beginAnalyticsSession()
            queue.resetBackoff()
            scope.launch {
                if (lastOpen == 0L) openSession() // never got a session while dormant: open one (it flushes too)
                else { queue.flush(); if (foreground) realtime.start() }
            }
        }
    }

    fun shutdown() {
        api.retired = true // a request already on its way out can't be followed by another from this instance
        realtime.stop()
        timer?.cancel()
        scope.cancel()
    }

    suspend fun openSession() {
        try {
            session.open()
            lastOpen = System.currentTimeMillis()
            identity.pushToken?.let { registerPush(it) }
            queue.flush()
            observePurchases()
            scope.launch { attribution.flush() } // anything pending from setAttribution (this or an earlier launch)
            scope.launch { referrals.claimInstallReferrerOnce() } // first launch: the Play Install Referrer's invite code
            scope.launch { flags.refreshQuietly() } // session start
            inApp.refresh()
            if (foreground) realtime.start()
        } catch (e: Exception) {
            Log.w { "Couldn't open a Snag session: ${e.message}. It will retry on the next call." }
        }
    }

    fun onForeground() {
        foreground = true
        levels.resume(LevelTracker.Pause.BACKGROUND)
        // Back after 30+ minutes: a new analytics session. ProcessLifecycleOwner also reports the launch itself,
        // whose session start() has just begun, hence the second check.
        val now = System.currentTimeMillis()
        val pending = pendingOpenAt
        pendingOpenAt = null
        if (pending != null && now - pending < LAUNCH_WINDOW_MS) {
            // The launch that configure() saw a moment ago: one session, opened when the process started.
            beginAnalyticsSession(keepSession = true, atMs = pending)
        } else if (now - lastOpen >= SESSION_GAP_MS && now - analyticsStartedAt >= SESSION_GAP_MS) beginAnalyticsSession()
        if (api.clock() >= sdkConfig.nextCheckAt) scope.launch { refreshConfig() }
        scope.launch {
            if (System.currentTimeMillis() - lastOpen < SESSION_GAP_MS && session.token != null) {
                realtime.start(); inApp.refresh()
                flags.refreshIfDue() // openSession() fetches flags itself
            } else openSession()
        }
    }

    fun onBackground() {
        foreground = false
        levels.pause(LevelTracker.Pause.BACKGROUND)
        realtime.stop()
        scope.launch { queue.flush() }
    }

    fun setUnread(n: Int) {
        if (n == unread) return
        unread = n
        main { cx.snag.Snag.onUnreadCountChange?.invoke(n) }
    }

    fun refreshUnread() {
        if (unreadInFlight) return
        unreadInFlight = true
        val g = session.generation
        scope.launch {
            try {
                val n = listConversations(g).sumOf { it.unreadCount }
                if (g == session.generation) setUnread(n) // else it's the count of a user who has since signed out
            } catch (_: Exception) { } finally { unreadInFlight = false }
        }
    }

    suspend fun listConversations(generation: Int? = null): List<SnagConversation> =
        (api.request("GET", "sdk/conversations", generation = generation)?.obj()?.arrAt("data") ?: emptyList()).mapNotNull { it.obj()?.let(SnagConversation::from) }

    // --- identity (docs/IDENTITY_LIFECYCLE.md) -----------------------------------------------------------------
    /** Identity calls (identify, logout, setTraits, deleteUser) run one at a time, in the order they were made. */
    private val identityChain = kotlinx.coroutines.channels.Channel<suspend () -> Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        .also { ch -> scope.launch { for (job in ch) job() } }

    fun <T> serially(callback: ((Result<T>) -> Unit)?, block: suspend () -> T) {
        identityChain.trySend {
            val r = runCatching { block() }
            r.exceptionOrNull()?.let { Log.w { it.message ?: "Snag call failed" } }
            callback?.let { cb -> main { cb(r) } }
        }
    }

    /**
     * Logout or a user switch, synchronously (works offline): a new identity generation, so late responses for the
     * old user are discarded, and no trace of the old user in memory: cached user, unread count, flags, realtime,
     * in-app messages and the messenger. Events the old user queued still go out with their token. Returns that
     * token, for detaching push.
     */
    fun retireIdentity(): String? {
        val old = identity.anonymousId?.let { identity.token(it) } ?: session.token
        flags.beginUserChange() // ended by the caller once the next session is in place
        session.retire()
        levels.reset()
        setUnread(0)
        realtime.stop()
        inApp.userChanged()
        _sessionChanges.tryEmit(Unit)
        return old
    }

    /**
     * Decided now, in call order. Switching from another identified user retires them at once; the first identify
     * after an anonymous session keeps the anonymous profile, which merges into this user. The id and hash are saved
     * before sending, so an offline login completes on the next session.
     */
    fun identify(userId: String, userHash: String?, traits: cx.snag.SnagTraits?, callback: ((Result<SnagUser>) -> Unit)?) {
        val traitsJson = traits?.takeUnless { it.isEmpty }?.toJson()
        val switching = identity.userId?.let { it != userId } ?: false
        val previousToken = if (switching) retireIdentity() else null
        if (!switching) flags.invalidateFetches() // a fetch made as the anonymous user must not land after this
        identity.userId = userId
        identity.userHash = userHash
        identity.pendingIdentify = PendingIdentify(userId, traitsJson)
        val g = session.generation
        serially(callback) {
            try {
                previousToken?.let { detachPush(it) }
                val u = session.identify(userId, userHash, traitsJson, g)
                if (switching) identity.pushToken?.let { registerPush(it) } // the push token moves to the new user
                observePurchases()
                realtime.stop() // reconnect as the identified user
                if (foreground) realtime.start()
                u
            } finally {
                if (switching) flags.endUserChange() else flags.invalidateFetches()
                scope.launch { flags.refreshQuietly() } // a fresh fetch, for the identified user
                _sessionChanges.tryEmit(Unit)
            }
        }
    }

    fun setTraits(traits: cx.snag.SnagTraits, callback: ((Result<SnagUser>) -> Unit)?) {
        val g = session.generation
        serially(callback) { session.setTraits(traits, g) }
    }

    /** Signs out at once (even offline); the old user's queued events are still sent as them. */
    fun logout(callback: ((Result<Unit>) -> Unit)?) {
        val previousToken = retireIdentity()
        serially(callback) {
            try {
                previousToken?.let { detachPush(it) }
                lastOpen = System.currentTimeMillis()
                try { session.open() } catch (e: IdentityChanged) { throw e } catch (e: Exception) {
                    Log.w { "Couldn't open the anonymous session after logout (${e.message}); it opens on the next call" }
                }
                identity.pushToken?.let { registerPush(it) }
                if (foreground) realtime.start()
                queue.flush()
                Unit
            } finally {
                flags.endUserChange()
                scope.launch { flags.refreshQuietly() } // flags for the new anonymous user
                _sessionChanges.tryEmit(Unit)
            }
        }
    }

    /**
     * Erases the user who is current when this is called. The identity (generation, anonymous id, token) is
     * captured here, as identify and setTraits do, so a logout or identify() that follows before this job runs
     * can't make it erase the next user: the DELETE goes out with the captured user's own token.
     */
    fun deleteUser(callback: ((Result<Unit>) -> Unit)?) {
        val g = session.generation
        val calledAs = identity.anonymousId
        val savedToken = calledAs?.let { identity.token(it) } ?: session.token
        serially(callback) {
            var anon = calledAs
            var token = savedToken
            if (session.generation == g) {
                // Still the current user: use (or open) their session, and keep it only if it's still theirs.
                val t = session.ready()
                if (session.generation == g) { token = t; anon = anon ?: identity.anonymousId }
            }
            val asUser = token ?: throw IdentityChanged()
            try { api.requestAs(asUser, "DELETE", "sdk/user/delete") } catch (e: cx.snag.SnagError.Api) {
                // An expired token is renewed for this same identity only; reauthenticate() refuses a newer one.
                if (e.status != 401) throw e
                api.requestAs(session.reauthenticate(g, asUser), "DELETE", "sdk/user/delete")
            }
            queue.clear(anon)
            anon?.let { identity.forgetRetired(it) } // erased: not kept as a retired identity
            if (session.generation != g) {
                // Signed out or switched since the call: that identity change stands, only the erased user is cleaned up.
                anon?.let { a -> identity.retiredIdentities = identity.retiredIdentities.filter { it.anonymousId != a } }
                return@serially Unit
            }
            retireIdentity()
            anon?.let { a ->
                identity.retiredIdentities = identity.retiredIdentities.filter { it.anonymousId != a }
                identity.forgetRetired(a) // again: retiring saved the erased user's hash for their queued events
            }
            try {
                lastOpen = System.currentTimeMillis()
                runCatching { session.open() }
                identity.pushToken?.let { registerPush(it) }
                if (foreground) realtime.start()
            } finally {
                flags.endUserChange()
                scope.launch { flags.refreshQuietly() }
            }
            Unit
        }
    }

    // Suspend forms of the identity calls (tests, wrappers): queued in the same order, awaited here.
    suspend fun identify(userId: String, userHash: String?, traits: cx.snag.SnagTraits?): SnagUser =
        awaitChain { identify(userId, userHash, traits, it) }
    suspend fun setTraits(traits: cx.snag.SnagTraits): SnagUser = awaitChain { setTraits(traits, it) }
    suspend fun logout() = awaitChain<Unit> { logout(it) }
    suspend fun deleteUser() = awaitChain<Unit> { deleteUser(it) }

    private suspend fun <T> awaitChain(start: (((Result<T>) -> Unit)) -> Unit): T =
        kotlinx.coroutines.suspendCancellableCoroutine { cont -> start { r -> if (cont.isActive) cont.resumeWith(r) } }

    /**
     * Stops push to a signed-out user, with that user's own token. One that couldn't be sent (offline, paused) is
     * kept and tried again ([retryPushDetach]) until it goes through or this device's push token is registered to
     * the next user, which moves it.
     */
    private suspend fun detachPush(token: String) {
        if (sendPushDetach(token)) return
        identity.pendingPushDetach = (identity.pendingPushDetach.filter { it.token != token } +
            PendingPushDetach(token, System.currentTimeMillis())).takeLast(MAX_PENDING_DETACH)
    }

    /** True when there is nothing more to do for [token]: detached, or the server will never accept it. */
    private suspend fun sendPushDetach(token: String): Boolean = try {
        api.requestAs(token, "DELETE", "sdk/push-token")
        true
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.d { "Couldn't detach push from the previous user (${e.message}); the next registration will" }
        // A refused token (expired, user deleted) is final. `sdk_disabled` and `paused` are this SDK's own answers.
        e is cx.snag.SnagError.Api && e.status in 400..499 && e.status !in setOf(408, 429) && e.code != "paused"
    }

    /** Detaches that failed at logout, oldest first. Run before each push registration and on the flush timer. */
    suspend fun retryPushDetach() {
        val now = System.currentTimeMillis()
        for (d in identity.pendingPushDetach) {
            if (now - d.at <= EventQueue.RETIRED_LIMIT_MS && !sendPushDetach(d.token)) continue
            identity.pendingPushDetach = identity.pendingPushDetach.filter { it.token != d.token }
        }
    }

    // --- purchases --------------------------------------------------------------------------------------------
    /** Background purchase sync after a session start / identify (when [SnagOptions.observePurchases] is on). */
    fun observePurchases() {
        if (purchases.source == null) return
        scope.launch {
            // An offer purchase Snag started and Play completed later is finished whatever the option says.
            try { purchases.finishUnfinished() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { Log.w { "Couldn't finish a purchase: ${e.message}" } }
            if (options.observePurchases) purchases.sync()
        }
    }

    /**
     * An automatic sync only logs what it couldn't do. A restore ([explicit]) is something the user is waiting on:
     * it opens the session if there isn't one yet, and fails when the purchases couldn't all be reported.
     */
    suspend fun syncPurchases(explicit: Boolean = false) {
        if (!explicit) { purchases.sync(false); return }
        session.ready()
        if (purchases.source == null) throw cx.snag.SnagError.Api(501, "billing_unavailable", "Google Play Billing isn't in this app, so there are no purchases to restore from it")
        if (!purchases.sync(true)) throw cx.snag.SnagError.Network("Some purchases couldn't be reported yet; Snag tries again on the next sync")
    }

    /** A purchase the app made itself (`Snag.reportPurchase`): reported as the current user's, whoever had it before. */
    suspend fun reportPurchase(purchaseToken: String, productId: String, orderId: String?) {
        if (purchaseToken.isBlank() || productId.isBlank()) throw cx.snag.SnagError.Api(400, "invalid_purchase", "reportPurchase needs the purchase token and the product id")
        session.ready()
        val userId = session.user?.id ?: throw cx.snag.SnagError.Network("No Snag session yet")
        val ok = purchases.report(userId, listOf(StorePurchase(purchaseToken, productId, orderId, purchased = true)), explicit = true)
        if (!ok) throw cx.snag.SnagError.Network("The purchase couldn't be reported yet; Snag tries again on the next sync")
    }

    // --- attribution ------------------------------------------------------------------------------------------
    /** Normalizes [data] now (a snapshot of the caller's map); hashing, storage and the request run in the background. */
    fun setAttribution(provider: cx.snag.SnagAttributionProvider, data: Map<*, *>) {
        val json = try { AttributionReporter.normalize(data) } catch (e: Exception) {
            Log.w { "Snag.setAttribution: couldn't read the ${provider.wireValue} payload (${e.javaClass.simpleName}); not sent" }
            return
        }
        scope.launch { attribution.submit(provider, json) }
    }

    // --- events -----------------------------------------------------------------------------------------------
    fun track(name: String, properties: Map<String, Any?>) {
        try { queue.validate(name) } catch (e: Exception) { Log.e { e.message ?: "Invalid event" }; return }
        record(name, properties)
    }

    /** Queue an event with this session's context. Cheap; never blocks. */
    fun record(name: String, properties: Map<String, Any?>, atMs: Long = System.currentTimeMillis()) {
        if (!analyticsOn) return
        val ts = isoAt(atMs)
        val props = jsonObjectOf(properties)
        val ctx = EventContext(appVersion, sessionId)
        val owner = identity.ensureAnonymousId() // decided now: a logout right after this call doesn't change it
        scope.launch(queueWriter) { if (queue.add(name, props, ts, ctx, owner) >= maxOf(1, options.flushAt)) scope.launch { queue.flush() } }
    }

    /** New analytics session, and `app_opened` when [SnagOptions.autoCapture] is on. */
    fun beginAnalyticsSession(keepSession: Boolean = false, atMs: Long = System.currentTimeMillis()) {
        if (!keepSession || sessionId == null) sessionId = UUID.randomUUID().toString()
        analyticsStartedAt = atMs
        paywallShownAt.clear()
        openRecorded = false
        recordAppOpened(atMs)
    }

    /** `app_opened` for the current analytics session, when auto-capture and analytics are on. */
    private fun recordAppOpened(atMs: Long = System.currentTimeMillis()) {
        if (!options.autoCapture || !analyticsOn || openRecorded) return
        openRecorded = true
        val first = !identity.appOpenedBefore
        identity.appOpenedBefore = true
        record("app_opened", mapOf("first_open" to first), atMs)
    }

    /**
     * The user's analytics and ads choice. Off: no events, attribution, ad revenue or ad context, and whatever was
     * still waiting to be sent is deleted. Support, messages, offers and flags are not affected.
     */
    @OptIn(cx.snag.SnagInternalApi::class)
    fun setAnalyticsEnabled(enabled: Boolean) {
        identity.analyticsChoice = enabled
        val was = analyticsOn
        analyticsOn = enabled
        if (was == enabled) return
        if (enabled) {
            Log.i { "Analytics switched on" }
            // This launch counts from now: its app_opened (if the app is in use), then what waited for consent.
            if (sessionId != null) recordAppOpened()
            if (session.token != null) {
                scope.launch { attribution.flush() }
                cx.snag.SnagAdsBridge.sessionOpened(identity.deviceId) // the ad context goes out now
            }
        } else {
            Log.i { "Analytics switched off" }
            scope.launch(queueWriter) { queue.clear() } // after any add already on its way
        }
    }

    // --- product analytics (backend docs/PRODUCT_ANALYTICS.md) ------------------------------------------------
    fun screen(name: String, properties: Map<String, Any?>) {
        if (name.isEmpty()) return
        record("screen_viewed", properties + ("screen" to name.take(100)))
    }

    fun onboardingStep(step: String, index: Int) {
        if (step.isEmpty()) return
        record("onboarding_step", mapOf("step" to step.take(100), "index" to index))
    }

    fun onboardingCompleted() = record("onboarding_completed", emptyMap())

    fun paywallViewed(paywall: String, placement: String?) {
        if (paywall.isEmpty()) return
        val now = System.currentTimeMillis()
        paywallShownAt[paywall] = now
        val p = mutableMapOf<String, Any?>("paywall" to paywall.take(100))
        placement?.takeIf { it.isNotEmpty() }?.let { p["placement"] = it.take(100) }
        record("paywall_viewed", p, now)
    }

    fun paywallClosed(paywall: String, outcome: SnagPaywallOutcome, productId: String?, placement: String?) {
        if (paywall.isEmpty()) return
        val now = System.currentTimeMillis()
        val shown = paywallShownAt.remove(paywall)
        val p = mutableMapOf<String, Any?>("paywall" to paywall.take(100), "outcome" to outcome.value)
        shown?.let { p["seconds"] = Math.round((now - it) / 100.0) / 10.0 }
        productId?.takeIf { it.isNotEmpty() }?.let { p["product_id"] = it }
        placement?.takeIf { it.isNotEmpty() }?.let { p["placement"] = it.take(100) }
        record("paywall_closed", p, now)
    }

    fun purchaseRestored(productId: String?) =
        record("purchase_restored", productId?.takeIf { it.isNotEmpty() }?.let { mapOf("product_id" to it) } ?: emptyMap())

    fun tutorialCompleted(seconds: Double?) =
        record("tutorial_completed", seconds?.takeIf { it.isFinite() && it >= 0 }
            ?.let { mapOf("duration_s" to LevelTracker.rounded(it)) } ?: emptyMap())

    /**
     * Queues `snag_ad_revenue` (reserved name, so it skips [EventQueue.validate]). `value` goes out as a plain decimal
     * string so a fraction of a cent survives JSON. Ignored, with a warning, unless value > 0 and currency is set.
     */
    fun trackAdRevenue(value: BigDecimal, currency: String, precision: AdRevenuePrecision, network: String, format: String,
                       adUnitId: String?, placement: String?) {
        if (value.signum() <= 0) { Log.w { "Snag.trackAdRevenue: value must be > 0 (got ${value.toPlainString()}); ignored" }; return }
        val cur = currency.trim().uppercase(Locale.ROOT)
        if (cur.isEmpty()) { Log.w { "Snag.trackAdRevenue: currency is blank; ignored" }; return }
        if (cur.length != 3) { Log.w { "Snag.trackAdRevenue: currency must be a 3-letter code such as USD (got '$cur'); ignored" }; return }
        val p = mutableMapOf<String, Any?>(
            // At most 10 decimal places, as iOS sends: far below anything an ad network reports.
            "value" to (if (value.scale() > 10) value.setScale(10, java.math.RoundingMode.HALF_EVEN) else value).stripTrailingZeros().toPlainString(),
            "currency" to cur,
            "precision" to precision.wireValue,
            "network" to (network.trim().ifEmpty { "admob" }).take(100),
            "format" to format.trim().take(100),
        )
        adUnitId?.trim()?.takeIf { it.isNotEmpty() }?.let { p["ad_unit_id"] = it.take(200) }
        placement?.trim()?.takeIf { it.isNotEmpty() }?.let { p["placement"] = it.take(100) }
        record(AD_REVENUE_EVENT, p)
    }

    companion object {
        const val AD_REVENUE_EVENT = "snag_ad_revenue"
        /** Foregrounding after this long since the last session opened starts a new one (same as iOS). */
        const val SESSION_GAP_MS = 30 * 60_000L
        /** A screen this soon after a screenless configure() is the same launch (Application.onCreate, then the activity). */
        const val LAUNCH_WINDOW_MS = 10_000L
        /** The same tap can arrive from the launch intent and from the app's push library moments apart. */
        const val TAP_REPEAT_MS = 5_000L
        const val TAP_KEY = "notification_tap_key"
        const val SERVER_TAP_KEY = "server_tap_key"
        /** Push detaches kept for a retry (one per signed-out user). */
        const val MAX_PENDING_DETACH = 5
    }

    // --- push -------------------------------------------------------------------------------------------------
    fun setPushToken(token: String) {
        identity.pushToken = token
        scope.launch { registerPush(token) }
    }

    suspend fun registerPush(token: String) {
        retryPushDetach() // first, so a late detach can't follow this registration
        try {
            val r = api.request("PUT", "sdk/push-token", buildJsonObject { put("push_token", token); put("provider", "fcm") })
            identity.pendingPushDetach = emptyList() // the token is this user's now: nothing left to detach
            // The key Snag signs this device's pushes with: lets a tap on a push the system showed be told from a forged one.
            (r as? JsonObject)?.nonEmpty("tap_key")?.let { secretStore.put(SERVER_TAP_KEY, it) }
        } catch (e: Exception) { Log.w { "Couldn't register the push token: ${e.message}" } }
    }

    /**
     * True when [signature] is Snag's HMAC of [raw] (the `snag` payload exactly as it arrived) under the key the
     * server gave this device. Pushes the system shows while the app is in the background carry it as `snag_sig`.
     */
    fun isServerSigned(raw: String, signature: String?): Boolean {
        if (signature.isNullOrEmpty()) return false
        val key = secretStore.get(SERVER_TAP_KEY) ?: return false
        return try {
            val mac = javax.crypto.Mac.getInstance("HmacSHA256")
            mac.init(javax.crypto.spec.SecretKeySpec(key.toByteArray(), "HmacSHA256"))
            val expected = mac.doFinal(raw.toByteArray()).joinToString("") { "%02x".format(it) }
            java.security.MessageDigest.isEqual(expected.toByteArray(), signature.lowercase().toByteArray())
        } catch (e: Exception) { false }
    }

    /**
     * Proof for a notification this install posts itself: an HMAC of the payload under a key kept in the secret
     * store. A tap that carries it came from our own notification; another app can't produce it.
     */
    fun tapProof(raw: String): String? = try {
        val key = secretStore.get(TAP_KEY) ?: ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }.also { secretStore.put(TAP_KEY, it) }
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(key.toByteArray(), "HmacSHA256"))
        mac.doFinal(raw.toByteArray()).joinToString("") { "%02x".format(it) }
    } catch (e: Exception) { Log.w { "Couldn't sign a notification tap: ${e.message}" }; null }

    fun isOwnTap(raw: String, proof: String?): Boolean {
        if (proof == null || secretStore.get(TAP_KEY) == null) return false
        val expected = tapProof(raw) ?: return false
        return java.security.MessageDigest.isEqual(expected.toByteArray(), proof.toByteArray())
    }

    /**
     * [trusted] is true only for a tap on a notification this install posted ([isOwnTap]). Anything else (a push
     * the system showed in the background, a payload handed over by the app) may have been made up by another app
     * on the device, so its link is routed with care: see [openNotificationLink].
     */
    /** The conversation thread on screen right now (set while its screen is resumed). */
    @Volatile var visibleConversation: cx.snag.ConversationStore? = null

    /**
     * True when [n] is a reply to the conversation the user is looking at. The thread is loaded again, so the reply
     * is there even if the realtime connection missed it.
     */
    fun showsInOpenConversation(n: SnagNotification): Boolean {
        if (n.kind != SnagNotification.Kind.REPLY || n.conversationId == null) return false
        val open = visibleConversation ?: return false
        if (open.state.value.conversationId != n.conversationId) return false
        open.load()
        return true
    }

    fun handleNotification(n: SnagNotification, trusted: Boolean = false) {
        // A delivery is tapped once. Wrappers pick the tap up from the launch intent, and the app's push library may
        // hand the same one over again.
        val now = System.currentTimeMillis()
        val key = n.deliveryId ?: "${n.kind}:${n.conversationId}:${n.link}"
        val before = handledTaps.put(key, now)
        if (before != null && (n.deliveryId != null || now - before < TAP_REPEAT_MS)) return
        if (handledTaps.size > 200) handledTaps.clear()
        n.deliveryId?.let { id -> scope.launch { runCatching { api.request("POST", "sdk/deliveries/${id.pathSegment()}/opened") } } }
        main {
            val handler = cx.snag.Snag.onNotificationOpened
            when {
                handler != null -> handler(n)
                cx.snag.Snag.opensMessengerForReplies && n.kind == SnagNotification.Kind.REPLY && n.conversationId != null ->
                    showMessenger(n.conversationId, false)
                n.link != null -> openNotificationLink(n.link, trusted)
            }
        }
    }

    /** Runs on the main thread. A notification's link, unlike an in-app message's, isn't authenticated by the API. */
    private fun openNotificationLink(url: String, trusted: Boolean) {
        if (cx.snag.ReferralLinks.isSnagReferralsUrl(url)) {
            // An invite code is claimed without asking, so only for a tap we can prove; otherwise show the sheet.
            if (trusted || cx.snag.ReferralLinks.parse(url) !is cx.snag.ReferralLinks.Link.Claim) cx.snag.SnagReferrals.handle(url)
            else { Log.w { "Ignored the invite code in an unverified notification tap; showing referrals instead" }; showReferrals() }
            return
        }
        when (NotificationLinks.check(url)) {
            NotificationLinks.Kind.BLOCKED -> Log.w { "Ignored a notification link with a scheme Snag doesn't open" }
            NotificationLinks.Kind.APP_ONLY -> if (cx.snag.Snag.onDeepLink?.invoke(url) != true) Log.i { "No handler took the notification link" }
            NotificationLinks.Kind.OPEN -> if (cx.snag.Snag.onDeepLink?.invoke(url) != true) openNotificationUrl(url)
        }
    }

    // --- actions ----------------------------------------------------------------------------------------------
    fun perform(action: SnagInAppMessage.Action) = main {
        when (action) {
            is SnagInAppMessage.Action.DeepLink -> action.url?.let { url ->
                // snag://referrals… is the SDK's own (referral sheet / invite code), before the app's handler.
                if (cx.snag.ReferralLinks.isSnagReferralsUrl(url)) cx.snag.SnagReferrals.handle(url)
                else if (cx.snag.Snag.onDeepLink?.invoke(url) != true) openUrl(url)
            }
            is SnagInAppMessage.Action.Paywall -> cx.snag.Snag.onPaywallRequested?.invoke(action.placement)
                ?: Log.w { "A message asked to open the paywall, but Snag.onPaywallRequested isn't set" }
            SnagInAppMessage.Action.OpenChat -> showMessenger(null, false)
            SnagInAppMessage.Action.Dismiss -> Unit
        }
    }

    // --- offers, cancel flow, help ----------------------------------------------------------------------------
    suspend fun offer(idOrKey: String): SnagOffer =
        SnagOffer.from(api.request("GET", "sdk/offers/${enc(idOrKey)}")?.obj() ?: throw cx.snag.SnagError.Decoding("Empty offer"))

    suspend fun offerRedeemed(offer: SnagOffer) {
        track("offer_purchase_completed", mapOf("offer_key" to offer.key, "product_id" to offer.productId))
        runCatching { api.request("POST", "sdk/offers/${enc(offer.ref)}/redeemed") }
    }

    suspend fun cancelFlow(): SnagCancelFlow = SnagCancelFlow.from(api.request("GET", "sdk/cancel-flow")?.obj() ?: JsonObject(emptyMap()))

    suspend fun submitCancelReason(reason: String, comment: String): Pair<Int?, SnagCancelResponse> {
        val res = api.request("POST", "sdk/cancel-flow/responses", buildJsonObject { put("reason", reason); put("comment", comment) })?.obj()
        return res?.int("response_id") to SnagCancelResponse.from(res?.objAt("response"))
    }

    suspend fun cancelOutcome(responseId: Int, accepted: Boolean) {
        runCatching { api.request("POST", "sdk/cancel-flow/responses/$responseId/outcome", buildJsonObject { put("outcome", if (accepted) "accepted" else "declined") }) }
    }

    suspend fun helpHome(): SnagHelpHome {
        val o = api.request("GET", "sdk/help")?.obj() ?: JsonObject(emptyMap())
        return SnagHelpHome(
            o.arrAt("collections")?.mapNotNull { it.obj() }?.map { SnagHelpCollection(it.strOrEmpty("id"), it.strOrEmpty("name"), it.nonEmpty("icon"), it.int("article_count") ?: 0) } ?: emptyList(),
            o.arrAt("popular")?.mapNotNull { it.obj()?.let(::articleSummary) } ?: emptyList(),
        )
    }

    suspend fun searchArticles(query: String? = null, collectionId: String? = null) =
        (api.request("GET", "sdk/help/articles?" + (query?.let { "q=${enc(it)}" } ?: "collection_id=${enc(collectionId ?: "")}"))?.obj()?.arrAt("data") ?: emptyList())
            .mapNotNull { it.obj()?.let(::articleSummary) }

    suspend fun article(id: String): SnagArticle {
        val o = api.request("GET", "sdk/help/articles/${enc(id)}")?.obj() ?: throw cx.snag.SnagError.Decoding("Empty article")
        return SnagArticle(o.strOrEmpty("id"), o.nonEmpty("collection_id"), o.strOrEmpty("title"), o.strOrEmpty("body"), o.instant("updated_at"))
    }

    suspend fun articleFeedback(id: String, helpful: Boolean) {
        runCatching { api.request("POST", "sdk/help/articles/${enc(id)}/feedback", buildJsonObject { put("helpful", helpful) }) }
    }

    private fun enc(s: String) = s.pathSegment()
}
