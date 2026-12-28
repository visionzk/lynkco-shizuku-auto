package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.engine.WorkflowRunOptions
import io.github.lkyauto.lynkco.notify.NotificationDispatcher
import io.github.lkyauto.lynkco.notify.NotifyPriority
import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.DailyDoneStore
import io.github.lkyauto.lynkco.state.EncryptedConfigStore
import io.github.lkyauto.lynkco.state.ExecutionMode
import io.github.lkyauto.lynkco.state.LynkCoClock
import io.github.lkyauto.lynkco.state.RunArchiveStore
import io.github.lkyauto.lynkco.state.RunRecord
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.io.IOException
import java.time.LocalDate
import java.time.OffsetDateTime

class ProtocolWorkflowEngine(
    private val configStore: EncryptedConfigStore,
    private val protocolStateStore: ProtocolStateStore,
    private val dailyDoneStore: DailyDoneStore,
    private val runArchiveStore: RunArchiveStore,
    private val notificationDispatcher: NotificationDispatcher,
    private val apiClientFactory: (
        secrets: ResolvedProtocolSecrets,
        deviceId: String,
        token: String,
        retries: Int
    ) -> LynkCoApiClient,
    private val clockDate: () -> LocalDate = { LynkCoClock.today() },
    private val nowIso: () -> String = { OffsetDateTime.now().toString() },
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val onStageProgress: (String) -> Unit = {},
    private val executionMutex: Mutex = Mutex()
) {
    private data class AuthSession(
        val token: String,
        val deviceId: String,
        val source: String,
        val hasRefreshToken: Boolean,
        val secrets: ResolvedProtocolSecrets
    )

    suspend fun run(options: WorkflowRunOptions = WorkflowRunOptions()): RunRecord = runExclusive(options, null)

    /** Only an explicit foreground confirmation can request this. Neither a retry nor a daily alarm can. */
    suspend fun tryShareOnly(confirmedDay: LocalDate): RunRecord =
        runExclusive(WorkflowRunOptions(forceRun = true, sendNotifications = false), confirmedDay)

    private suspend fun runExclusive(options: WorkflowRunOptions, shareDay: LocalDate?): RunRecord {
        if (!executionMutex.tryLock()) {
            val today = clockDate()
            return RunRecord(
                runId = "busy_${today}_${nowMillis()}",
                startedAtIso = nowIso(),
                status = "busy",
                engineMode = ExecutionMode.PROTOCOL_API.name,
                error = "已有自动化任务正在执行，已跳过并发触发"
            )
        }
        try {
            return runLocked(options, shareDay)
        } finally {
            executionMutex.unlock()
        }
    }

    suspend fun queryStatusOnly(): ProtocolStatusSnapshot = readStatus(reconcile = false)

    /** Explicit user check. No remote task writes, only reconcile an existing local run. */
    suspend fun verifyTodayTasks(): ProtocolStatusSnapshot = readStatus(reconcile = true)

    private suspend fun readStatus(reconcile: Boolean): ProtocolStatusSnapshot {
        if (!executionMutex.tryLock()) {
            throw IllegalStateException("已有自动化任务正在执行，请稍后再试")
        }
        try {
            val config = configStore.load()
            val today = clockDate()
            val pending = if (reconcile) dailyDoneStore.isDoneToday(today, requireShare = true)
                .withLegacyShareHint(runArchiveStore.listRecent()).takeIf { it.runId.startsWith("proto_${today}_") }
                else null
            if (config.connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) {
                throw IllegalStateException("当前处于云端联动模式，已拦截本机协议直连查验防顶号")
            }
            val secrets = protocolStateStore.resolveSecrets(config)
            if (!secrets.hasRequiredSignSecrets()) {
                throw ProtocolConfigMissingException("未配置签名密钥，请先一键提取或手动粘贴 LYNKCO_APP_SECRETS")
            }
            var session = loadOrRefreshToken(config, secrets, forceRefresh = false) {}
            val client = apiClientFactory(secrets, session.deviceId, session.token, config.protocolRetries)

            val (energyResp, s1) = callReadBaselineWithKickoutProbe(config, session, client, "myEnergy") { it.getMyEnergy() }
            session = s1
            val (dayInfoResp, _) = callReadBaselineWithKickoutProbe(config, session, client, "signDayInfo") { it.getSignDayInfo() }

            if (protocolStateStore.load().authInvalid) {
                protocolStateStore.update { st ->
                    st.copy(authInvalid = false, authInvalidReason = "")
                }
            }

            val continueResp = tryResponse { client.getContinueDays() }
            val growthResp = tryResponse { client.getGrowth() }
            val tasksResp = tryResponse { client.getTaskList() }

            val sign = extractSignStatus(dayInfoResp)
            val alreadySigned = sign == 1
            val point = extractPoint(energyResp)
            val (level, growth) = extractGrowth(growthResp)
            val continueDays = extractContinueDays(continueResp)
            val tasks = extractTaskSummaries(tasksResp)
            val shareComplete = dailyShareCompletion(tasksResp, energyResp, growthResp)
            checkCurrentDay(today, config, client)
            if (pending != null && sign != null) {
                // A negative task check says nothing about whether a report was sent.
                // Preserve skipped/failed, a lost receipt and any verification requirement.
                val share = if (shareComplete == true) "shared" else pending.shareStatus
                dailyDoneStore.recordProtocolProgress(
                    today, pending.runId, when {
                        alreadySigned -> "already_signed"
                        pending.signStatus == "not_attempted" -> "not_attempted"
                        else -> "not_signed"
                    }, share
                )
            }

            return ProtocolStatusSnapshot(
                tokenSource = session.source,
                alreadySigned = alreadySigned,
                coPoints = point,
                growthLevel = level,
                growthValue = growth,
                continueDays = continueDays,
                tasksSummary = tasks,
                dailyShareCompleted = shareComplete,
                daySignStatus = sign,
                checkedDate = today.toString()
            )
        } catch (auth: ProtocolAuthExpiredException) {
            val detail = SecretMasker.redact(auth.message ?: "登录态已失效")
            val reason = if (detail.contains("登录态已失效") && detail.contains("顶下线")) {
                detail
            } else {
                "登录态已失效（可能在其他设备或本机领克官方 App 登录被顶下线，或 RefreshToken 已过期），请重新登录或切换为 Shizuku 控屏模式。详情：$detail"
            }
            protocolStateStore.markAuthInvalid(reason, nowIso = nowIso())
            throw auth
        } finally {
            executionMutex.unlock()
        }
    }

    private suspend fun runLocked(options: WorkflowRunOptions, shareDay: LocalDate?): RunRecord {
        val config = configStore.load()
        if (config.connectionMode == io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) {
            val now = nowIso()
            return RunRecord(
                runId = "cloud_blocked_${clockDate()}_${nowMillis()}",
                startedAtIso = now,
                status = "skipped",
                engineMode = ExecutionMode.PROTOCOL_API.name,
                error = "当前处于云端联动模式，已禁止本机协议执行防顶号"
            )
        }
        val today = clockDate()
        val shareOnly = shareDay != null
        if (shareOnly) {
            check(shareDay == today && config.executionMode == ExecutionMode.PROTOCOL_API) {
                "日期或执行方式已变更，请重新确认分享"
            }
        }
        val effectiveDoShare = shareOnly || (!options.signOnlyOverride && config.protocolDoShare)
        val source = when {
            shareOnly -> "share_only"
            options.isRetryRun -> "retry"
            options.triggeredByAlarm -> "alarm"
            options.signOnlyOverride -> "sign_only"
            else -> "manual"
        }
        val runId = "proto_${today}_${nowMillis()}"
        val startedAt = nowIso()

        val states = mutableListOf<String>()
        val logs = mutableListOf<String>()

        fun enterState(stage: String) {
            states += stage
            logs += "[$stage] 进入阶段"
            onStageProgress(stage)
        }

        fun log(msg: String) {
            logs += SecretMasker.redact(msg)
        }

        enterState("INIT")
        enterState("PRECHECK")

        val prior = dailyDoneStore.isDoneToday(today, requireShare = effectiveDoShare).let {
            if (it.runId.isBlank()) it.withLegacyShareHint(runArchiveStore.listRecent()) else it
        }
        val automatic = !options.forceRun || options.isRetryRun || options.triggeredByAlarm
        // An earlier share-only check must never consume today's scheduled sign-in.
        val holdShare = effectiveDoShare && prior.shareNeedsCheck && prior.signStatus == "not_attempted"
        val pending = prior.signNeedsCheck || (effectiveDoShare && prior.shareNeedsCheck && !holdShare)
        if (!shareOnly && (automatic || (pending && !options.signOnlyOverride))) {
            val doneCheck = prior
            if (doneCheck.done || pending) {
                log(if (pending) "今日任务待核对，未重新提交签到或分享" else
                    "今日 ($today) 已完成签到任务（runId=${doneCheck.runId}），协议模式零网络跳过")
                val skipped = RunRecord(
                    runId = runId,
                    startedAtIso = startedAt,
                    status = "skipped",
                    engineMode = ExecutionMode.PROTOCOL_API.name,
                    stateHistory = states,
                    triggerSource = source,
                    signStatus = doneCheck.signStatus,
                    signReadback = if (doneCheck.signCompleted) 1 else null,
                    signDetail = if (pending) "请在服务页核对今日任务" else "当日防重锁生效，跳过重复执行",
                    shareStatus = doneCheck.shareStatus,
                    shareDetail = if (pending) "请在服务页核对今日任务" else "当日防重锁生效，跳过重复执行",
                    logLines = logs
                )
                runArchiveStore.saveRecord(skipped)
                if (!pending && config.notifyOnSkip && options.sendNotifications) {
                    notificationDispatcher.dispatch(
                        config = config,
                        title = "领克每日任务已跳过（协议）",
                        body = "今日（$today）任务已完成，无需重复执行。",
                        priority = NotifyPriority.NORMAL
                    )
                }
                return skipped
            }
        }

        var status = "failed"
        var signStatus = ""
        var signDetail = ""
        var shareStatus = if (effectiveDoShare) "" else "skipped"
        var shareDetail = if (effectiveDoShare) "" else "已关闭每日分享或仅签到模式"
        var coPointsDisplay = ""
        var energyDisplay = ""
        var errorMsg = ""
        var isAuthExpired = false
        var notifyBody = ""
        val finishedRun: RunRecord
        var signReadback: Int? = null
        var rewardSummary = ""
        var pointReview = ""
        var pointsPending = false
        var progressWriteFailed = false

        try {
            check(!prior.clockRolledBack) { "设备日期早于已有任务记录，请校准系统时间" }
            val secrets = protocolStateStore.resolveSecrets(config)
            if (!secrets.hasRequiredSignSecrets()) {
                throw ProtocolConfigMissingException("未配置签名密钥（nativeAppKey / nativeAppSecret），请先一键获取或手动导入")
            }

            enterState("AUTH_REFRESH")
            var session = loadOrRefreshToken(config, secrets, forceRefresh = false, log = ::log)
            val client = apiClientFactory(secrets, session.deviceId, session.token, config.protocolRetries)

            enterState("FETCH_BASELINE")
            val (energyBeforeResp, s1) = callReadBaselineWithKickoutProbe(config, session, client, "myEnergy") {
                it.getMyEnergy()
            }
            session = s1
            val (dayInfoResp, _) = callReadBaselineWithKickoutProbe(config, session, client, "signDayInfo") {
                it.getSignDayInfo()
            }
            val pointBefore = extractPoint(energyBeforeResp)
            val initialSign = extractSignStatus(dayInfoResp)
            val alreadySigned = initialSign == 1
            val growthBeforeResp = tryResponse { client.getGrowth() }
            val (_, growthBefore) = extractGrowth(growthBeforeResp)
            log("基线读取完成：Co积分=$pointBefore，能量体=$growthBefore，签到状态=${initialSign ?: "未知"}")
            checkCurrentDay(today, config, client)

            if (!shareOnly) enterState("DAILY_SIGN")
            val submitted = !shareOnly && initialSign == 0
            val signResp = if (submitted) tryResponse { client.doSign() } else null
            val accepted = signResp?.isSubmissionAccepted() == true
            val rewards = if (accepted) SignRewards.from(signResp) else SignRewards()
            rewardSummary = rewards.summary
            signReadback = initialSign.takeIf { alreadySigned }
            when {
                shareOnly -> log("本次仅测试分享，未提交签到，未修改定时设置")
                alreadySigned -> log("领克已返回今日已签到，跳过提交")
                !submitted -> log("未读取到明确的今日签到状态，暂停提交")
                accepted -> log("签到已提交，等待领克回读当天状态")
                signResp == null -> log("签到请求未收到有效回执，仅查询当天状态，不重复提交")
                else -> log("签到回执未确认受理，继续核对当天状态")
            }
            if (submitted) signStatus = "unconfirmed"
            checkCurrentDay(today, config, client)

            enterState("POST_SHARE")
            var shareOk = !effectiveDoShare
            var reportStarted = false
            val shareBefore = if (effectiveDoShare && (initialSign != null || shareOnly)) {
                dailyShareCompletion(tryResponse { client.getTaskList() }, energyBeforeResp, growthBeforeResp)
            } else null
            val knownShared = effectiveDoShare && (prior.shareStatus == "shared" || shareBefore == true)
            if (!shareOnly && holdShare && !knownShared) {
                shareOk = false
                shareStatus = prior.shareStatus
                shareDetail = "已保留上次分享结果，本次定时只处理签到"
            } else if (options.signOnlyOverride && config.protocolDoShare && prior.shareNeedsCheck) {
                // Correcting the sign cannot clear the previously unconfirmed share.
                shareOk = false
                shareStatus = prior.shareStatus
                shareDetail = if (prior.shareVerificationPending) "本次仅签到，分享仍需在领克 App 完成验证"
                    else "本次仅签到，未重复上报分享"
            } else if (!shareOnly && effectiveDoShare && initialSign == null) {
                shareStatus = "skipped"
                shareDetail = "未取得今日签到状态，暂未提交分享"
            } else if (knownShared) {
                shareOk = true
                shareStatus = "shared"
                shareDetail = "已记录今日分享，不重复提交"
            } else if (shareOnly && prior.shareReportPending) {
                shareOk = false
                shareStatus = prior.shareStatus
                shareDetail = "本次只查分享进度，未重复上报。请在领克 App 核对当天浏览和奖励"
            } else if (effectiveDoShare) {
                checkCurrentDay(today, config, client)
                val shareRes = runCatching {
                    client.doShare(beforeReport = {
                        checkCurrentDay(today, config, client)
                        // If the process stops during the POST or its readback, the next
                        // run must check progress instead of replaying a possible write.
                        val sign = when {
                            alreadySigned -> "already_signed"
                            submitted -> "unconfirmed"
                            prior.signNeedsCheck || prior.signCompleted -> prior.signStatus
                            else -> "not_attempted"
                        }
                        try {
                            dailyDoneStore.recordProtocolProgress(today, runId, sign, "unconfirmed")
                        } catch (error: IOException) {
                            progressWriteFailed = true
                            throw IllegalStateException("无法保存分享进度，本次未上报，请检查存储空间", error)
                        }
                        reportStarted = true
                    })
                }.getOrElse { err ->
                    if (err is CancellationException) throw err
                    ShareTaskResult(
                        ok = false,
                        via = "simple",
                        articleId = "",
                        articleTitle = "",
                        detailMessage = SecretMasker.redact(err.message ?: err.toString()),
                        reportUnconfirmed = reportStarted
                    )
                }
                shareOk = shareRes.ok
                shareStatus = when {
                    shareRes.verificationRequired -> "verification_required"
                    shareRes.reportUnconfirmed -> if (reportStarted) "unconfirmed" else "response_invalid"
                    shareRes.ok -> "reported"
                    else -> "failed"
                }
                shareDetail = shareRes.detailMessage
                log("协议分享结果：ok=${shareRes.ok}, via=${shareRes.via}, detail=${shareRes.detailMessage}")
            }

            enterState("SETTLE_METRICS")
            val delaySec = config.protocolEnergyDelaySec.coerceIn(0, 300)
            val settleReport = reportStarted && shareStatus in setOf("reported", "unconfirmed")
            if (delaySec > 0 && (submitted || settleReport)) {
                delayFn(delaySec * 1_000L)
            }
            val settlement = settleSign(
                client, config, today, submitted, alreadySigned, signResp,
                pointBefore, rewards.points
            )
            signReadback = if (shareOnly) initialSign else settlement.dayStatus
            val signOk = signReadback == 1
            signStatus = when {
                signOk && alreadySigned -> "already_signed"
                shareOnly && prior.signNeedsCheck -> prior.signStatus
                shareOnly && initialSign == null && prior.signCompleted -> "already_signed"
                shareOnly -> "not_attempted"
                signOk -> "signed"
                signResp != null && !accepted -> "failed"
                signReadback == 0 -> "not_signed"
                else -> "unconfirmed"
            }
            signDetail = if (shareOnly) "本次仅测试分享，未提交签到" else when (signStatus) {
                "already_signed" -> "今日已签到，未重复提交"
                "signed" -> "领克回读确认今日已签到"
                "failed" -> SecretMasker.redact(signResp?.message.orEmpty().ifBlank { "签到请求未获确认" }).take(120)
                "not_signed" -> "领克回读今日仍未签到，请在“服务”核对后仅补签到。"
                else -> "未能确认今日签到状态，请在“服务”核对后再操作。"
            }
            log(signDetail)
            val growth = tryResponse { client.getGrowth() }
            val continueDays = extractContinueDays(tryResponse { client.getContinueDays() })
            val initial = ShareReadback(tryResponse { client.getTaskList() }, settlement.energyResponse, growth)
            val after = if (settleReport) settleShare(client, config, today, initial) else initial
            checkCurrentDay(today, config, client)

            val shareReadback = after.completed
            val pointAfter = extractPoint(after.energy).takeUnless { it == "?" } ?: extractPoint(initial.energy)
            if (shareStatus !in setOf("skipped", "")) {
                when {
                    shareReadback == true -> {
                        shareOk = true
                        shareStatus = "shared"
                        shareDetail = "领克任务中心已确认今日分享完成"
                    }
                    shareReadback == false && shareStatus == "reported" -> {
                        shareOk = false
                        shareDetail = "分享请求已上报，今日任务仍未完成。请在领克 App 核对当日浏览和奖励"
                        shareStatus = "not_shared"
                    }
                    shareStatus == "reported" && reportStarted -> {
                        shareOk = false
                        shareDetail = "分享请求已上报，是否被浏览及奖励到账情况请在领克 App 核对"
                    }
                }
                log(shareDetail)
            }
            val (levelAfter, growthAfter) = extractGrowth(after.growth)
            coPointsDisplay = formatDelta(pointBefore, pointAfter)
            energyDisplay = formatDelta(growthBefore, growthAfter)
            val difference = pointAfter.toLongOrNull()?.let { end -> pointBefore.toLongOrNull()?.let { end - it } }
            pointsPending = rewards.points?.let { it > 0 && (difference == null || difference < it) } == true
            pointReview = buildString {
                append("Co 积分 $pointBefore → $pointAfter")
                when {
                    difference == null -> append("（未能核对余额变化）")
                    difference == 0L -> append("（无变化）")
                    difference > 0L -> append("（+$difference）")
                    else -> append("（$difference）")
                }
                if (pointsPending) append("，回执中的积分奖励尚未核实")
            }
            if (rewardSummary.isNotBlank()) log(rewardSummary)
            log("结算读取：$pointReview，能量体=${energyDisplay.ifBlank { "未知" }}，连签=${continueDays ?: "-"}")

            protocolStateStore.update { st ->
                st.copy(
                    authInvalid = false,
                    authInvalidReason = "",
                    lastContinueDays = continueDays ?: st.lastContinueDays,
                    lastPointAfter = pointAfter.takeIf { it != "?" } ?: st.lastPointAfter,
                    lastGrowthAfter = growthAfter.takeIf { it != "?" } ?: st.lastGrowthAfter,
                    lastGrowthLevel = levelAfter.takeIf { it != "?" } ?: st.lastGrowthLevel
                )
            }

            val overallOk = (shareOnly || signOk) && shareOk
            status = when {
                overallOk -> "success"
                shareOnly -> if (shareStatus == "failed") "failed" else "partial"
                signOk -> "partial"
                signStatus == "unconfirmed" -> "unconfirmed"
                else -> "failed"
            }
            if (!overallOk) {
                errorMsg = buildList {
                    if (!shareOnly && !signOk) add(signDetail)
                    if (shareStatus == "verification_required") add(shareDetail)
                    else if (!shareOk) add(shareDetail)
                }.joinToString("；")
            }

            notifyBody = buildNotificationBody(
                status = status,
                signStatus = signStatus,
                signDetail = signDetail,
                shareStatus = shareStatus,
                shareDetail = shareDetail,
                pointReview = pointReview,
                rewardSummary = rewardSummary,
                pointsPending = pointsPending,
                energy = energyDisplay,
                continueDays = continueDays,
                tasks = extractTaskSummaries(after.tasks),
                error = errorMsg
            )
        } catch (auth: ProtocolAuthExpiredException) {
            isAuthExpired = true
            val detail = SecretMasker.redact(auth.message ?: "登录态已失效")
            errorMsg = if (detail.contains("登录态已失效") && detail.contains("顶下线")) {
                detail
            } else {
                "登录态已失效（可能在其他设备或本机领克官方 App 登录被顶下线，或 RefreshToken 已过期），请重新登录或切换为 Shizuku 控屏模式。详情：$detail"
            }
            protocolStateStore.markAuthInvalid(errorMsg, nowIso = nowIso())
            log("协议鉴权失效：$errorMsg")
        } catch (cfgErr: ProtocolConfigMissingException) {
            errorMsg = SecretMasker.redact(cfgErr.message ?: "未配置协议密钥或凭据")
            log("协议配置缺失：$errorMsg")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Throwable) {
            errorMsg = SecretMasker.redact(e.message ?: e.toString())
            log("协议执行异常：$errorMsg")
        } finally {
            enterState("ARCHIVE_AND_NOTIFY")
            if (notifyBody.isNotBlank() && !progressWriteFailed && today == clockDate()) {
                val savedShare = if (shareStatus == "skipped" && prior.shareNeedsCheck) prior.shareStatus else shareStatus
                dailyDoneStore.recordProtocolProgress(today, runId, signStatus, savedShare)
            }
            val record = RunRecord(
                runId = runId,
                startedAtIso = startedAt,
                status = status,
                engineMode = ExecutionMode.PROTOCOL_API.name,
                stateHistory = states,
                signStatus = signStatus,
                signDetail = signDetail,
                triggerSource = source,
                signReadback = signReadback,
                pointReview = pointReview,
                pointsPending = pointsPending,
                rewardSummary = rewardSummary,
                shareStatus = shareStatus,
                shareDetail = shareDetail,
                popupsDismissed = 0,
                coPoints = coPointsDisplay,
                energy = energyDisplay,
                error = errorMsg,
                logLines = logs
            )
            finishedRun = record
            runArchiveStore.saveRecord(record)
            runArchiveStore.pruneOldRuns()

            if (options.sendNotifications) {
                val priority = if (status == "success" || record.signCompleted && shareStatus in setOf("verification_required", "reported"))
                    NotifyPriority.NORMAL else NotifyPriority.HIGH_ALERT
                val title = when {
                    record.signNeedsCheck || status == "partial" || pointsPending ->
                        "领克${record.signLabel}${if (pointsPending) " · 积分待核对" else ""} · ${record.shareLabel}（$today）"
                    status == "success" -> "领克每日任务完成（协议 · $today）"
                    isAuthExpired -> "领克协议凭据已失效（可能被顶下线）"
                    else -> "领克每日任务失败（协议 · $today）"
                }
                val finalBody = notifyBody.ifBlank {
                    buildString {
                        appendLine("模式：直连协议")
                        appendLine("状态：$status")
                        if (errorMsg.isNotBlank()) appendLine("原因：$errorMsg")
                    }.trim()
                }
                runCatching { notificationDispatcher.dispatch(config, title, finalBody, priority) }
            }
        }

        return runArchiveStore.listRecent().firstOrNull { it.runId == runId } ?: finishedRun
    }

    private fun checkCurrentDay(today: LocalDate, config: AppConfig, client: LynkCoApiClient) {
        check(today == clockDate()) { "已跨日，请重新核对今日任务" }
        val current = configStore.load()
        val session = protocolStateStore.load()
        check(!session.loggedOut && config.connectionMode == current.connectionMode &&
            config.executionMode == current.executionMode &&
            config.protocolManualToken == current.protocolManualToken &&
            config.protocolManualRefreshToken == current.protocolManualRefreshToken &&
            (session.token.isBlank() || GatewaySigner.normalizeBearerToken(session.token) == client.token)
        ) { "账号或连接方式已更改，请重新核对今日任务" }
    }

    private suspend fun tryResponse(call: suspend () -> ApiJsonResponse): ApiJsonResponse? =
        try {
            call()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }

    private data class SignRewards(val points: Int? = null, val energy: Int? = null, val cards: Int? = null) {
        val summary: String get() = listOfNotNull(
            points?.let { "Co 积分 +$it" },
            energy?.let { "能量体 +$it" },
            cards?.let { "补签卡 +$it 张" }
        ).joinToString("，").let { if (it.isBlank()) "" else "签到回执 $it" }

        companion object {
            fun from(resp: ApiJsonResponse?): SignRewards {
                val data = resp?.dataElement as? JsonObject ?: return SignRewards()
                fun count(key: String) = (data[key] as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }
                return SignRewards(count("rewardPointNumber"), count("rewardEnergyNumber"), count("rewardSignCardNumber"))
            }
        }
    }

    private data class SignSettlement(val dayStatus: Int?, val energyResponse: ApiJsonResponse?)

    private data class ShareReadback(
        val tasks: ApiJsonResponse?,
        val energy: ApiJsonResponse?,
        val growth: ApiJsonResponse?
    ) {
        val completed = dailyShareCompletion(tasks, energy, growth)
    }

    /** Only re-read sources that showed an unfinished daily share. Never repeat the report. */
    private suspend fun settleShare(
        client: LynkCoApiClient, config: AppConfig, today: LocalDate, initial: ShareReadback
    ): ShareReadback {
        suspend fun refresh(previous: ApiJsonResponse?, read: suspend () -> ApiJsonResponse): ApiJsonResponse? {
            if (dailyShareCompletion(previous) != false) return previous
            checkCurrentDay(today, config, client)
            return tryResponse(read)?.takeIf { dailyShareCompletion(it) != null } ?: previous
        }

        var current = initial
        for (pause in listOf(1_500L, 3_000L)) {
            if (current.completed != false) break
            delayFn(pause)
            current = ShareReadback(
                refresh(current.tasks, client::getTaskList),
                refresh(current.energy, client::getMyEnergy),
                refresh(current.growth, client::getGrowth)
            )
        }
        // Even the first task read can confirm the share after the balance was fetched.
        if (current.completed == true && dailyShareCompletion(current.energy) == null) {
            checkCurrentDay(today, config, client)
            val latest = tryResponse { client.getMyEnergy() }
            if (extractPoint(latest) != "?") current = current.copy(energy = latest)
        }
        return current
    }

    /** Refresh independent observations, never the write. A streak or a balance cannot prove a sign. */
    private suspend fun settleSign(
        client: LynkCoApiClient,
        config: AppConfig,
        today: LocalDate,
        submitted: Boolean,
        alreadySigned: Boolean,
        receipt: ApiJsonResponse?,
        before: String,
        reward: Int?
    ): SignSettlement {
        var dayStatus: Int? = if (alreadySigned) 1 else null
        var energyResponse: ApiJsonResponse? = null
        var checkDay = submitted
        var checkPoint = true
        val maySettle = submitted && (receipt == null || receipt.isSubmissionAccepted())
        for (pause in listOf(0L, 1_500L, 3_000L)) {
            if (pause > 0L) delayFn(pause)
            checkCurrentDay(today, config, client)
            if (checkDay) {
                dayStatus = extractSignStatus(tryResponse { client.getSignDayInfo() })
                checkDay = maySettle && dayStatus != 1
            }
            if (checkPoint) {
                val latest = tryResponse { client.getMyEnergy() }
                if (extractPoint(latest) != "?" || energyResponse == null) energyResponse = latest
                val point = extractPoint(energyResponse)
                val delta = point.toLongOrNull()?.let { end -> before.toLongOrNull()?.let { end - it } }
                // Daily sign-in can award energy alone. Poll points only for missing data or an explicit credit.
                checkPoint = maySettle && (point == "?" || (reward != null && reward > 0 && delta != null && delta < reward))
            }
            if (!checkDay && !checkPoint) break
        }
        return SignSettlement(dayStatus, energyResponse)
    }

    private suspend fun loadOrRefreshToken(
        config: AppConfig,
        secrets: ResolvedProtocolSecrets,
        forceRefresh: Boolean,
        log: (String) -> Unit
    ): AuthSession {
        val currentState = protocolStateStore.load()
        val resolved = protocolStateStore.resolveCredentials(config, currentState, nowIso = nowIso())
        var activeState = resolved.state
        if (resolved.mutated) {
            protocolStateStore.save(activeState)
        }
        if (resolved.decision == "logged_out") {
            throw ProtocolConfigMissingException("当前已手动登出领克账号，请重新登录领克账号或导入迁移 JSON")
        }

        val now = nowMillis()
        if (!forceRefresh && resolved.stateToken.isNotBlank() && resolved.tokenExpireAt != null) {
            val remainMs = resolved.tokenExpireAt - now
            if (remainMs > LynkCoApiClient.TOKEN_CACHE_SAFETY_MARGIN_MS) {
                log("命中缓存 token（剩余约 ${remainMs / 1000} 秒），跳过续期")
                return AuthSession(
                    token = GatewaySigner.normalizeBearerToken(resolved.stateToken),
                    deviceId = resolved.deviceId,
                    source = "cache",
                    hasRefreshToken = resolved.refreshToken.isNotBlank() && resolved.deviceId.isNotBlank(),
                    secrets = secrets
                )
            }
        }

        if (resolved.refreshToken.isNotBlank() && resolved.deviceId.isNotBlank()) {
            val refreshClient = apiClientFactory(secrets, resolved.deviceId, "", config.protocolRetries)
            try {
                val refreshed = refreshClient.refreshToken(resolved.refreshToken, resolved.deviceId)
                activeState = protocolStateStore.applyRefreshedCredentials(
                    rawState = activeState,
                    token = refreshed.token,
                    refreshToken = refreshed.refreshToken,
                    expireAt = refreshed.expireAt,
                    refreshExpireAt = refreshed.refreshExpireAt,
                    deviceId = resolved.deviceId,
                    nowIso = nowIso()
                )
                protocolStateStore.save(activeState)
                log("已通过 refreshToken 自动续期并持久化最新凭据")
                return AuthSession(
                    token = refreshed.token,
                    deviceId = resolved.deviceId,
                    source = "refresh",
                    hasRefreshToken = true,
                    secrets = secrets
                )
            } catch (io: IOException) {
                throw io
            } catch (auth: ProtocolAuthExpiredException) {
                if (forceRefresh || config.protocolManualToken.isBlank()) {
                    throw auth
                }
                log("refreshToken 续期失败，尝试回退静态 token")
            }
        }

        if (!forceRefresh && resolved.token.isNotBlank()) {
            return AuthSession(
                token = GatewaySigner.normalizeBearerToken(resolved.token),
                deviceId = resolved.deviceId,
                source = "static",
                hasRefreshToken = false,
                secrets = secrets
            )
        }

        throw ProtocolConfigMissingException("未找到有效领克账号凭据，请先在应用内完成「滑块 + 短信登录」或导入迁移 JSON")
    }

    private suspend fun callReadBaselineWithKickoutProbe(
        config: AppConfig,
        session: AuthSession,
        client: LynkCoApiClient,
        label: String,
        call: suspend (LynkCoApiClient) -> ApiJsonResponse
    ): Pair<ApiJsonResponse, AuthSession> {
        val resp = call(client)
        if (resp.isBaselineHealthy()) {
            return resp to session
        }

        // Authoritative kickout probe when using cached token with an available refreshToken
        if (session.source == "cache" && session.hasRefreshToken) {
            val refreshedSession = loadOrRefreshToken(
                config = config,
                secrets = session.secrets,
                forceRefresh = true,
                log = {}
            )
            client.setToken(refreshedSession.token)
            val retried = call(client)
            if (retried.isBaselineHealthy()) {
                return retried to refreshedSession
            }
            if (retried.looksLikeAuthFailure()) {
                throw ProtocolAuthExpiredException("[$label] 强制续期后仍返回鉴权失效（HTTP ${retried.httpStatus}）")
            }
            throw IllegalStateException("[$label] 接口返回业务异常（HTTP ${retried.httpStatus}）：${SecretMasker.redact(retried.message.ifBlank { retried.codeStr })}")
        }

        if (resp.looksLikeAuthFailure()) {
            throw ProtocolAuthExpiredException("[$label] 返回登录失效（HTTP ${resp.httpStatus}）：${SecretMasker.redact(resp.message)}")
        }
        throw IllegalStateException("[$label] 接口返回异常（HTTP ${resp.httpStatus}）：${SecretMasker.redact(resp.message.ifBlank { resp.codeStr })}")
    }

    private fun buildNotificationBody(
        status: String,
        signStatus: String,
        signDetail: String,
        shareStatus: String,
        shareDetail: String,
        pointReview: String,
        rewardSummary: String,
        pointsPending: Boolean,
        energy: String,
        continueDays: Int?,
        tasks: List<String>,
        error: String
    ): String {
        val lines = mutableListOf(
            "模式：直连协议（免 Shizuku / 免微信）",
            "状态：" + when (status) {
                "success" -> if (pointsPending) "签到已确认，积分待核对" else "今日任务完成"
                "unconfirmed" -> "签到待核对"
                "partial" -> when (shareStatus) {
                    "verification_required" -> "签到已确认，分享待验证"
                    "reported", "unconfirmed" -> "签到已确认，分享待核对"
                    else -> "签到已确认，分享未完成"
                }
                else -> "任务未完成"
            },
            "签到：" + when (signStatus) {
                "signed" -> "领克回读确认今日已签到"
                "already_signed" -> "今日已签到"
                else -> signDetail.ifBlank { "未完成" }
            },
            "分享：" + if (shareStatus == "verification_required") "待验证。$shareDetail" else shareDetail
        )
        if (rewardSummary.isNotBlank()) lines += rewardSummary
        if (pointReview.isNotBlank()) lines += pointReview
        if (energy.isNotBlank()) lines += "能量体：$energy"
        if (shareStatus !in setOf("", "shared", "skipped")) lines += SHARE_RULE
        if (continueDays != null) lines += "连续签到：$continueDays 天"
        if (tasks.isNotEmpty()) {
            lines += "任务：${tasks.take(3).joinToString("；")}"
        }
        if (error.isNotBlank() && status != "partial" && shareStatus != "verification_required") {
            lines += "异常：$error"
        }
        return lines.joinToString("\n")
    }

    companion object {
        fun extractPoint(resp: ApiJsonResponse?): String {
            if (resp?.isBaselineHealthy() != true) return "?"
            val data = resp.dataElement as? JsonObject ?: return "?"
            return (data["point"] as? JsonPrimitive)?.contentOrNull?.trim()?.toLongOrNull()?.toString() ?: "?"
        }

        fun extractSignStatus(resp: ApiJsonResponse?): Int? {
            if (resp?.isBaselineHealthy() != true) return null
            val data = resp.dataElement as? JsonObject ?: return null
            return (data["signStatus"] as? JsonPrimitive)?.intOrNull?.takeIf { it == 0 || it == 1 }
        }

        fun extractContinueDays(resp: ApiJsonResponse?): Int? {
            if (resp?.isBaselineHealthy() != true) return null
            val data = resp.dataElement as? JsonObject ?: return null
            return (data["continueDays"] as? JsonPrimitive)?.intOrNull
        }

        fun extractGrowth(resp: ApiJsonResponse?): Pair<String, String> {
            if (resp?.isBaselineHealthy() != true) return "?" to "?"
            val data = resp.dataElement as? JsonObject ?: return "?" to "?"
            val levelVo = (data["accountLevelVo"] as? JsonObject) ?: data
            val name = (levelVo["name"] as? JsonPrimitive)?.contentOrNull?.trim().takeUnless { it.isNullOrEmpty() } ?: "?"
            val growth = (levelVo["growth"] as? JsonPrimitive)?.contentOrNull?.trim().takeUnless { it.isNullOrEmpty() } ?: "?"
            return name to growth
        }

        const val SHARE_RULE = "“分享热爱”需车主当日首次分享内容且当日被浏览，奖励以领克 App 为准。"

        private val shareNames = setOf("分享热爱", "每日分享", "每日分享文章", "每日文章分享")
        private val taskCollections = listOf("taskList", "dailyTasks", "dailyTaskList", "tasks", "list", "rows")
        private val fraction = Regex("""([0-9]{1,3})\s*/\s*([0-9]{1,3})次?""")

        /** Some responses only contain streak milestones. Do not use those or balance changes as evidence. */
        internal fun dailyShareCompletion(vararg responses: ApiJsonResponse?): Boolean? {
            val observations = mutableSetOf<Boolean>()
            fun inspect(value: JsonElement?, depth: Int) {
                if (depth > 4) return
                when (value) {
                    is JsonArray -> value.forEach { inspect(it, depth + 1) }
                    is JsonObject -> {
                        val name = ((value["taskName"] ?: value["name"]) as? JsonPrimitive)?.contentOrNull?.trim()
                        if (name in shareNames) {
                            for (key in listOf("taskProcess", "statusText", "buttonText", "taskStatusName")) {
                                val text = (value[key] as? JsonPrimitive)?.contentOrNull?.trim() ?: continue
                                when (text) {
                                    "已完成" -> observations += true
                                    "去完成", "未完成" -> observations += false
                                    else -> {
                                        val parts = fraction.matchEntire(text) ?: continue
                                        val goal = parts.groupValues[2].toInt()
                                        if (goal > 0) observations += (parts.groupValues[1].toInt() >= goal)
                                    }
                                }
                            }
                            (value["completed"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                                ?.let { observations += it }
                        }
                        taskCollections.forEach { key -> inspect(value[key], depth + 1) }
                    }
                    else -> Unit
                }
            }
            for (resp in responses) if (resp?.isBaselineHealthy() == true) inspect(resp.dataElement, 0)
            return observations.singleOrNull()
        }

        fun extractTaskSummaries(resp: ApiJsonResponse?): List<String> {
            val arr = resp?.json?.get("data") as? JsonArray ?: return emptyList()
            return arr.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val name = (obj["taskName"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val proc = (obj["taskProcess"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (name.isEmpty()) null else "$name $proc".trim()
            }
        }

        fun formatDelta(before: String, after: String): String {
            if (after == "?") return ""
            val b = before.toLongOrNull()
            val a = after.toLongOrNull()
            if (b != null && a != null) {
                val delta = a - b
                return when {
                    delta > 0L -> "$after (+$delta)"
                    delta < 0L -> "$after ($delta)"
                    else -> after
                }
            }
            return after
        }
    }
}
