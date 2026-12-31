# Snag Android SDK

In-app support and engagement for Android subscription apps. Kotlin, Jetpack Compose UI, minSdk 26 (Android 8.0).
Feature parity with the [iOS SDK](https://github.com/snagcx/snag-ios).

| Module | |
|---|---|
| `snag/` | The SDK library (`cx.snag`) |
| `snag-ads/` | Optional ad context for Meta conversion forwarding (`cx.snag:snag-ads`, adds the `AD_ID` permission) |
| `example/` | "Stillwater", a sample app with a complete integration and the end-to-end tests |

## Install

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://raw.githubusercontent.com/snagcx/snag-android/maven") {
            content { includeGroup("cx.snag") }
        }
    }
}

// app/build.gradle.kts
dependencies {
    implementation("cx.snag:snag-android:0.2.14")
}
```

## Quickstart

```kotlin
// Application.onCreate
Snag.configure(this, "pk_live_…")                       // public SDK key from Settings → SDK keys

// After login (userHash = HMAC-SHA256(identity secret, userId), computed on your server)
Snag.identify(user.id, userHash = user.snagHash, traits = SnagTraits(email = user.email, attributes = mapOf("plan" to "annual")))

Snag.track("session_completed", mapOf("minutes" to 10))
Snag.logout()
```

### Messenger, help center, cancel flow

```kotlin
Snag.presentMessenger(activity)                         // or embed: SnagMessenger(onClose = { … })
Snag.onUnreadCountChange = { count -> badge = count }
Snag.theme = SnagTheme(primary = Color(0xFF4F46E5))     // defaults come from the dashboard

Snag.presentHelpCenter(activity)
Snag.presentArticle("art_…", activity)
Snag.presentCancelFlow(activity) { result -> }          // SAVED, PAUSED, CHATTING, PROCEEDED_TO_CANCEL, DISMISSED
```

### In-app messages and offers

Messages from workflows and broadcasts (modal, banner, card, full screen, offer, review prompt, survey) are fetched
on launch and foreground and arrive live while the app is open.

```kotlin
Snag.onPaywallRequested = { placement -> Superwall.instance.register(placement ?: "default") }
Snag.onDeepLink = { url -> router.open(url) }           // return false to let Snag open it
Snag.inAppMessagesPaused = true                         // e.g. during onboarding
Snag.shouldShowInAppMessage = { msg -> !inCheckout }

Snag.redeemOffer(activity, "annual_save50") { result -> }
// Offers use Google Play Billing by default (add com.android.billingclient:billing-ktx to your app),
// matching the dashboard offer's base plan / offer id. To buy through RevenueCat instead:
Snag.purchaseHandler = { purchase -> /* buy purchase.offer.productId; return true on success */ true }
```

### Referrals

Each user gets an invite link (`https://snag.cx/r/{code}`); a friend who installs and subscribes earns both of them the
rewards set in the dashboard (Acquire → Referrals).

```kotlin
Snag.referrals.presentSheet(activity)                  // or embed: SnagReferralScreen(onClose = { … })
Snag.referrals.share(activity)                         // system share sheet with the share text

// In your deep-link / App Links handler: claims the code in https://snag.cx/r/{code}, ?snag_ref={code} and
// snag://referrals?code={code}, or opens the sheet for snag://referrals. Returns false for other links.
intent.data?.let { Snag.referrals.handle(it) }

// Custom rewards: grant them and return true.
Snag.referrals.onCustomReward = { reward -> wallet.add(reward.value); true }

// Your own UI (suspend functions):
val info = Snag.referrals.info()                       // code, url, shareText, rewards, invited, qualified, referredBy
val result = Snag.referrals.claim("ABCD2345")          // "Have an invite code?"; status claimed | rejected
Snag.referrals.redeem(reward, activity)                // offer code → Play redeem page, offer → Play Billing, custom → onCustomReward
```

