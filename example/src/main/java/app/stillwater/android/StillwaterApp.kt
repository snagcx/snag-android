package app.stillwater.android

import android.app.Application
import android.util.Log
import cx.snag.Snag
import cx.snag.SnagLogLevel
import cx.snag.SnagOptions

class StillwaterApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.SNAG_APP_KEY.isEmpty()) {
            Log.w("Stillwater", "Set -PsnagAppKey=pk_… to connect the example to Snag")
            return
        }
        Snag.configure(this, BuildConfig.SNAG_APP_KEY, SnagOptions(apiUrl = BuildConfig.SNAG_API_URL, logLevel = SnagLogLevel.DEBUG))
        Snag.onPaywallRequested = { placement -> Log.i("Stillwater", "Show paywall for placement $placement") }
        Snag.onDeepLink = { url -> Log.i("Stillwater", "Deep link $url"); url.startsWith("stillwater://") }
        // In a real app: FirebaseMessaging.getInstance().token.addOnSuccessListener { Snag.setPushToken(it) }
    }
}
