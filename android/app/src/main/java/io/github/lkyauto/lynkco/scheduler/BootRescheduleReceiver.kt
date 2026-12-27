package io.github.lkyauto.lynkco.scheduler

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.lkyauto.lynkco.state.AndroidKeystoreCipher
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.EncryptedConfigStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

class BootRescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val appCtx = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                runCatching {
                    val cloudLinked = AutomationServiceHooks.isCloudLinkedMode?.invoke(appCtx)
                        ?: runCatching {
                            EncryptedConfigStore(
                                file = File(appCtx.filesDir, "config.json"),
                                cipher = AndroidKeystoreCipher()
                            ).load().connectionMode == ConnectionMode.CLOUD_LINKED
                        }.getOrDefault(false)
                    if (cloudLinked) {
                        DailyAlarmScheduler(appCtx).cancelAll()
                        CouponAlarmScheduler(appCtx).cancelAll()
                        DepartureAlarmScheduler(appCtx).cancelAll()
                        AutomationForegroundService.syncKeepAlive(appCtx, false)
                        return@runCatching
                    }
                    AutomationServiceHooks.onSystemReschedule?.invoke(appCtx)
                }
            } finally {
                pending.finish()
            }
        }
    }
}
