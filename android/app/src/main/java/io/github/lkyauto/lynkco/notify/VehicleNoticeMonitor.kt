package io.github.lkyauto.lynkco.notify

import io.github.lkyauto.lynkco.protocol.CloudApiResult
import io.github.lkyauto.lynkco.protocol.GricAuthException
import io.github.lkyauto.lynkco.protocol.ProtocolAuthExpiredException
import io.github.lkyauto.lynkco.protocol.VehicleNotice
import io.github.lkyauto.lynkco.protocol.VehicleNotices
import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.CURRENT_LEGAL_CONSENT_VERSION
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.resolveEffectiveFeatures
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex

internal const val NOTICE_INTERVAL_SEC = 30

internal data class VehicleNoticeState(
    val feed: VehicleNotices = VehicleNotices(),
    val history: NoticeHistory = NoticeHistory(),
    val historyError: String = "",
    val loading: Boolean = false,
    val lastSuccess: Long = 0,
    val error: String = "",
    val running: Boolean = false,
    val accessError: CloudApiResult<Nothing>? = null
)

internal fun AppConfig.noticeSetupError(): String = when {
    !onboardingCompleted || upgradeConsentDeclined || legalConsentVersion < CURRENT_LEGAL_CONSENT_VERSION ->
        "请先完成初始化和授权。"
    !resolveEffectiveFeatures(this).gric -> "请先在设置中开启 GRIC 车联服务。"
    connectionMode == ConnectionMode.CLOUD_LINKED ->
        if (cloudDeviceToken.isBlank() || cloudServerBaseUrl.isBlank()) "请先绑定云端账号。" else ""
    cloudCredentialsFrozen -> "本机凭据已冻结，请先恢复单机登录。"
    gricSecret.isBlank() -> "请先在设置中配置 GRIC 车联密钥。"
    else -> ""
}

private fun AppConfig.sameNoticeAccount(other: AppConfig): Boolean =
    connectionMode == other.connectionMode && if (connectionMode == ConnectionMode.CLOUD_LINKED) {
        cloudNoticeProfile == other.cloudNoticeProfile &&
            cloudServerBaseUrl == other.cloudServerBaseUrl && cloudDeviceToken == other.cloudDeviceToken &&
            cloudVaultToken == other.cloudVaultToken
    } else {
        localNoticeProfile == other.localNoticeProfile &&
            protocolManualDeviceId == other.protocolManualDeviceId && protocolManualToken == other.protocolManualToken &&
            protocolManualRefreshToken == other.protocolManualRefreshToken && gricSecret == other.gricSecret
    }

