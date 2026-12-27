package io.github.lkyauto.lynkco.scheduler

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import io.github.lkyauto.lynkco.notify.AndroidLocalNotifier
import io.github.lkyauto.lynkco.notify.NotifyPriority

class DepartureAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != DepartureAlarmScheduler.ACTION_DEPARTURE_ALARM) return
        val svcIntent = Intent(context, AutomationForegroundService::class.java).apply {
            action = AutomationForegroundService.ACTION_RUN_DEPARTURE
            putExtra(AutomationForegroundService.EXTRA_TRIGGERED_BY_ALARM, true)
        }
        runCatching {
            ContextCompat.startForegroundService(context, svcIntent)
        }.onFailure { err ->
            // A rejected foreground-service start must not silently consume all future alarms.
            runCatching { AutomationServiceHooks.scheduleFollowingDeparture?.invoke() }
            runCatching {
                AndroidLocalNotifier(context.applicationContext).post(
                    title = "领克预约出行未能后台启动",
                    body = "系统阻止了后台前台服务启动（${err.javaClass.simpleName}）。请确认已授予「精确闹钟」与「忽略电池优化」权限。",
                    priority = NotifyPriority.HIGH_ALERT
                )
            }
        }
    }
}
