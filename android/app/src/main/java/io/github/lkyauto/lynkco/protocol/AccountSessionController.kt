package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.EncryptedConfigStore
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.IOException
import java.time.OffsetDateTime

class AccountSessionController(
    private val configStore: EncryptedConfigStore,
    private val protocolStateStore: ProtocolStateStore,
    private val vehicleCacheStore: VehicleCacheStore,
    private val apiClientFactory: (
        secrets: ResolvedProtocolSecrets,
        deviceId: String,
        token: String,
        retries: Int
    ) -> LynkCoApiClient,
    private val executionMutex: Mutex = Mutex(),
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val nowIso: () -> String = { OffsetDateTime.now().toString() }
) : LynkCoSessionProvider {

    override fun currentDeviceId(): String {
        val st = protocolStateStore.load()
        if (st.deviceId.isNotBlank()) return st.deviceId.trim()
        return configStore.load().protocolManualDeviceId.trim()
    }

    override suspend fun fetchGricAccessCode(lynkcoAppsecret: String): String {
        return executionMutex.withLock {
            val config = configStore.load()
            if (config.connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) {
                throw IllegalStateException("当前处于云端联动模式，已禁止本机获取 GRIC accessCode 防顶号")
            }
            val curIso = nowIso()
            val rawState = protocolStateStore.load()
            val resolved = protocolStateStore.resolveCredentials(config, rawState, nowIso = curIso)
            var activeState = resolved.state
            if (resolved.mutated) {
                protocolStateStore.save(activeState)
            }

            if (resolved.decision == "logged_out" || activeState.loggedOut) {
                throw ProtocolAuthExpiredException("当前已手动登出领克账号，请先重新登录领克账号")
            }
            if (activeState.authInvalid) {
                val reason = activeState.authInvalidReason.ifBlank { "领克登录态已失效，请重新登录领克账号" }
                throw ProtocolAuthExpiredException(reason)
            }

            val secrets = protocolStateStore.resolveSecrets(config)
            if (!secrets.hasRequiredSignSecrets()) {
                throw ProtocolConfigMissingException("未配置签名密钥（nativeAppKey / nativeAppSecret），请先提取或导入")
            }

            val hasRefresh = resolved.refreshToken.isNotBlank() && resolved.deviceId.isNotBlank()
            val now = nowMillis()
            val cachedValid = resolved.stateToken.isNotBlank() &&
                resolved.tokenExpireAt != null &&
                (resolved.tokenExpireAt - now) > LynkCoApiClient.TOKEN_CACHE_SAFETY_MARGIN_MS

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
                    val reason = SecretMasker.redact(auth.message ?: "RefreshToken 已失效")
                    protocolStateStore.markAuthInvalid(reason, nowIso = curIso)
                    throw auth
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
            } else if (resolved.token.isNotBlank()) {
                activeToken = GatewaySigner.normalizeBearerToken(resolved.token)
            } else {
                throw ProtocolConfigMissingException("未找到有效领克账号凭据，请先登录领克账号")
            }

            val effectiveAppSecret = lynkcoAppsecret.trim().ifEmpty { config.lynkcoAppsecret.trim() }
            val client = apiClientFactory(secrets, resolved.deviceId, activeToken, config.protocolRetries)

            suspend fun callAccessCode(): ApiJsonResponse {
                return client.getOAuth2AccessCode(effectiveAppSecret)
            }

            var resp = callAccessCode()
            if (resp.isGatewayError()) {
                throw ProtocolHttpStatusException(
                    resp.httpStatus,
                    "获取 accessCode 遇到网关异常（HTTP ${resp.httpStatus}）：${SecretMasker.redact(resp.message)}"
                )
            }

            if (resp.looksLikeAuthFailure()) {
                if (usedCached && hasRefresh) {
                    val refreshClient = apiClientFactory(secrets, resolved.deviceId, "", config.protocolRetries)
                    val refreshed = try {
                        refreshClient.refreshToken(resolved.refreshToken, resolved.deviceId)
                    } catch (auth: ProtocolAuthExpiredException) {
                        val reason = SecretMasker.redact(auth.message ?: "RefreshToken 已失效")
                        protocolStateStore.markAuthInvalid(reason, nowIso = curIso)
                        throw auth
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
                    client.setToken(refreshed.token)

                    resp = callAccessCode()
                    if (resp.isGatewayError()) {
                        throw ProtocolHttpStatusException(
                            resp.httpStatus,
                            "获取 accessCode 遇到网关异常（HTTP ${resp.httpStatus}）：${SecretMasker.redact(resp.message)}"
                        )
                    }
                    if (resp.looksLikeAuthFailure()) {
                        val reason = "刷新凭据后获取 accessCode 仍返回鉴权失效（HTTP ${resp.httpStatus}）"
                        protocolStateStore.markAuthInvalid(reason, nowIso = curIso)
                        throw ProtocolAuthExpiredException(reason)
                    }
                } else {
                    val reason = "获取 accessCode 返回鉴权失效（HTTP ${resp.httpStatus}）：${SecretMasker.redact(resp.message)}"
                    protocolStateStore.markAuthInvalid(reason, nowIso = curIso)
                    throw ProtocolAuthExpiredException(reason)
                }
            }

            if (!LynkCoApiClient.isApiOk(resp)) {
                val safeMsg = SecretMasker.redact(resp.message.ifBlank { resp.codeStr.ifBlank { "HTTP ${resp.httpStatus}" } })
                throw IllegalStateException("access-code 获取失败：$safeMsg")
            }

            val dataObj = resp.dataElement as? JsonObject
            val code = (dataObj?.get("accessCode") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (code.isEmpty()) {
                throw IllegalStateException("access-code 获取失败：响应缺少 accessCode")
            }
            SecretMasker.register(code, SecretMasker.PROTOCOL_STATE_SCOPE)
            code
        }
    }

    suspend fun probeLynkcoSession(configOverride: AppConfig? = null): SessionProbeResult {
        return executionMutex.withLock {
            val curIso = nowIso()
            val config = configOverride ?: configStore.load()
            if (config.connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) {
                return@withLock SessionProbeResult(
                    state = ProbeSessionState.CHECK_FAILED,
                    message = "当前处于云端联动模式，已停用本机协议探针防顶号",
                    tokenRefreshed = false,
                    checkedAtIso = curIso
                )
            }
            val rawState = protocolStateStore.load()
            val resolved = protocolStateStore.resolveCredentials(config, rawState, nowIso = curIso)
            var activeState = resolved.state
            if (resolved.mutated) {
                protocolStateStore.save(activeState)
            }

            val hasRefresh = resolved.refreshToken.isNotBlank() && resolved.deviceId.isNotBlank()
            val hasAnyCreds = hasRefresh || resolved.token.isNotBlank()
            if (resolved.decision == "logged_out" || activeState.loggedOut || !hasAnyCreds) {
                return@withLock SessionProbeResult(
                    state = ProbeSessionState.LOGGED_OUT,
                    message = "当前已登出或未登录领克账号，请先登录领克账号",
                    tokenRefreshed = false,
                    checkedAtIso = curIso
                )
            }

            if (activeState.authInvalid) {
                return@withLock SessionProbeResult(
                    state = ProbeSessionState.AUTH_INVALID,
                    message = activeState.authInvalidReason.ifBlank { "检测到领克账号登录态已失效，请重新登录" },
                    tokenRefreshed = false,
                    checkedAtIso = curIso
                )
            }

            val secrets = protocolStateStore.resolveSecrets(config)
            if (!secrets.hasRequiredSignSecrets()) {
                return@withLock SessionProbeResult(
                    state = ProbeSessionState.CHECK_FAILED,
                    message = "未配置领克签名密钥，无法检测登录态",
                    tokenRefreshed = false,
                    checkedAtIso = curIso
                )
            }

            val now = nowMillis()
            val cachedValid = resolved.stateToken.isNotBlank() &&
                resolved.tokenExpireAt != null &&
                (resolved.tokenExpireAt - now) > LynkCoApiClient.TOKEN_CACHE_SAFETY_MARGIN_MS

            var usedCached = false
            var tokenRefreshed = false
            var activeToken: String

            if (cachedValid) {
                activeToken = GatewaySigner.normalizeBearerToken(resolved.stateToken)
                usedCached = true
            } else if (hasRefresh) {
                val refreshClient = apiClientFactory(secrets, resolved.deviceId, "", config.protocolRetries)
                val refreshed = try {
                    refreshClient.refreshToken(resolved.refreshToken, resolved.deviceId)
                } catch (auth: ProtocolAuthExpiredException) {
                    val reason = buildAuthInvalidMessage(auth.message)
                    protocolStateStore.markAuthInvalid(reason, nowIso = curIso)
                    return@withLock SessionProbeResult(
                        state = ProbeSessionState.AUTH_INVALID,
                        message = reason,
                        tokenRefreshed = false,
                        checkedAtIso = curIso
                    )
                } catch (e: Throwable) {
                    return@withLock SessionProbeResult(
                        state = ProbeSessionState.CHECK_FAILED,
                        message = "领克登录态检测暂不可用（${SecretMasker.redact(e.message ?: e.toString())}），已保留原状态",
                        tokenRefreshed = false,
                        checkedAtIso = curIso
                    )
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
                tokenRefreshed = true
            } else {
                activeToken = GatewaySigner.normalizeBearerToken(resolved.token)
            }

            val client = apiClientFactory(secrets, resolved.deviceId, activeToken, config.protocolRetries)

            suspend fun probeOnce(): Pair<ApiJsonResponse?, SessionProbeResult?> {
                return try {
                    client.getSignDayInfoProbe() to null
                } catch (auth: ProtocolAuthExpiredException) {
                    null to SessionProbeResult(
                        state = ProbeSessionState.AUTH_INVALID,
                        message = buildAuthInvalidMessage(auth.message),
                        tokenRefreshed = tokenRefreshed,
                        checkedAtIso = curIso
                    )
                } catch (e: IOException) {
                    null to SessionProbeResult(
                        state = ProbeSessionState.CHECK_FAILED,
                        message = "网络请求超时或中断（${SecretMasker.redact(e.message ?: e.toString())}），已保留原状态",
                        tokenRefreshed = tokenRefreshed,
                        checkedAtIso = curIso
                    )
                } catch (e: Throwable) {
                    null to SessionProbeResult(
                        state = ProbeSessionState.CHECK_FAILED,
                        message = "领克登录态检测暂不可用（${SecretMasker.redact(e.message ?: e.toString())}），已保留原状态",
                        tokenRefreshed = tokenRefreshed,
                        checkedAtIso = curIso
                    )
                }
            }

            val (firstResp, firstErr) = probeOnce()
            if (firstErr != null) {
                if (firstErr.state == ProbeSessionState.AUTH_INVALID) {
                    protocolStateStore.markAuthInvalid(firstErr.message, nowIso = curIso)
                }
                return@withLock firstErr
            }

            val resp = firstResp!!
            if (resp.isGatewayError()) {
                return@withLock SessionProbeResult(
                    state = ProbeSessionState.CHECK_FAILED,
                    message = "上游网关异常（HTTP ${resp.httpStatus}）：${SecretMasker.redact(resp.message)}，已保留原状态",
                    tokenRefreshed = tokenRefreshed,
                    checkedAtIso = curIso
                )
            }

            if (resp.isBaselineHealthy() || LynkCoApiClient.isApiOk(resp)) {
                val signedFlag = ProtocolWorkflowEngine.extractSignStatus(resp)?.let { it == 1 }
                return@withLock SessionProbeResult(
                    state = ProbeSessionState.VALID,
                    message = if (tokenRefreshed) "领克登录态校验正常（已静默续期凭据）" else "领克登录态校验正常",
                    tokenRefreshed = tokenRefreshed,
                    checkedAtIso = curIso,
                    alreadySigned = signedFlag
                )
            }

            if (resp.looksLikeAuthFailure()) {
                if (usedCached && hasRefresh) {
                    val refreshClient = apiClientFactory(secrets, resolved.deviceId, "", config.protocolRetries)
                    val refreshed = try {
                        refreshClient.refreshToken(resolved.refreshToken, resolved.deviceId)
                    } catch (auth: ProtocolAuthExpiredException) {
                        val reason = buildAuthInvalidMessage(auth.message)
                        protocolStateStore.markAuthInvalid(reason, nowIso = curIso)
                        return@withLock SessionProbeResult(
                            state = ProbeSessionState.AUTH_INVALID,
                            message = reason,
                            tokenRefreshed = tokenRefreshed,
                            checkedAtIso = curIso
                        )
                    } catch (e: Throwable) {
                        return@withLock SessionProbeResult(
                            state = ProbeSessionState.CHECK_FAILED,
                            message = "领克登录态检测暂不可用（${SecretMasker.redact(e.message ?: e.toString())}），已保留原状态",
                            tokenRefreshed = tokenRefreshed,
                            checkedAtIso = curIso
                        )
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
                    tokenRefreshed = true
                    client.setToken(refreshed.token)

                    val (retryResp, retryErr) = probeOnce()
                    if (retryErr != null) {
                        if (retryErr.state == ProbeSessionState.AUTH_INVALID) {
                            protocolStateStore.markAuthInvalid(retryErr.message, nowIso = curIso)
                        }
                        return@withLock retryErr
                    }
                    val r2 = retryResp!!
                    if (r2.isGatewayError()) {
                        return@withLock SessionProbeResult(
                            state = ProbeSessionState.CHECK_FAILED,
                            message = "上游网关异常（HTTP ${r2.httpStatus}）：${SecretMasker.redact(r2.message)}，已保留原状态",
                            tokenRefreshed = tokenRefreshed,
                            checkedAtIso = curIso
                        )
                    }
                    if (r2.isBaselineHealthy() || LynkCoApiClient.isApiOk(r2)) {
                        val signedFlag = ProtocolWorkflowEngine.extractSignStatus(r2)?.let { it == 1 }
                        return@withLock SessionProbeResult(
                            state = ProbeSessionState.VALID,
                            message = "领克登录态校验正常（已静默续期凭据）",
                            tokenRefreshed = true,
                            checkedAtIso = curIso,
                            alreadySigned = signedFlag
                        )
                    }
                    if (r2.looksLikeAuthFailure()) {
                        val reason = buildAuthInvalidMessage(r2.message.ifBlank { "HTTP ${r2.httpStatus}" })
                        protocolStateStore.markAuthInvalid(reason, nowIso = curIso)
                        return@withLock SessionProbeResult(
                            state = ProbeSessionState.AUTH_INVALID,
                            message = reason,
                            tokenRefreshed = true,
                            checkedAtIso = curIso
                        )
                    }
                    return@withLock SessionProbeResult(
                        state = ProbeSessionState.CHECK_FAILED,
                        message = "领克登录态检测返回非预期响应（HTTP ${r2.httpStatus}）",
                        tokenRefreshed = true,
                        checkedAtIso = curIso
                    )
                }

                val reason = buildAuthInvalidMessage(resp.message.ifBlank { "HTTP ${resp.httpStatus}" })
                protocolStateStore.markAuthInvalid(reason, nowIso = curIso)
                return@withLock SessionProbeResult(
                    state = ProbeSessionState.AUTH_INVALID,
                    message = reason,
                    tokenRefreshed = tokenRefreshed,
                    checkedAtIso = curIso
                )
            }

            SessionProbeResult(
                state = ProbeSessionState.CHECK_FAILED,
                message = "领克登录态检测返回异常（${SecretMasker.redact(resp.message.ifBlank { resp.codeStr })}）",
                tokenRefreshed = tokenRefreshed,
                checkedAtIso = curIso
            )
        }
    }

    suspend fun logoutLynkco() {
        executionMutex.withLock {
            val curIso = nowIso()
            protocolStateStore.update { st ->
                st.copy(
                    token = "",
                    refreshToken = "",
                    deviceId = "",
                    tokenExpireAt = null,
                    refreshExpireAt = null,
                    lastConfigRefreshTokenHash = "",
                    source = "logout",
                    updatedAtIso = curIso,
                    authInvalid = false,
                    authInvalidReason = "",
                    loggedOut = true,
                    gricJwt = "",
                    gricJwtExpireAtSec = 0L
                )
            }
            SecretMasker.clearScope(SecretMasker.PROTOCOL_STATE_SCOPE)

            configStore.update { cfg ->
                cfg.copy(
                    vehicleNoticePushSince = 0L,
                    localNoticeProfile = java.util.UUID.randomUUID().toString(),
                    protocolManualToken = "",
                    protocolManualRefreshToken = "",
                    protocolManualDeviceId = ""
                )
            }
            vehicleCacheStore.clearAll()
        }
    }

    suspend fun importProtocolJson(rawJson: String): ProtocolImportOutcome {
        return executionMutex.withLock {
            val curCfg = configStore.load()
            val curState = protocolStateStore.load()
            val outcome = ProtocolConfigImporter.importJson(
                rawJson = rawJson,
                currentConfig = curCfg,
                currentState = curState,
                nowIso = nowIso()
            )
            val imported = outcome.updatedConfig
            val changedLogin = imported.protocolManualDeviceId != curCfg.protocolManualDeviceId ||
                imported.protocolManualToken != curCfg.protocolManualToken ||
                imported.protocolManualRefreshToken != curCfg.protocolManualRefreshToken
            val updated = imported.copy(
                vehicleNoticePushSince = 0L,
                localNoticeProfile = if (changedLogin) java.util.UUID.randomUUID().toString() else curCfg.localNoticeProfile
            )
            configStore.save(updated)
            protocolStateStore.save(outcome.updatedState)
            outcome.copy(updatedConfig = updated)
        }
    }

    fun exportMigrationJson(): String {
        val cfg = configStore.load()
        val st = protocolStateStore.load()
        return ProtocolConfigImporter.exportMigrationJson(cfg, st)
    }

    private fun buildAuthInvalidMessage(rawDetail: String?): String {
        val clean = SecretMasker.redact(rawDetail.orEmpty().trim()).take(180)
        return if (clean.isNotEmpty()) {
            "检测到领克账号登录态已失效（可能在其他设备或官方 App 登录被顶下线）：$clean"
        } else {
            "检测到领克账号登录态已失效（可能在其他设备或官方 App 登录被顶下线），请重新登录"
        }
    }
}
