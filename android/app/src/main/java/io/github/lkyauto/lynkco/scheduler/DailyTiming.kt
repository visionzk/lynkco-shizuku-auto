package io.github.lkyauto.lynkco.scheduler

import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.LegalConsentCoordinator
import io.github.lkyauto.lynkco.state.RunRecord
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Random

/** Local scheduling receipts. No account data, network responses or task inputs. */
@Serializable
data class DailyAlarmState(
    val key: String = "",
    val nextAt: Long = 0L,
    val exact: Boolean = false,
    val failed: Boolean = false,
    val lastDailyAt: Long = 0L,
    val retryAt: Long = 0L,
    val receivedAt: Long = 0L,
    val missedAt: Long = 0L,
    val lastIsRetry: Boolean = false,
    val outcome: String = "",
    val probeAt: Long = 0L,
    val probeResult: String = ""
) {
    fun nextText(config: AppConfig, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
        if (config.connectionMode == ConnectionMode.CLOUD_LINKED) return "云端托管"
        if (!config.scheduleEnabled) return "未开启定时"
        if (!LegalConsentCoordinator.shouldArmBackgroundScheduling(config)) return "定时未启用，请先完成设置"
        if (key != DailyTiming.key(config, zone)) return "等待登记闹钟"
        if (failed) return "闹钟登记失败，请检查权限"
        if (nextAt <= 0L) return "等待登记闹钟"
        val mode = if (DailyAlarmScheduler.isDynamicScheduleEffective(config)) "${config.scheduleWindowMode.label} · " else ""
        val suffix = when {
            now >= nextAt -> " · 待触发"
            !exact -> " · 可能延迟"
            else -> ""
        }
        return mode + formatTime(nextAt, zone).take(11) + suffix
    }

    fun lastText(zone: ZoneId = ZoneId.systemDefault()): String {
        if (missedAt > receivedAt) return "原计划 ${formatTime(missedAt, zone)} · 未收到闹钟，请检查权限并运行定时自检"
        if (receivedAt == 0L) return ""
        val label = if (lastIsRetry) "上次重试" else "上次定时"
        return "$label ${formatTime(receivedAt, zone)} · $outcome"
    }

    fun probeText(now: Long = System.currentTimeMillis()): String = when {
        probeAt <= 0L -> probeResult
        now < probeAt -> "自检计划于 ${formatTime(probeAt)} 触发，可锁屏等待"
        else -> "自检已到时，尚未收到系统闹钟，请检查闹钟权限和后台限制"
    }

    companion object {
        fun formatTime(value: Long, zone: ZoneId = ZoneId.systemDefault()): String =
            Instant.ofEpochMilli(value).atZone(zone).format(DateTimeFormatter.ofPattern("MM-dd HH:mm:ss"))
    }
}

internal object DailyTiming {
    fun key(config: AppConfig, zone: ZoneId): String {
        val time = if (DailyAlarmScheduler.isDynamicScheduleEffective(config)) config.scheduleWindowMode.name
            else "${config.scheduleHour}:${config.scheduleMinute}"
        return "${config.executionMode}|$time|${zone.id}"
    }

    fun canArm(config: AppConfig) = config.scheduleEnabled && LegalConsentCoordinator.shouldArmBackgroundScheduling(config)

    /** Reuse the complete instant until delivery. Settings edits and process recreation must not redraw it. */
    fun next(config: AppConfig, state: DailyAlarmState, now: ZonedDateTime, rng: Random): Long {
        val zone = now.zone
        val today = now.toLocalDate()
        val samePlan = state.key == key(config, zone)
        val dynamic = DailyAlarmScheduler.isDynamicScheduleEffective(config)
        val currentMinute = now.hour * 60 + now.minute
        val window = config.scheduleWindowMode
        val start = if (dynamic) window.startMinute else
            config.scheduleHour.coerceIn(0, 23) * 60 + config.scheduleMinute.coerceIn(0, 59)
        val end = if (dynamic) window.endMinute else start
        fun date(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
        fun at(day: LocalDate, minute: Int) = day.atTime(minute / 60, minute % 60).atZone(zone).toInstant().toEpochMilli()
        val firedToday = samePlan && state.lastDailyAt > 0L && date(state.lastDailyAt) == today
        if (samePlan && state.nextAt > 0L) {
            val planned = Instant.ofEpochMilli(state.nextAt).atZone(zone)
            val day = planned.toLocalDate()
            val valid = planned.hour * 60 + planned.minute in start..end
            if (valid && day == today.plusDays(1)) return state.nextAt
            if (valid && !firedToday && day == today) {
                if (planned.isAfter(now)) return state.nextAt
                // An exact/inexact broadcast can already be in flight on process startup.
                // Keep its identity. Never turn a past, previously unregistered time into a catch-up.
                if (currentMinute <= end) return state.nextAt
            }
        }
        val tomorrow = firedToday || currentMinute > end
        val day = if (tomorrow) today.plusDays(1) else today
        if (!dynamic) return at(day, start)
        val from = if (tomorrow || currentMinute < start) start else minOf(end, currentMinute + 1)
        // 2.0.4 saved only a minute, without a date. Reuse it on first upgrade if it is still in range.
        val legacy = config.nextDynamicTriggerMinuteOfDay?.takeIf { state.key.isEmpty() && it in from..end }
        val minute = legacy ?: if (from == start) DailyAlarmScheduler.pickRandomMinuteInWindow(window, rng)
            else from + rng.nextInt(end - from + 1)
        return at(day, minute)
    }

    fun outcome(record: RunRecord?): String = when {
        record == null -> "未执行，请检查连接与定时设置"
        record.status == "busy" -> "有其他任务在运行，本次未执行"
        record.status == "skipped" && record.shareVerificationRequired -> "分享待验证，未重复提交"
        record.status == "skipped" && (record.signNeedsCheck || record.shareStatus in setOf("reported", "unconfirmed", "not_shared")) ->
            "任务待核对，未重复提交"
        record.status == "skipped" && record.signCompleted -> "今日已完成，跳过重复执行"
        record.status == "skipped" -> "已跳过，请查看执行日志"
        record.shareVerificationRequired -> "${record.signLabel} · 分享待验证"
        record.status == "success" -> "执行完成"
        record.status == "partial" -> record.stepSummary
        else -> "执行未完成，请查看执行日志"
    }
}
