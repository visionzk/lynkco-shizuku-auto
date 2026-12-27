package io.github.lkyauto.lynkco.scheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.ExecutionMode
import io.github.lkyauto.lynkco.state.ScheduleWindowMode
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Random

class DailyAlarmScheduler(
    private val context: Context
) {
    private val alarmManager: AlarmManager?
        get() = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

    fun canScheduleExactAlarms(): Boolean {
        val am = alarmManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.canScheduleExactAlarms()
        } else {
            true
        }
    }

    fun scheduleNextDaily(
        config: AppConfig,
        nowMillis: Long = System.currentTimeMillis(),
        onDynamicMinuteAssigned: ((Int?) -> Unit)? = null
    ): Long? {
        if (!config.scheduleEnabled || config.connectionMode == ConnectionMode.CLOUD_LINKED) {
            cancelAll()
            return null
        }
        val am = alarmManager ?: return null
        val nowZdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMillis), ZoneId.systemDefault())
        val (targetHour, targetMinute, assignedDyn) = if (isDynamicScheduleEffective(config)) {
            val minuteOfDay = pickRandomMinuteInWindow(config.scheduleWindowMode)
            Triple(minuteOfDay / 60, minuteOfDay % 60, minuteOfDay)
        } else {
            Triple(config.scheduleHour, config.scheduleMinute, null)
        }
        onDynamicMinuteAssigned?.invoke(assignedDyn)
        val triggerAt = computeNextTriggerMillis(targetHour, targetMinute, nowZdt)
        val pi = createPendingIntent(REQ_DAILY, isRetry = false)
        setExactAlarmClock(am, triggerAt, pi)
        return triggerAt
    }

    fun scheduleTransientRetry(config: AppConfig, nowMillis: Long = System.currentTimeMillis()): Long {
        if (config.connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) {
            cancelAll()
            return nowMillis
        }
        val am = alarmManager ?: return nowMillis
        val delayMs = config.retryDelayMinutes.coerceIn(5, 180) * 60_000L
        val triggerAt = nowMillis + delayMs
        val pi = createPendingIntent(REQ_RETRY, isRetry = true)
        setExactAlarmClock(am, triggerAt, pi)
        return triggerAt
    }

    fun cancelAll() {
        val am = alarmManager ?: return
        am.cancel(createPendingIntent(REQ_DAILY, isRetry = false))
        am.cancel(createPendingIntent(REQ_RETRY, isRetry = true))
    }

    private fun setExactAlarmClock(am: AlarmManager, triggerAtMillis: Long, operation: PendingIntent) {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val showIntent = launchIntent?.let {
            PendingIntent.getActivity(
                context,
                REQ_SHOW,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        runCatching {
            val info = AlarmManager.AlarmClockInfo(triggerAtMillis, showIntent)
            am.setAlarmClock(info, operation)
        }.onFailure {
            runCatching {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, operation)
            }
        }
    }

    private fun createPendingIntent(requestCode: Int, isRetry: Boolean): PendingIntent {
        val intent = Intent(context, DailyAlarmReceiver::class.java).apply {
            action = ACTION_DAILY_ALARM
            putExtra(EXTRA_IS_RETRY, isRetry)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        const val ACTION_DAILY_ALARM = "io.github.lkyauto.lynkco.action.DAILY_ALARM"
        const val EXTRA_IS_RETRY = "extra_is_retry"
        private const val REQ_DAILY = 7001
        private const val REQ_RETRY = 7002
        private const val REQ_SHOW = 7003

        fun isDynamicScheduleEffective(config: AppConfig): Boolean =
            config.executionMode == ExecutionMode.PROTOCOL_API &&
                config.connectionMode == ConnectionMode.STANDALONE_LOCAL &&
                config.scheduleWindowMode != ScheduleWindowMode.FIXED

        fun pickRandomMinuteInWindow(
            window: ScheduleWindowMode,
            rng: Random = SecureRandom()
        ): Int {
            if (window == ScheduleWindowMode.FIXED || window.startMinute < 0 || window.endMinute < window.startMinute) {
                return 6 * 60 + 30
            }
            val span = (window.endMinute - window.startMinute) + 1
            return window.startMinute + rng.nextInt(span)
        }

        fun resolveEffectiveHourMinute(config: AppConfig): Pair<Int, Int> {
            val dynMin = config.nextDynamicTriggerMinuteOfDay
            return if (isDynamicScheduleEffective(config) && dynMin != null && dynMin in 0..1439) {
                (dynMin / 60) to (dynMin % 60)
            } else {
                config.scheduleHour.coerceIn(0, 23) to config.scheduleMinute.coerceIn(0, 59)
            }
        }

        fun computeNextTriggerMillis(hour: Int, minute: Int, now: ZonedDateTime): Long {
            val safeHour = hour.coerceIn(0, 23)
            val safeMinute = minute.coerceIn(0, 59)
            var candidate = now
                .withHour(safeHour)
                .withMinute(safeMinute)
                .withSecond(0)
                .withNano(0)
            if (!candidate.isAfter(now)) {
                candidate = candidate.plusDays(1)
            }
            return candidate.toInstant().toEpochMilli()
        }
    }
}
