package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.EncryptedConfigStore
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference

enum class GricExtractMode {
    DEVICE_FLOW_L0,
    MANUAL_L1,
    AUTO_L2,
    MANUAL_SECRET_L3
}

enum class GricExtractSessionState {
    IDLE,
    AWAITING_DEVICE_AUTH,
    PREPARING_FORK,
    AWAITING_PASTE,
    QUEUED,
    IN_PROGRESS,
    COMPLETED,
    FAILED,
    EXPIRED
}

data class GricSessionSnapshot(
    val sealedPubKey: String,
    val pubKeyFingerprint: String,
    val jobNonce: String,
    val workflowUrl: String,
    val expiresAtEpochSec: Long
)

data class GricExtractUiState(
    val sessionState: GricExtractSessionState = GricExtractSessionState.IDLE,
    val mode: GricExtractMode? = null,
    val busy: Boolean = false,
    val polling: Boolean = false,
    val sealedPubKey: String = "",
    val pubKeyFingerprint: String = "",
    val jobNonce: String = "",
    val workflowUrl: String = GricExtractClient.workflowPageUrl(GricExtractClient.DEFAULT_GITHUB_REPO),
    val runId: Long? = null,
    val runUrl: String = "",
    val expiresAtEpochSec: Long = 0L,
    val sysimgApi: String = GricExtractClient.DEFAULT_SYSIMG_API,
    val apkVersion: String = "",
    val verifiedBy: String = "",
    val githubRepo: String = GricExtractClient.DEFAULT_GITHUB_REPO,
    val githubRef: String = GricExtractClient.DEFAULT_GITHUB_REF,
    val githubOauthClientId: String = GricExtractClient.DEFAULT_GITHUB_DEVICE_CLIENT_ID,
    val deviceUserCode: String = "",
    val deviceVerificationUri: String = "",
    val deviceExpiresAtEpochSec: Long = 0L,
    val targetRepoResolved: String = "",
    val hasGithubPat: Boolean = false,
    val hasGricSecret: Boolean = false,
    val hasLynkcoAppsecret: Boolean = false,
    val statusMessage: String = "",
    val errorMessage: String = ""
)

private class EphemeralGricSession(
    val privRaw: ByteArray,
    val sealedPubKey: String,
    val pubKeyFingerprint: String,
    val jobNonce: String,
    val mode: GricExtractMode,
    val repo: String,
    val ref: String,
    val sysimgApi: String,
    val apkVersion: String,
    val workflowUrl: String,
    val createdAtEpochSec: Long,
    val expiresAtEpochSec: Long,
    @Volatile var runId: Long? = null,
    @Volatile var runUrl: String = ""
) {
    fun clearPrivateKey() {
        privRaw.fill(0)
    }
}

