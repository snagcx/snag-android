## 0.2.14 — 2026-12-31

**Feedback**
* New: `Snag.presentFeedback(activity)` shows one screen where a user can suggest a feature or report a problem.
  Ideas are public once your team approves them, and other users vote on them; the screen has search and the
  filters Top, New, Planned, In progress, Shipped and My votes. While typing a new idea the user is shown existing
  ones that look the same, to vote for instead.
* A problem report is private: it becomes a conversation your team answers in the messenger. The user can add a
  screenshot, and the app version, OS and device model are sent with it.
* Issues your team already knows about are listed with their status, and users can tap "I have this too".
* The messenger home gets a "Feedback" entry.
* Feedback is off until you turn it on for the app in the dashboard. While it is off the entry is hidden and
  `presentFeedback` only logs.

## 0.2.13 — 2026-12-31

**Messenger**
* One messenger at a time. `Snag.presentMessenger` called while the messenger is open (a reply notification tapped,
  a second tap on your help button) goes to the conversation inside the open one instead of stacking another on top.
  The help center, an article and the referral screen also open once when asked for twice in a row.

**In-app messages**
* A message that arrives while no screen is showing (the app is in the background or between screens) is kept and
  shown on the next screen. It used to be reported as shown and dismissed without anyone seeing it.
* A custom `InAppPresenter` that throws no longer stops the messages behind it.

**Offers**
* An offer paid for later (cash, a slow card) comes back from Google Play as pending. Snag now remembers it and, when
  a later session opens and Play has completed it, reports it for the user who bought it and acknowledges it. Before,
  nothing acknowledged it and Google refunded it after three days unless your own billing code did.
* An acknowledgement that fails right after a purchase is tried again the same way.
* Only purchases Snag started through an offer are acknowledged. Your app's own purchases are left to your app.

**Notifications**
* `Snag.handleRemoteMessage` shows the push's picture (`imageUrl`, https only) as a big-picture notification.
* A reply to the conversation that is on screen is no longer also shown as a notification; the thread is refreshed.
* Showing a notification can no longer throw into your messaging service.

## 0.2.12 — 2026-12-31

**Stability**
* Images in messages are read up to 10 MB; a larger or endless response can no longer exhaust the app's memory.
* Fixed: a long message with many `[` characters could freeze the screen while it was laid out.

**Links in content**
* A link written inside a chat message, an article or an in-app message body is tappable only when it is a web or
  mail address; an attachment opens only when its address is one. Other targets, including your app's own deep
  links, are shown as plain text. Buttons on in-app messages open links as before.
* Links opened from buttons and rewards skip `intent:`, `file:`, `content:`, `javascript:` and `data:` addresses,
  as notification links already did. A reward's redeem link is used only when it is `https`.
* `snag_ref` is ignored on those same schemes.

**Identity**
* A request made for one user (events, traits, a purchase report, a chat message or upload) is no longer sent as
  the next user when a logout or user switch happens while it waits, and a logout can't be undone by an identify
  that was still on its way. A late unread count or in-app message for the previous user is dropped.
* `deleteUser()` leaves no saved hash of the erased user.
* If the push token can't be detached at logout, the SDK tries again later instead of giving up.

**SnagAds**
* A tracking opt-out is checked again right before a report is sent.
* State restored from a device backup onto a new install is not reused as that install's identity; the opt-out is
  kept.

## 0.2.11 — 2026-12-31

**Push**
* Snag now signs each push it sends with a key only your install and Snag hold (the key arrives when the push token
  is registered). A tap on a signed push is trusted in full, including pushes Android showed itself while the app
  was in the background: its link opens as you set it up, and a referral link in it claims the code. Unsigned taps
  keep the careful handling added in 0.2.10. Nothing to change in your app.

