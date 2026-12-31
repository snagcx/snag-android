package cx.snag.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import cx.snag.SnagJson
import cx.snag.SnagNotification
import cx.snag.internal.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/** Foreground display of Snag pushes, with the push's picture when it has one. Taps open the app's launcher activity with the `snag` extra. */
internal object SnagNotifications {
    const val CHANNEL = "snag_messages"
    /** Carries [cx.snag.internal.SnagCore.tapProof] for a notification shown here, so its tap can be told from a forged one. */
    const val PROOF_EXTRA = "snag_proof"
    /** Snag's signature of the `snag` payload, sent with every push (data key and, on a tap, intent extra). */
    const val SIGNATURE_EXTRA = "snag_sig"

    /** The FCM `snag` data value is a JSON-encoded string. */
    fun parse(raw: String): SnagNotification? = try {
        (SnagJson.parseToJsonElement(raw) as? JsonObject)?.let { SnagNotification.from(it) }
    } catch (_: Exception) { null }

    /** How long a notification waits for its picture before it is shown without one. */
    private const val PICTURE_WAIT_MS = 5_000L
    private const val PICTURE_SIDE = 512
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** A picture is fetched only over https; anything else (a file, a content address, plain http) is left out. */
    fun pictureUrl(imageUrl: String?): String? =
        imageUrl?.trim()?.takeIf { it.length <= 2048 && it.startsWith("https://", ignoreCase = true) }

    fun show(context: Context, raw: String, title: String?, body: String?, imageUrl: String?) {
        val n = parse(raw) ?: return
        val app = context.applicationContext ?: context
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        try {
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Messages", NotificationManager.IMPORTANCE_HIGH))
            }
        } catch (e: RuntimeException) { Log.w { "Couldn't create the notification channel: ${e.message}" } }
        val launch = app.packageManager.getLaunchIntentForPackage(app.packageName)?.apply {
            putExtra("snag", raw); cx.snag.Snag.core?.tapProof(raw)?.let { putExtra(PROOF_EXTRA, it) }; addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        } ?: return
        val pi = PendingIntent.getActivity(app, (n.deliveryId ?: raw).hashCode(), launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val icon = app.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.sym_action_chat
        val tag = n.conversationId ?: n.deliveryId ?: raw
        fun post(picture: Bitmap?, quiet: Boolean = false) {
            val b = NotificationCompat.Builder(app, CHANNEL).setSmallIcon(icon)
                .setContentTitle(title).setContentText(body)
                .setAutoCancel(true).setContentIntent(pi).setPriority(NotificationCompat.PRIORITY_HIGH).setOnlyAlertOnce(quiet)
            if (picture != null) {
                b.setLargeIcon(picture).setStyle(NotificationCompat.BigPictureStyle().bigPicture(picture).bigLargeIcon(null as Bitmap?).setSummaryText(body))
            } else {
                b.setStyle(NotificationCompat.BigTextStyle().bigText(body))
            }
            try {
                NotificationManagerCompat.from(app).notify(tag, 1, b.build())
            } catch (e: SecurityException) {
                Log.w { "Notification permission missing; couldn't show a Snag push" }
            } catch (e: RuntimeException) {
                // Never take the app's messaging service down over a notification.
                Log.w { "Couldn't show a Snag push: ${e.message}" }
            }
        }
        val url = pictureUrl(imageUrl)
        val ready = url?.let { SnagImageLoader.cached(it) }
        if (url == null || ready != null) { post(ready); return }
        val loading = scope.async { SnagImageLoader.load(url, PICTURE_SIDE) }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            // A messaging service's own thread: wait a little for the picture, as the system does for its own.
            post(runBlocking { withTimeoutOrNull(PICTURE_WAIT_MS) { loading.await() } })
        } else {
            // Never hold the main thread: show it now and add the picture if the notification is still there.
            post(null)
            scope.launch {
                val picture = withTimeoutOrNull(PICTURE_WAIT_MS) { loading.await() } ?: return@launch
                val stillThere = try { nm.activeNotifications.any { it.id == 1 && it.tag == tag } } catch (_: RuntimeException) { false }
                if (stillThere) post(picture, quiet = true)
            }
        }
    }
}
