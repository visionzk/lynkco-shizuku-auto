package io.github.lkyauto.lynkco.scheduler

import io.github.lkyauto.lynkco.protocol.DeparturePlanConfig
import java.time.LocalTime
import java.time.ZonedDateTime

/** Use the departure date for weekday selection and deduplication, even when preparation starts yesterday. */
internal data class DepartureWindow(val start: ZonedDateTime, val departure: ZonedDateTime) {
    val occurrenceDate: String get() = departure.toLocalDate().toString()
    fun contains(now: ZonedDateTime) = !now.isBefore(start) && now.isBefore(departure)
}

internal object DepartureTiming {
    fun usesPhone(plan: DeparturePlanConfig): Boolean =
        plan.enabled && plan.mode in setOf("cloud_only", "native_fallback") &&
            plan.hasAnyLocalComfortAction() &&
            (plan.localFallbackActive || plan.mode == "native_fallback" && plan.nativeStatus == "synced")

    fun triggerTime(plan: DeparturePlanConfig): String? =
        parseTime(plan.time)?.minusMinutes(plan.durationMin.coerceIn(5, 30).toLong())?.toString()

    private fun parseTime(value: String): LocalTime? {
        val text = value.trim()
        if (text.length != 5 || text[2] != ':') return null
        return runCatching { LocalTime.parse(text) }.getOrNull()
    }

    fun next(
        plan: DeparturePlanConfig,
        now: ZonedDateTime,
        catchUp: Boolean = true
    ): DepartureWindow? {
        if (!usesPhone(plan)) return null
        return findWindow(plan.time, plan.days, now, plan.durationMin.coerceIn(5, 30).toLong(), plan.lastLocalRunDate, catchUp)
    }

    fun nextClockTime(time: String, days: List<Int>, now: ZonedDateTime): ZonedDateTime? =
        findWindow(time, days, now, 0, "", catchUp = false)?.departure

    private fun findWindow(
        value: String, days: List<Int>, now: ZonedDateTime, lead: Long, lastDate: String, catchUp: Boolean
    ): DepartureWindow? {
        val time = parseTime(value) ?: return null
        // +8 covers next week's cross-midnight occurrence after an already-claimed window.
        for (offset in 0L..8L) {
            val day = now.toLocalDate().plusDays(offset)
            if (day.dayOfWeek.value !in days || lastDate == day.toString()) continue
            val departure = day.atTime(time).atZone(now.zone)
            val window = DepartureWindow(departure.minusMinutes(lead), departure)
            if (window.start.isAfter(now) || (catchUp && window.contains(now))) return window
        }
        return null
    }

    fun due(plan: DeparturePlanConfig, now: ZonedDateTime): DepartureWindow? =
        next(plan, now)?.takeIf { it.contains(now) }
}