**Referrals**
* A `custom` reward is now reserved on Snag's servers before your `onCustomReward` handler runs, so it is granted
  once however often Redeem is tapped and on however many of the user's devices. If the handler returns false the
  reservation is given back and the user can try again. If the app is killed mid-grant the reward can be tried
  again about two minutes later, so keep keying what you grant on `reward.id`.
* New `Snag.referrals.onCustomRewardAsync`: the same handler as a suspending function, for grants that wait on
  your server. Used instead of `onCustomReward` when both are set.

## 0.2.10 — 2026-12-31

**Push**
* A notification tap reaches the app as a plain intent extra, which another app on the device can also send. Taps
  the SDK can't prove it posted are now routed with care: a `snag://referrals?code=` link opens the referral sheet
  instead of claiming the code, links with `intent:`, `file:`, `content:` or `javascript:` schemes are ignored, and
  a link is never opened into a screen of your app that isn't exported. Notifications the SDK shows itself carry a
  proof and behave as before.

**Identity**
* Fixed: `deleteUser()` followed straight away by `logout()` or `identify()` could erase the next user and leave
  the one who asked in place. It now erases the user who was current when it was called.
* Fixed: a request that started in the middle of `logout()` or a user switch could pick up the previous user's
  saved session.
* A request made while `logout()` or a user switch is under way now waits for the new user's session instead of
  failing.
* Real-time updates from the previous user's connection are ignored from the moment the user changes, and updates
  that arrive without the ids they refer to are dropped.

**Feature flags**
* While the user is changing (`logout()`, `deleteUser()`, `identify()` as someone else), no flags are fetched or
  applied until the new user's session is in place, and a response that comes back for the previous user is
  fetched again for the new one, so `refreshFlags` completes with the new user's values rather than none.
* Values fetched before sign-in are kept after the first `identify()`, across a relaunch too. They used to be
  dropped on the next launch when the fetch after `identify()` had failed.

**In-app messages**
* A message on screen when the user signs out or is switched is taken down; it used to stay up for the next user.
  Custom presenters can do the same by overriding the new `InAppPresenter.dismiss(message)`; the default does
  nothing.

**Messenger**
* Older messages that finish loading after a user change are no longer added to the next user's thread.

**Events**
* Events are ordered by their time. An event tracked exactly on a whole second could be queued after later events
  from that second.
* `SnagOptions(flushAt = 0)` and `maxQueuedEvents = 0` are treated as 1. A queue size of zero used to drop every
  event.
* A warning is logged when the queue is full and the oldest events are dropped.
* An unexpected error during an upload keeps the events and retries later, like any other failure.

**Kill switch**
* When the server closes the real-time connection because Snag is paused for the app, the SDK goes quiet and stops
  reconnecting, as it does for any other request.
* The config is never checked more often than once a minute, whatever the server asks for.
* After a second `Snag.configure`, the instance it replaced sends nothing more.

**Ad revenue**
* `trackAdRevenue` ignores, with a warning, a currency that isn't a 3-letter code, and sends at most 10 decimal
  places. Both match iOS.

**Attribution**
* A payload from one provider that Snag can't accept yet no longer holds back another provider's.

**Feature flags**
* Listeners aren't called for a fetch that brought the same values when the response had no etag.

**Purchases**
* New `Snag.reportPurchase(purchaseToken, productId, orderId)`: report a purchase your app just made with Google
  Play Billing, so it is linked to the current user at once rather than at the next session start. Matches
  `Snag.report(transaction:)` on iOS.
* A purchase made through `Snag.redeemOffer`, an offer message or the cancel flow is always reported, as the
  current user's. It used to wait for the next sync when `observePurchases` was off.
* One purchase that can't be reported yet no longer stops the ones after it in the same sync, and a purchase
  refused because the session had expired is tried again instead of being given up on.

**Referrals**
* `Snag.referrals.redeem` does nothing for a reward that is already redeemed (or not ready): it used to open the
  link, run the purchase or call `onCustomReward` again.
* Invite codes are cleaned up as the server does: only letters and digits are kept, 16 at most, so a code typed
  with a dash or a space is accepted.

