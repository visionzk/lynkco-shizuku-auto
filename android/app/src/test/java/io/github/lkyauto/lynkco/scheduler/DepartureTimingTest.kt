package io.github.lkyauto.lynkco.scheduler

import io.github.lkyauto.lynkco.protocol.DeparturePlanConfig
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.*
import org.junit.Test

class DepartureTimingTest {
    private val monday = ZonedDateTime.of(2026, 12, 14, 8, 0, 0, 0, ZoneId.of("Asia/Shanghai"))
    private val plan = DeparturePlanConfig(
        enabled = true, mode = "native_fallback", time = "08:00", days = listOf(1),
        durationMin = 15, acEnabled = true, localFallbackActive = true
    )

    @Test fun eightOClockDepartureStartsAtSevenFortyFiveAndStopsAtEight() {
        val start = monday.minusMinutes(15)
        assertEquals("07:45", DepartureTiming.triggerTime(plan))
        assertEquals(start, DepartureTiming.next(plan, start.minusMinutes(1))?.start)
        assertNull(DepartureTiming.due(plan, start.minusNanos(1)))
        assertNotNull(DepartureTiming.due(plan, start))
        assertNotNull(DepartureTiming.due(plan, start.plusMinutes(8)))
        assertNotNull(DepartureTiming.due(plan, monday.minusNanos(1)))
        assertNull(DepartureTiming.due(plan, monday))
        assertEquals(start.plusWeeks(1), DepartureTiming.next(plan, monday)?.start)
        assertEquals(start.plusWeeks(1), DepartureTiming.next(plan, start, catchUp = false)?.start)
    }

    @Test fun claimedOccurrenceCannotFireAgainEvenOnProcessRestart() {
        val claimed = plan.copy(lastLocalRunDate = "2026-12-14")
        assertNull(DepartureTiming.due(claimed, monday.minusMinutes(5)))
        assertEquals(monday.plusDays(7), DepartureTiming.next(claimed, monday.minusMinutes(5))?.departure)
    }

    @Test fun midnightPreparationUsesTheDepartureWeekdayNotTheAlarmWeekday() {
        val night = plan.copy(time = "00:05")
        val sunday = monday.minusHours(8).minusMinutes(10)
        assertEquals("23:50", DepartureTiming.triggerTime(night))
        assertEquals(sunday, DepartureTiming.next(night, sunday.minusSeconds(1))?.start)
        assertEquals("2026-12-14", DepartureTiming.due(night, sunday)?.occurrenceDate)
        assertEquals("2026-12-14", DepartureTiming.due(night, sunday.plusMinutes(11))?.occurrenceDate)
        assertNull(DepartureTiming.due(night, sunday.plusMinutes(15)))
        assertNull(DepartureTiming.due(night.copy(days = listOf(7)), sunday))
        val claimed = night.copy(lastLocalRunDate = "2026-12-14")
        assertEquals(sunday.plusDays(7), DepartureTiming.next(claimed, sunday)?.start)
    }

    @Test fun onlyEnabledLocalComfortPlansAreArmed() {
        val whenDue = monday.minusMinutes(12)
        assertNotNull(DepartureTiming.due(plan.copy(localFallbackActive = false, nativeStatus = "synced"), whenDue))
        assertNotNull(DepartureTiming.due(plan.copy(mode = "cloud_only"), whenDue))
        assertNull(DepartureTiming.due(plan.copy(days = listOf(2)), whenDue))
        listOf(
            plan.copy(mode = "native_only"), plan.copy(enabled = false),
            plan.copy(acEnabled = false, batteryWarm = true), plan.copy(mode = "other"),
            plan.copy(time = "bad"), plan.copy(time = "24:00"), plan.copy(days = emptyList()),
            plan.copy(localFallbackActive = false, nativeStatus = "failed")
        ).forEach { assertNull(DepartureTiming.next(it, whenDue)) }
    }

    @Test fun obeysSelectedLeadTimeAndLocalTimeZone() {
        for (minutes in listOf(5, 10, 15, 20, 30)) {
            val next = DepartureTiming.next(plan.copy(durationMin = minutes), monday.minusHours(1))
            assertEquals(monday.minusMinutes(minutes.toLong()), next?.start)
        }
        val la = monday.withZoneSameLocal(ZoneId.of("America/Los_Angeles"))
        assertEquals(la.minusMinutes(15), DepartureTiming.next(plan, la.minusHours(1))?.start)
    }
}
