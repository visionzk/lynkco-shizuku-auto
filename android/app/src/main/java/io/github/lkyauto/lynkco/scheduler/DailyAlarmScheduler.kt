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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class DailyAlarmScheduler(
    private val context: Context,
    private val currentConfig: (() -> AppConfig)? = null
) {
    private val alarmManager: AlarmManager?
        get() = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

    private val store by lazy { context.getSharedPreferences("daily_alarm_receipts", Context.MODE_PRIVATE) }
    private val json = Json { ignoreUnknownKeys = true }
    private val receipt = MutableStateFlow(runCatching {
        json.decodeFromString<DailyAlarmState>(store.getString("state", null).orEmpty())
    }.getOrDefault(DailyAlarmState()))
    val state: StateFlow<DailyAlarmState> = receipt.asStateFlow()
    private val rng = SecureRandom()

    private fun save(next: DailyAlarmState) {
        if (receipt.value == next) return
        store.edit().putString("state", json.encodeToString(next)).apply()
        receipt.value = next
    }

    fun canScheduleExactAlarms(): Boolean {
        val am = alarmManager ?: return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S || runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
    }

    @Synchronized
    fun scheduleNextDaily(config: AppConfig, nowMillis: Long = System.currentTimeMillis()): Long? {
        val cfg = currentConfig?.invoke() ?: config
        if (!DailyTiming.canArm(cfg)) {
            cancelAll()
            return null
        }
        val now = Instant.ofEpochMilli(nowMillis).atZone(ZoneId.systemDefault())
        val key = DailyTiming.key(cfg, now.zone)
        var old = receipt.value
        val next = DailyTiming.next(cfg, old, now, rng)
        if (old.key != key || !cfg.retryOnceOnTransientError) {
            cancel(REQ_RETRY)
            old = old.copy(retryAt = 0L, lastDailyAt = if (old.key == key) old.lastDailyAt else 0L)
        } else if (old.retryAt > 0L) {
            // Android removes alarms on reboot. Restore a pending retry without extending its delay.
            if (old.retryAt < now.toLocalDate().atStartOfDay(now.zone).toInstant().toEpochMilli() ||
                old.retryAt >= next || register(REQ_RETRY, old.retryAt, key) == null
            ) {
                cancel(REQ_RETRY)
                old = old.copy(retryAt = 0L)
            }
        }
        if (old.key == key && old.nextAt in 1L until nowMillis && old.nextAt != next &&
            old.nextAt > old.lastDailyAt) {
            // If the system never delivered it, don't replace the evidence with just tomorrow's time.
            old = old.copy(missedAt = old.nextAt)
        }
        val exact = register(REQ_DAILY, next, key)
        if (exact == null) cancel(REQ_DAILY)
        save(old.copy(key = key, nextAt = if (exact == null) 0L else next,
            exact = exact == true, failed = exact == null))
        return next.takeIf { exact != null }
    }

    @Synchronized
    fun scheduleTransientRetry(config: AppConfig, nowMillis: Long = System.currentTimeMillis()): Long? {
        val cfg = currentConfig?.invoke() ?: config
        val old = receipt.value
        if (!DailyTiming.canArm(cfg) || !cfg.retryOnceOnTransientError ||
            old.key != DailyTiming.key(cfg, ZoneId.systemDefault())) return null
        val at = nowMillis + cfg.retryDelayMinutes.coerceIn(5, 180) * 60_000L
        val zone = ZoneId.systemDefault()
        if (Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate() != Instant.ofEpochMilli(at).atZone(zone).toLocalDate() ||
            (old.nextAt > 0 && at >= old.nextAt)) return null
        if (register(REQ_RETRY, at, old.key) == null) return null
        save(old.copy(retryAt = at))
        return at
    }

    @Synchronized
    fun scheduleProbe(config: AppConfig, nowMillis: Long = System.currentTimeMillis()): Boolean {
        val cfg = currentConfig?.invoke() ?: config
        if (!DailyTiming.canArm(cfg)) return false
        val at = nowMillis + 60_000L
        val registered = register(REQ_PROBE, at, "") != null
        save(receipt.value.copy(probeAt = if (registered) at else 0L,
            probeResult = if (registered) "" else "自检闹钟登记失败，请检查闹钟权限"))
        return registered
    }

    @Synchronized
    fun receive(config: AppConfig, intent: Intent, nowMillis: Long = System.currentTimeMillis()): Boolean {
        val cfg = currentConfig?.invoke() ?: config
        val old = receipt.value
        val expected = intent.getLongExtra(EXTRA_EXPECTED, 0L)
        if (!DailyTiming.canArm(cfg) || expected <= 0L || expected > nowMillis) return false
        if (intent.action == ACTION_DAILY_PROBE) {
            if (expected != old.probeAt) return false
            save(old.copy(probeAt = 0L, probeResult = "自检闹钟已触发，等待后台服务启动"))
            return true
        }
        if (intent.action != ACTION_DAILY_ALARM) return false
        val zone = ZoneId.systemDefault()
        val key = DailyTiming.key(cfg, zone)
        if (intent.getStringExtra(EXTRA_KEY) != key || old.key != key) return false
        fun day(time: Long) = Instant.ofEpochMilli(time).atZone(zone).toLocalDate()
        val retry = intent.getBooleanExtra(EXTRA_IS_RETRY, false)
        if (retry && (!cfg.retryOnceOnTransientError || expected != old.retryAt)) return false
        if (!retry && old.lastDailyAt > 0L && day(old.lastDailyAt) == day(nowMillis)) return false
        // A cold process may have scheduled tomorrow before receiving today's delayed broadcast.
        if (!retry && old.nextAt != expected && (old.nextAt <= 0L || day(old.nextAt) <= day(nowMillis))) return false
        if (day(expected) != day(nowMillis)) {
            if (retry) save(old.copy(retryAt = 0L)) else scheduleNextDaily(cfg, nowMillis)
            return false
        }
        save(old.copy(
            receivedAt = nowMillis, missedAt = 0L, lastIsRetry = retry, outcome = "闹钟已触发，等待后台启动",
            retryAt = 0L, lastDailyAt = if (retry) old.lastDailyAt else nowMillis,
            nextAt = if (retry || old.nextAt != expected) old.nextAt else 0L
        ))
        if (!retry) {
            cancel(REQ_RETRY)
            // Arm the following day even when Android subsequently blocks the foreground service.
            scheduleNextDaily(cfg, nowMillis)
        }
        return true
    }

    @Synchronized
    fun markResult(probe: Boolean, result: String) {
        val old = receipt.value
        save(if (probe) old.copy(probeResult = result) else old.copy(outcome = result))
    }

    @Synchronized
    fun cancelAll() {
        cancel(REQ_DAILY)
        cancel(REQ_RETRY)
        cancel(REQ_PROBE)
        val old = receipt.value
        save(old.copy(key = "", nextAt = 0L, exact = false, failed = false, lastDailyAt = 0L, retryAt = 0L,
            probeAt = 0L, probeResult = if (old.probeAt > 0L) "定时已关闭，自检已取消" else old.probeResult))
    }

    private fun cancel(id: Int) {
        runCatching {
            val intent = createPendingIntent(id, 0L, "", PendingIntent.FLAG_NO_CREATE) ?: return
            alarmManager?.cancel(intent)
            intent.cancel()
        }
    }

    /** true = alarm clock, false = inexact fallback, null = neither call succeeded. */
    private fun register(id: Int, at: Long, key: String): Boolean? {
        val am = alarmManager ?: return null
        val operation = runCatching { createPendingIntent(id, at, key, PendingIntent.FLAG_UPDATE_CURRENT) }
            .getOrNull() ?: return null
        if (canScheduleExactAlarms() && runCatching {
                val show = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                    PendingIntent.getActivity(context, REQ_SHOW, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                }
                am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), operation)
            }.isSuccess
        ) return true
        return runCatching {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation)
            false
        }.getOrNull()
    }

    private fun createPendingIntent(id: Int, at: Long, key: String, flags: Int): PendingIntent? {
        val intent = Intent(context, DailyAlarmReceiver::class.java).apply {
            action = if (id == REQ_PROBE) ACTION_DAILY_PROBE else ACTION_DAILY_ALARM
            putExtra(EXTRA_IS_RETRY, id == REQ_RETRY)
            putExtra(EXTRA_EXPECTED, at)
            putExtra(EXTRA_KEY, key)
        }
        return PendingIntent.getBroadcast(context, id, intent, flags or PendingIntent.FLAG_IMMUTABLE)
    }

    companion object {
        const val ACTION_DAILY_ALARM = "io.github.lkyauto.lynkco.action.DAILY_ALARM"
        const val ACTION_DAILY_PROBE = "io.github.lkyauto.lynkco.action.DAILY_PROBE"
        const val EXTRA_IS_RETRY = "extra_is_retry"
        internal const val EXTRA_EXPECTED = "expected_at"
        internal const val EXTRA_KEY = "daily_key"
        private const val REQ_PROBE = 7004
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
