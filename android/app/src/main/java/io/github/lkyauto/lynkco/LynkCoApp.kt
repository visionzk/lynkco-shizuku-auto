package io.github.lkyauto.lynkco

import android.app.Application
import io.github.lkyauto.lynkco.calibration.WeChatCalibrationSession
import io.github.lkyauto.lynkco.ota.ApkInstaller
import io.github.lkyauto.lynkco.scheduler.AutomationForegroundService
import io.github.lkyauto.lynkco.scheduler.AutomationServiceHooks
import io.github.lkyauto.lynkco.scheduler.DailyAlarmScheduler
import io.github.lkyauto.lynkco.scheduler.KeepAliveStatus
import io.github.lkyauto.lynkco.state.LegalConsentCoordinator
import io.github.lkyauto.lynkco.ui.OemGuideHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

class LynkCoApp : Application() {

    private var _container: AppContainer? = null
    val container: AppContainer
        get() = checkNotNull(_container) { "AppContainer is only initialized in the main process" }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        val procName = runCatching { getProcessName() }.getOrNull()
        // CRITICAL: Never initialize UI/container/stores inside Shizuku's remote UserService process
        if (!OemGuideHelper.isMainProcess(packageName, procName)) {
            return
        }

        val c = AppContainer(this)
        _container = c

        WeChatCalibrationSession.activeSessionProvider = { c.calibrationSession }

        AutomationServiceHooks.isCloudLinkedMode = {
            c.configStore.load().connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED
        }
        AutomationServiceHooks.runWorkflow = { _, options, onProgress ->
            val cfg = c.configStore.load()
            if (cfg.connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) {
                null
            } else {
                c.executionDispatcher.run(options = options, onStageProgress = onProgress)
            }
        }
        AutomationServiceHooks.runCouponScan = { _ ->
            val cfg = c.configStore.load()
            if (LegalConsentCoordinator.shouldArmBackgroundScheduling(cfg) && cfg.aftersaleCouponAutoEnabled) {
                c.couponController.claimAftersaleCoupons(scheduled = true)
                val freshCfg = c.configStore.load()
                val freshState = c.protocolStateStore.load()
                c.couponAlarmScheduler.scheduleNext(freshCfg, freshState)
            } else {
                c.couponAlarmScheduler.cancelAll()
            }
        }
        AutomationServiceHooks.scheduleFollowingDeparture = {
            val cfg = c.configStore.load()
            if (LegalConsentCoordinator.shouldArmBackgroundScheduling(cfg)) {
                c.departureAlarmScheduler.scheduleNext(cfg.departurePlan, catchUp = false)
            } else {
                c.departureAlarmScheduler.cancelAll()
            }
        }
        AutomationServiceHooks.runDeparturePlan = { _ ->
            try {
                if (LegalConsentCoordinator.shouldArmBackgroundScheduling(c.configStore.load())) {
                    c.remoteControlController.runScheduledDepartureIfDue()
                }
            } finally {
                AutomationServiceHooks.scheduleFollowingDeparture?.invoke()
            }
        }
        AutomationServiceHooks.onAlarmStartedReschedule = {
            val cfg = c.configStore.load()
            if (LegalConsentCoordinator.shouldArmBackgroundScheduling(cfg) && cfg.scheduleEnabled) {
                c.alarmScheduler.scheduleNextDaily(cfg) { assignedMin ->
                    c.configStore.update { it.copy(nextDynamicTriggerMinuteOfDay = assignedMin) }
                }
            }
        }
        AutomationServiceHooks.onTransientFailureRetry = { _, _, _ ->
            val cfg = c.configStore.load()
            if (LegalConsentCoordinator.shouldArmBackgroundScheduling(cfg) && cfg.retryOnceOnTransientError) {
                c.alarmScheduler.scheduleTransientRetry(cfg)
            }
        }
        AutomationServiceHooks.getKeepAliveStatus = {
            val cfg = c.configStore.load()
            val allowed = LegalConsentCoordinator.shouldArmBackgroundScheduling(cfg)
            val summary = if (allowed && cfg.scheduleEnabled) {
                val (effH, effM) = DailyAlarmScheduler.resolveEffectiveHourMinute(cfg)
                val triggerAt = DailyAlarmScheduler.computeNextTriggerMillis(
                    effH,
                    effM,
                    ZonedDateTime.now()
                )
                val dt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(triggerAt), ZoneId.systemDefault())
                val modeTag = if (DailyAlarmScheduler.isDynamicScheduleEffective(cfg)) "动态错峰" else "防杀后台已开启"
                "下次定时：${dt.format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))}（$modeTag）"
            } else {
                "每日定时未开启（仅保持后台常驻）"
            }
            KeepAliveStatus(enabled = allowed && cfg.keepAliveEnabled, scheduleSummary = summary)
        }
        AutomationServiceHooks.onSystemReschedule = {
            val cfg = c.configStore.load()
            val st = c.protocolStateStore.load()
            if (LegalConsentCoordinator.shouldArmBackgroundScheduling(cfg)) {
                if (cfg.scheduleEnabled) {
                    c.alarmScheduler.scheduleNextDaily(cfg) { assignedMin ->
                        c.configStore.update { it.copy(nextDynamicTriggerMinuteOfDay = assignedMin) }
                    }
                }
                c.couponAlarmScheduler.scheduleNext(cfg, st)
                c.departureAlarmScheduler.scheduleNext(cfg.departurePlan)
                AutomationForegroundService.syncKeepAlive(this, cfg.keepAliveEnabled)
            } else {
                c.alarmScheduler.cancelAll()
                c.couponAlarmScheduler.cancelAll()
                c.departureAlarmScheduler.cancelAll()
                AutomationForegroundService.syncKeepAlive(this, false)
            }
            runCatching { c.accessibilityGuard.recoverPendingCleanupIfNeeded() }
            runCatching {
                ApkInstaller.cleanupStaleCache(
                    otaDir = c.otaCacheDir,
                    maxAgeMillis = 24L * 60L * 60L * 1000L
                )
            }
        }

        appScope.launch {
            val cfg = c.configStore.load()
            val st = c.protocolStateStore.load()
            if (cfg.connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) {
                c.alarmScheduler.cancelAll()
                c.couponAlarmScheduler.cancelAll()
                c.departureAlarmScheduler.cancelAll()
                AutomationForegroundService.syncKeepAlive(this@LynkCoApp, false)
            } else if (LegalConsentCoordinator.shouldAutoArmOnAppLaunch(cfg)) {
                if (cfg.scheduleEnabled) {
                    c.alarmScheduler.scheduleNextDaily(cfg) { assignedMin ->
                        c.configStore.update { it.copy(nextDynamicTriggerMinuteOfDay = assignedMin) }
                    }
                }
                c.couponAlarmScheduler.scheduleNext(cfg, st)
                c.departureAlarmScheduler.scheduleNext(cfg.departurePlan)
                if (cfg.keepAliveEnabled) {
                    AutomationForegroundService.syncKeepAlive(this@LynkCoApp, true)
                }
            }
            runCatching { c.accessibilityGuard.recoverPendingCleanupIfNeeded() }
            runCatching {
                ApkInstaller.cleanupStaleCache(
                    otaDir = c.otaCacheDir,
                    maxAgeMillis = 24L * 60L * 60L * 1000L
                )
            }
        }
    }
}
