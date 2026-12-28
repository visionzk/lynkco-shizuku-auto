package io.github.lkyauto.lynkco.scheduler

import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.ExecutionMode
import io.github.lkyauto.lynkco.state.RunRecord
import io.github.lkyauto.lynkco.state.ScheduleWindowMode
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Random
import org.junit.Assert.*
import org.junit.Test

class DailyTimingTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val fixed = AppConfig(
        onboardingCompleted = true, legalConsentVersion = 1,
        executionMode = ExecutionMode.PROTOCOL_API, scheduleEnabled = true,
        scheduleHour = 6, scheduleMinute = 30
    )
    private val dynamic = fixed.copy(scheduleWindowMode = ScheduleWindowMode.MORNING)
    private fun at(h: Int, m: Int, s: Int = 0, day: Int = 28) =
        ZonedDateTime.of(2026, 12, day, h, m, s, 0, zone)
    private val ZonedDateTime.ms get() = toInstant().toEpochMilli()
    private fun next(config: AppConfig, time: ZonedDateTime, state: DailyAlarmState = DailyAlarmState(), seed: Long = 0) =
        DailyTiming.next(config, state, time, Random(seed))
    private fun receipt(cfg: AppConfig, target: ZonedDateTime) =
        DailyAlarmState(key = DailyTiming.key(cfg, zone), nextAt = target.ms, exact = true)

    @Test fun fixedTimeUsesTodayThenTomorrowAndDoesNotSkipTheCurrentMinute() {
        assertEquals(at(6, 30).ms, next(fixed, at(6, 29, 59)))
        assertEquals(at(6, 30).ms, next(fixed, at(6, 30, 20)))
        val actual = next(fixed, at(8, 34))
        assertEquals(at(6, 30, day = 29).ms, actual)
        val sent = receipt(fixed, at(6, 30)).copy(nextAt = 0L, lastDailyAt = at(6, 30).ms)
        assertEquals(actual, next(fixed, at(6, 30), sent))
        val changed = fixed.copy(scheduleHour = 8, scheduleMinute = 36)
        assertEquals(at(8, 36).ms, next(changed, at(8, 34), sent))
    }

    @Test fun insideWindowEveryNewPlanUsesOnlyRemainingMinutes() {
        val selections = (1L..500L).map { seed -> next(dynamic, at(8, 34, 19), seed = seed) }
        assertTrue(selections.all { it in at(8, 35).ms..at(10, 30).ms })
        assertTrue(selections.toSet().size > 20)
        assertEquals(at(10, 30).ms, next(dynamic, at(10, 29, 59)))
        assertEquals(at(10, 30).ms, next(dynamic, at(10, 30, 24)))
        assertTrue(next(dynamic, at(10, 31)) in at(8, 30, day = 29).ms..at(10, 30, day = 29).ms)
    }

    @Test fun fullInstantSurvivesReopenUnrelatedChangesAndTheDateBoundary() {
        val plan = receipt(dynamic, at(9, 38))
        val edited = dynamic.copy(keepAliveEnabled = true, protocolDoShare = !dynamic.protocolDoShare)
        repeat(60) {
            assertEquals(plan.nextAt, next(edited, at(8, 34), plan, it.toLong()))
        }
        val tomorrow = plan.copy(nextAt = at(9, 41, day = 29).ms, lastDailyAt = at(9, 38).ms)
        assertEquals(tomorrow.nextAt, next(edited, at(9, 40), tomorrow))
        assertEquals(tomorrow.nextAt, next(edited, at(1, 0, day = 29), tomorrow))
        assertEquals(tomorrow.nextAt, next(edited, at(9, 41, day = 29), tomorrow))
    }

    @Test fun dynamicAlarmNeverDrawsAnotherTimeOnTheSameDayAfterDelivery() {
        val delivered = receipt(dynamic, at(8, 42)).copy(nextAt = 0L, lastDailyAt = at(8, 42).ms)
        repeat(500) {
            val n = next(dynamic, at(8, 42, 8), delivered, it.toLong())
            assertTrue(n in at(8, 30, day = 29).ms..at(10, 30, day = 29).ms)
        }
        val changed = dynamic.copy(scheduleWindowMode = ScheduleWindowMode.NOON)
        assertTrue(next(changed, at(8, 45), delivered) in at(11, 30).ms..at(13, 30).ms)
    }

    @Test fun previousReleaseKeepsValidAssignmentButCannotMoveAnOpenWindowToTomorrow() {
        val legacy = dynamic.copy(nextDynamicTriggerMinuteOfDay = 9 * 60 + 22)
        assertEquals(at(9,22).ms, next(legacy, at(8,34)))
        assertEquals(at(9,22,day=29).ms, next(legacy, at(13,44)))
        val expired = legacy.copy(nextDynamicTriggerMinuteOfDay = 8 * 60 + 33)
        assertTrue(next(expired, at(8,34)) in at(8,35).ms..at(10,30).ms)
        val wrongWindow = legacy.copy(nextDynamicTriggerMinuteOfDay = 425)
        assertTrue(next(wrongWindow, at(6,0)) in at(8,30).ms..at(10,30).ms)
        val active = receipt(legacy, at(10,22))
        assertEquals(active.nextAt, next(legacy, at(8,35), active))
    }

    @Test fun receiptShowsTheRegisteredSlotAndRealFallbackOrError() {
        val status = receipt(dynamic, at(9, 38))
        assertEquals("上午错峰 · 12-28 09:38", status.nextText(dynamic, at(8, 34).ms, zone))
        assertTrue(status.copy(exact = false).nextText(dynamic, at(8, 34).ms, zone).contains("可能延迟"))
        assertTrue(status.nextText(dynamic, at(9, 38).ms, zone).contains("待触发"))
        assertTrue(status.copy(failed = true, nextAt = 0L).nextText(dynamic, at(8, 34).ms, zone).contains("登记失败"))
        assertFalse(status.nextText(fixed, at(8, 34).ms, zone).contains("06:30"))
        assertTrue(status.copy(probeAt = at(8, 34).ms).probeText(at(8, 35).ms).contains("尚未收到"))
    }

    @Test fun exactAndDynamicPlanKeysSeparateModesAndTimezone() {
        assertFalse(DailyTiming.canArm(dynamic.copy(connectionMode = ConnectionMode.CLOUD_LINKED)))
        assertFalse(DailyTiming.canArm(fixed.copy(scheduleEnabled = false)))
        assertFalse(DailyTiming.canArm(fixed.copy(onboardingCompleted = false)))
        assertFalse(DailyTiming.canArm(fixed.copy(upgradeConsentDeclined = true)))
        assertTrue(DailyTiming.canArm(dynamic))
        val shizuku = dynamic.copy(executionMode = ExecutionMode.SHIZUKU_UI)
        assertEquals(at(6,30, day = 29).ms, next(shizuku, at(8,34), receipt(dynamic, at(9,38))))
        val otherZone = ZoneId.of("Europe/Paris")
        val local = at(8,34).withZoneSameInstant(otherZone)
        val remapped = Instant.ofEpochMilli(next(dynamic, local, receipt(dynamic, at(9,38)))).atZone(otherZone)
        assertTrue(remapped.hour * 60 + remapped.minute in 510..630)
    }

    @Test fun probeIsNeverDispatchedAsARealWorkflowAndBusyRetryIsBounded() {
        assertEquals(ServiceLifecyclePolicy.CommandMode.TEST_SCHEDULE,
            ServiceLifecyclePolicy.resolveCommandMode(AutomationForegroundService.ACTION_TEST_SCHEDULE, false, 0))
        assertEquals(ServiceLifecyclePolicy.CommandMode.STOP_IMMEDIATELY,
            ServiceLifecyclePolicy.resolveCommandMode(AutomationForegroundService.ACTION_TEST_SCHEDULE, true, 0, true))
        val r = RunRecord("fake", "now", "busy", engineMode = "PROTOCOL_API")
        assertTrue(ServiceLifecyclePolicy.shouldRetryDaily(r, true, false))
        assertFalse(ServiceLifecyclePolicy.shouldRetryDaily(r, false, false))
        assertFalse(ServiceLifecyclePolicy.shouldRetryDaily(r, true, true))
        assertTrue(DailyTiming.outcome(r).contains("未执行"))
        val skipped = r.copy(status = "skipped", signStatus = "already_signed", shareStatus = "verification_required")
        assertTrue(DailyTiming.outcome(skipped).contains("分享待验证"))
        assertFalse(ServiceLifecyclePolicy.shouldRetryDaily(skipped, true, false))
    }
}
