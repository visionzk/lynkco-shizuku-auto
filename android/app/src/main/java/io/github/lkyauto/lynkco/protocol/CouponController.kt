package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.notify.NotificationDispatcher
import io.github.lkyauto.lynkco.notify.NotifyPriority
import io.github.lkyauto.lynkco.state.EncryptedConfigStore
import io.github.lkyauto.lynkco.state.RunArchiveStore
import io.github.lkyauto.lynkco.state.RunRecord
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.OffsetDateTime

class CouponController(
    private val configStore: EncryptedConfigStore,
    private val protocolStateStore: ProtocolStateStore,
    private val runArchiveStore: RunArchiveStore? = null,
    private val notificationDispatcher: NotificationDispatcher? = null,
    private val apiClientFactory: (
        secrets: ResolvedProtocolSecrets,
        deviceId: String,
        token: String,
        retries: Int
    ) -> LynkCoApiClient,
    private val executionMutex: Mutex = Mutex(),
    private val sleepFn: suspend (Long) -> Unit = { delay(it) },
    private val claimIntervalMs: Long = CouponClient.DEFAULT_CLAIM_INTERVAL_MS,
    private val nowSec: () -> Long = { System.currentTimeMillis() / 1000L },
    private val nowIso: () -> String = { OffsetDateTime.now().toString() }
) {

    suspend fun checkAftersaleCoupons(retryIneligible: Boolean = false): CouponScanResult =
        executeScan(dryRun = true, scheduled = false, retryIneligible = retryIneligible)

    suspend fun claimAftersaleCoupons(
        scheduled: Boolean = false,
        retryIneligible: Boolean = false
    ): CouponScanResult =
        executeScan(dryRun = false, scheduled = scheduled, retryIneligible = retryIneligible)

    private suspend fun executeScan(
        dryRun: Boolean,
        scheduled: Boolean,
        retryIneligible: Boolean
    ): CouponScanResult = executionMutex.withLock {
        val curSec = nowSec()
        val curIso = nowIso()
        val config = configStore.load()
        val rawState = protocolStateStore.load()
        if (config.connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) {
            return@withLock CouponScanResult(
                ok = false,
                dryRun = dryRun,
                status = "cloud_linked_blocked",
                errorKind = "cloud_linked_blocked",
                errorMessage = "当前处于云端联动模式，已禁止本机协议巡检防顶号",
                checkedAtIso = curIso,
                updatedState = rawState.aftersaleCouponState
            )
        }
        val resolved = protocolStateStore.resolveCredentials(config, rawState, nowIso = curIso)
        var activeState = resolved.state
        if (resolved.mutated) {
            protocolStateStore.save(activeState)
        }

        val hasRefresh = resolved.refreshToken.isNotBlank() && resolved.deviceId.isNotBlank()
        val hasAnyCreds = hasRefresh || resolved.token.isNotBlank()
        if (resolved.decision == "logged_out" || activeState.loggedOut || !hasAnyCreds) {
            return@withLock CouponScanResult(
                ok = false,
                dryRun = dryRun,
                status = "logged_out",
                errorKind = "logged_out",
                errorMessage = "当前已手动登出或未登录领克账号，请先登录领克账号",
                checkedAtIso = curIso,
                updatedState = activeState.aftersaleCouponState
            )
        }

        if (activeState.authInvalid) {
            val msg = activeState.authInvalidReason.ifBlank { "领克登录态已失效，请重新登录" }
            return@withLock CouponScanResult(
                ok = false,
                dryRun = dryRun,
                status = "auth_invalid",
                authError = true,
                errorKind = "auth_invalid",
                errorMessage = msg,
                checkedAtIso = curIso,
                updatedState = activeState.aftersaleCouponState
            )
        }

        val secrets = protocolStateStore.resolveSecrets(config)
        if (!secrets.hasRequiredSignSecrets()) {
            val missingMsg = "未配置签名密钥（nativeAppKey / nativeAppSecret），请先提取或导入"
            var nextCouponState = activeState.aftersaleCouponState
            if (scheduled) {
                val intervalSec = config.aftersaleCouponIntervalHours.coerceAtLeast(1) * 3600L
                nextCouponState = nextCouponState.copy(retryAfterEpochSec = curSec + intervalSec)
                activeState = protocolStateStore.update { st ->
                    st.copy(
                        lastCouponCheckAtIso = curIso,
                        lastCouponCheckStatus = "failed",
                        lastCouponCheckSummary = missingMsg,
                        aftersaleCouponState = nextCouponState
                    )
                }
            }
            return@withLock CouponScanResult(
                ok = false,
                dryRun = dryRun,
                status = "failed",
                errorKind = "config_missing",
                errorMessage = missingMsg,
                checkedAtIso = curIso,
                updatedState = nextCouponState
            )
        }

        suspend fun recordGatewayFailure(rawMsg: String): CouponScanResult {
            val safeMsg = SecretMasker.redact(rawMsg).take(300)
            val retryTs = curSec + RETRY_BACKOFF_SEC
            val updatedCouponState = activeState.aftersaleCouponState.copy(retryAfterEpochSec = retryTs)
            if (!dryRun) {
                activeState = protocolStateStore.update { st ->
                    st.copy(
                        lastCouponCheckAtIso = curIso,
                        lastCouponCheckStatus = "failed",
                        lastCouponCheckSummary = "售后券巡检网关/网络异常：$safeMsg".take(300),
                        aftersaleCouponState = updatedCouponState
                    )
                }
            }
            return CouponScanResult(
                ok = false,
                dryRun = dryRun,
                status = "failed",
                errorKind = "gateway_error",
                errorMessage = safeMsg,
                checkedAtIso = curIso,
                updatedState = updatedCouponState
            )
        }

        suspend fun recordAuthInvalid(rawMsg: String): CouponScanResult {
            val safeMsg = SecretMasker.redact(rawMsg).take(300)
            val summary = "售后券巡检鉴权失效：$safeMsg".take(300)
            val clearedState = activeState.aftersaleCouponState.copy(retryAfterEpochSec = null)
            activeState = protocolStateStore.update { st ->
                st.copy(
                    authInvalid = true,
                    authInvalidReason = safeMsg,
                    updatedAtIso = curIso,
                    lastCouponCheckAtIso = if (dryRun) st.lastCouponCheckAtIso else curIso,
                    lastCouponCheckStatus = if (dryRun) st.lastCouponCheckStatus else "auth_invalid",
                    lastCouponCheckSummary = if (dryRun) st.lastCouponCheckSummary else summary,
                    aftersaleCouponState = if (dryRun) st.aftersaleCouponState else clearedState
                )
            }
            if (!dryRun) {
                appendArchiveAndNotify(
                    config = config,
                    status = "auth_invalid",
                    summary = summary,
                    errorMsg = safeMsg,
                    claimedCount = 0,
                    markdownBody = "### 登录态失效告警\n- 场景：售后服务券巡检\n- 原因：$safeMsg\n- 请前往设置重新登录领克账号。",
                    priority = NotifyPriority.HIGH_ALERT,
                    curSec = curSec,
                    curIso = curIso
                )
            }
            return CouponScanResult(
                ok = false,
                dryRun = dryRun,
                status = "auth_invalid",
                authError = true,
                errorKind = "auth_invalid",
                errorMessage = safeMsg,
                checkedAtIso = curIso,
                updatedState = clearedState
            )
        }

        val nowMs = curSec * 1000L
        val cachedValid = resolved.stateToken.isNotBlank() &&
            resolved.tokenExpireAt != null &&
            (resolved.tokenExpireAt - nowMs) > LynkCoApiClient.TOKEN_CACHE_SAFETY_MARGIN_MS

        var usedCached = false
        var activeToken: String
        if (cachedValid) {
            activeToken = GatewaySigner.normalizeBearerToken(resolved.stateToken)
            usedCached = true
        } else if (hasRefresh) {
            val refreshClient = apiClientFactory(secrets, resolved.deviceId, "", config.protocolRetries)
            val refreshed = try {
                refreshClient.refreshToken(resolved.refreshToken, resolved.deviceId)
            } catch (auth: ProtocolAuthExpiredException) {
                return@withLock recordAuthInvalid(auth.message ?: "RefreshToken 已失效")
            } catch (http: ProtocolHttpStatusException) {
                if (http.statusCode == 401) {
                    return@withLock recordAuthInvalid(http.message ?: "RefreshToken 鉴权失效（HTTP 401）")
                }
                return@withLock recordGatewayFailure(http.message ?: http.toString())
            } catch (e: Throwable) {
                return@withLock recordGatewayFailure(e.message ?: e.toString())
            }
            activeState = protocolStateStore.applyRefreshedCredentials(
                rawState = activeState,
                token = refreshed.token,
                refreshToken = refreshed.refreshToken,
                expireAt = refreshed.expireAt,
                refreshExpireAt = refreshed.refreshExpireAt,
                deviceId = resolved.deviceId,
                nowIso = curIso
            )
            protocolStateStore.save(activeState)
            activeToken = refreshed.token
        } else {
            activeToken = GatewaySigner.normalizeBearerToken(resolved.token)
        }

        val apiClient = apiClientFactory(secrets, resolved.deviceId, activeToken, config.protocolRetries)
        val couponClient = CouponClient(apiClient, sleepFn = sleepFn)

        suspend fun runScanOnce(stateToUse: AftersaleCouponState): Pair<CouponScanResult?, CouponScanResult?> {
            return try {
                val res = couponClient.scanAndClaimAftersaleCoupons(
                    dryRun = dryRun,
                    currentState = stateToUse,
                    retryIneligible = retryIneligible,
                    claimIntervalMs = claimIntervalMs,
                    nowSec = curSec,
                    nowIso = curIso
                )
                res to null
            } catch (auth: ProtocolAuthExpiredException) {
                val err = CouponScanResult(
                    ok = false,
                    dryRun = dryRun,
                    status = "auth_invalid",
                    authError = true,
                    errorKind = "auth_invalid",
                    errorMessage = SecretMasker.redact(auth.message ?: "登录态已失效"),
                    checkedAtIso = curIso,
                    updatedState = stateToUse
                )
                err to null
            } catch (http: ProtocolHttpStatusException) {
                if (http.statusCode == 401) {
                    val err = CouponScanResult(
                        ok = false,
                        dryRun = dryRun,
                        status = "auth_invalid",
                        authError = true,
                        errorKind = "auth_invalid",
                        errorMessage = SecretMasker.redact(http.message ?: "登录态已失效（HTTP 401）"),
                        checkedAtIso = curIso,
                        updatedState = stateToUse
                    )
                    err to null
                } else {
                    null to recordGatewayFailure(http.message ?: http.toString())
                }
            } catch (e: Throwable) {
                null to recordGatewayFailure(e.message ?: e.toString())
            }
        }

        val (firstScan, firstNetworkErr) = runScanOnce(activeState.aftersaleCouponState)
        if (firstNetworkErr != null) {
            return@withLock firstNetworkErr
        }

        var finalRes = firstScan!!
        if (finalRes.errorKind == "gateway_error") {
            return@withLock recordGatewayFailure(finalRes.errorMessage.ifBlank { "网关异常" })
        }

        if (finalRes.authError) {
            if (usedCached && hasRefresh) {
                val refreshClient = apiClientFactory(secrets, resolved.deviceId, "", config.protocolRetries)
                val refreshed = try {
                    refreshClient.refreshToken(resolved.refreshToken, resolved.deviceId)
                } catch (auth: ProtocolAuthExpiredException) {
                    return@withLock recordAuthInvalid(auth.message ?: "RefreshToken 已失效")
                } catch (http: ProtocolHttpStatusException) {
                    if (http.statusCode == 401) {
                        return@withLock recordAuthInvalid(http.message ?: "RefreshToken 鉴权失效（HTTP 401）")
                    }
                    return@withLock recordGatewayFailure(http.message ?: http.toString())
                } catch (e: Throwable) {
                    return@withLock recordGatewayFailure(e.message ?: e.toString())
                }
                activeState = protocolStateStore.applyRefreshedCredentials(
                    rawState = activeState,
                    token = refreshed.token,
                    refreshToken = refreshed.refreshToken,
                    expireAt = refreshed.expireAt,
                    refreshExpireAt = refreshed.refreshExpireAt,
                    deviceId = resolved.deviceId,
                    nowIso = curIso
                )
                protocolStateStore.save(activeState)
                apiClient.setToken(refreshed.token)

                val (retryScan, retryNetErr) = runScanOnce(finalRes.updatedState)
                if (retryNetErr != null) {
                    return@withLock retryNetErr
                }
                finalRes = retryScan!!
                if (finalRes.errorKind == "gateway_error") {
                    return@withLock recordGatewayFailure(finalRes.errorMessage.ifBlank { "网关异常" })
                }
                if (finalRes.authError) {
                    return@withLock recordAuthInvalid(finalRes.errorMessage.ifBlank { "登录态已失效" })
                }
            } else {
                return@withLock recordAuthInvalid(finalRes.errorMessage.ifBlank { "登录态已失效" })
            }
        }

        if (dryRun) {
            return@withLock finalRes
        }

        val status = when {
            finalRes.claimed.isNotEmpty() -> "claimed"
            finalRes.riskStopped -> "risk_stopped"
            finalRes.failed.isNotEmpty() -> "failed"
            else -> "no_new"
        }

        val summary = when (status) {
            "claimed" -> {
                val preview = finalRes.claimed.take(3).joinToString("、") { it.name.ifBlank { "售后券" } }
                val suffix = if (finalRes.claimed.size > 3) " 等 ${finalRes.claimed.size} 张" else ""
                "售后券成功领取 ${finalRes.claimed.size} 张：$preview$suffix"
            }
            "risk_stopped" -> "售后券领取触发风控/验证码已中止：${finalRes.errorMessage.ifBlank { "请稍后再试" }}"
            "failed" -> "售后券扫描 ${finalRes.counts.total} 张，领取失败 ${finalRes.failed.size} 张"
            else -> {
                val base = "售后券巡检完成：在架 ${finalRes.counts.total} 张，暂无新的免费可领券"
                if (finalRes.ineligible.isNotEmpty()) "$base（资格不符 ${finalRes.ineligible.size} 张）" else base
            }
        }
        val safeSummary = SecretMasker.redact(summary).take(300)
        val persistedCouponState = finalRes.updatedState.copy(retryAfterEpochSec = null)

        activeState = protocolStateStore.update { st ->
            st.copy(
                lastCouponCheckAtIso = curIso,
                lastCouponCheckStatus = status,
                lastCouponCheckSummary = safeSummary,
                aftersaleCouponState = persistedCouponState
            )
        }

        val shouldRecordAndNotify = status == "claimed" || status == "risk_stopped"
        if (shouldRecordAndNotify) {
            val mdBody = buildAftersaleCouponMarkdownReport(finalRes)
            val priority = if (status == "risk_stopped") NotifyPriority.HIGH_ALERT else NotifyPriority.NORMAL
            appendArchiveAndNotify(
                config = config,
                status = status,
                summary = safeSummary,
                errorMsg = if (status == "claimed") "" else finalRes.errorMessage,
                claimedCount = finalRes.claimed.size,
                markdownBody = mdBody,
                priority = priority,
                curSec = curSec,
                curIso = curIso
            )
        }

        return@withLock finalRes.copy(
            status = status,
            updatedState = persistedCouponState
        )
    }

    private suspend fun appendArchiveAndNotify(
        config: io.github.lkyauto.lynkco.state.AppConfig,
        status: String,
        summary: String,
        errorMsg: String,
        claimedCount: Int,
        markdownBody: String,
        priority: NotifyPriority,
        curSec: Long,
        curIso: String
    ) {
        runArchiveStore?.let { store ->
            val record = RunRecord(
                runId = "coupon_${curSec}",
                startedAtIso = curIso,
                status = if (status == "claimed") "success" else "failed",
                engineMode = ENGINE_MODE_AFTERSALE_COUPON,
                stateHistory = listOf("COUPON_SCAN", "ARCHIVE_AND_NOTIFY"),
                signStatus = status,
                signDetail = summary,
                shareStatus = "claimed=$claimedCount",
                shareDetail = summary,
                error = SecretMasker.redact(errorMsg),
                logLines = listOf("[$status] $summary")
            )
            runCatching {
                store.saveRecord(record)
                store.pruneOldRuns()
            }
        }
        notificationDispatcher?.let { dispatcher ->
            val title = when (status) {
                "claimed" -> "领克售后服务券自动领取（成功 $claimedCount 张）"
                "risk_stopped" -> "领克售后服务券巡检已中止（触发风控/验证码）"
                "auth_invalid" -> "领克售后服务券巡检鉴权失效"
                else -> "领克售后服务券巡检通知"
            }
            runCatching {
                dispatcher.dispatch(
                    config = config,
                    title = title,
                    body = markdownBody,
                    priority = priority
                )
            }
        }
    }

    companion object {
        const val ENGINE_MODE_AFTERSALE_COUPON = "AFTERSALE_COUPON"
        const val RETRY_BACKOFF_SEC = 1_800L

        fun buildAftersaleCouponMarkdownReport(result: CouponScanResult): String {
            val lines = mutableListOf<String>()
            when {
                result.claimed.isNotEmpty() -> {
                    lines += "### 成功领取 ${result.claimed.size} 张售后服务券"
                    for (item in result.claimed) {
                        val name = item.name.ifBlank { "售后服务券" }
                        val label = if (item.value.isNotBlank()) "$name（${item.value}）" else name
                        if (item.validity.isNotBlank()) {
                            lines += "- **$label** · ${item.validity}"
                        } else {
                            lines += "- **$label**"
                        }
                    }
                }
                result.riskStopped -> {
                    lines += "### 售后服务券巡检已中止（风控/验证码）"
                }
                else -> {
                    lines += "### 售后服务券巡检结果"
                    lines += "- 本次未新增领取售后服务券"
                }
            }
            if (result.riskStopped) {
                val safeErr = SecretMasker.redact(result.errorMessage.ifBlank { "触发风控或验证码拦截" })
                lines += ""
                lines += "> 已立即中止后续领取：$safeErr（本工具不绕过验证码，请稍后或手动前往 App 查看）"
            }
            lines += ""
            lines += "### 巡检统计"
            lines += "- 在架售后券总数：**${result.counts.total}**"
            val alreadyCnt = result.counts.alreadyClaimed + result.alreadyClaimedOnSubmit.size
            val ineligCnt = result.counts.ineligibleCached + result.ineligible.size
            if (alreadyCnt > 0) lines += "- 已领跳过：$alreadyCnt"
            if (result.counts.skippedPaid > 0) lines += "- 非免费/积分券跳过：${result.counts.skippedPaid}"
            if (ineligCnt > 0) lines += "- 不符合资格跳过：$ineligCnt"
            if (result.unavailable.isNotEmpty()) lines += "- 暂不可领：${result.unavailable.size}"
            if (result.failed.isNotEmpty()) lines += "- 领取失败：${result.failed.size}"
            return lines.joinToString("\n")
        }
    }
}
