package io.github.lkyauto.lynkco.scheduler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class ExtendedSchedulerTest {

    @Test
    fun couponComputeNextTriggerSupportsAllAllowedIntervalsAndFallback() {
        val nowSec = 1_700_000_000L

        for (hours in listOf(6, 12, 24, 72, 168)) {
            val trigger = CouponAlarmScheduler.computeNextTriggerMillis(
                intervalHours = hours,
                lastCheckAtIso = "",
                retryAfterEpochSec = null,
                nowEpochSec = nowSec
            )
            assertEquals(
                "Interval ${hours}h mismatch",
                (nowSec + hours * 3600L) * 1000L,
                trigger
            )
        }

        // Invalid intervals fall back to 24h
        for (invalidHours in listOf(-1, 0, 2, 48, 99, 336)) {
            val trigger = CouponAlarmScheduler.computeNextTriggerMillis(
                intervalHours = invalidHours,
                lastCheckAtIso = "",
                retryAfterEpochSec = null,
                nowEpochSec = nowSec
            )
            assertEquals(
                "Invalid interval $invalidHours should fall back to 24h",
                (nowSec + 24L * 3600L) * 1000L,
                trigger
            )
        }
    }

    @Test
    fun couponComputeNextTriggerPrioritizesRetryBackoffOverIntervalAndLastCheck() {
        val nowSec = 1_700_000_000L
        val retryAfterSec = nowSec + 1800L // 30-minute gateway 502 backoff

        // Future retryAfterEpochSec takes precedence regardless of interval or lastCheckAtIso
        for (hours in listOf(6, 12, 24, 72, 168)) {
            val trigger = CouponAlarmScheduler.computeNextTriggerMillis(
                intervalHours = hours,
                lastCheckAtIso = "2023-11-14T22:00:00Z",
                retryAfterEpochSec = retryAfterSec,
                nowEpochSec = nowSec
            )
            assertEquals(retryAfterSec * 1000L, trigger)
        }

        // Expired retryAfterEpochSec is ignored and normal schedule applies
        val normalTrigger = CouponAlarmScheduler.computeNextTriggerMillis(
            intervalHours = 12,
            lastCheckAtIso = "",
            retryAfterEpochSec = nowSec - 1L,
            nowEpochSec = nowSec
        )
        assertEquals((nowSec + 12L * 3600L) * 1000L, normalTrigger)
    }

    @Test
    fun departureComputeNextTriggerHandlesSameDayFuturePassedAndWeekBoundary() {
        val zone = ZoneId.of("Asia/Shanghai")

        // Same-day future: Monday 2026-12-21 07:00 -> 2026-12-21 07:30
        val monMorning = ZonedDateTime.of(2026, 12, 21, 7, 0, 0, 0, zone)
        assertEquals(
            ZonedDateTime.of(2026, 12, 21, 7, 30, 0, 0, zone).toInstant().toEpochMilli(),
            DepartureAlarmScheduler.computeNextTriggerMillis("07:30", listOf(1, 3, 5), monMorning)
        )

        // Exact minute boundary is not "after" -> advances to next matching weekday (Wednesday)
        val monExact = ZonedDateTime.of(2026, 12, 21, 7, 30, 0, 0, zone)
        assertEquals(
            ZonedDateTime.of(2026, 12, 23, 7, 30, 0, 0, zone).toInstant().toEpochMilli(),
            DepartureAlarmScheduler.computeNextTriggerMillis("07:30", listOf(1, 3, 5), monExact)
        )

        // Same-day passed -> next matching weekday
        val monPassed = ZonedDateTime.of(2026, 12, 21, 8, 15, 0, 0, zone)
        assertEquals(
            ZonedDateTime.of(2026, 12, 23, 7, 30, 0, 0, zone).toInstant().toEpochMilli(),
            DepartureAlarmScheduler.computeNextTriggerMillis("07:30", listOf(1, 3, 5), monPassed)
        )

        // Wrap-around across week (and year) boundary: Sat 2026-12-26 09:00, days=[1,5] -> Mon 2026-12-28 07:30
        val satMorning = ZonedDateTime.of(2026, 12, 26, 9, 0, 0, 0, zone)
        assertEquals(
            ZonedDateTime.of(2026, 12, 28, 7, 30, 0, 0, zone).toInstant().toEpochMilli(),
            DepartureAlarmScheduler.computeNextTriggerMillis("07:30", listOf(1, 5), satMorning)
        )

        // Wrap-around across year boundary: Tue 2026-12-29 10:00, days=[1] -> Mon 2027-01-04 06:45
        val tueLateDec = ZonedDateTime.of(2026, 12, 29, 10, 0, 0, 0, zone)
        assertEquals(
            ZonedDateTime.of(2027, 1, 4, 6, 45, 0, 0, zone).toInstant().toEpochMilli(),
            DepartureAlarmScheduler.computeNextTriggerMillis("06:45", listOf(1), tueLateDec)
        )
    }

    @Test
    fun departureComputeNextTriggerReturnsNullForEmptyDaysOrInvalidTime() {
        val zone = ZoneId.of("Asia/Shanghai")
        val now = ZonedDateTime.of(2026, 12, 21, 7, 0, 0, 0, zone)

        assertNull(DepartureAlarmScheduler.computeNextTriggerMillis("07:30", emptyList(), now))
        assertNull(DepartureAlarmScheduler.computeNextTriggerMillis("07:30", listOf(0, 8, -1), now))

        for (badTime in listOf("", "7:30", "07:3", "24:00", "25:00", "12:60", "ab:cd", "07:30:00")) {
            assertNull(
                "Invalid time '$badTime' must return null",
                DepartureAlarmScheduler.computeNextTriggerMillis(badTime, listOf(1, 2, 3, 4, 5), now)
            )
        }
    }

    @Test
    fun resolveCommandModeHandlesCouponAndDepartureAcrossKeepAliveAndActiveJobs() {
        val cases = listOf(
            Triple(AutomationForegroundService.ACTION_RUN_COUPON, false, 0) to ServiceLifecyclePolicy.CommandMode.RUN_COUPON,
            Triple(AutomationForegroundService.ACTION_RUN_COUPON, true, 0) to ServiceLifecyclePolicy.CommandMode.RUN_COUPON,
            Triple(AutomationForegroundService.ACTION_RUN_COUPON, false, 2) to ServiceLifecyclePolicy.CommandMode.RUN_COUPON,
            Triple(AutomationForegroundService.ACTION_RUN_DEPARTURE, false, 0) to ServiceLifecyclePolicy.CommandMode.RUN_DEPARTURE,
            Triple(AutomationForegroundService.ACTION_RUN_DEPARTURE, true, 0) to ServiceLifecyclePolicy.CommandMode.RUN_DEPARTURE,
            Triple(AutomationForegroundService.ACTION_RUN_DEPARTURE, true, 1) to ServiceLifecyclePolicy.CommandMode.RUN_DEPARTURE
        )
        for ((input, expected) in cases) {
            val (action, keepAlive, activeJobs) = input
            val actual = ServiceLifecyclePolicy.resolveCommandMode(
                action = action,
                keepAliveEnabled = keepAlive,
                activeJobCount = activeJobs
            )
            assertEquals(expected, actual)
            assertTrue(ServiceLifecyclePolicy.isTaskCommand(actual))
        }

        assertFalse(ServiceLifecyclePolicy.isTaskCommand(ServiceLifecyclePolicy.CommandMode.ENTER_KEEP_ALIVE))
        assertFalse(ServiceLifecyclePolicy.isTaskCommand(ServiceLifecyclePolicy.CommandMode.STOP_IMMEDIATELY))
    }
}