**Behavior changes**
* `Snag.syncPurchases(restore = true)` now fails when the purchases couldn't be read or some couldn't be reported
  (it used to always succeed), so a "Restore purchases" button can say so. Without Play Billing in the app it
  fails with `billing_unavailable`. `Snag.syncPurchases()` is unchanged.

**Ads**
* `snag-ads` 0.2.10: no changes.

## 0.2.8 — 2026-12-30

**Consent**
* Fixed: an event tracked just before `setAnalyticsEnabled(false)` could still be sent when a flush ran straight
  after it. Nothing queued is sent once analytics is off.
* `snag-ads` 0.2.8: no changes.

## 0.2.9 — 2026-12-30

**Consent**
* Fixed: switching analytics off and back on in the same session recorded a second `app_opened`. A session now
  has one.
* `snag-ads` 0.2.9: no changes.

## 0.2.7 — 2026-12-30

**Consent**
* New `Snag.setAnalyticsEnabled(enabled)` and `Snag.isAnalyticsEnabled`: one switch for the user's analytics and ads
  choice, remembered across launches. Off stops events, ad revenue, attribution (`setAttribution`) and the
  `snag-ads` ad context, and deletes events still waiting to be sent. Support chat, in-app messages, offers,
  referrals, feature flags, push and purchase status keep working.
* New `SnagOptions(analyticsEnabled = ...)`, default true. Set false to collect nothing until the user agrees.
  `SnagOptions` has one more constructor parameter: Kotlin callers using named arguments need no change.
* `snag-ads` 0.2.7: reads no advertising ID and sends nothing while analytics is off.

## 0.2.6 — 2026-12-30

**Offers**
* Works with Google Play Billing 8. Billing 8 changed the callback that returns product details, so on an app using
  it `Snag.redeemOffer`, offers in in-app messages and the cancel flow could crash with `AbstractMethodError` when
  `Snag.purchaseHandler` wasn't set. Billing 7 keeps working.

**Sessions**
* A process that Android starts with no screen (for a push, a job or a receiver) no longer records `app_opened` or
  opens a Snag session, which counted background wake-ups as opens. When `configure` runs before the first
  activity, as in `Application.onCreate`, the open is recorded once that activity starts, timed at the launch.
* Adding Snag to an app that people already use no longer marks their first open as `first_open`. An app that has
  been updated since it was installed counts as already in use.

**Push**
* A notification tap handed to the SDK twice (from the launch intent and again from the app's push library, as the
  React Native and Flutter guides had it) is reported and routed once.

## 0.2.5 — 2026-12-29

**Games**
* New `Snag.levelStarted`, `levelCompleted`, `levelFailed`, `levelQuit`, `levelPaused`, `levelResumed` and
  `tutorialCompleted`, for Snag's game reports. The SDK counts attempts per level (kept across launches and cleared on
  logout or a user switch), measures play time without pauses and background, and sends at most one ending per start.
  A level left open when the app is killed gets its `level_quit` on the next launch.

## 0.2.4 — 2026-12-27

**New: `cx.snag:snag-ads`** (optional module, same version as `cx.snag:snag-android`)
* `SnagAds.enable(context)`, `SnagAds.setTrackingAllowed(Boolean)` and `SnagAds.isTrackingAllowed` send the ad context
  Snag needs to forward conversions to Meta server-side (`POST /v1/sdk/ad-context`): advertising ID, Play install
  referrer, installer package and basic app/device details, after each session opens. Identical bodies are skipped
  for 24 hours. With tracking not allowed only the status is sent; a limited or all-zeros advertising ID is never
  sent. Adds the `com.google.android.gms.permission.AD_ID` permission and Play services ads-identifier, only to apps
  that add the module.

**Core**
* `cx.snag.SnagAdsBridge`, for the snag-ads module only. It needs `@OptIn(SnagInternalApi::class)` and isn't app
  API. No other API changes.
