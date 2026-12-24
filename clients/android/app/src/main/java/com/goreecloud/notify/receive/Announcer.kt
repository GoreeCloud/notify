package com.goreecloud.notify.receive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.goreecloud.notify.MainActivity
import com.goreecloud.notify.R
import com.goreecloud.notify.data.AlertLevel
import com.goreecloud.notify.data.AlertText
import com.goreecloud.notify.data.readableTopic
import com.goreecloud.notify.net.Alert

/**
 * Android notifications. Each source has its own category, so people can silence one in the phone's settings.
 * Its critical alerts have a second one, which slides over the screen, so that they stand out from the rest.
 */
class Announcer(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun announce(alert: Alert) {
        val source = alert.publisherName ?: context.getString(R.string.unnamed_source)
        val text = AlertText.of(alert)
        val critical = text.level == AlertLevel.Critical
        val name = "$source: ${readableTopic(alert.topic)}"
        val channel = "${if (critical) "critical" else "source"}.${alert.publisherId}.${alert.topic}"
        manager.createNotificationChannel(
            if (critical) NotificationChannel(channel, context.getString(R.string.channel_critical, name), NotificationManager.IMPORTANCE_HIGH)
                .apply { vibrationPattern = LONG }
            else NotificationChannel(channel, name, NotificationManager.IMPORTANCE_DEFAULT),
        )
        val icon = if (critical) R.drawable.gc_keyline_rounded_stroke_octagon_alert else R.drawable.notify_status
        val title = text.title ?: source
        val body = text.body ?: readableTopic(alert.topic)
        // Shown on a locked screen when the person hides sensitive content.
        val hidden = Notification.Builder(context, channel).setSmallIcon(icon)
            .setContentTitle(context.getString(R.string.hidden_alert)).build()
        manager.notify(
            alert.id.toString(), ALERT,
            Notification.Builder(context, channel)
                .setSmallIcon(icon).setColor(context.getColor(if (critical) R.color.critical else R.color.brand))
                .setContentTitle(title).setContentText(body).setSubText(source.takeIf { text.title != null })
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setWhen(alert.created.toEpochMilli()).setShowWhen(true)
                .setCategory(Notification.CATEGORY_MESSAGE).setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(hidden)
                .setOnlyAlertOnce(true).setAutoCancel(true)
                .setContentIntent(open(alert.id.toString())).build(),
        )
    }

    /** Someone who relies on alerts has to know when they have stopped. */
    fun stopped(state: ReceiverState) {
        val text = when (state) {
            ReceiverState.SignedOut -> R.string.stopped_signed_out
            ReceiverState.DeviceRemoved -> R.string.stopped_removed
            ReceiverState.TooManyDevices -> R.string.stopped_too_many
            else -> R.string.stopped_by_phone
        }
        manager.createNotificationChannel(
            NotificationChannel(PROBLEMS, context.getString(R.string.channel_problems), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val message = context.getString(text)
        manager.notify(
            PROBLEM,
            Notification.Builder(context, PROBLEMS).setSmallIcon(R.drawable.gc_keyline_rounded_stroke_cloud_off)
                .setColor(context.getColor(R.color.brand)).setContentTitle(context.getString(R.string.stopped_title)).setContentText(message)
                .setStyle(Notification.BigTextStyle().bigText(message)).setAutoCancel(true).setContentIntent(open(null)).build(),
        )
    }

    fun running() = manager.cancel(PROBLEM)
    fun dismiss(alertId: String) = manager.cancel(alertId, ALERT)
    fun clear() = manager.cancelAll()

    /** Android requires a visible notice while an app keeps a connection open. */
    fun connection(state: ReceiverState): Notification {
        manager.createNotificationChannel(
            NotificationChannel(CONNECTION, context.getString(R.string.channel_connection), NotificationManager.IMPORTANCE_MIN)
                .apply { setShowBadge(false) },
        )
        val text = if (state == ReceiverState.Connected) R.string.connection_on else R.string.connection_waiting
        return Notification.Builder(context, CONNECTION).setSmallIcon(R.drawable.gc_keyline_rounded_stroke_radio)
            .setColor(context.getColor(R.color.brand)).setContentTitle(context.getString(text)).setOngoing(true)
            .setVisibility(Notification.VISIBILITY_SECRET).setContentIntent(open(null)).build()
    }

    fun update(state: ReceiverState) = manager.notify(CONNECTION_ID, connection(state))

    private fun open(alertId: String?): PendingIntent = PendingIntent.getActivity(
        context, alertId.hashCode(),
        Intent(context, MainActivity::class.java).setAction("open:${alertId.orEmpty()}")
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP).putExtra(MainActivity.ALERT, alertId),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        const val CONNECTION_ID = 1
        private const val PROBLEM = 2
        private const val ALERT = 3
        private const val CONNECTION = "connection"
        private const val PROBLEMS = "problems"

        /** Wait, buzz, wait, buzz, wait, buzz: longer than the phone's usual pattern. */
        private val LONG = longArrayOf(0, 600, 200, 600, 200, 600)
    }
}
