package cx.snag.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import cx.snag.SnagJson
import cx.snag.SnagNotification
import cx.snag.internal.Log
import kotlinx.serialization.json.JsonObject

/** Foreground display of Snag pushes. Taps open the app's launcher activity with the `snag` extra. */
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

    fun show(context: Context, raw: String, title: String?, body: String?, @Suppress("UNUSED_PARAMETER") imageUrl: String?) {
        val n = parse(raw) ?: return
        val nm = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Messages", NotificationManager.IMPORTANCE_HIGH))
        }
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            putExtra("snag", raw); cx.snag.Snag.core?.tapProof(raw)?.let { putExtra(PROOF_EXTRA, it) }; addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        } ?: return
        val pi = PendingIntent.getActivity(context, (n.deliveryId ?: raw).hashCode(), launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val icon = context.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.sym_action_chat
        val notif = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(icon)
            .setContentTitle(title).setContentText(body).setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true).setContentIntent(pi).setPriority(NotificationCompat.PRIORITY_HIGH).build()
        try {
            NotificationManagerCompat.from(context).notify(n.conversationId ?: n.deliveryId ?: raw, 1, notif)
        } catch (e: SecurityException) { Log.w { "Notification permission missing; couldn't show a Snag push" } }
    }
}
