package io.github.lkyauto.lynkco.notify

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import io.github.lkyauto.lynkco.LynkCoApp
import io.github.lkyauto.lynkco.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Started from a visible activity only. Independent of sign-in automation and vehicle controls. */
class VehicleNoticeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val monitor get() = (application as LynkCoApp).container.vehicleNotices
    private var loop: Job? = null
    private var latestStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val manager = getSystemService(NotificationManager::class.java)
        try {
            VehicleNoticeNotifier.ensureChannels(manager)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "原车通知同步", NotificationManager.IMPORTANCE_LOW)
            )
            val status = NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("正在检查原车提醒和报警")
                .setContentText("点按查看同步状态或关闭推送")
                .setContentIntent(VehicleNoticeNotifier.openInbox(this))
                .setSilent(true)
                .setOngoing(true)
                .build()
            startForeground(STATUS_ID, status, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (_: RuntimeException) {
            monitor.setRunning(false, "系统暂不允许后台同步，请稍后重试。")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (loop?.isActive == true) return START_NOT_STICKY
        monitor.setRunning(true)
        loop = scope.launch {
            try {
                while (isActive) {
                    if (!VehicleNoticeNotifier.canNotify(manager)) {
                        monitor.setRunning(false, "系统通知已关闭，推送已暂停。")
                        break
                    }
                    val seconds = kotlinx.coroutines.withContext(Dispatchers.IO) { monitor.refresh(background = true) }
                    if (seconds <= 0) break
                    delay(seconds * 1000L)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                monitor.setRunning(false, "后台同步已停止，请重新开启。")
            } finally {
                if (isActive) stopSelf(latestStartId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        loop?.cancel()
        monitor.setRunning(false, "已达到系统后台同步时限，请重新开启推送。")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        monitor.setRunning(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL = "vehicle_notice_sync"
        const val STATUS_ID = 7132
    }
}
