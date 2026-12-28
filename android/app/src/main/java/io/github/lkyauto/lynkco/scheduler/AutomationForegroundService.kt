package io.github.lkyauto.lynkco.scheduler

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.lkyauto.lynkco.R
import io.github.lkyauto.lynkco.engine.WorkflowRunOptions
import io.github.lkyauto.lynkco.notify.AndroidLocalNotifier
import io.github.lkyauto.lynkco.notify.NotifyPriority
import kotlinx.coroutines.CancellationException
import io.github.lkyauto.lynkco.state.RunRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

data class KeepAliveStatus(
    val enabled: Boolean,
    val scheduleSummary: String
)

internal object ServiceLifecyclePolicy {
    enum class CommandMode {
        RUN_WORKFLOW,
        RUN_COUPON,
        RUN_DEPARTURE,
        TEST_SCHEDULE,
        ENTER_KEEP_ALIVE,
        STOP_IMMEDIATELY
    }

    fun resolveCommandMode(
        action: String?,
        keepAliveEnabled: Boolean,
        activeJobCount: Int,
        isCloudLinked: Boolean = false
    ): CommandMode {
        if (isCloudLinked) {
            return CommandMode.STOP_IMMEDIATELY
        }
        return when (action) {
            AutomationForegroundService.ACTION_RUN_DAILY -> CommandMode.RUN_WORKFLOW
            AutomationForegroundService.ACTION_TEST_SCHEDULE -> CommandMode.TEST_SCHEDULE
            AutomationForegroundService.ACTION_RUN_COUPON -> CommandMode.RUN_COUPON
            AutomationForegroundService.ACTION_RUN_DEPARTURE -> CommandMode.RUN_DEPARTURE
            else -> if (keepAliveEnabled || activeJobCount > 0) {
                CommandMode.ENTER_KEEP_ALIVE
            } else {
                CommandMode.STOP_IMMEDIATELY
            }
        }
    }

    fun isTaskCommand(mode: CommandMode): Boolean =
        mode == CommandMode.RUN_WORKFLOW ||
            mode == CommandMode.RUN_COUPON ||
            mode == CommandMode.RUN_DEPARTURE || mode == CommandMode.TEST_SCHEDULE

    fun shouldStopAfterWorkflowFinished(
        remainingActiveJobs: Int,
        keepAliveEnabled: Boolean
    ): Boolean = remainingActiveJobs <= 0 && !keepAliveEnabled

    fun startStickyMode(keepAliveEnabled: Boolean): Int =
        if (keepAliveEnabled) Service.START_STICKY else Service.START_NOT_STICKY

    fun shouldRetryDaily(record: RunRecord, triggeredByAlarm: Boolean, isRetry: Boolean): Boolean {
        if (!triggeredByAlarm || isRetry || record.shareVerificationRequired || record.signNeedsCheck ||
            record.shareStatus in setOf("reported", "unconfirmed", "not_shared", "response_invalid")
        ) return false
        val failedStep = record.status == "failed" || record.status == "busy" ||
            (record.status == "partial" && record.shareStatus == "failed")
        return failedStep && !isNonRetryableError(record.error)
    }

    fun isNonRetryableError(error: String): Boolean {
        if (error.isBlank()) return false
        return NON_RETRYABLE_KEYWORDS.any { error.contains(it, ignoreCase = true) }
    }

    private val NON_RETRYABLE_KEYWORDS = listOf(
        "Shizuku",
        "锁屏",
        "熔断",
        "PIN",
        "登录态已失效",
        "顶下线",
        "RefreshToken",
        "未配置",
        "签名密钥",
        "账号凭据",
        "未找到有效",
        "share.need.validate.check",
        "领克要求验证分享"
    )
}

object AutomationServiceHooks {
    @Volatile
    var runWorkflow: (suspend (Context, WorkflowRunOptions, (String) -> Unit) -> RunRecord?)? = null

    @Volatile
    var runCouponScan: (suspend (Context) -> Unit)? = null

    @Volatile
    var runDeparturePlan: (suspend (Context) -> Unit)? = null

