package io.github.lkyauto.lynkco.scheduler

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import io.github.lkyauto.lynkco.notify.AndroidLocalNotifier
import io.github.lkyauto.lynkco.notify.NotifyPriority

class CouponAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != CouponAlarmScheduler.ACTION_COUPON_ALARM) return
        val svcIntent = Intent(context, AutomationForegroundService::class.java).apply {
            action = AutomationForegroundService.ACTION_RUN_COUPON
            putExtra(AutomationForegroundService.EXTRA_TRIGGERED_BY_ALARM, true)
        }
        runCatching {
            ContextCompat.startForegroundService(context, svcIntent)
        }.onFailure { err ->
            runCatching {
                AndroidLocalNotifier(context.applicationContext).post(
                    title = "领克售后券巡检未能后台启动",
                    body = "系统阻止了后台前台服务启动（${err.javaClass.simpleName}）。请确认已授予「忽略电池优化」与「精确闹钟」权限。",
                    priority = NotifyPriority.HIGH_ALERT
                )
            }
        }
    }
}
