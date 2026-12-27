package io.github.lkyauto.lynkco.scheduler

import android.app.Service
import io.github.lkyauto.lynkco.protocol.ProtocolRuntimeState
import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.ExecutionMode
import io.github.lkyauto.lynkco.state.RunRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class ServiceLifecyclePolicyTest {

    @Test
    fun retryOnlyTransientFailuresAndNeverResubmitAChallengeOrUnsettledSign() {
        val failed = RunRecord(
            runId = "proto_test", startedAtIso = "", status = "failed",
            engineMode = ExecutionMode.PROTOCOL_API.name, error = "网络超时"
        )
        fun retry(r: RunRecord) = ServiceLifecyclePolicy.shouldRetryDaily(r, triggeredByAlarm = true, isRetry = false)
        assertTrue(retry(failed))
        assertFalse(retry(failed.copy(signStatus = "not_signed")))
        assertFalse(retry(failed.copy(signStatus = "unconfirmed")))
        assertFalse(retry(failed.copy(shareStatus = "verification_required")))
        assertFalse(retry(failed.copy(signStatus = "signed", shareStatus = "failed", error = "share.need.validate.check")))
        val partial = failed.copy(status = "partial", signStatus = "signed", signReadback = 1, shareStatus = "failed")
        assertTrue(retry(partial))
        assertFalse(ServiceLifecyclePolicy.shouldRetryDaily(partial, triggeredByAlarm = false, isRetry = false))
        assertFalse(ServiceLifecyclePolicy.shouldRetryDaily(partial, triggeredByAlarm = true, isRetry = true))
        assertFalse(retry(partial.copy(shareStatus = "verification_required")))
    }

    @Test
    fun keepAliveDisabledByDefaultInAppConfig() {
        val cfg = AppConfig()
        assertFalse("keepAliveEnabled must default to false for zero idle overhead on AOSP/Pixel", cfg.keepAliveEnabled)
    }

    @Test
    fun runDailyActionAlwaysTriggersWorkflowRegardlessOfKeepAlive() {
        assertEquals(
            ServiceLifecyclePolicy.CommandMode.RUN_WORKFLOW,
            ServiceLifecyclePolicy.resolveCommandMode(
                action = AutomationForegroundService.ACTION_RUN_DAILY,
                keepAliveEnabled = false,
                activeJobCount = 0
            )
        )
        assertEquals(
            ServiceLifecyclePolicy.CommandMode.RUN_WORKFLOW,
            ServiceLifecyclePolicy.resolveCommandMode(
                action = AutomationForegroundService.ACTION_RUN_DAILY,
                keepAliveEnabled = true,
                activeJobCount = 0
            )
        )
    }

    @Test
    fun nullRestartIntentWithKeepAliveEnabledEntersKeepAliveWithoutRunningWorkflow() {
        assertEquals(
            ServiceLifecyclePolicy.CommandMode.ENTER_KEEP_ALIVE,
            ServiceLifecyclePolicy.resolveCommandMode(
                action = null,
                keepAliveEnabled = true,
                activeJobCount = 0
            )
        )
        assertEquals(
            ServiceLifecyclePolicy.CommandMode.ENTER_KEEP_ALIVE,
            ServiceLifecyclePolicy.resolveCommandMode(
                action = AutomationForegroundService.ACTION_SYNC_KEEP_ALIVE,
                keepAliveEnabled = true,
                activeJobCount = 0
            )
        )
    }

    @Test
    fun syncWithKeepAliveDisabledStopsImmediatelyWhenIdle() {
        assertEquals(
            ServiceLifecyclePolicy.CommandMode.STOP_IMMEDIATELY,
            ServiceLifecyclePolicy.resolveCommandMode(
                action = AutomationForegroundService.ACTION_SYNC_KEEP_ALIVE,
                keepAliveEnabled = false,
                activeJobCount = 0
            )
        )
        assertEquals(
            ServiceLifecyclePolicy.CommandMode.ENTER_KEEP_ALIVE,
            ServiceLifecyclePolicy.resolveCommandMode(
                action = AutomationForegroundService.ACTION_SYNC_KEEP_ALIVE,
                keepAliveEnabled = false,
                activeJobCount = 1
            )
        )
    }

    @Test
    fun workflowFinishAndStickyModeFollowKeepAliveFlag() {
        assertTrue(ServiceLifecyclePolicy.shouldStopAfterWorkflowFinished(remainingActiveJobs = 0, keepAliveEnabled = false))
        assertFalse(ServiceLifecyclePolicy.shouldStopAfterWorkflowFinished(remainingActiveJobs = 0, keepAliveEnabled = true))
        assertFalse(ServiceLifecyclePolicy.shouldStopAfterWorkflowFinished(remainingActiveJobs = 1, keepAliveEnabled = false))

        assertEquals(Service.START_NOT_STICKY, ServiceLifecyclePolicy.startStickyMode(keepAliveEnabled = false))
        assertEquals(Service.START_STICKY, ServiceLifecyclePolicy.startStickyMode(keepAliveEnabled = true))
    }

    @Test
    fun runCouponAndRunDepartureActionsResolveRegardlessOfKeepAlive() {
        for (keepAlive in listOf(false, true)) {
            for (activeCount in listOf(0, 1)) {
                assertEquals(
                    ServiceLifecyclePolicy.CommandMode.RUN_COUPON,
                    ServiceLifecyclePolicy.resolveCommandMode(
                        action = AutomationForegroundService.ACTION_RUN_COUPON,
                        keepAliveEnabled = keepAlive,
                        activeJobCount = activeCount
                    )
                )
                assertEquals(
                    ServiceLifecyclePolicy.CommandMode.RUN_DEPARTURE,
                    ServiceLifecyclePolicy.resolveCommandMode(
                        action = AutomationForegroundService.ACTION_RUN_DEPARTURE,
                        keepAliveEnabled = keepAlive,
                        activeJobCount = activeCount
                    )
                )
            }
        }
        assertTrue(ServiceLifecyclePolicy.isTaskCommand(ServiceLifecyclePolicy.CommandMode.RUN_WORKFLOW))
        assertTrue(ServiceLifecyclePolicy.isTaskCommand(ServiceLifecyclePolicy.CommandMode.RUN_COUPON))
        assertTrue(ServiceLifecyclePolicy.isTaskCommand(ServiceLifecyclePolicy.CommandMode.RUN_DEPARTURE))
        assertFalse(ServiceLifecyclePolicy.isTaskCommand(ServiceLifecyclePolicy.CommandMode.ENTER_KEEP_ALIVE))
        assertFalse(ServiceLifecyclePolicy.isTaskCommand(ServiceLifecyclePolicy.CommandMode.STOP_IMMEDIATELY))
    }

    @Test
    fun couponTriggerMillisRespectsRetryBackoffAndIntervals() {
        val nowSec = 1_700_000_000L
        assertEquals(
            (nowSec + 1800L) * 1000L,
            CouponAlarmScheduler.computeNextTriggerMillis(
                intervalHours = 24,
                lastCheckAtIso = "",
                retryAfterEpochSec = nowSec + 1800L,
                nowEpochSec = nowSec
            )
        )
        assertEquals(
            (nowSec + 6L * 3600L) * 1000L,
            CouponAlarmScheduler.computeNextTriggerMillis(
                intervalHours = 6,
                lastCheckAtIso = "",
                retryAfterEpochSec = nowSec - 10L,
                nowEpochSec = nowSec
            )
        )
        assertEquals(
            (nowSec + 24L * 3600L) * 1000L,
            CouponAlarmScheduler.computeNextTriggerMillis(
                intervalHours = 99,
                lastCheckAtIso = "",
                retryAfterEpochSec = null,
                nowEpochSec = nowSec
            )
        )
    }

    @Test
    fun departureTriggerMillisHandlesWeekdaysAndEdgeCases() {
        val zone = ZoneId.of("Asia/Shanghai")
        // 2026-12-21 is Monday (dayOfWeek = 1)
        val mondayMorning = ZonedDateTime.of(2026, 12, 21, 7, 0, 0, 0, zone)
        val sameDay = DepartureAlarmScheduler.computeNextTriggerMillis("07:30", listOf(1, 3, 5), mondayMorning)
        assertEquals(
            ZonedDateTime.of(2026, 12, 21, 7, 30, 0, 0, zone).toInstant().toEpochMilli(),
            sameDay
        )

        val mondayAfter = ZonedDateTime.of(2026, 12, 21, 8, 0, 0, 0, zone)
        val nextWed = DepartureAlarmScheduler.computeNextTriggerMillis("07:30", listOf(1, 3, 5), mondayAfter)
        assertEquals(
            ZonedDateTime.of(2026, 12, 23, 7, 30, 0, 0, zone).toInstant().toEpochMilli(),
            nextWed
        )

        val nextWeekSameDay = DepartureAlarmScheduler.computeNextTriggerMillis("07:30", listOf(1), mondayAfter)
        assertEquals(
            ZonedDateTime.of(2026, 12, 28, 7, 30, 0, 0, zone).toInstant().toEpochMilli(),
            nextWeekSameDay
        )

        assertNull(DepartureAlarmScheduler.computeNextTriggerMillis("07:30", emptyList(), mondayMorning))
        assertNull(DepartureAlarmScheduler.computeNextTriggerMillis("25:00", listOf(1), mondayMorning))
        assertNull(DepartureAlarmScheduler.computeNextTriggerMillis("7:30", listOf(1), mondayMorning))
    }

    @Test
    fun couponShouldScheduleGuardsAgainstLoggedOutAndAuthInvalid() {
        val armedConfig = AppConfig(
            onboardingCompleted = true,
            upgradeConsentDeclined = false,
            aftersaleCouponAutoEnabled = true
        )
        assertTrue(CouponAlarmScheduler.shouldSchedule(armedConfig, ProtocolRuntimeState()))
        assertFalse(
            CouponAlarmScheduler.shouldSchedule(
                armedConfig,
                ProtocolRuntimeState(loggedOut = true)
            )
        )
        assertFalse(
            CouponAlarmScheduler.shouldSchedule(
                armedConfig,
                ProtocolRuntimeState(authInvalid = true)
            )
        )
        assertFalse(
            CouponAlarmScheduler.shouldSchedule(
                armedConfig.copy(aftersaleCouponAutoEnabled = false),
                ProtocolRuntimeState()
            )
        )
        assertFalse(
            CouponAlarmScheduler.shouldSchedule(
                armedConfig.copy(onboardingCompleted = false),
                ProtocolRuntimeState()
            )
        )
    }
}
