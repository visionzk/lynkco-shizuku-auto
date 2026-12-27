package io.github.lkyauto.lynkco.scheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import io.github.lkyauto.lynkco.protocol.DeparturePlanConfig
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

class DepartureAlarmScheduler(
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

    fun scheduleNext(plan: DeparturePlanConfig): Long? {
        if (!plan.enabled || !plan.localFallbackActive || !plan.hasAnyLocalComfortAction()) {
            cancelAll()
            return null
        }
        val am = alarmManager ?: return null
        val nowZdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(System.currentTimeMillis()), ZoneId.systemDefault())
        val triggerAtMillis = computeNextTriggerMillis(
            time = plan.time,
            days = plan.days,
            now = nowZdt
        ) ?: run {
            cancelAll()
            return null
        }
        val pi = createPendingIntent()
        setExactAlarmClock(am, triggerAtMillis, pi)
        return triggerAtMillis
    }

    fun cancelAll() {
        val am = alarmManager ?: return
        am.cancel(createPendingIntent())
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

    private fun createPendingIntent(): PendingIntent {
        val intent = Intent(context, DepartureAlarmReceiver::class.java).apply {
            action = ACTION_DEPARTURE_ALARM
        }
        return PendingIntent.getBroadcast(
            context,
            REQ_DEPARTURE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        const val ACTION_DEPARTURE_ALARM = "io.github.lkyauto.lynkco.action.DEPARTURE_ALARM"
        const val REQ_DEPARTURE = 7201
        private const val REQ_SHOW = 7202

        fun computeNextTriggerMillis(
            time: String,
            days: List<Int>,
            now: ZonedDateTime
        ): Long? {
            val validDays = days.filter { it in 1..7 }.toSet()
            if (validDays.isEmpty()) return null

            val parts = time.trim().split(':')
            if (parts.size != 2 || parts[0].length != 2 || parts[1].length != 2) return null
            if (!parts[0].all { it.isDigit() } || !parts[1].all { it.isDigit() }) return null
            val hour = parts[0].toIntOrNull() ?: return null
            val minute = parts[1].toIntOrNull() ?: return null
            if (hour !in 0..23 || minute !in 0..59) return null

            for (offset in 0L..7L) {
                val candidate = now
                    .plusDays(offset)
                    .withHour(hour)
                    .withMinute(minute)
                    .withSecond(0)
                    .withNano(0)
                if (candidate.dayOfWeek.value in validDays && candidate.isAfter(now)) {
                    return candidate.toInstant().toEpochMilli()
                }
            }
            return null
        }
    }
}
