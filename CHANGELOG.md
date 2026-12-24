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
