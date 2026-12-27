package io.github.lkyauto.lynkco.scheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import io.github.lkyauto.lynkco.protocol.DeparturePlanConfig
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

    fun scheduleNext(plan: DeparturePlanConfig, catchUp: Boolean = true): Long? {
        val am = alarmManager ?: return null
        val now = ZonedDateTime.now(ZoneId.systemDefault())
        val window = DepartureTiming.next(plan, now, catchUp) ?: run {
            cancelAll()
            return null
        }
        val triggerAtMillis = maxOf(now.toInstant().toEpochMilli(), window.start.toInstant().toEpochMilli())
        val pi = createPendingIntent()
        return if (setExactAlarmClock(am, triggerAtMillis, pi)) triggerAtMillis else null
    }

    fun cancelAll() {
        val am = alarmManager ?: return
        am.cancel(createPendingIntent())
    }

    private fun setExactAlarmClock(am: AlarmManager, triggerAtMillis: Long, operation: PendingIntent): Boolean {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val showIntent = launchIntent?.let {
            PendingIntent.getActivity(
                context,
                REQ_SHOW,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        return runCatching {
            val info = AlarmManager.AlarmClockInfo(triggerAtMillis, showIntent)
            am.setAlarmClock(info, operation)
        }.recoverCatching {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, operation)
        }.isSuccess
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

        /** Raw clock calculation for callers that already supply the alarm time. */
        fun computeNextTriggerMillis(time: String, days: List<Int>, now: ZonedDateTime): Long? =
            DepartureTiming.nextClockTime(time, days, now)?.toInstant()?.toEpochMilli()
    }
}