class GricExtractController(
    private val configStore: EncryptedConfigStore,
    private val extractClient: GricExtractClient,
    private val scope: CoroutineScope,
    private val nowSecProvider: () -> Long = { System.currentTimeMillis() / 1000L },
    private val sleepFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val random: SecureRandom = SecureRandom(),
    private val onConfigUpdated: () -> Unit = {}
) {
    private val sessionRef = AtomicReference<EphemeralGricSession?>(null)
    private val pollJobRef = AtomicReference<Job?>(null)
    // Ephemeral OAuth Device Flow token: strictly memory-only, never persisted to disk.
    private val ephemeralDeviceTokenRef = AtomicReference<String?>(null)

    private val _uiState = MutableStateFlow(buildInitialUiState())
    val uiState: StateFlow<GricExtractUiState> = _uiState.asStateFlow()

    private fun buildInitialUiState(): GricExtractUiState {
        val cfg = configStore.load()
        val repo = cfg.gricExtractGithubRepo.trim().ifEmpty { GricExtractClient.DEFAULT_GITHUB_REPO }
        val ref = cfg.gricExtractGithubRef.trim().ifEmpty { GricExtractClient.DEFAULT_GITHUB_REF }
        val clientId = cfg.gricGithubOauthClientId.trim().ifEmpty { GricExtractClient.DEFAULT_GITHUB_DEVICE_CLIENT_ID }
        return GricExtractUiState(
            githubRepo = repo,
            githubRef = ref,
            githubOauthClientId = clientId,
            workflowUrl = GricExtractClient.workflowPageUrl(repo),
            hasGithubPat = cfg.gricExtractGithubPat.isNotBlank(),
            hasGricSecret = cfg.gricSecret.isNotBlank(),
            hasLynkcoAppsecret = cfg.lynkcoAppsecret.isNotBlank()
        )
    }

    fun refreshFromConfig() {
        val cfg = configStore.load()
        val repo = cfg.gricExtractGithubRepo.trim().ifEmpty { GricExtractClient.DEFAULT_GITHUB_REPO }
        val ref = cfg.gricExtractGithubRef.trim().ifEmpty { GricExtractClient.DEFAULT_GITHUB_REF }
        val clientId = cfg.gricGithubOauthClientId.trim().ifEmpty { GricExtractClient.DEFAULT_GITHUB_DEVICE_CLIENT_ID }
        _uiState.update { cur ->
            cur.copy(
                githubRepo = repo,
                githubRef = ref,
                githubOauthClientId = clientId,
                workflowUrl = GricExtractClient.workflowPageUrl(repo),
                hasGithubPat = cfg.gricExtractGithubPat.isNotBlank(),
                hasGricSecret = cfg.gricSecret.isNotBlank(),
                hasLynkcoAppsecret = cfg.lynkcoAppsecret.isNotBlank()
            )
        }
    }

    fun saveGithubOauthClientId(clientId: String) {
        val cleaned = clientId.trim()
        val valid = if (cleaned.isEmpty()) "" else GricExtractClient.validateOauthClientId(cleaned)
        val updated = configStore.update { it.copy(gricGithubOauthClientId = valid) }
        onConfigUpdated()
        _uiState.update { cur ->
            cur.copy(
                githubOauthClientId = updated.gricGithubOauthClientId,
                statusMessage = if (valid.isNotEmpty()) "GitHub Device Flow Client ID 已保存" else "已清空 Client ID",
                errorMessage = ""
            )
        }
    }

    fun saveGithubConfig(
        repo: String,
        ref: String,
        pat: String = "",
        clearPat: Boolean = false
    ) {
        val validRepo = GricExtractClient.validateGithubRepo(repo)
        val validRef = GricExtractClient.validateGithubRef(ref)
        val cleanedPat = if (clearPat) {
            ""
        } else if (pat.isNotBlank()) {
            GricExtractClient.validateGithubPat(pat)
        } else {
            null
        }
        val updated = configStore.update { cur ->
            cur.copy(
                gricExtractGithubRepo = validRepo,
                gricExtractGithubRef = validRef,
                gricExtractGithubPat = cleanedPat ?: cur.gricExtractGithubPat
            )
        }
        onConfigUpdated()
        _uiState.update { cur ->
            cur.copy(
                githubRepo = updated.gricExtractGithubRepo,
                githubRef = updated.gricExtractGithubRef,
                workflowUrl = GricExtractClient.workflowPageUrl(updated.gricExtractGithubRepo),
                hasGithubPat = updated.gricExtractGithubPat.isNotBlank(),
                statusMessage = "GitHub 提取配置已加密保存",
                errorMessage = ""
            )
        }
    }

    fun startManualSession(
        repo: String? = null,
        ref: String? = null
    ): GricSessionSnapshot {
        cancelPollingOnly()
        clearActiveSession()

        val cfg = configStore.load()
        val effectiveRepo = GricExtractClient.validateGithubRepo(
            repo?.trim()?.takeIf { it.isNotEmpty() } ?: cfg.gricExtractGithubRepo
        )
        val effectiveRef = GricExtractClient.validateGithubRef(
            ref?.trim()?.takeIf { it.isNotEmpty() } ?: cfg.gricExtractGithubRef
        )
        if (effectiveRepo != cfg.gricExtractGithubRepo || effectiveRef != cfg.gricExtractGithubRef) {
            configStore.update {
                it.copy(
                    gricExtractGithubRepo = effectiveRepo,
                    gricExtractGithubRef = effectiveRef
                )
            }
            onConfigUpdated()
        }

        val (privRaw, pubRaw) = X25519Pure.generateKeyPair(random)
        val pubB64 = GricSealCrypto.encodeBase64UrlNoPad(pubRaw)
        val fingerprint = GricSealCrypto.fingerprintPublicKey(pubB64)
        val jobNonce = randomHexNonce8()
        val nowSec = nowSecProvider()
        val expiresAt = nowSec + SESSION_TTL_SEC
        val wfUrl = GricExtractClient.workflowPageUrl(effectiveRepo)

        val session = EphemeralGricSession(
            privRaw = privRaw,
            sealedPubKey = pubB64,
            pubKeyFingerprint = fingerprint,
            jobNonce = jobNonce,
            mode = GricExtractMode.MANUAL_L1,
            repo = effectiveRepo,
            ref = effectiveRef,
            sysimgApi = GricExtractClient.DEFAULT_SYSIMG_API,
            apkVersion = "",
            workflowUrl = wfUrl,
            createdAtEpochSec = nowSec,
            expiresAtEpochSec = expiresAt
        )
        sessionRef.set(session)

        _uiState.update { cur ->
            cur.copy(
                sessionState = GricExtractSessionState.AWAITING_PASTE,
                mode = GricExtractMode.MANUAL_L1,
                busy = false,
                polling = false,
                sealedPubKey = pubB64,
                pubKeyFingerprint = fingerprint,
                jobNonce = jobNonce,
                workflowUrl = wfUrl,
                runId = null,
                runUrl = "",
                expiresAtEpochSec = expiresAt,
                githubRepo = effectiveRepo,
                githubRef = effectiveRef,
                statusMessage = "已生成一次性 X25519 公钥与 Nonce（30 分钟有效），请在 GitHub Actions 运行提取后粘贴 CCSEAL1. 密文。",
                errorMessage = ""
            )
        }

        return GricSessionSnapshot(
            sealedPubKey = pubB64,
            pubKeyFingerprint = fingerprint,
            jobNonce = jobNonce,
            workflowUrl = wfUrl,
            expiresAtEpochSec = expiresAt
        )
    }

    suspend fun unsealAndSave(sealedText: String): UnsealedGricResult =
        unsealAndSaveInternal(sealedText = sealedText, cancelPoller = true)

    private suspend fun unsealAndSaveInternal(
        sealedText: String,
        cancelPoller: Boolean
    ): UnsealedGricResult {
        val session = sessionRef.get()
            ?: throw IllegalStateException("当前没有有效的一次性提取会话，请先生成公钥或发起提取。")

        val nowSec = nowSecProvider()
        if (nowSec >= session.expiresAtEpochSec) {
            expireSession(session)
            throw IllegalStateException("提取会话已超过 30 分钟有效期，已自动销毁内存私钥，请重新发起。")
        }

        val privCopy = synchronized(session) {
            if (session.privRaw.all { it == 0.toByte() }) {
                throw IllegalStateException("当前会话一次性私钥已销毁，请重新发起提取会话。")
            }
            session.privRaw.copyOf()
        }

        val result = try {
            GricSealCrypto.unsealGricPayload(
                sealedEnvelope = sealedText,
                privRaw = privCopy,
                expectedNonce = session.jobNonce
            )
        } catch (exc: Exception) {
            failSession(
                session = session,
                message = SecretMasker.redact(exc.message ?: "加密信封解包失败")
            )
            throw exc
        } finally {
            privCopy.fill(0)
        }

        configStore.update { cur ->
            cur.copy(gricSecret = result.gricSecret)
        }
        onConfigUpdated()

        synchronized(session) {
            session.clearPrivateKey()
        }
        sessionRef.compareAndSet(session, null)
        if (cancelPoller) {
            cancelPollingOnly()
        }

        _uiState.update { cur ->
            cur.copy(
                sessionState = GricExtractSessionState.COMPLETED,
                busy = false,
                polling = false,
                apkVersion = result.apkVersion,
                verifiedBy = result.verifiedBy,
                hasGricSecret = true,
                statusMessage = "gricSecret 已通过 X25519 端到端解密校验并加密落盘，一次性内存私钥已清零销毁。",
                errorMessage = ""
            )
        }
        return result
    }

    suspend fun startAutoExtract(
        repo: String = "",
        ref: String = "",
        pat: String = "",
        sysimgApi: String = GricExtractClient.DEFAULT_SYSIMG_API,
        apkVersion: String = ""
    ): GricSessionSnapshot {
        cancelPollingOnly()
        clearActiveSession()

        val cfg = configStore.load()
        val effectiveRepo = GricExtractClient.validateGithubRepo(
            repo.trim().ifEmpty { cfg.gricExtractGithubRepo }
        )
        val effectiveRef = GricExtractClient.validateGithubRef(
            ref.trim().ifEmpty { cfg.gricExtractGithubRef }
        )
        val rawPat = pat.trim().ifEmpty { cfg.gricExtractGithubPat }
        if (rawPat.isBlank()) {
            throw IllegalArgumentException("尚未配置 GitHub PAT（仅需 actions:write 权限），请填入 PAT 或改用 L1 免 Token 模式。")
        }
        val effectivePat = GricExtractClient.validateGithubPat(rawPat)
        val validApi = GricExtractClient.validateSysimgApi(sysimgApi)
        val validApkVer = GricExtractClient.validateApkVersion(apkVersion)

        if (effectiveRepo != cfg.gricExtractGithubRepo ||
            effectiveRef != cfg.gricExtractGithubRef ||
            effectivePat != cfg.gricExtractGithubPat
        ) {
            configStore.update {
                it.copy(
                    gricExtractGithubRepo = effectiveRepo,
                    gricExtractGithubRef = effectiveRef,
                    gricExtractGithubPat = effectivePat
                )
            }
            onConfigUpdated()
        }

        val (privRaw, pubRaw) = X25519Pure.generateKeyPair(random)
        val pubB64 = GricSealCrypto.encodeBase64UrlNoPad(pubRaw)
        val fingerprint = GricSealCrypto.fingerprintPublicKey(pubB64)
        val jobNonce = randomHexNonce8()
        val nowSec = nowSecProvider()
        val expiresAt = nowSec + SESSION_TTL_SEC
        val wfUrl = GricExtractClient.workflowPageUrl(effectiveRepo)

        val session = EphemeralGricSession(
            privRaw = privRaw,
            sealedPubKey = pubB64,
            pubKeyFingerprint = fingerprint,
            jobNonce = jobNonce,
            mode = GricExtractMode.AUTO_L2,
            repo = effectiveRepo,
            ref = effectiveRef,
            sysimgApi = validApi,
            apkVersion = validApkVer,
            workflowUrl = wfUrl,
            createdAtEpochSec = nowSec,
            expiresAtEpochSec = expiresAt
        )

        _uiState.update { cur ->
            cur.copy(
                busy = true,
                errorMessage = "",
                statusMessage = "正在向 GitHub Actions 派发提取任务...",
                githubRepo = effectiveRepo,
                githubRef = effectiveRef,
                hasGithubPat = true,
                workflowUrl = wfUrl
            )
        }

        try {
            extractClient.dispatchWorkflow(
                repo = effectiveRepo,
                ref = effectiveRef,
                pat = effectivePat,
                sealedPubKey = pubB64,
                jobNonce = jobNonce,
                sysimgApi = validApi,
                apkVersion = validApkVer
            )
        } catch (exc: Exception) {
            session.clearPrivateKey()
            val safeErr = SecretMasker.redact(exc.message ?: "派发工作流失败")
            _uiState.update { cur ->
                cur.copy(
                    sessionState = GricExtractSessionState.FAILED,
                    mode = GricExtractMode.AUTO_L2,
                    busy = false,
                    polling = false,
                    statusMessage = "",
                    errorMessage = safeErr
                )
            }
            throw exc
        }

        sessionRef.set(session)
        _uiState.update { cur ->
            cur.copy(
                sessionState = GricExtractSessionState.QUEUED,
                mode = GricExtractMode.AUTO_L2,
                busy = false,
                polling = true,
                sealedPubKey = pubB64,
                pubKeyFingerprint = fingerprint,
                jobNonce = jobNonce,
                workflowUrl = wfUrl,
                runId = null,
                runUrl = "",
                expiresAtEpochSec = expiresAt,
                sysimgApi = validApi,
                apkVersion = validApkVer,
                statusMessage = "已派发 GitHub Actions 提取任务，正在每 15 秒轮询结果...",
                errorMessage = ""
            )
        }

        val job = scope.launch(start = CoroutineStart.LAZY) {
            pollLoop(session, effectivePat, clearDeviceTokenOnFinish = false)
        }
        pollJobRef.set(job)
        job.start()

        return GricSessionSnapshot(
            sealedPubKey = pubB64,
            pubKeyFingerprint = fingerprint,
            jobNonce = jobNonce,
            workflowUrl = wfUrl,
            expiresAtEpochSec = expiresAt
        )
    }

    /**
     * Scheme 1: Zero-PAT GitHub App / OAuth Device Flow one-tap extraction.
     * The temporary GitHub access token is kept ONLY in memory, never written to EncryptedConfigStore,
     * and wiped in `finally` on completion, error, expiry, or cancellation.
     */
    suspend fun startDeviceFlowExtract(
        clientId: String = "",
        upstreamRepo: String = "",
        ref: String = "",
        sysimgApi: String = GricExtractClient.DEFAULT_SYSIMG_API,
        apkVersion: String = "",
        scopeOauth: String = "public_repo workflow"
    ) {
        cancelPollingOnly()
        clearActiveSession()
        ephemeralDeviceTokenRef.set(null)

        val cfg = configStore.load()
        val effectiveClientId = GricExtractClient.validateOauthClientId(
            clientId.trim().ifEmpty { cfg.gricGithubOauthClientId }
                .ifEmpty { GricExtractClient.DEFAULT_GITHUB_DEVICE_CLIENT_ID }
        )
        val effectiveUpstream = GricExtractClient.validateGithubRepo(
            upstreamRepo.trim().ifEmpty { cfg.gricExtractGithubRepo }
        )
        val effectiveRef = GricExtractClient.validateGithubRef(
            ref.trim().ifEmpty { cfg.gricExtractGithubRef }
        )
        val validApi = GricExtractClient.validateSysimgApi(sysimgApi)
        val validApkVer = GricExtractClient.validateApkVersion(apkVersion)

        if (effectiveClientId != cfg.gricGithubOauthClientId) {
            configStore.update { it.copy(gricGithubOauthClientId = effectiveClientId) }
            onConfigUpdated()
        }

        _uiState.update { cur ->
            cur.copy(
                busy = true,
                polling = false,
                mode = GricExtractMode.DEVICE_FLOW_L0,
                githubOauthClientId = effectiveClientId,
                githubRepo = effectiveUpstream,
                githubRef = effectiveRef,
                deviceUserCode = "",
                deviceVerificationUri = "",
                targetRepoResolved = "",
                statusMessage = "正在向 GitHub 申请一次性设备授权码...",
                errorMessage = ""
            )
        }

        val devResp = try {
            extractClient.requestDeviceCode(clientId = effectiveClientId, scope = scopeOauth)
        } catch (exc: Exception) {
            _uiState.update { cur ->
                cur.copy(
                    sessionState = GricExtractSessionState.FAILED,
                    busy = false,
                    polling = false,
                    errorMessage = SecretMasker.redact(exc.message ?: "申请设备授权码失败"),
                    statusMessage = ""
                )
            }
            throw exc
        }

        val authDeadlineSec = nowSecProvider() + devResp.expiresInSec
        _uiState.update { cur ->
            cur.copy(
                sessionState = GricExtractSessionState.AWAITING_DEVICE_AUTH,
                mode = GricExtractMode.DEVICE_FLOW_L0,
                busy = false,
                polling = true,
                deviceUserCode = devResp.userCode,
                deviceVerificationUri = devResp.verificationUri,
                deviceExpiresAtEpochSec = authDeadlineSec,
                statusMessage = "请复制上方授权码 ${devResp.userCode}，点击「打开 GitHub 授权」完成一次确认；回到 App 后将自动 Fork、提取并销毁临时令牌。",
                errorMessage = ""
            )
        }

        val job = scope.launch(start = CoroutineStart.LAZY) {
            runDeviceFlowLifecycle(
                clientId = effectiveClientId,
                devResp = devResp,
                authDeadlineSec = authDeadlineSec,
                upstreamRepo = effectiveUpstream,
                ref = effectiveRef,
                sysimgApi = validApi,
                apkVersion = validApkVer
            )
        }
        pollJobRef.set(job)
        job.start()
    }

    private suspend fun runDeviceFlowLifecycle(
        clientId: String,
        devResp: DeviceCodeResponse,
        authDeadlineSec: Long,
        upstreamRepo: String,
        ref: String,
        sysimgApi: String,
        apkVersion: String
    ) {
        var intervalMs = (devResp.intervalSec * 1000L).coerceAtLeast(pollIntervalMs.coerceAtMost(5_000L))
        if (pollIntervalMs < 500L) {
            // Fast deterministic interval when overridden by offline unit tests
            intervalMs = pollIntervalMs
        }
        var accessToken: String? = null
        var createdSession: EphemeralGricSession? = null
        try {
            while (scope.isActive && accessToken == null) {
                sleepFn(intervalMs)
                if (nowSecProvider() >= authDeadlineSec) {
                    _uiState.update { cur ->
                        cur.copy(
                            sessionState = GricExtractSessionState.EXPIRED,
                            polling = false,
                            deviceUserCode = "",
                            statusMessage = "",
                            errorMessage = "GitHub 设备授权超时未确认，请重新发起。"
                        )
                    }
                    return
                }
                when (val poll = extractClient.pollDeviceAccessToken(clientId, devResp.deviceCode)) {
                    is DeviceTokenPollResult.Pending -> Unit
                    is DeviceTokenPollResult.SlowDown -> {
                        val nextSec = poll.newIntervalSec
                        intervalMs = if (nextSec != null && pollIntervalMs >= 500L) {
                            nextSec * 1000L
                        } else if (pollIntervalMs < 500L) {
                            pollIntervalMs
                        } else {
                            (intervalMs + 5_000L).coerceAtMost(60_000L)
                        }
                    }
                    is DeviceTokenPollResult.Authorized -> {
                        accessToken = poll.accessToken
                        ephemeralDeviceTokenRef.set(poll.accessToken)
                    }
                    is DeviceTokenPollResult.Failed -> {
                        _uiState.update { cur ->
                            cur.copy(
                                sessionState = GricExtractSessionState.FAILED,
                                polling = false,
                                deviceUserCode = "",
                                statusMessage = "",
                                errorMessage = SecretMasker.redact(poll.reason)
                            )
                        }
                        return
                    }
                }
            }
            val token = accessToken ?: return

            _uiState.update { cur ->
                cur.copy(
                    sessionState = GricExtractSessionState.PREPARING_FORK,
                    deviceUserCode = "",
                    statusMessage = "授权成功（临时令牌仅存内存），正在检查并准备提取仓库..."
                )
            }

            val repoName = upstreamRepo.substringAfter('/')
            val targetRepo = if (extractClient.canPushToRepo(upstreamRepo, token)) {
                upstreamRepo
            } else {
                val login = extractClient.getAuthenticatedUserLogin(token)
                val expectedFork = "$login/$repoName"
                val resolvedFork = if (extractClient.repoExists(expectedFork, token)) {
                    expectedFork
                } else {
                    _uiState.update { cur ->
                        cur.copy(statusMessage = "正在为您的账号自动 Fork 提取仓库 $expectedFork...")
                    }
                    val forked = extractClient.forkRepo(upstreamRepo, token)
                    var ready = false
                    repeat(10) {
                        if (extractClient.repoExists(forked, token)) {
                            ready = true
                            return@repeat
                        }
                        sleepFn(if (pollIntervalMs < 500L) pollIntervalMs else 2_000L)
                    }
                    if (!ready) {
                        throw IllegalStateException("Fork 仓库仍在创建中，请稍候 10 秒重试")
                    }
                    forked
                }
                extractClient.enableRepoActionsBestEffort(resolvedFork, token)
                resolvedFork
            }

            val (privRaw, pubRaw) = X25519Pure.generateKeyPair(random)
            val pubB64 = GricSealCrypto.encodeBase64UrlNoPad(pubRaw)
            val fingerprint = GricSealCrypto.fingerprintPublicKey(pubB64)
            val jobNonce = randomHexNonce8()
            val nowSec = nowSecProvider()
            val expiresAt = nowSec + SESSION_TTL_SEC
            val wfUrl = GricExtractClient.workflowPageUrl(targetRepo)

            val session = EphemeralGricSession(
                privRaw = privRaw,
                sealedPubKey = pubB64,
                pubKeyFingerprint = fingerprint,
                jobNonce = jobNonce,
                mode = GricExtractMode.DEVICE_FLOW_L0,
                repo = targetRepo,
                ref = ref,
                sysimgApi = sysimgApi,
                apkVersion = apkVersion,
                workflowUrl = wfUrl,
                createdAtEpochSec = nowSec,
                expiresAtEpochSec = expiresAt
            )
            createdSession = session
            sessionRef.set(session)

            extractClient.dispatchWorkflow(
                repo = targetRepo,
                ref = ref,
                pat = token,
                sealedPubKey = pubB64,
                jobNonce = jobNonce,
                sysimgApi = sysimgApi,
                apkVersion = apkVersion
            )

            _uiState.update { cur ->
                cur.copy(
                    sessionState = GricExtractSessionState.QUEUED,
                    mode = GricExtractMode.DEVICE_FLOW_L0,
                    polling = true,
                    sealedPubKey = pubB64,
                    pubKeyFingerprint = fingerprint,
                    jobNonce = jobNonce,
                    workflowUrl = wfUrl,
                    targetRepoResolved = targetRepo,
                    expiresAtEpochSec = expiresAt,
                    sysimgApi = sysimgApi,
                    apkVersion = apkVersion,
                    statusMessage = "已在 $targetRepo 派发云端提取任务，正在自动轮询（完成后立即销毁临时授权令牌）...",
                    errorMessage = ""
                )
            }

            pollLoop(session, token, clearDeviceTokenOnFinish = true)
        } catch (_: CancellationException) {
            // Cancelled cleanly
        } catch (exc: Exception) {
            val safeErr = SecretMasker.redact(exc.message ?: "GitHub 授权提取失败")
            val s = createdSession
            if (s != null) {
                failSession(s, safeErr)
            } else {
                _uiState.update { cur ->
                    cur.copy(
                        sessionState = GricExtractSessionState.FAILED,
                        busy = false,
                        polling = false,
                        deviceUserCode = "",
                        statusMessage = "",
                        errorMessage = safeErr
                    )
                }
            }
        } finally {
            ephemeralDeviceTokenRef.set(null)
            pollJobRef.compareAndSet(currentCoroutineContext()[Job], null)
        }
    }

    private suspend fun pollLoop(
        session: EphemeralGricSession,
        pat: String,
        clearDeviceTokenOnFinish: Boolean = false
    ) {
        try {
            while (scope.isActive && sessionRef.get() === session) {
                sleepFn(pollIntervalMs)
                if (sessionRef.get() !== session) return

                if (nowSecProvider() >= session.expiresAtEpochSec) {
                    expireSession(session)
                    return
                }

                try {
                    val currentRunId = session.runId
                    val runInfo = if (currentRunId == null) {
                        extractClient.findTriggeredRun(
                            repo = session.repo,
                            pat = pat,
                            createdSinceEpochSec = session.createdAtEpochSec
                        )
                    } else {
                        extractClient.getRunStatus(
                            repo = session.repo,
                            pat = pat,
                            runId = currentRunId
                        )
                    }

                    if (runInfo == null) {
                        continue
                    }

                    session.runId = runInfo.id
                    if (runInfo.htmlUrl.isNotBlank()) {
                        session.runUrl = runInfo.htmlUrl
                    }

                    if (runInfo.status == "completed") {
                        if (runInfo.conclusion != "success") {
                            failSession(
                                session = session,
                                message = "云端提取任务结束（${runInfo.conclusion.ifBlank { "failed" }}），请查看运行日志。"
                            )
                            return
                        }

                        val artName = "gric-sealed-${session.jobNonce}"
                        val artifacts = extractClient.listArtifacts(session.repo, pat, runInfo.id)
                        val matched = artifacts.firstOrNull { it.name == artName } ?: continue

                        val sealedEnvelope = extractClient.downloadAndExtractEnvelopeFromZip(
                            repo = session.repo,
                            pat = pat,
                            artifactId = matched.id,
                            expectedSizeBytes = matched.sizeInBytes
                        )
                        unsealAndSaveInternal(sealedEnvelope, cancelPoller = false)
                        runCatching {
                            extractClient.deleteArtifact(session.repo, pat, matched.id)
                        }
                        return
                    } else {
                        val nextState = if (runInfo.status == "in_progress") {
                            GricExtractSessionState.IN_PROGRESS
                        } else {
                            GricExtractSessionState.QUEUED
                        }
                        val statusText = if (nextState == GricExtractSessionState.IN_PROGRESS) {
                            "云端无头模拟器正在提取并校验 gricSecret..."
                        } else {
                            "云端任务排队中，等待 runner 分配..."
                        }
                        _uiState.update { cur ->
                            cur.copy(
                                sessionState = nextState,
                                polling = true,
                                runId = session.runId,
                                runUrl = session.runUrl,
                                statusMessage = statusText
                            )
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (ioe: IOException) {
                    val safeErr = SecretMasker.redact(ioe.message ?: "网络波动").take(140)
                    _uiState.update { cur ->
                        cur.copy(statusMessage = "轮询云端状态暂遇波动（将自动重试）：$safeErr")
                    }
                } catch (fatal: Exception) {
                    val safeErr = SecretMasker.redact(fatal.message ?: "云端提取或解包失败")
                    failSession(session, safeErr)
                    return
                }
            }
        } catch (_: CancellationException) {
            // Cancelled cleanly
        } finally {
            if (clearDeviceTokenOnFinish) {
                ephemeralDeviceTokenRef.set(null)
            }
            pollJobRef.compareAndSet(currentCoroutineContext()[Job], null)
        }
    }

    fun saveManualGricSecret(
        secret: String,
        lynkcoAppsecret: String = ""
    ) {
        val validSecret = GricSealCrypto.validateGricSecret(secret)
        val cleanedAppsecret = lynkcoAppsecret.trim()
        if (cleanedAppsecret.isNotEmpty()) {
            require(cleanedAppsecret.length in 8..256 && cleanedAppsecret.none { it.isWhitespace() || it.code < 33 || it.code > 126 }) {
                "lynkcoAppsecret 格式或长度非法"
            }
            SecretMasker.register(cleanedAppsecret)
        }

        val updated = configStore.update { cur ->
            cur.copy(
                gricSecret = validSecret,
                lynkcoAppsecret = if (cleanedAppsecret.isNotEmpty()) cleanedAppsecret else cur.lynkcoAppsecret
            )
        }
        onConfigUpdated()
        _uiState.update { cur ->
            cur.copy(
                hasGricSecret = updated.gricSecret.isNotBlank(),
                hasLynkcoAppsecret = updated.lynkcoAppsecret.isNotBlank(),
                statusMessage = "GRIC 密钥已校验并加密保存至本机 Keystore",
                errorMessage = ""
            )
        }
    }

    fun cancelSession() {
        cancelPollingOnly()
        clearActiveSession()
        ephemeralDeviceTokenRef.set(null)
        _uiState.update { cur ->
            cur.copy(
                sessionState = GricExtractSessionState.IDLE,
                busy = false,
                polling = false,
                sealedPubKey = "",
                pubKeyFingerprint = "",
                jobNonce = "",
                deviceUserCode = "",
                deviceVerificationUri = "",
                targetRepoResolved = "",
                runId = null,
                runUrl = "",
                expiresAtEpochSec = 0L,
                statusMessage = "已取消提取会话并清零销毁内存私钥与临时授权令牌",
                errorMessage = ""
            )
        }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = "") }
    }

    private fun expireSession(session: EphemeralGricSession) {
        synchronized(session) {
            session.clearPrivateKey()
        }
        sessionRef.compareAndSet(session, null)
        cancelPollingOnly()
        _uiState.update { cur ->
            cur.copy(
                sessionState = GricExtractSessionState.EXPIRED,
                busy = false,
                polling = false,
                statusMessage = "",
                errorMessage = "提取会话已超过 30 分钟有效期，已自动销毁内存私钥，请重新发起。"
            )
        }
    }

    private fun failSession(session: EphemeralGricSession, message: String) {
        synchronized(session) {
            session.clearPrivateKey()
        }
        sessionRef.compareAndSet(session, null)
        cancelPollingOnly()
        _uiState.update { cur ->
            cur.copy(
                sessionState = GricExtractSessionState.FAILED,
                busy = false,
                polling = false,
                runId = session.runId,
                runUrl = session.runUrl,
                statusMessage = "",
                errorMessage = SecretMasker.redact(message)
            )
        }
    }

    private fun clearActiveSession() {
        val old = sessionRef.getAndSet(null)
        if (old != null) {
            synchronized(old) {
                old.clearPrivateKey()
            }
        }
    }

    private fun cancelPollingOnly() {
        pollJobRef.getAndSet(null)?.cancel()
    }

    internal suspend fun awaitPollingForTest() {
        pollJobRef.get()?.join()
    }

    internal fun hasLivePrivateKeyForTest(): Boolean {
        val s = sessionRef.get() ?: return false
        return synchronized(s) {
            s.privRaw.any { it != 0.toByte() }
        }
    }

    internal fun hasLiveDeviceTokenForTest(): Boolean =
        !ephemeralDeviceTokenRef.get().isNullOrEmpty()

    private fun randomHexNonce8(): String {
        val bytes = ByteArray(8)
        random.nextBytes(bytes)
        val sb = StringBuilder(16)
        for (b in bytes) {
            sb.append(HEX_CHARS[(b.toInt() ushr 4) and 0x0f])
            sb.append(HEX_CHARS[b.toInt() and 0x0f])
        }
        return sb.toString()
    }

    companion object {
        const val SESSION_TTL_SEC: Long = 1800L
        const val DEFAULT_POLL_INTERVAL_MS: Long = 15_000L
        private val HEX_CHARS = "0123456789abcdef".toCharArray()
    }
}
