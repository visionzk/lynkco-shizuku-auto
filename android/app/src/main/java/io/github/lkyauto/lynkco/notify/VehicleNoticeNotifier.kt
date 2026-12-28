package io.github.lkyauto.lynkco.notify

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import io.github.lkyauto.lynkco.R
import io.github.lkyauto.lynkco.protocol.VehicleNotice
import io.github.lkyauto.lynkco.protocol.VehicleNoticeKind
import io.github.lkyauto.lynkco.ui.MainActivity

internal object VehicleNoticeNotifier {
    const val OPEN_INBOX = "io.github.lkyauto.lynkco.OPEN_VEHICLE_NOTICES"
    const val REMINDERS = "vehicle_reminders"
    const val ALARMS = "vehicle_alarms"

    fun ensureChannels(manager: NotificationManager) {
        manager.createNotificationChannels(listOf(
            NotificationChannel(REMINDERS, "原车提醒", NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(ALARMS, "原车报警", NotificationManager.IMPORTANCE_HIGH)
        ))
    }

    fun openInbox(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 0,
        Intent(context, MainActivity::class.java).setAction(OPEN_INBOX)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    fun canNotify(manager: NotificationManager): Boolean = manager.areNotificationsEnabled() &&
        listOf(REMINDERS, ALARMS).any { manager.getNotificationChannel(it)?.importance != NotificationManager.IMPORTANCE_NONE }

    fun post(context: Context, notice: VehicleNotice) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        ensureChannels(manager)
        val alarm = notice.kind == VehicleNoticeKind.ALARM
        val channel = if (alarm) ALARMS else REMINDERS
        if (manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(notice.title)
            .setContentText(notice.body.ifBlank { "点按查看原车通知" })
            .apply {
                notice.timeMillis?.let { setWhen(it) }
                if (notice.body.isNotBlank()) setStyle(NotificationCompat.BigTextStyle().bigText(notice.body))
            }
            .setSubText(if (alarm) "原车报警" else "原车提醒")
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openInbox(context))
            .build()
        try {
            manager.notify(notice.notificationTag, 1, notification)
        } catch (_: SecurityException) {
            // Notification permission may be revoked between the check and notify().
        }
    }
}
