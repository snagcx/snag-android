## Unreleased

* Ad revenue: `Snag.trackAdRevenue(...)` records what one ad impression earned (reserved event `snag_ad_revenue`), so
  the dashboard shows ad revenue next to subscriptions and in-app purchases. Takes a `BigDecimal` value, or AdMob's
  `AdValue` fields directly (`valueMicros`, `currencyCode`, `precisionType`; converted exactly). New
  `AdRevenuePrecision` enum. No Google Mobile Ads dependency.

## 0.1.0

* First release: sessions and identity, events, push (FCM), messenger, help center, in-app messages, offers (Google
  Play Billing), cancel flow, referrals, product analytics and attribution.