Play Store installs from an invite link carry the code in the Play Install Referrer. Add
`com.android.installreferrer:installreferrer:2.2` to your app and Snag claims it once, on the first launch after
install. Without the library this is skipped. In-app message buttons linking to `snag://referrals` open the sheet.

### Feedback

One screen where users suggest features (and vote on each other's) or report a problem, which reaches you as a
private conversation. Turn it on per app in the dashboard; while it is off the call only logs.

```kotlin
Snag.presentFeedback(activity)
```

The messenger home also shows a "Feedback" entry while it is on.

### Subscriptions from Google Play

With Play Billing in your app, Snag reports the user's Google Play purchases (subscriptions and one-time products in
the `PURCHASED` state) after each session start and `identify`, so the dashboard shows their subscription. Each purchase
is sent once per Snag user; failures are logged and retried on the next sync, never thrown.

```kotlin
// Link purchases you make yourself to the Snag user (redeemOffer does this for you):
BillingFlowParams.newBuilder()
    .setProductDetailsParamsList(products)
    .apply { Snag.appAccountToken?.let { setObfuscatedAccountId(it) } }   // null until a session is open
    .build()

// Report a purchase your app just made, from onPurchasesUpdated (PURCHASED state only):
Snag.reportPurchase(purchase.purchaseToken, purchase.products.first(), purchase.orderId)

Snag.syncPurchases()                                    // report everything Play has for this user now
Snag.syncPurchases(restore = true) { result -> }        // your "Restore purchases" button; fails if some couldn't be reported
Snag.configure(this, "pk_live_…", SnagOptions(observePurchases = false))   // opt out of automatic reporting
```

Snag never acknowledges or consumes a purchase your app made: your app does.

### Product analytics

Screens, onboarding and paywalls, for the dashboard's funnels, retention and paywall reports. Each call is an event
with a fixed name, so it also works in segments and workflow triggers.

```kotlin
Snag.screen("Home")                                     // screen_viewed
Snag.onboardingStep("pick_goal", index = 2)             // onboarding_step (1 = first step)
Snag.onboardingCompleted()                              // onboarding_completed
Snag.paywallViewed("main", placement = "onboarding")    // paywall_viewed
Snag.paywallClosed("main", SnagPaywallOutcome.PURCHASED, productId = "pro_annual")  // paywall_closed, with seconds on it
Snag.purchaseRestored(productId = "pro_annual")         // purchase_restored
```

Each session start (launch, or return after 30+ minutes) records `app_opened` with `first_open` on a new install.
Every event, `track()` included, carries the app's `versionName` and a session id. Purchases themselves come from
Google Play, not from these calls.

```kotlin
Snag.configure(this, "pk_live_…", SnagOptions(autoCapture = false))       // no app_opened
```

### Games: levels

For the dashboard's game reports (Settings → Game reports). Say what happened; the SDK counts attempts and measures the
time:

```kotlin
Snag.levelStarted(3)                          // each retry too
Snag.levelCompleted(3, score = 1200)          // or levelFailed(3, reason = "time_up"), or levelQuit(3)
Snag.levelPaused(); Snag.levelResumed()       // your pause menu, or while an ad plays
Snag.tutorialCompleted(seconds = 41.0)
```

- **Attempts** go up each time the same level is started, and survive a relaunch.
- Each start gets **at most one ending**. An ending without a matching start is ignored, with a warning in the log.
- **Duration** leaves out time in the background and time between `levelPaused()` and `levelResumed()`.
- Going to the background isn't a quit. If the app is killed mid-level, `level_quit` is sent on the next launch.