    @Volatile
    var scheduleFollowingDeparture: (() -> Unit)? = null

    @Volatile
    var receiveDaily: ((Intent) -> Boolean)? = null

    @Volatile
    var onDailyResult: ((Boolean, String) -> Unit)? = null

    @Volatile
    var onAlarmStartedReschedule: ((Context) -> Unit)? = null

    @Volatile
    var onTransientFailureRetry: ((Context, WorkflowRunOptions, RunRecord) -> Unit)? = null

    @Volatile
    var onSystemReschedule: (suspend (Context) -> Unit)? = null

    @Volatile
    var getKeepAliveStatus: ((Context) -> KeepAliveStatus)? = null

    @Volatile
    var isCloudLinkedMode: ((Context) -> Boolean)? = null
}

class AutomationForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = java.util.concurrent.atomic.AtomicInteger(0)
    private val latestStartId = java.util.concurrent.atomic.AtomicInteger(0)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId.set(startId)
        ensureChannels()

        val cloudLinked = runCatching {
            AutomationServiceHooks.isCloudLinkedMode?.invoke(applicationContext) ?: false
        }.getOrDefault(false)
        val keepAlive = queryKeepAliveStatus()
        val mode = ServiceLifecyclePolicy.resolveCommandMode(
            action = intent?.action,
            keepAliveEnabled = keepAlive.enabled,
            activeJobCount = activeJobs.get(),
            isCloudLinked = cloudLinked
        )

        val initialNotification = when {
            mode == ServiceLifecyclePolicy.CommandMode.TEST_SCHEDULE ->
                buildForegroundNotification("正在自检定时唤醒与后台启动", title = "定时自检")
            mode == ServiceLifecyclePolicy.CommandMode.RUN_WORKFLOW ->
                buildForegroundNotification("准备执行领克每日任务...")
            mode == ServiceLifecyclePolicy.CommandMode.RUN_COUPON ->
                buildForegroundNotification("准备执行售后服务券巡检...", title = "领克售后券巡检中")
            mode == ServiceLifecyclePolicy.CommandMode.RUN_DEPARTURE ->
                buildForegroundNotification("准备执行预约出行车控...", title = "领克预约出行执行中")
            activeJobs.get() > 0 ->
                buildForegroundNotification("准备执行领克每日任务...")
            else ->
                buildKeepAliveNotification(keepAlive.scheduleSummary)
        }
        try {
            startForegroundCompat(initialNotification)
        } catch (failure: RuntimeException) {
            if (mode != ServiceLifecyclePolicy.CommandMode.TEST_SCHEDULE &&
                mode != ServiceLifecyclePolicy.CommandMode.RUN_WORKFLOW) throw failure
            AutomationServiceHooks.onDailyResult?.invoke(
                mode == ServiceLifecyclePolicy.CommandMode.TEST_SCHEDULE,
                "闹钟已触发，系统拒绝前台服务，请检查后台运行权限"
            )
            stopSelf(startId)
            return START_NOT_STICKY
        }

        when (mode) {
            ServiceLifecyclePolicy.CommandMode.STOP_IMMEDIATELY -> {
                isKeepAliveActive = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            ServiceLifecyclePolicy.CommandMode.ENTER_KEEP_ALIVE -> {
                isKeepAliveActive = keepAlive.enabled
                return ServiceLifecyclePolicy.startStickyMode(keepAlive.enabled)
            }
            ServiceLifecyclePolicy.CommandMode.RUN_WORKFLOW,
            ServiceLifecyclePolicy.CommandMode.TEST_SCHEDULE,
            ServiceLifecyclePolicy.CommandMode.RUN_COUPON,
            ServiceLifecyclePolicy.CommandMode.RUN_DEPARTURE -> {
                isKeepAliveActive = keepAlive.enabled
            }
        }

        val triggeredByAlarm = intent?.getBooleanExtra(EXTRA_TRIGGERED_BY_ALARM, false) ?: false
        val isRetry = intent?.getBooleanExtra(EXTRA_IS_RETRY, false) ?: false
        val forceRun = intent?.getBooleanExtra(EXTRA_FORCE_RUN, false) ?: false
        val signOnly = intent?.getBooleanExtra(EXTRA_SIGN_ONLY, false) ?: false

        activeJobs.incrementAndGet()
        isWorkflowActive = true
        serviceScope.launch {
            val wakeLock = runCatching { acquireGuardedWakeLock() }.getOrNull()
            try {
                when (mode) {
                    ServiceLifecyclePolicy.CommandMode.TEST_SCHEDULE -> {
                        val text = "自检通过 · ${DailyAlarmState.formatTime(System.currentTimeMillis())} 闹钟已触发，后台服务启动成功"
                        AutomationServiceHooks.onDailyResult?.invoke(true, text)
                        runCatching {
                            AndroidLocalNotifier(applicationContext).post(
                                title = "定时自检通过", body = "闹钟与后台服务正常，未执行签到或分享。",
                                priority = NotifyPriority.NORMAL
                            )
                        }
                    }
                    ServiceLifecyclePolicy.CommandMode.RUN_WORKFLOW -> {
                        val options = WorkflowRunOptions(
                            forceRun = forceRun,
                            signOnlyOverride = signOnly,
                            sendNotifications = true,
                            triggeredByAlarm = triggeredByAlarm,
                            isRetryRun = isRetry
                        )
                        if (triggeredByAlarm) AutomationServiceHooks.onDailyResult?.invoke(false, "后台已启动，正在执行")
                        val runner = AutomationServiceHooks.runWorkflow
                        val record = runner?.invoke(applicationContext, options) { stage ->
                            updateNotification("当前阶段：$stage")
                        }
                        if (triggeredByAlarm) AutomationServiceHooks.onDailyResult?.invoke(false, DailyTiming.outcome(record))
                        if (record != null && ServiceLifecyclePolicy.shouldRetryDaily(record, triggeredByAlarm, isRetry)) {
                            runCatching {
                                AutomationServiceHooks.onTransientFailureRetry?.invoke(applicationContext, options, record)
                            }
                        }
                    }
                    ServiceLifecyclePolicy.CommandMode.RUN_COUPON -> {
                        updateNotification("正在巡检售后服务券...", title = "领克售后券巡检中")
                        runCatching {
                            AutomationServiceHooks.runCouponScan?.invoke(applicationContext)
                        }
                    }
                    ServiceLifecyclePolicy.CommandMode.RUN_DEPARTURE -> {
                        updateNotification("正在执行预约出行准备...", title = "领克预约出行执行中")
                        runCatching {
                            AutomationServiceHooks.runDeparturePlan?.invoke(applicationContext)
                        }
                    }
                    else -> Unit
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!triggeredByAlarm || mode != ServiceLifecyclePolicy.CommandMode.RUN_WORKFLOW) throw failure
                AutomationServiceHooks.onDailyResult?.invoke(false, "后台已启动，执行异常，请查看执行日志")
            } finally {
                runCatching {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                }
                val remaining = activeJobs.decrementAndGet()
                if (remaining <= 0) {
                    isWorkflowActive = false
                    val freshKeepAlive = queryKeepAliveStatus()
                    if (ServiceLifecyclePolicy.shouldStopAfterWorkflowFinished(remaining, freshKeepAlive.enabled)) {
                        isKeepAliveActive = false
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf(latestStartId.get())
                    } else {
                        isKeepAliveActive = true
                        startForegroundCompat(buildKeepAliveNotification(freshKeepAlive.scheduleSummary))
                    }
                }
            }
        }
        return ServiceLifecyclePolicy.startStickyMode(keepAlive.enabled)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val cloudLinked = runCatching {
            AutomationServiceHooks.isCloudLinkedMode?.invoke(applicationContext) ?: false
        }.getOrDefault(false)
        val keepAlive = queryKeepAliveStatus()
        if (!cloudLinked && keepAlive.enabled) {
            runCatching { AutomationServiceHooks.onAlarmStartedReschedule?.invoke(applicationContext) }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isKeepAliveActive = false
        isWorkflowActive = false
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun queryKeepAliveStatus(): KeepAliveStatus {
        return runCatching {
            AutomationServiceHooks.getKeepAliveStatus?.invoke(applicationContext)
        }.getOrNull() ?: KeepAliveStatus(enabled = false, scheduleSummary = "按需冷启动")
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun acquireGuardedWakeLock(): PowerManager.WakeLock? {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
        return pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lkyauto:DailyWorkflowWakeLock").apply {
            setReferenceCounted(false)
            acquire(MAX_WAKELOCK_MS)
        }
    }

    private fun launchMainPendingIntent(): PendingIntent? {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName) ?: return null
        return PendingIntent.getActivity(
            this,
            REQ_OPEN_APP,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildForegroundNotification(
        text: String,
        title: String = "领克自动签到运行中"
    ): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(launchMainPendingIntent())
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    private fun buildKeepAliveNotification(scheduleSummary: String): Notification =
        NotificationCompat.Builder(this, KEEP_ALIVE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("领克自动签到后台保活中")
            .setContentText(scheduleSummary)
            .setContentIntent(launchMainPendingIntent())
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()

    private fun updateNotification(text: String, title: String = "领克自动签到运行中") {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIFICATION_ID, buildForegroundNotification(text, title = title))
    }

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val runnerChannel = NotificationChannel(
            CHANNEL_ID,
            "自动化任务前台服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "每日定时执行领克签到与分享时保活显示"
            setShowBadge(false)
        }
        val keepAliveChannel = NotificationChannel(
            KEEP_ALIVE_CHANNEL_ID,
            "后台常驻保活通知",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "国产 ROM 可选常驻静音通知，防止划掉任务卡后被系统清理"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(runnerChannel)
        nm.createNotificationChannel(keepAliveChannel)
    }

    companion object {
        const val ACTION_RUN_DAILY = "io.github.lkyauto.lynkco.action.RUN_DAILY"
        const val ACTION_TEST_SCHEDULE = "io.github.lkyauto.lynkco.action.TEST_SCHEDULE"
        const val ACTION_RUN_COUPON = "io.github.lkyauto.lynkco.action.RUN_COUPON"
        const val ACTION_RUN_DEPARTURE = "io.github.lkyauto.lynkco.action.RUN_DEPARTURE"
        const val ACTION_SYNC_KEEP_ALIVE = "io.github.lkyauto.lynkco.action.SYNC_KEEP_ALIVE"
        const val EXTRA_TRIGGERED_BY_ALARM = "extra_triggered_by_alarm"
        const val EXTRA_IS_RETRY = "extra_is_retry"
        const val EXTRA_FORCE_RUN = "extra_force_run"
        const val EXTRA_SIGN_ONLY = "extra_sign_only"
        private const val CHANNEL_ID = "lky_fgs_runner"
        private const val KEEP_ALIVE_CHANNEL_ID = "lky_fgs_keepalive"
        private const val NOTIFICATION_ID = 3101
        private const val REQ_OPEN_APP = 3102
        private const val MAX_WAKELOCK_MS = 5L * 60L * 1000L

        @Volatile
        var isKeepAliveActive: Boolean = false
            private set

        @Volatile
        var isWorkflowActive: Boolean = false
            private set

        fun stopImmediately(context: Context) {
            val appCtx = context.applicationContext
            isKeepAliveActive = false
            runCatching {
                appCtx.stopService(Intent(appCtx, AutomationForegroundService::class.java))
            }
        }

        fun syncKeepAlive(context: Context, enabled: Boolean): Boolean {
            val appCtx = context.applicationContext
            val svcIntent = Intent(appCtx, AutomationForegroundService::class.java).apply {
                action = ACTION_SYNC_KEEP_ALIVE
            }
            return if (enabled) {
                runCatching {
                    ContextCompat.startForegroundService(appCtx, svcIntent)
                    true
                }.getOrDefault(false)
            } else {
                isKeepAliveActive = false
                if (!isWorkflowActive) {
                    runCatching { appCtx.stopService(svcIntent) }
                }
                true
            }
        }
    }
}