* The SDK version now lives in `gradle.properties` (`snagSdkVersion`), shared by both modules.

## 0.2.3 — 2026-12-25

**Fix**
* In-app messages and messenger replies no longer crash the app when a line starts with a long number followed by a
  period, such as "18005551234. Call us". Numbered lists accept up to 9 digits; longer numbers render as a paragraph.

## 0.2.2 — 2026-12-24

Reliability and privacy fixes, matching iOS 0.2.2. No source changes needed; see "Behavior changes".

**Identity**
* Logout and user switches take effect at once, even offline: the cached user, unread count, flags, realtime,
  in-app messages and messenger are cleared before any request. `identify`, `setTraits`, `logout` and `deleteUser`
  run in call order, and a late response can no longer restore an older user.
* Events are sent only with the token of the user who tracked them. Offline events from user A are no longer sent as
  user B after a switch. A signed-out user's token is kept up to 7 days for their unsent events, and if they never
  got a session (offline the whole time), one is opened for them just to send those events.
* An `identify` made offline completes on the next launch. A saved login whose hash is rejected continues
  anonymously.
* The user hash is now kept with the session token (encrypted with an Android Keystore key), moved from plain
  preferences on first read.
* A socket that was stopped at logout delivers nothing more.

**Events**
* NaN and infinite numbers become `null` instead of making the server reject the batch.
* One rejected event no longer drops the other 99 in its batch: on 400/413/422 the batch is split until the bad event
  is alone. 408 is retried instead of dropped.
* `Snag.flush()` skips the SDK's own backoff and flush interval (never the server's Retry-After or the kill switch).
* The saved queue is read on first use instead of in `Snag.configure`.

**Messenger and in-app**
* Two quick first messages go to one conversation.
* A new user never sees the previous user's conversations, open thread or queued in-app messages.
* An in-app message that expired while waiting behind another isn't shown, and a late second outcome is ignored.
* IDs in request paths are percent-encoded (`/`, `?`, `#` and spaces stay in one segment).

**Purchases**
* `Snag.syncPurchases(restore = true)` for a "Restore purchases" button: the backend then moves the subscription to
  this user. Automatic syncs never take a subscription away from a signed-in user.

**Behavior changes**
* `Snag.currentUser` is null as soon as `logout()` is called, and `logout()` succeeds without a connection.
* `Snag.identify` failing offline keeps the user id: the next session opens as that user.

## 0.2.1 — 2026-12-24

* Sessions report the build type: `debug` (debuggable), `store` (installed by Google Play or another store,
  including Play's testing tracks) or `test` (sideloaded, Firebase App Distribution), so segments, flag rules and
  workflows can target test builds.

## 0.2.0 — 2026-12-23

* Feature flags and remote config: `Snag.flag(key, default)`, `Snag.config(key, default)` (String, Int, Long, Double,
  Boolean), `Snag.configJson(key)` (`JSONObject`/`JSONArray`), `Snag.flagVariant(key)`, `Snag.flags()`,
  `Snag.refreshFlags(...)` and `Snag.addFlagsListener { }` (returns a `Closeable`). Values come from
  `GET /v1/sdk/flags`, cached per app key so reads never block; fetched at session start, after identify/logout and on
  foreground once `check_again_in` has passed. The first read of each flag per session records `snag_flag_exposed`.
* Ad revenue: `Snag.trackAdRevenue(...)` records what one ad impression earned (reserved event `snag_ad_revenue`), so
  the dashboard shows ad revenue next to subscriptions and in-app purchases. Takes a `BigDecimal` value, or AdMob's
  `AdValue` fields directly (`valueMicros`, `currencyCode`, `precisionType`; converted exactly). New
  `AdRevenuePrecision` enum. No Google Mobile Ads dependency.

## 0.1.0

* First release: sessions and identity, events, push (FCM), messenger, help center, in-app messages, offers (Google
  Play Billing), cancel flow, referrals, product analytics and attribution.
