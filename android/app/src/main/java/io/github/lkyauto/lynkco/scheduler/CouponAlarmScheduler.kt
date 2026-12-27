package io.github.lkyauto.lynkco.scheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import io.github.lkyauto.lynkco.protocol.ProtocolRuntimeState
import io.github.lkyauto.lynkco.state.ALLOWED_COUPON_INTERVAL_HOURS
import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.LegalConsentCoordinator
import io.github.lkyauto.lynkco.state.LynkCoClock
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZonedDateTime

class CouponAlarmScheduler(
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

    fun scheduleNext(config: AppConfig, state: ProtocolRuntimeState): Long? {
        if (!shouldSchedule(config, state)) {
            cancelAll()
            return null
        }
        val am = alarmManager ?: return null
        val nowEpochSec = System.currentTimeMillis() / 1000L
        val triggerAtMillis = computeNextTriggerMillis(
            intervalHours = config.aftersaleCouponIntervalHours,
            lastCheckAtIso = state.lastCouponCheckAtIso,
            retryAfterEpochSec = state.aftersaleCouponState.retryAfterEpochSec,
            nowEpochSec = nowEpochSec
        )
        val pi = createPendingIntent()
        scheduleWakeupAlarm(am, triggerAtMillis, pi)
        return triggerAtMillis
    }

    fun cancelAll() {
        val am = alarmManager ?: return
        am.cancel(createPendingIntent())
    }

    private fun scheduleWakeupAlarm(
        am: AlarmManager,
        triggerAtMillis: Long,
        operation: PendingIntent
    ) {
        if (canScheduleExactAlarms()) {
            val exactOk = runCatching {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, operation)
            }.isSuccess
            if (exactOk) return
        }
        runCatching {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, operation)
        }
    }

    private fun createPendingIntent(): PendingIntent {
        val intent = Intent(context, CouponAlarmReceiver::class.java).apply {
            action = ACTION_COUPON_ALARM
        }
        return PendingIntent.getBroadcast(
            context,
            REQ_COUPON,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        const val ACTION_COUPON_ALARM = "io.github.lkyauto.lynkco.action.COUPON_ALARM"
        const val REQ_COUPON = 7101
        private const val DEFAULT_INTERVAL_HOURS = 24
        private const val OVERDUE_MIN_DELAY_SEC = 60L

        fun shouldSchedule(config: AppConfig, state: ProtocolRuntimeState): Boolean {
            return config.connectionMode != io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED &&
                LegalConsentCoordinator.shouldArmBackgroundScheduling(config) &&
                config.aftersaleCouponAutoEnabled &&
                !state.loggedOut &&
                !state.authInvalid
        }

        fun computeNextTriggerMillis(
            intervalHours: Int,
            lastCheckAtIso: String,
            retryAfterEpochSec: Long?,
            nowEpochSec: Long
        ): Long {
            if (retryAfterEpochSec != null && retryAfterEpochSec > nowEpochSec) {
                return retryAfterEpochSec * 1000L
            }
            val safeIntervalHours = if (intervalHours in ALLOWED_COUPON_INTERVAL_HOURS) {
                intervalHours
            } else {
                DEFAULT_INTERVAL_HOURS
            }
            val baseEpochSec = parseIsoEpochSec(lastCheckAtIso) ?: nowEpochSec
            val targetEpochSec = baseEpochSec + safeIntervalHours * 3600L
            val effectiveEpochSec = if (targetEpochSec > nowEpochSec) {
                targetEpochSec
            } else {
                nowEpochSec + OVERDUE_MIN_DELAY_SEC
            }
            return effectiveEpochSec * 1000L
        }

        private fun parseIsoEpochSec(rawIso: String): Long? {
            val cleaned = rawIso.trim()
            if (cleaned.isEmpty()) return null
            return runCatching { OffsetDateTime.parse(cleaned).toEpochSecond() }
                .recoverCatching { ZonedDateTime.parse(cleaned).toEpochSecond() }
                .recoverCatching { Instant.parse(cleaned).epochSecond }
                .recoverCatching {
                    LocalDateTime.parse(cleaned).atZone(LynkCoClock.CHINA_ZONE).toEpochSecond()
                }
                .getOrNull()
        }
    }
}