/** Manual and background reads share one request gate and one encrypted, per-vehicle cursor. */
internal class VehicleNoticeMonitor(
    private val config: () -> AppConfig,
    private val fetch: suspend (AppConfig) -> CloudApiResult<VehicleNotices>,
    private val advance: (Long, VehicleNotices, (VehicleNotice) -> Unit) -> Unit,
    private val post: (VehicleNotice) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val store: VehicleNoticeHistoryStore? = null
) {
    private val mutable = MutableStateFlow(VehicleNoticeState())
    val state = mutable.asStateFlow()
    private val mutex = Mutex()
    private var account: AppConfig? = null
    private var retryAt = 0L
    private var failures = 0

    fun setRunning(running: Boolean, reason: String = "") {
        mutable.update { it.copy(running = running, error = if (running) "" else reason.ifBlank { it.error }) }
    }

    @Synchronized
    fun checkAccount(cfg: AppConfig) {
        val allowed = cfg.noticeSetupError().isEmpty()
        if (account?.sameNoticeAccount(cfg) != true || !allowed || account?.noticeSetupError()?.isNotEmpty() == true) {
            val restored = runCatching {
                if (allowed && (cfg.connectionMode != ConnectionMode.CLOUD_LINKED || cfg.cloudVaultToken.isNotBlank()))
                    store?.load(cfg) else null
            }
            mutable.update {
                VehicleNoticeState(
                    running = it.running,
                    history = restored.getOrNull() ?: NoticeHistory(),
                    historyError = if (restored.isFailure) "无法读取本机通知历史。" else ""
                )
            }
            failures = 0
            retryAt = 0
        }
        account = cfg
    }

    @Synchronized
    private fun mergeHistory(cfg: AppConfig, feed: VehicleNotices) {
        if (account?.sameNoticeAccount(cfg) != true || !config().sameNoticeAccount(cfg)) return
        val current = if (feed.vehicle.isBlank()) NoticeHistory() else state.value.history
        val result = runCatching { store?.merge(cfg, feed) }
        mutable.update {
            it.copy(
                history = result.getOrNull() ?: current.merge(feed),
                historyError = when {
                    result.isFailure -> "本机通知历史保存失败，稍后将重试。"
                    feed.vehicle.isBlank() -> "未获取到车辆标识，本次通知仅临时显示。"
                    else -> ""
                }
            )
        }
    }

    @Synchronized
    fun markRead(cfg: AppConfig, displayed: NoticeHistory) {
        if (account?.sameNoticeAccount(cfg) != true || !config().sameNoticeAccount(cfg)) return
        val current = state.value.history
        if (current.vehicle != displayed.vehicle || current.unread == 0) return
        val saved = runCatching { if (current.vehicle.isBlank()) null else store?.markRead(cfg, displayed) }
        mutable.update {
            it.copy(
                history = saved.getOrNull() ?: current.markRead(displayed),
                historyError = if (saved.isFailure) "本机已读状态保存失败。" else it.historyError
            )
        }
    }

    /** Use the already visible inbox as the baseline so events during startup are not swallowed. */
    @Synchronized
    fun prepareSubscription(cfg: AppConfig, since: Long) {
        if (account?.sameNoticeAccount(cfg) == true && state.value.feed.available) {
            advance(since, state.value.feed) {}
        }
    }

    // Zero asks the foreground service to stop until the user resolves the issue.
    suspend fun refresh(background: Boolean): Int {
        if (!mutex.tryLock()) return 2
        try {
            val cfg = config()
            checkAccount(cfg)
            if (cfg.noticeSetupError().isNotBlank()) return stop(cfg.noticeSetupError())
            if (background && cfg.vehicleNoticePushSince <= 0L) return 0
            val remaining = retryAt - now()
            if (remaining > 0) return ((remaining + 999L) / 1000L).toInt()
            mutable.update { it.copy(loading = true, error = "", accessError = null) }
            val result = try {
                fetch(cfg)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ProtocolAuthExpiredException) {
                return stop("领克登录已失效，请重新登录。")
            } catch (_: GricAuthException) {
                return stop("车联授权已失效，请检查登录状态。")
            } catch (_: kotlinx.serialization.SerializationException) {
                return retry("车联通知格式异常，请稍后重试。")
            } catch (_: Exception) {
                CloudApiResult.NetworkError("未能读取原车通知")
            }
            currentCoroutineContext().ensureActive()
            val latest = config()
            if (!cfg.sameNoticeAccount(latest) || latest.noticeSetupError().isNotBlank() ||
                cfg.vehicleNoticePushSince != latest.vehicleNoticePushSince) {
                checkAccount(latest)
                return if (latest.vehicleNoticePushSince == 0L) 0 else 1
            }
            return when (result) {
                is CloudApiResult.Success -> {
                    val feed = result.data
                    if (!feed.available) return retry(feed.message)
                    mergeHistory(cfg, feed)
                    if (cfg.vehicleNoticePushSince > 0L) {
                        val context = currentCoroutineContext()
                        try {
                            advance(cfg.vehicleNoticePushSince, feed) { notice ->
                                context.ensureActive()
                                val active = config()
                                if (cfg.sameNoticeAccount(active) && active.vehicleNoticePushSince == cfg.vehicleNoticePushSince &&
                                    active.noticeSetupError().isBlank()) post(notice)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            return retry("推送或本地记录失败，请检查通知权限和存储空间。")
                        }
                    }
                    failures = 0
                    retryAt = now() + 5_000L
                    mutable.update { it.copy(feed = feed, lastSuccess = now(), error = "") }
                    NOTICE_INTERVAL_SEC
                }
                is CloudApiResult.Cooldown -> {
                    val seconds = result.retryAfterSec.coerceAtLeast(1)
                    retryAt = now() + seconds * 1000L
                    mutable.update { it.copy(error = "云端查询冷却中，${seconds} 秒后可重试。") }
                    seconds
                }
                is CloudApiResult.VaultLocked -> stop("请先解锁云端隐私库。", result)
                is CloudApiResult.SessionRevoked -> stop("云端登录已失效，请重新验证。", result)
                is CloudApiResult.HttpError -> when {
                    result.httpCode == 404 -> stop("请先将服务端升级至 2.0.5 或更高版本，再同步原车通知。")
                    result.code == "gric_not_configured" -> stop("请先在云端配置 GRIC 车联服务。")
                    result.httpCode in setOf(401, 403, 409) -> stop("请检查车联授权和账号登录状态。")
                    else -> retry("暂时无法同步云端通知。")
                }
                is CloudApiResult.NetworkError -> retry("网络异常，请检查连接。")
            }
        } finally {
            mutable.update { it.copy(loading = false) }
            mutex.unlock()
        }
    }

    private fun stop(message: String, access: CloudApiResult<Nothing>? = null): Int {
        mutable.update { VehicleNoticeState(running = it.running, error = message, accessError = access) }
        return 0
    }

    private fun retry(message: String): Int {
        val seconds = (NOTICE_INTERVAL_SEC shl failures.coerceAtMost(4)).coerceAtMost(300)
        failures++
        retryAt = now() + 5_000L
        mutable.update { it.copy(error = message) }
        return seconds
    }
}