[Game analytics guide](https://docs.snag.cx/guides/game-analytics)

### Ad revenue (AdMob)

Report what each ad impression earned, so the dashboard shows ad revenue next to subscriptions and in-app purchases
(total and daily revenue, per-user value, and revenue by acquisition source). First turn on impression-level ad
revenue in AdMob (**Settings → Impression-level ad revenue**), or AdMob never calls the paid event listener. Then
forward the paid event:

```kotlin
rewardedAd.onPaidEventListener = OnPaidEventListener { adValue ->
    Snag.trackAdRevenue(adValue.valueMicros, adValue.currencyCode, adValue.precisionType,
        format = "rewarded", adUnitId = rewardedAd.adUnitId, placement = "extra_life")
}
```

The micros are converted exactly (1234 micros is sent as `0.001234`), and Snag converts the currency to USD. `format`
is `rewarded`, `interstitial`, `banner`, `app_open`, `native`, `rewarded_interstitial` or your own. From another ad
network, pass the amount in major units: `Snag.trackAdRevenue(BigDecimal("0.0021"), "USD",
AdRevenuePrecision.ESTIMATED, network = "applovin", format = "interstitial")`. The SDK doesn't depend on Google Mobile
Ads. Calls with a value of zero or less, or no currency, are ignored with a warning.

### Feature flags and remote config

Flags are created in the Snag dashboard and evaluated by Snag for each user. The SDK fetches this user's values at
session start, after `identify`/`logout`, and on foreground when they're due, and keeps the last ones on the device, so
reads are instant, work offline and never throw. Before the first fetch, for unknown keys, or when the type doesn't
match the default's, you get the default.

```kotlin
if (Snag.flag("new_onboarding")) showNewOnboarding()                // bool flag, default false

val title = Snag.config("paywall_copy", "Start your free trial")    // String, Int, Long, Double or Boolean
val maxSkips = Snag.config("max_skips", 3)
val layout = Snag.configJson("home_layout") as? JSONObject          // JSONObject, JSONArray or null
val variant = Snag.flagVariant("paywall_copy")                      // "v2", "on", … or null

val listener = Snag.addFlagsListener { values -> applyTheme(values) } // main thread, when a fetch changes values
listener.close()

Snag.refreshFlags { result -> /* values after the fetch, or the error; the cache is kept on failure */ }
```

The first read of each flag in a session that returns its value (not a default) records `snag_flag_exposed` (flag
and variant), so experiments can compare
variants. `Snag.flags()` returns every value without recording exposures. Signing out or identifying as another user
clears the previous user's values before fetching new ones.

### Attribution from AppsFlyer, Adjust or Branch

Pass your attribution provider's answer to Snag so the dashboard's channel report knows which ad network (Meta,
TikTok, Google, …) brought each user. Call it from the provider's callback, every time: each distinct payload is sent
once per install, in the background, and retried on a later launch if the network or server fails. Never throws.

```kotlin
// AppsFlyer: AppsFlyerConversionListener
override fun onConversionDataSuccess(data: MutableMap<String, Any>) =
    Snag.setAttribution(data, SnagAttributionProvider.APPSFLYER)

// Adjust: AdjustConfig.setOnAttributionChangedListener
config.setOnAttributionChangedListener { a ->
    Snag.setAttribution(mapOf("network" to a.network, "campaign" to a.campaign, "adgroup" to a.adgroup,
        "creative" to a.creative, "tracker_name" to a.trackerName), SnagAttributionProvider.ADJUST)
}

// Branch: session init callback
Branch.sessionBuilder(activity).withCallback { params, error ->
    if (error == null && params != null) Snag.setAttribution(params.keys().asSequence().associateWith { params.opt(it) }, SnagAttributionProvider.BRANCH)
}.init()

// Your own attribution (network is required; campaign_id, campaign_name, ad_group_id, ad_group_name, ad_id, ad_name, country optional)
Snag.setAttribution(mapOf("network" to "tiktok", "campaign_id" to "1801"), SnagAttributionProvider.CUSTOM)
```

### Meta conversions (optional `snag-ads` module, from 0.2.4)

Snag can forward installs, trials and purchases to Meta server-side (Conversions API), so you don't need the Meta
SDK. That needs the advertising ID and install referrer, which live in a separate artifact so apps that don't forward
to ad networks never get the `AD_ID` permission or the Play services dependency.

```kotlin
// app/build.gradle.kts (same version as cx.snag:snag-android)
implementation("cx.snag:snag-ads:0.2.14")

// Application.onCreate, after Snag.configure
SnagAds.enable(this)

// Your in-app "don't track me" setting (persisted; default true)
SnagAds.setTrackingAllowed(false)
SnagAds.isTrackingAllowed
```

After each session opens (and after `setTrackingAllowed`), it sends the advertising ID (off the main thread, 5 s
timeout), the Play install referrer (read once per install), the installer package and basic app/device details
(screen size, model, OS version, locale, time zone, CPU cores). An identical body isn't sent again within 24 hours.
Only users who allow ad tracking are forwarded: with `setTrackingAllowed(false)` only the status is sent, and when the
user limited ad tracking or deleted their advertising ID no ID is sent. Never collected: carrier, storage, Android ID.
Declare advertising ID use in Play Console's data safety form when you add it.

### Push (FCM)

```kotlin
class Messaging : FirebaseMessagingService() {
    override fun onNewToken(token: String) = Snag.setPushToken(token)
    override fun onMessageReceived(m: RemoteMessage) {
        if (!Snag.handleRemoteMessage(this, m.data, m.notification?.title, m.notification?.body, m.notification?.imageUrl?.toString())) { /* yours */ }
    }
}
// In your launcher activity's onCreate and onNewIntent:
Snag.handleNotificationIntent(intent)                   // reply pushes open the conversation
```

Upload your FCM service account in the dashboard (Settings → Push credentials).

A tap arrives as an intent extra, which other apps on the device can send too. Snag ignores unsafe link schemes and
never claims an invite code from a tap it can't verify, but treat a link passed to `Snag.onDeepLink` like any other
deep link: check it before acting on it.

### Consent

For a consent screen, one switch turns analytics and ads data on or off for the user. The choice is remembered
across launches.

```kotlin
// Collect nothing until the user agrees:
Snag.configure(this, "pk_live_...", SnagOptions(analyticsEnabled = false))
Snag.setAnalyticsEnabled(true)   // they agreed
Snag.setAnalyticsEnabled(false)  // they declined, or changed their mind later
Snag.isAnalyticsEnabled
```

Off stops events (`track`, screens, onboarding, paywalls, levels, `app_opened`), ad revenue, attribution
(`setAttribution`) and the `snag-ads` ad context (the advertising ID isn't read), and deletes events still waiting
to be sent. Support chat, the help center, in-app messages, offers, the cancel flow, referrals, feature flags, push
and purchase status keep working, so a session with the device details is still opened. It doesn't delete what Snag
already has: `Snag.deleteUser()` does that. Without `analyticsEnabled = false`, data is collected until you call
`setAnalyticsEnabled(false)`.

### Privacy

The user token is encrypted with an Android Keystore key. Identifiers live in `SharedPreferences("cx.snag.sdk")`;
exclude `cx.snag.sdk*.xml` from Auto Backup so a restored device doesn't inherit the identity.
`Snag.deleteUser()` erases the user's data in Snag (GDPR) and starts a fresh anonymous session.
The core SDK collects no advertising ID; only the optional `snag-ads` module does.

## Develop and test

```bash
./gradlew :snag:testDebugUnitTest                       # JVM tests against a scripted API (MockWebServer)
./gradlew :snag-ads:testDebugUnitTest                   # snag-ads JVM tests

# Live tests on an emulator against a local API (emulator reaches the host at 10.0.2.2)
./gradlew :snag:connectedDebugAndroidTest -PsnagApiUrl=http://10.0.2.2:8010 \
  -PsnagAppKey=pk_… -PsnagSecretKey=sk_… -PsnagAppId=app_…
./gradlew :example:connectedDebugAndroidTest -PsnagAppKey=pk_… -PsnagSecretKey=sk_… -PsnagAppId=app_…
```

The secret key is only used by the tests to play the support agent and to send test messages; it never ships in the app.
Every live test erases its user at the end.

## License

MIT. See [LICENSE](LICENSE). Docs: [docs.snag.cx](https://docs.snag.cx). Help: hi@snag.cx.
