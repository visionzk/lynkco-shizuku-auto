package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.engine.WorkflowRunOptions
import io.github.lkyauto.lynkco.notify.LocalNotificationSink
import io.github.lkyauto.lynkco.notify.NotificationDispatcher
import io.github.lkyauto.lynkco.notify.NotifyPriority
import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.DailyDoneStore
import io.github.lkyauto.lynkco.state.EncryptedConfigStore
import io.github.lkyauto.lynkco.state.ExecutionMode
import io.github.lkyauto.lynkco.state.RunArchiveStore
import io.github.lkyauto.lynkco.state.RunRecord
import io.github.lkyauto.lynkco.state.SecretCipher
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LynkCoApiClientAndWorkflowTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer

    private val fakeCipher = object : SecretCipher {
        override fun encrypt(plain: String): String {
            val xored = plain.toByteArray(Charsets.UTF_8).map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
            return Base64.getEncoder().encodeToString(xored)
        }

        override fun decrypt(cipherText: String): String {
            val raw = Base64.getDecoder().decode(cipherText)
            val restored = raw.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
            return String(restored, Charsets.UTF_8)
        }
    }

    private class RecordingLocalSink : LocalNotificationSink {
        val events = mutableListOf<Triple<String, String, NotifyPriority>>()
        override fun post(title: String, body: String, priority: NotifyPriority) {
            events += Triple(title, body, priority)
        }
    }

    @Before
    fun setUp() {
        SecretMasker.clear()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        SecretMasker.clear()
    }

    private fun testClient(): OkHttpClient = LynkCoApiClient.defaultHttpClient(timeoutSec = 5)

    private fun baseConfig(doShare: Boolean = true, appCode: String = ""): AppConfig = AppConfig(
        executionMode = ExecutionMode.PROTOCOL_API,
        protocolDoShare = doShare,
        protocolEnergyDelaySec = 1,
        protocolRetries = 2,
        protocolNativeAppKey = "203900001",
        protocolNativeAppSecret = "SyntheticTestSecretKey32Chars123",
        protocolNativeAppCode = appCode,
        protocolManualRefreshToken = "bearerRT_INIT_001",
        protocolManualDeviceId = "dev0011223344556"
    )

    private class DirectDailyCase(
        val engine: ProtocolWorkflowEngine,
        val done: DailyDoneStore,
        val archive: RunArchiveStore,
        val session: ProtocolStateStore,
        val notifications: RecordingLocalSink,
        val calls: MutableList<String>,
        var today: LocalDate = LocalDate.of(2026, 12, 28),
        var signed: Boolean = false,
        var signRejected: Boolean = false,
        var applySign: Boolean = true,
        var signReply: String = """{"success":true,"code":"200"}""",
        var staleDayReads: Int = 0,
        var stalePointReads: Int = 0,
        var pointAfter: Int = 5,
        var growthBefore: Int = 1603,
        var dayOverride: String? = null,
        var dayAfter: String? = null,
        var pointReplyAfter: String? = null,
        var onTaskRead: (Int) -> Unit = {},
        var loseSignResponse: Boolean = false,
        var loseShareResponse: Boolean = false,
        var gateAtArticleList: Boolean = false,
        var redirectReport: Boolean = false,
        var afterSubmit: () -> Unit = {},
        var onShareReport: () -> Unit = {},
        var codeReply: String = """{"code":"share.need.validate.check","message":"share.need.validate.check","data":null}""",
        var reportReply: String = """{"code":"200"}""",
        var taskReply: String = """{"success":true,"data":[{"taskName":"连续签到7天","taskProcess":"6/7"}]}"""
    )

    private fun directDailyCase(config: AppConfig = baseConfig()): DirectDailyCase {
        val cfg = EncryptedConfigStore(File(tempFolder.root, "case-config.json"), fakeCipher)
        cfg.save(config.copy(protocolEnergyDelaySec = 0))
        val session = ProtocolStateStore(File(tempFolder.root, "case-session.json"), fakeCipher)
        val done = DailyDoneStore(File(tempFolder.root, "case-done.json"))
        val archive = RunArchiveStore(File(tempFolder.root, "case-archive"))
        val sink = RecordingLocalSink()
        val url = server.url("").toString().trimEnd('/')
        val steps = mutableListOf<String>()
        var tick = 0L
        lateinit var test: DirectDailyCase
        val engine = ProtocolWorkflowEngine(
            configStore = cfg, protocolStateStore = session, dailyDoneStore = done, runArchiveStore = archive,
            notificationDispatcher = NotificationDispatcher(localSink = sink),
            apiClientFactory = { secrets, deviceId, token, retries ->
                LynkCoApiClient(testClient(), secrets, deviceId, token, baseUrl = url, nativeBaseUrl = url,
                    retries = retries, retryDelayMs = 0L, sleepFn = {})
            },
            clockDate = { test.today }, nowIso = { "${test.today}T06:30:00+08:00" },
            nowMillis = { 1_798_400_000_000L + tick++ }, delayFn = {}
        )
        test = DirectDailyCase(engine, done, archive, session, sink, steps)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                steps += path
                val body = when (path) {
                    LynkCoApiClient.EP_REFRESH ->
                        """{"code":"success","data":{"centerTokenDto":{"token":"bearerTEST_SIGN","refreshToken":"bearerTEST_REFRESH","expireAt":1999999999999}}}"""
                    LynkCoApiClient.EP_MY_ENERGY -> {
                        val after = steps.count { it == path } > 1
                        val pt = if (after && test.stalePointReads-- <= 0) test.pointAfter else 5
                        test.pointReplyAfter?.takeIf { after } ?: """{"code":"success","data":{"point":$pt}}"""
                    }
                    LynkCoApiClient.EP_SIGN_DAY_INFO -> {
                        val after = steps.contains(LynkCoApiClient.EP_SIGN_UPGRADE)
                        val signed = test.signed && (!after || test.staleDayReads-- <= 0)
                        test.dayOverride ?: test.dayAfter?.takeIf { after } ?:
                            """{"success":true,"data":{"signStatus":${if (signed) 1 else 0}}}"""
                    }
                    LynkCoApiClient.EP_SIGN_UPGRADE -> {
                        test.signed = !test.signRejected && test.applySign
                        test.afterSubmit()
                        if (test.loseSignResponse) return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                        if (test.signRejected) """{"success":false,"code":"fail","message":"签到未受理"}"""
                        else test.signReply
                    }
                    LynkCoApiClient.EP_CONTINUE_DAYS -> """{"success":true,"data":{"continueDays":57}}"""
                    LynkCoApiClient.EP_MY_GROWTH -> {
                        val value = if (steps.contains(LynkCoApiClient.EP_SIGN_UPGRADE)) 1603 else test.growthBefore
                        """{"code":"success","data":{"accountLevelVo":{"growth":$value}}}"""
                    }
                    LynkCoApiClient.EP_TASK_LIST -> {
                        test.onTaskRead(steps.count { it == path })
                        test.taskReply
                    }
                    LynkCoApiClient.EP_EXPLORE_SQUARE_INDEX ->
                        if (test.gateAtArticleList) return MockResponse().setResponseCode(403)
                            .setBody("""{"code":"share.need.validate.check","message":"NEVER_LOG_THIS_TEXT"}""")
                        else """{"code":"success","data":{"list":[{"articleId":"998877","contentType":"文章","title":"模拟测试"}]}}"""
                    LynkCoApiClient.EP_GET_SHARE_CODE -> test.codeReply
                    LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE -> {
                        test.onShareReport()
                        if (test.redirectReport) return MockResponse().setResponseCode(302)
                            .setHeader("Location", "/unexpected-redirect")
                        if (test.loseShareResponse) return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                        test.reportReply
                    }
                    else -> """{"code":"unknown","message":"unexpected route"}"""
                }
                return MockResponse().setBody(body)
            }
        }
        return test
    }

    @Test
    fun shareStopsIfPendingProgressCannotBeSaved() = runTest {
        val c = directDailyCase()
        c.signed = true
        c.codeReply = """{"code":"200","data":"SYNTHETIC_SHARE"}"""
        val blocked = File(tempFolder.root, "case-done.json.tmp")
        assertTrue(blocked.mkdir())
        val result = c.engine.run()
        assertEquals("failed", result.shareStatus)
        assertTrue(result.shareDetail.contains("未上报"))
        assertFalse(c.calls.contains(LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE))
        assertTrue(blocked.delete())
        assertEquals("reported", c.engine.run().shareStatus)
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
    }

    @Test
    fun yesterdayReceiptCannotCompleteTodayAndClockRollbackDoesNotReplayIt() = runTest {
        val c = directDailyCase()
        val yesterday = c.today
        c.signed = true
        c.codeReply = """{"code":"200","data":"SYNTHETIC_SHARE"}"""
        c.onShareReport = { c.today = yesterday.plusDays(1) }
        assertTrue(c.engine.run().error.contains("跨日"))
        assertEquals("unconfirmed", c.done.isDoneToday(yesterday, true).shareStatus)
        assertTrue(c.done.isDoneToday(c.today, true).runId.isBlank())
        c.onShareReport = {}
        assertEquals("reported", c.engine.run().shareStatus)
        c.today = yesterday
        assertTrue(c.engine.tryShareOnly(c.today).error.contains("设备日期"))
        assertEquals(2, c.calls.count { it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
    }

    @Test
    fun lateConfirmationResolvesLostReplyAndStaleChecksDoNotReopenSharing() = runTest {
        val c = directDailyCase()
        c.codeReply = """{"code":"200","data":"SYNTHETIC_SHARE"}"""
        c.loseShareResponse = true
        assertEquals("unconfirmed", c.engine.run().shareStatus)
        c.taskReply = """{"success":true,"data":[{"taskName":"分享热爱","completed":true}]}"""
        assertEquals(true, c.engine.verifyTodayTasks().dailyShareCompleted)
        assertTrue(c.done.isDoneToday(c.today, true).done)
        c.taskReply = """{"success":true,"data":[{"taskName":"分享热爱","completed":false}]}"""
        assertEquals(false, c.engine.verifyTodayTasks().dailyShareCompleted)
        assertTrue(c.done.isDoneToday(c.today, true).done)
        c.engine.tryShareOnly(c.today)
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
    }

    @Test
    fun pendingReportIsDurableBeforeTheRequestAndAnEmptyReceiptIsNotRetried() = runTest {
        val c = directDailyCase()
        c.signed = true
        c.codeReply = """{"code":200,"data":"SYNTHETIC_SHARE"}"""
        c.reportReply = "{}"
        var persisted = ""
        c.onShareReport = { persisted = c.done.isDoneToday(c.today, true).shareStatus }
        val first = c.engine.run(WorkflowRunOptions(triggeredByAlarm = true))
        assertEquals("unconfirmed", persisted)
        assertEquals("unconfirmed", first.shareStatus)
        assertEquals("partial", first.status)
        c.engine.run(WorkflowRunOptions(triggeredByAlarm = true, isRetryRun = true))
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
    }

    @Test
    fun firstConfirmedShareReadRefreshesAnEarlierStaleBalance() = runTest {
        val c = directDailyCase()
        c.signed = true
        c.codeReply = """{"code":200,"data":"SYNTHETIC_SHARE"}"""
        c.onTaskRead = { count ->
            if (count == 2) {
                c.taskReply = """{"success":true,"data":[{"taskName":"分享热爱","completed":true}]}"""
                c.pointAfter = 20
            }
        }
        val result = c.engine.run(WorkflowRunOptions(triggeredByAlarm = true))
        assertEquals("shared", result.shareStatus)
        assertEquals("20 (+15)", result.coPoints)
        assertEquals(2, c.calls.count { it == LynkCoApiClient.EP_TASK_LIST })
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
    }

    @Test
    fun delayedShareProgressRefreshesBalanceWithoutRepeatingTheWrite() = runTest {
        val c = directDailyCase()
        c.codeReply = """{"code":"200","data":"SYNTHETIC_SHARE"}"""
        c.taskReply = """{"success":true,"data":[{"taskName":"分享热爱","taskProcess":"0/1"}]}"""
        c.onTaskRead = { count ->
            if (count == 3) {
                c.taskReply = """{"success":true,"data":[{"taskName":"分享热爱","taskProcess":"1/1"}]}"""
                c.pointAfter = 20
            }
        }
        val result = c.engine.run(WorkflowRunOptions(triggeredByAlarm = true))
        assertEquals("success", result.status)
        assertEquals("shared", result.shareStatus)
        assertEquals("20 (+15)", result.coPoints)
        assertTrue(c.done.isDoneToday(c.today, true).done)
        assertEquals(3, c.calls.count { it == LynkCoApiClient.EP_TASK_LIST })
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SIGN_UPGRADE })
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
    }

    @Test
    fun checkingIncompleteMissionAfterSignOnlyStillAllowsFirstScheduledShare() = runTest {
        val c = directDailyCase(baseConfig().copy(protocolManualRefreshToken = "", protocolManualToken = "bearerTEST_STATIC"))
        c.taskReply = """{"success":true,"data":[{"taskName":"分享热爱","taskProcess":"0/1"}]}"""
        c.codeReply = """{"code":"200","data":{"shareCode":"SYNTHETIC_SHARE"}}"""
        assertTrue(c.engine.run(WorkflowRunOptions(forceRun = true, signOnlyOverride = true)).signCompleted)
        assertEquals(false, c.engine.verifyTodayTasks().dailyShareCompleted)
        assertFalse(c.calls.contains(LynkCoApiClient.EP_GET_SHARE_CODE))
        val beforeAlarm = c.calls.size
        val scheduled = c.engine.run(WorkflowRunOptions(triggeredByAlarm = true))
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
        assertEquals("partial", scheduled.status)
        assertTrue(scheduled.shareDetail.contains("已上报"))
        assertEquals(4, c.calls.drop(beforeAlarm).count { it == LynkCoApiClient.EP_TASK_LIST })
        assertFalse(c.done.isDoneToday(c.today, true).done)
        c.engine.verifyTodayTasks()
        c.engine.tryShareOnly(c.today)
        c.engine.run(WorkflowRunOptions(triggeredByAlarm = true, isRetryRun = true))
        assertFalse(c.calls.contains(LynkCoApiClient.EP_REFRESH))
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SIGN_UPGRADE })
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_GET_SHARE_CODE })
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
    }

    @Test
    fun zeroBusinessCodeSupportsShareCodeReportAndTaskReadback() = runTest {
        val c = directDailyCase()
        c.signed = true
        c.codeReply = """{"code":0,"data":{"shareCode":"SYNTHETIC_SHARE"}}"""
        c.reportReply = """{"code":"0","success":true}"""
        val result = c.engine.run(WorkflowRunOptions(triggeredByAlarm = true))
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
        assertEquals("reported", result.shareStatus)
        assertFalse(c.done.isDoneToday(c.today, true).done)
        c.taskReply = """{"code":0,"data":[{"taskName":"分享热爱","taskProcess":"1/1"}]}"""
        assertEquals(true, c.engine.verifyTodayTasks().dailyShareCompleted)
        assertTrue(c.done.isDoneToday(c.today, true).done)
        assertFalse(c.calls.contains(LynkCoApiClient.EP_SIGN_UPGRADE))
    }

    @Test
    fun zeroBusinessCodeDoesNotOverrideRejectionOrVerification() = runTest {
        val c = directDailyCase()
        c.codeReply = """{"code":0,"success":false,"data":"NOT_A_CODE"}"""
        c.taskReply = """{"code":0,"success":false,"data":[{"taskName":"分享热爱","completed":true}]}"""
        assertEquals("failed", c.engine.run().shareStatus)
        c.codeReply = """{"code":"0","data":{"shareCode":"share.need.validate.check"}}"""
        assertTrue(c.engine.tryShareOnly(c.today).shareVerificationRequired)
        assertFalse(c.calls.contains(LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE))
    }

    @Test
    fun incompleteMissionDoesNotAuthorizeAnotherReportAfterLostReply() = runTest {
        val c = directDailyCase()
        c.codeReply = """{"code":200,"data":"SYNTHETIC_SHARE"}"""
        c.loseShareResponse = true
        c.taskReply = """{"success":true,"data":[{"taskName":"分享热爱","taskProcess":"0/1"}]}"""
        assertEquals("unconfirmed", c.engine.run(WorkflowRunOptions(triggeredByAlarm = true)).shareStatus)
        assertEquals(false, c.engine.verifyTodayTasks().dailyShareCompleted)
        c.engine.tryShareOnly(c.today)
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_GET_SHARE_CODE })
        assertFalse(c.done.isDoneToday(c.today, true).done)
        c.today = c.today.plusDays(1)
        c.loseShareResponse = false
        c.engine.run(WorkflowRunOptions(triggeredByAlarm = true))
        assertEquals(2, c.calls.count { it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
    }

    @Test
    fun manualShareTestChecksAgainWithoutRepeatingSignOrEnablingAutomaticRetries() = runTest {
        val c = directDailyCase()
        c.signed = true
        val first = c.engine.run(WorkflowRunOptions(triggeredByAlarm = true))
        assertEquals("alarm", first.triggerSource)
        assertTrue(first.shareVerificationRequired)
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_GET_SHARE_CODE })
        val tried = c.engine.tryShareOnly(c.today)
        assertTrue(tried.isShareOnly)
        assertFalse("DAILY_SIGN" in tried.stateHistory)
        assertTrue(tried.shareVerificationRequired)
        assertTrue(tried.signCompleted)
        assertEquals("分享待验证", tried.displayStatus)
        assertTrue(c.archive.listRecent().any { it.runId == tried.runId && it.isShareOnly })
        assertEquals(2, c.calls.count { it == LynkCoApiClient.EP_GET_SHARE_CODE })
        assertFalse(c.calls.contains(LynkCoApiClient.EP_SIGN_UPGRADE))
        assertFalse(c.calls.contains(LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE))
        val before = c.calls.size
        val skipped = c.engine.run(WorkflowRunOptions(triggeredByAlarm = true))
        assertEquals("skipped", skipped.status)
        assertEquals(before, c.calls.size)
        assertEquals(1, c.notifications.events.size)
    }

    @Test
    fun manualShareBeforeDailyAlarmDoesNotConsumeSignAndAnUnclearReportIsNotDuplicated() = runTest {
        val c = directDailyCase()
        c.codeReply = """{"code":"200","data":{"shareCode":"SYNTHETIC_SHARE"}}"""
        val tried = c.engine.tryShareOnly(c.today)
        assertEquals("not_attempted", tried.signStatus)
        assertEquals("reported", tried.shareStatus)
        assertFalse(tried.signCompleted)
        assertFalse(c.done.isDoneToday(c.today, false).done)
        c.engine.verifyTodayTasks()
        assertEquals("not_attempted", c.done.isDoneToday(c.today, true).signStatus)
        val repeated = c.engine.tryShareOnly(c.today)
        assertTrue(repeated.shareDetail.contains("未重复上报"))
        assertEquals(0, c.calls.count { it == LynkCoApiClient.EP_SIGN_UPGRADE })
        val scheduled = c.engine.run(WorkflowRunOptions(triggeredByAlarm = true))
        assertTrue(scheduled.signCompleted)
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SIGN_UPGRADE })
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_GET_SHARE_CODE })
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
        assertEquals("reported", scheduled.shareStatus)
    }

    @Test
    fun manualShareAfterOnlySignAcceptsAConfirmedTaskAndSuppressesDuplicateReport() = runTest {
        val c = directDailyCase()
        val signed = c.engine.run(WorkflowRunOptions(forceRun = true, signOnlyOverride = true))
        assertTrue(signed.signCompleted)
        assertEquals("sign_only", signed.triggerSource)
        c.codeReply = """{"code":"200","data":{"shareCode":"SYNTHETIC_SHARE"}}"""
        c.taskReply = """{"success":true,"data":[{"taskName":"分享热爱","taskProcess":"去完成"}]}"""
        val tried = c.engine.tryShareOnly(c.today)
        assertEquals("not_shared", tried.shareStatus)
        assertTrue(tried.isShareOnly)
        assertFalse(c.done.isDoneToday(c.today, true).done)
        c.taskReply = """{"success":true,"data":{"dailyTaskList":[{"taskName":"分享热爱","buttonText":"已完成"}]}}"""
        assertEquals("shared", c.engine.tryShareOnly(c.today).shareStatus)
        assertTrue(c.done.isDoneToday(c.today, true).done)
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SIGN_UPGRADE })
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_GET_SHARE_CODE })
    }

    @Test
    fun manualShareWithYesterdayConsentDoesNotExecute() = runTest {
        val c = directDailyCase()
        val attempt = runCatching { c.engine.tryShareOnly(c.today.minusDays(1)) }
        assertTrue(attempt.isFailure)
        assertTrue(c.calls.isEmpty())
    }

    @Test
    fun manualShareWithLostReportChecksTaskBeforeAnyFurtherAttempt() = runTest {
        val c = directDailyCase()
        c.signed = true
        c.loseShareResponse = true
        c.codeReply = """{"code":"200","data":{"shareCode":"SYNTHETIC_SHARE"}}"""
        assertEquals("unconfirmed", c.engine.tryShareOnly(c.today).shareStatus)
        val after = c.engine.tryShareOnly(c.today)
        assertEquals("unconfirmed", after.shareStatus)
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
        assertTrue(after.shareDetail.contains("未重复上报"))
        assertFalse(c.calls.contains(LynkCoApiClient.EP_SIGN_UPGRADE))
    }

    @Test
    fun signSucceededButShareNeedsVerificationRetainsStreakAndNeverRetriesTheChallenge() = runTest {
        val c = directDailyCase()
        val record = c.engine.run(WorkflowRunOptions(triggeredByAlarm = true))
        assertEquals("partial", record.status)
        assertEquals("signed", record.signStatus)
        assertEquals("verification_required", record.shareStatus)
        assertTrue(c.done.isDoneToday(c.today, requireShare = false).done)
        assertFalse(c.done.isDoneToday(c.today, requireShare = true).done)
        assertFalse(c.session.load().authInvalid)
        assertEquals(57, c.session.load().lastContinueDays)
        assertEquals("5", record.coPoints)
        assertEquals("1603", record.energy)
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SIGN_UPGRADE })
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_GET_SHARE_CODE })
        assertFalse(c.calls.contains(LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE))
        val notice = c.notifications.events.single()
        assertTrue(notice.first.contains("签到已确认"))
        assertTrue(notice.first.contains("分享待验证"))
        assertFalse(notice.first.contains("失败"))
        assertTrue(notice.second.contains("57 天"))
        assertTrue(notice.second.contains("领克 App"))
        assertFalse(notice.second.contains("getShareCode"))
        assertFalse(notice.second.contains("bearerTEST"))
        assertEquals(NotifyPriority.NORMAL, notice.third)
        val before = c.calls.size
        val retry = c.engine.run(WorkflowRunOptions(triggeredByAlarm = true, isRetryRun = true))
        assertEquals("skipped", retry.status)
        assertEquals("verification_required", retry.shareStatus)
        assertEquals(before, c.calls.size)
        assertEquals(1, c.notifications.events.size)
        assertEquals("skipped", c.engine.run(WorkflowRunOptions(signOnlyOverride = true)).status)
        assertEquals(before, c.calls.size)
    }

    @Test
    fun articleListVerificationStopsBeforePaginationOrRequestingAnyShareCode() = runTest {
        val c = directDailyCase()
        c.gateAtArticleList = true
        val r = c.engine.run()
        assertTrue(r.signCompleted)
        assertTrue(r.shareVerificationRequired)
        assertFalse(r.toString().contains("NEVER_LOG_THIS_TEXT"))
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_EXPLORE_SQUARE_INDEX })
        assertFalse(c.calls.contains(LynkCoApiClient.EP_GET_SHARE_CODE))
    }

    @Test
    fun redirectAfterSubmissionIsNotFollowedOrRetried() = runTest {
        val c = directDailyCase()
        c.codeReply = """{"code":"200","data":{"shareCode":"SYNTHETIC_SHARE"}}"""
        c.redirectReport = true
        val r = c.engine.run()
        assertTrue(r.signCompleted)
        assertEquals("unconfirmed", r.shareStatus)
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
        assertFalse(c.calls.contains("/unexpected-redirect"))
        assertFalse(r.toString().contains("SYNTHETIC_SHARE"))
    }

    @Test
    fun challengeInTheMessageMustNotBeSentAsAShareCodeOrReportedAsSuccess() = runTest {
        val c = directDailyCase()
        c.signed = true
        c.codeReply = """{"code":"failed","msg":"share.need.validate.check","data":"secretChalValue123"}"""
        val record = c.engine.run()
        assertEquals("already_signed", record.signStatus)
        assertEquals("verification_required", record.shareStatus)
        assertEquals("partial", record.status)
        assertFalse(c.calls.contains(LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE))
        assertFalse(c.calls.contains(LynkCoApiClient.EP_SIGN_UPGRADE))
        assertFalse(record.toString().contains("secretChalValue123"))
        assertTrue(c.notifications.events.single().first.contains("已签到"))
    }

    @Test
    fun rejectedSignDoesNotBecomePartialSuccessEvenWhenShareNeedsVerification() = runTest {
        val c = directDailyCase()
        c.signRejected = true
        val record = c.engine.run()
        assertEquals("failed", record.status)
        assertEquals("failed", record.signStatus)
        assertFalse(c.done.isDoneToday(c.today, requireShare = false).done)
        assertEquals(NotifyPriority.HIGH_ALERT, c.notifications.events.single().third)
        assertTrue(c.notifications.events.single().first.contains("失败"))
    }

    @Test
    fun acceptedSignWithFivePointsButDayStatusStillZeroIsNotCompleted() = runTest {
        val c = directDailyCase()
        c.applySign = false
        val r = c.engine.run(WorkflowRunOptions(triggeredByAlarm = true))
        assertEquals("not_signed", r.signStatus)
        assertFalse(c.done.isDoneToday(c.today, requireShare = false).done)
        assertTrue(r.signDetail.contains("未签到"))
        assertEquals("verification_required", r.shareStatus)
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SIGN_UPGRADE })
        assertEquals(4, c.calls.count { it == LynkCoApiClient.EP_SIGN_DAY_INFO })
        val (title, body) = c.notifications.events.single()
        assertFalse(title.contains("签到成功"))
        assertFalse(body.contains("签到成功"))
        assertTrue(body.contains("5 → 5"))
        assertTrue(body.contains("无变化"))
        assertTrue(body.contains("分享"))
        assertTrue(body.contains("未签到"))
        val before = c.calls.size
        assertEquals("skipped", c.engine.run(WorkflowRunOptions(triggeredByAlarm = true)).status)
        assertEquals(before, c.calls.size)
    }

    @Test
    fun zeroRewardAndOneExtraEnergyAreReadSeparatelyAndTheBaselinePrecedesSign() = runTest {
        val c = directDailyCase()
        c.signReply = """{"success":true,"data":{"rewardPointNumber":"0","rewardEnergyNumber":1,"rewardSignCardNumber":0}}"""
        c.growthBefore = 1602
        val r = c.engine.run()
        assertTrue(c.calls.indexOf(LynkCoApiClient.EP_MY_GROWTH) < c.calls.indexOf(LynkCoApiClient.EP_SIGN_UPGRADE))
        assertEquals("signed", r.signStatus)
        assertTrue(r.energy.contains("+1"))
        val body = c.notifications.events.single().second
        assertTrue(body.contains("签到回执"))
        assertTrue(body.contains("Co 积分 +0"))
        assertTrue(body.contains("能量体 +1"))
        assertTrue(body.contains("5 → 5"))
    }

    @Test
    fun delayedConfirmationIsReadAgainWithoutAnyDuplicateSubmission() = runTest {
        val c = directDailyCase()
        c.staleDayReads = 1
        c.signReply = """{"code":"200","data":{"rewardPointNumber":10}}"""
        c.stalePointReads = 1
        c.pointAfter = 15
        val r = c.engine.run(WorkflowRunOptions(signOnlyOverride = true))
        assertEquals("success", r.status)
        assertTrue(r.coPoints.contains("+10"))
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SIGN_UPGRADE })
        assertEquals(3, c.calls.count { it == LynkCoApiClient.EP_SIGN_DAY_INFO })
        assertEquals(3, c.calls.count { it == LynkCoApiClient.EP_MY_ENERGY })
        assertFalse(c.calls.contains(LynkCoApiClient.EP_GET_SHARE_CODE))
    }

    @Test
    fun rejectedResponseWithCode200AndSuccessFalseIsNotAccepted() = runTest {
        val c = directDailyCase()
        c.signReply = """{"success":false,"code":200,"message":"请求未受理","data":{"rewardPointNumber":100}}"""
        c.applySign = false
        val r = c.engine.run(WorkflowRunOptions(signOnlyOverride = true))
        assertEquals("failed", r.signStatus)
        assertFalse(c.done.isDoneToday(c.today, requireShare = false).done)
        assertFalse(c.notifications.events.single().second.contains("+100"))
    }

    @Test
    fun unverifiedLegacyRunIsOnlyAHintAndDoesNotRewriteOldEvidence() = runTest {
        val c = directDailyCase()
        val old = RunRecord(
            runId = "proto_${c.today}_111", startedAtIso = "${c.today}T06:30:00+08:00", status = "failed",
            engineMode = ExecutionMode.PROTOCOL_API.name,
            signStatus = "signed", signDetail = "协议签到成功", shareStatus = "failed",
            shareDetail = "getShareCode 未返回有效 shareCode（share.need.validate.check）", coPoints = "5"
        )
        c.archive.saveRecord(old)
        assertFalse(old.signCompleted)
        assertTrue(old.signNeedsCheck)
        assertTrue(old.stepSummary.contains("签到待核对"))
        assertFalse(old.displayReason.contains("无需补签"))
        assertTrue(old.shareVerificationRequired)
        val hint = c.done.isDoneToday(c.today, true).withLegacyShareHint(c.archive.listRecent())
        assertTrue(hint.needsReview)
        assertFalse(hint.done)
        assertFalse(hint.signCompleted)
        assertEquals("skipped", c.engine.run(WorkflowRunOptions(triggeredByAlarm = true)).status)
        assertTrue(c.calls.isEmpty())
        val result = c.engine.verifyTodayTasks()
        assertEquals(0, result.daySignStatus)
        assertEquals("5", result.coPoints)
        assertFalse(c.done.isDoneToday(c.today, false).done)
        assertTrue(c.done.isDoneToday(c.today, true).shareVerificationPending)
        assertEquals(old, c.archive.listRecent().first { it.runId == old.runId })
        assertFalse(c.calls.contains(LynkCoApiClient.EP_SIGN_UPGRADE))
        assertFalse(c.calls.contains(LynkCoApiClient.EP_GET_SHARE_CODE))
        assertTrue(c.notifications.events.isEmpty())
    }

    @Test
    fun oldSuccessfulPostLockIsNotProofUntilTheDayIsConfirmed() = runTest {
        val c = directDailyCase()
        File(tempFolder.root, "case-done.json").writeText(
            """{"date":"${c.today}","runId":"proto_${c.today}_111","signStatus":"signed","shareStatus":"shared"}"""
        )
        assertFalse(c.done.isDoneToday(c.today, true).done)
        c.signed = true
        c.engine.queryStatusOnly()
        assertFalse(c.done.isDoneToday(c.today, true).done)
        val result = c.engine.verifyTodayTasks()
        assertEquals(1, result.daySignStatus)
        assertTrue(c.done.isDoneToday(c.today, true).done)
        assertTrue(c.calls.none { it == LynkCoApiClient.EP_SIGN_UPGRADE || it == LynkCoApiClient.EP_GET_SHARE_CODE })
    }

    @Test
    fun signOnlyCorrectionPreservesVerificationAndActualShareIsReconciledWithoutWrites() = runTest {
        val c = directDailyCase()
        c.applySign = false
        c.engine.run()
        assertEquals(0, c.engine.verifyTodayTasks().daySignStatus)
        c.applySign = true
        val r = c.engine.run(WorkflowRunOptions(signOnlyOverride = true, forceRun = true))
        assertTrue(r.signCompleted)
        assertEquals("partial", r.status)
        assertTrue(r.shareVerificationRequired)
        assertTrue(c.notifications.events.last().first.contains("分享待验证"))
        assertTrue(c.done.isDoneToday(c.today, false).done)
        assertFalse(c.done.isDoneToday(c.today, true).done)
        assertTrue(c.done.isDoneToday(c.today, true).shareVerificationPending)
        c.taskReply = """{"success":true,"data":[{"taskName":"每日分享","taskProcess":"0/1"},{"taskName":"连续签到7天","taskProcess":"1/1"}]}"""
        assertEquals(false, c.engine.verifyTodayTasks().dailyShareCompleted)
        assertFalse(c.done.isDoneToday(c.today, true).done)
        c.taskReply = """{"success":true,"data":[{"taskName":"每日分享文章","taskProcess":"1/1"}]}"""
        assertEquals(true, c.engine.queryStatusOnly().dailyShareCompleted)
        assertFalse(c.done.isDoneToday(c.today, true).done)
        assertEquals(true, c.engine.verifyTodayTasks().dailyShareCompleted)
        assertTrue(c.done.isDoneToday(c.today, true).done)
        assertEquals(2, c.calls.count { it == LynkCoApiClient.EP_SIGN_UPGRADE })
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_GET_SHARE_CODE })
        assertFalse(c.calls.contains(LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE))
        assertEquals(2, c.notifications.events.size)
        c.today = c.today.plusDays(1)
        assertFalse(c.done.isDoneToday(c.today, true).withLegacyShareHint(c.archive.listRecent()).needsReview)
    }

    @Test
    fun confirmedDayButMissingPromisedPointsIsNotReportedAsAnAwardOrResubmitted() = runTest {
        val c = directDailyCase()
        c.signReply = """{"success":true,"data":{"rewardPointNumber":10,"rewardEnergyNumber":"0","rewardSignCardNumber":1,"token":"not-for-history"}}"""
        val r = c.engine.run(WorkflowRunOptions(signOnlyOverride = true))
        assertTrue(r.signCompleted)
        assertTrue(r.pointsPending)
        assertTrue(r.pointReview.contains("5 → 5"))
        assertTrue(r.rewardSummary.contains("Co 积分 +10"))
        assertTrue(r.rewardSummary.contains("补签卡 +1 张"))
        assertFalse(r.toString().contains("not-for-history"))
        assertTrue(c.notifications.events.single().first.contains("积分待核对"))
        assertTrue(c.done.isDoneToday(c.today, false).done)
        assertEquals("skipped", c.engine.run(WorkflowRunOptions(signOnlyOverride = true)).status)
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SIGN_UPGRADE })
        assertEquals(4, c.calls.count { it == LynkCoApiClient.EP_MY_ENERGY })
    }

    @Test
    fun staleOrFailedReadbackMustNotFabricateUnchangedPointsOrSuccess() = runTest {
        val c = directDailyCase()
        c.dayAfter = """{"success":false,"code":200,"data":{"signStatus":1}}"""
        c.pointReplyAfter = """{"code":"fail","data":{"point":5}}"""
        val r = c.engine.run(WorkflowRunOptions(signOnlyOverride = true))
        assertEquals("unconfirmed", r.signStatus)
        assertEquals(null, r.signReadback)
        assertTrue(r.coPoints.isBlank())
        assertTrue(r.pointReview.contains("未能核对"))
        assertFalse(r.pointReview.contains("无变化"))
        assertFalse(c.done.isDoneToday(c.today, false).done)
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SIGN_UPGRADE })
    }

    @Test
    fun unknownInitialSignStatusIsNotTreatedAsPermissionToSubmit() = runTest {
        val c = directDailyCase()
        c.dayOverride = """{"success":true,"data":{"signStatus":2}}"""
        val result = c.engine.queryStatusOnly()
        assertEquals(null, result.daySignStatus)
        assertTrue(result.signText.contains("核对"))
        val r = c.engine.run()
        assertEquals("unconfirmed", r.signStatus)
        assertFalse(c.calls.contains(LynkCoApiClient.EP_SIGN_UPGRADE))
        assertFalse(c.calls.contains(LynkCoApiClient.EP_GET_SHARE_CODE))
        assertFalse(c.done.isDoneToday(c.today, false).done)
    }

    @Test
    fun transportLostAfterSignChecksTheDayWithoutRepeatingTheWrite() = runTest {
        val c = directDailyCase()
        c.loseSignResponse = true
        val r = c.engine.run(WorkflowRunOptions(signOnlyOverride = true))
        assertEquals(1, r.signReadback)
        assertTrue(r.signCompleted)
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SIGN_UPGRADE })
        assertTrue(r.rewardSummary.isEmpty())
    }

    @Test
    fun crossingMidnightCannotConfirmYesterdayFromTodaysStatusOrPostAShare() = runTest {
        val c = directDailyCase()
        val before = c.today
        c.afterSubmit = { c.today = c.today.plusDays(1) }
        val r = c.engine.run()
        assertFalse(r.signCompleted)
        assertTrue(r.error.contains("跨日"))
        assertFalse(c.done.isDoneToday(before, false).done)
        assertFalse(c.done.isDoneToday(c.today, false).done)
        assertFalse(c.calls.contains(LynkCoApiClient.EP_GET_SHARE_CODE))
    }

    @Test
    fun challengeInShareReportDoesNotTriggerASecondRequestOrSuppressSignReadback() = runTest {
        val c = directDailyCase()
        c.codeReply = """{"code":"200","data":{"shareCode":"TEST_SHARE_CODE"}}"""
        c.reportReply = """{"code":200,"success":false,"data":{"errorCode":"share.need.validate.check"}}"""
        val r = c.engine.run()
        assertTrue(r.signCompleted)
        assertTrue(r.shareVerificationRequired)
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
        assertFalse(c.calls.contains(LynkCoApiClient.EP_SHARE_REPORT))
        assertFalse(r.toString().contains("TEST_SHARE_CODE"))
    }

    @Test
    fun unrelatedMissionsOrAmbiguousTaskProcessesNeverConfirmAShare() = runTest {
        val c = directDailyCase()
        c.signed = true
        c.engine.run()
        listOf(
            """{"taskName":"连续签到7天","taskProcess":"1/1"}""",
            """{"taskName":"每日分享","taskProcess":"0"}""",
            """{"taskName":"每日分享","taskProcess":"0/0"}""",
            """{"taskName":"每日分享","taskProcess":"未知"}""",
            """{"taskName":"每日分享","taskProcess":"1/1"},{"taskName":"每日分享","taskProcess":"0/1"}"""
        ).forEach { row ->
            c.taskReply = """{"code":"200","data":[$row]}"""
            assertEquals(null, c.engine.verifyTodayTasks().dailyShareCompleted)
            assertFalse(c.done.isDoneToday(c.today, true).done)
        }
        c.taskReply = """{"code":"200","data":[{"taskName":"每日分享","taskProcess":"已完成"}]}"""
        assertEquals(true, c.engine.verifyTodayTasks().dailyShareCompleted)
        assertTrue(c.done.isDoneToday(c.today, true).done)
    }

    @Test
    fun verificationTextInNestedCodeIsNotAShareCode() = runTest {
        val c = directDailyCase()
        c.codeReply = """{"success":true,"data":{"shareCode":"share.need.validate.check"}}"""
        val r = c.engine.run()
        assertTrue(r.shareVerificationRequired)
        assertFalse(c.calls.contains(LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE))
    }

    @Test
    fun acceptedReportDoesNotOverrideIncompleteDailyMission() = runTest {
        val c = directDailyCase()
        c.codeReply = """{"code":"200","data":"SC_TEST_123"}"""
        c.taskReply = """{"success":true,"data":[{"taskName":"每日分享","taskProcess":"0/1"}]}"""
        val r = c.engine.run()
        assertEquals("partial", r.status)
        assertEquals("not_shared", r.shareStatus)
        assertFalse(c.done.isDoneToday(c.today, true).done)
        assertTrue(c.done.isDoneToday(c.today, true).shareNeedsCheck)
        assertTrue(c.done.isDoneToday(c.today, false).done)
        assertTrue(r.shareDetail.contains("未完成"))
        c.engine.run(WorkflowRunOptions(forceRun = true))
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
    }

    @Test
    fun reportWithoutAnyDailyMissionIsNotClaimedAsConfirmedShare() = runTest {
        val c = directDailyCase()
        c.codeReply = """{"code":"200","data":"SC_TEST_123"}"""
        val r = c.engine.run()
        assertEquals("reported", r.shareStatus)
        assertEquals("partial", r.status)
        assertTrue(r.shareLabel.contains("已上报"))
        assertFalse(c.done.isDoneToday(c.today, true).done)
        assertTrue(c.done.isDoneToday(c.today, true).shareNeedsCheck)
    }

    @Test
    fun noBlindShareRetryAfterLostReportResponse() = runTest {
        val c = directDailyCase()
        c.codeReply = """{"success":true,"data":"SC_TEST_123"}"""
        c.loseShareResponse = true
        val r = c.engine.run()
        assertEquals("unconfirmed", r.shareStatus)
        assertFalse(c.done.isDoneToday(c.today, true).done)
        assertEquals("skipped", c.engine.run(WorkflowRunOptions(triggeredByAlarm = true, isRetryRun = true)).status)
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
        assertFalse(r.toString().contains("SC_TEST_123"))
    }

    @Test
    fun completedMissionBeforeSubmissionSkipsRequestingAShareCode() = runTest {
        val c = directDailyCase()
        c.taskReply = """{"success":true,"data":[{"taskName":"每日分享","taskProcess":"1/1"}]}"""
        val r = c.engine.run()
        assertTrue(r.signCompleted)
        assertEquals("shared", r.shareStatus)
        assertTrue(c.done.isDoneToday(c.today, true).done)
        assertFalse(c.calls.contains(LynkCoApiClient.EP_GET_SHARE_CODE))
        assertFalse(c.calls.contains(LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE))
    }

    @Test
    fun ifSignBecameEffectiveBetweenReadbackAndCorrectionNothingIsPosted() = runTest {
        val c = directDailyCase()
        c.applySign = false
        c.engine.run()
        assertEquals(0, c.engine.verifyTodayTasks().daySignStatus)
        val countBefore = c.calls.size
        c.signed = true
        val result = c.engine.run(WorkflowRunOptions(signOnlyOverride = true, forceRun = true))
        assertEquals("already_signed", result.signStatus)
        assertTrue(result.shareVerificationRequired)
        assertTrue(c.calls.drop(countBefore).none { it == LynkCoApiClient.EP_SIGN_UPGRADE ||
            it == LynkCoApiClient.EP_GET_SHARE_CODE || it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
    }

    @Test
    fun logoutBetweenSignAndShareDoesNotWriteToTheNextSession() = runTest {
        val c = directDailyCase()
        c.afterSubmit = { c.session.update { it.copy(loggedOut = true) } }
        val r = c.engine.run()
        assertFalse(r.signCompleted)
        assertTrue(r.error.contains("账号或连接方式已更改"))
        assertTrue(c.session.load().loggedOut)
        assertFalse(c.done.isDoneToday(c.today, false).done)
        assertFalse(c.calls.contains(LynkCoApiClient.EP_GET_SHARE_CODE))
    }

    @Test
    fun completedEnergyOnlySignAndIncompleteShareAreIndependentOfPoints() = runTest {
        val c = directDailyCase()
        c.growthBefore = 1602
        c.signReply = """{"success":true,"data":{"rewardEnergyNumber":1}}"""
        c.taskReply = """{"success":true,"data":[{"taskName":"签到","taskProcess":"已完成"},{"taskName":"分享热爱","taskProcess":"去完成"}]}"""
        val r = c.engine.run()
        assertTrue(r.signCompleted)
        assertTrue(r.shareVerificationRequired)
        assertFalse(r.pointsPending)
        assertEquals("1603 (+1)", r.energy)
        assertEquals("签到回执 能量体 +1", r.rewardSummary)
        assertEquals("Co 积分 5 → 5（无变化）", r.pointReview)
        assertEquals(2, c.calls.count { it == LynkCoApiClient.EP_MY_ENERGY })
        assertFalse(c.notifications.events.single().first.contains("积分待核对"))
        assertTrue(c.notifications.events.single().second.contains("当日被浏览"))
        assertEquals(false, c.engine.verifyTodayTasks().dailyShareCompleted)
        c.taskReply = """{"success":true,"data":{"dailyTaskList":[{"taskName":"分享热爱","buttonText":"已完成"}]}}"""
        assertEquals(true, c.engine.verifyTodayTasks().dailyShareCompleted)
        assertTrue(c.done.isDoneToday(c.today, true).done)
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_GET_SHARE_CODE })
    }

    @Test
    fun nonJsonShareResponseIdentifiesStageAndNeverExposesBodyOrRetries() = runTest {
        val c = directDailyCase()
        c.codeReply = "<html>private_body_fixture</html>"
        val r = c.engine.run()
        assertTrue(r.signCompleted)
        assertTrue(r.shareDetail.contains("getShareCode"))
        assertTrue(r.shareDetail.contains("HTTP 200"))
        assertTrue(r.shareDetail.contains("HTML"))
        assertEquals("response_invalid", r.shareStatus)
        assertFalse(r.toString().contains("private_body_fixture"))
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_GET_SHARE_CODE })
        assertFalse(c.calls.contains(LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE))
        c.codeReply = """{"code":200,"data":"SYNTHETIC_SHARE"}"""
        assertEquals("reported", c.engine.tryShareOnly(c.today).shareStatus)
        assertEquals(1, c.calls.count { it == LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE })
    }

    @Test
    fun fullDailyWorkflowSignsSharesDelaysAndRecordsMetricsAndDailyLock() = runTest {
        val signCalls = AtomicInteger(0)
        val energyCalls = AtomicInteger(0)
        val growthCalls = AtomicInteger(0)
        val capturedShareHeaders = mutableListOf<Pair<String?, String?>>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    LynkCoApiClient.EP_REFRESH -> MockResponse().setBody(
                        """{"code":"success","data":{"centerTokenDto":{"token":"bearerNEW_TOK_1","refreshToken":"bearerNEW_RT_2","expireAt":1999999999999,"refreshExpireAt":2000999999999}}}"""
                    )
                    LynkCoApiClient.EP_MY_ENERGY -> {
                        val pt = if (energyCalls.getAndIncrement() == 0) 1000 else 1025
                        MockResponse().setBody("""{"code":"success","data":{"point":$pt}}""")
                    }
                    LynkCoApiClient.EP_SIGN_DAY_INFO -> MockResponse().setBody(
                        """{"success":true,"data":{"signStatus":${signCalls.get()}}}"""
                    )
                    LynkCoApiClient.EP_SIGN_UPGRADE -> {
                        signCalls.incrementAndGet()
                        MockResponse().setBody("""{"success":true,"data":{"rewardPointNumber":10,"rewardEnergyNumber":5}}""")
                    }
                    LynkCoApiClient.EP_CONTINUE_DAYS -> MockResponse().setBody(
                        """{"success":true,"data":{"continueDays":7,"signCardNumber":2}}"""
                    )
                    LynkCoApiClient.EP_MY_GROWTH -> {
                        val g = if (growthCalls.getAndIncrement() == 0) 500 else 515
                        MockResponse().setBody("""{"code":"success","data":{"accountLevelVo":{"name":"Lv3","growth":$g}}}""")
                    }
                    LynkCoApiClient.EP_TASK_LIST -> {
                        val progress = if (capturedShareHeaders.isEmpty()) "0/1" else "1/1"
                        MockResponse().setBody(
                            """{"success":true,"data":[{"taskName":"每日分享","taskProcess":"$progress","rewardContent":["+15积分"]}]}"""
                        )
                    }
                    LynkCoApiClient.EP_EXPLORE_SQUARE_INDEX -> MockResponse().setBody(
                        """{"code":"success","data":{"list":[{"articleId":"998877","contentType":"文章","title":"测试领克新帖"}]}}"""
                    )
                    LynkCoApiClient.EP_GET_SHARE_CODE -> {
                        capturedShareHeaders += request.getHeader("risk_type") to request.getHeader("os")
                        MockResponse().setBody("""{"code":"success","data":"SC_TEST_123"}""")
                    }
                    LynkCoApiClient.EP_SHARE_REPORTING_SIMPLE -> {
                        assertEquals("SC_TEST_123", request.requestUrl?.queryParameter("shareCode"))
                        assertEquals("https://h5.lynkco.com", request.getHeader("Origin"))
                        MockResponse().setBody("""{"code":"200","message":"success"}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val cfgStore = EncryptedConfigStore(File(tempFolder.root, "cfg.json"), fakeCipher)
        cfgStore.save(baseConfig())
        val stateStore = ProtocolStateStore(File(tempFolder.root, "pstate.json"), fakeCipher)
        val doneStore = DailyDoneStore(File(tempFolder.root, "done.json"))
        val archiveStore = RunArchiveStore(File(tempFolder.root, "runs"))
        val sink = RecordingLocalSink()
        val notifier = NotificationDispatcher(localSink = sink)
        val baseUrl = server.url("").toString().trimEnd('/')
        val today = LocalDate.of(2026, 12, 16)

        val engine = ProtocolWorkflowEngine(
            configStore = cfgStore,
            protocolStateStore = stateStore,
            dailyDoneStore = doneStore,
            runArchiveStore = archiveStore,
            notificationDispatcher = notifier,
            apiClientFactory = { secrets, deviceId, token, retries ->
                LynkCoApiClient(
                    httpClient = testClient(),
                    secrets = secrets,
                    deviceId = deviceId,
                    token = token,
                    baseUrl = baseUrl,
                    nativeBaseUrl = baseUrl,
                    retries = retries,
                    retryDelayMs = 0L,
                    sleepFn = {}
                )
            },
            clockDate = { today },
            nowMillis = { 1_797_400_000_000L },
            delayFn = {}
        )

        val record = engine.run(WorkflowRunOptions())
        assertEquals("success", record.status)
        assertEquals(ExecutionMode.PROTOCOL_API.name, record.engineMode)
        assertEquals("signed", record.signStatus)
        assertEquals("shared", record.shareStatus)
        assertTrue(record.coPoints.contains("1025"))
        assertTrue(record.energy.contains("515"))
        assertEquals(listOf("1" to "13"), capturedShareHeaders)
        assertTrue(doneStore.isDoneToday(today, requireShare = true).done)
        assertEquals("bearerNEW_RT_2", stateStore.load().refreshToken)
        assertEquals(1, sink.events.size)
        assertEquals(NotifyPriority.NORMAL, sink.events.first().third)
        assertFalse(sink.events.first().second.contains("NEW_TOK_1"))

        val reqCountAfterFirst = server.requestCount
        val second = engine.run(WorkflowRunOptions())
        assertEquals("skipped", second.status)
        assertEquals(reqCountAfterFirst, server.requestCount)
    }

    @Test
    fun appCodeRefreshFallsBackToHmacAndTransientIoRetriesWithFreshNonce() = runTest {
        val refreshAttempts = AtomicInteger(0)
        val energyNonces = mutableListOf<String>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    LynkCoApiClient.EP_REFRESH -> {
                        val n = refreshAttempts.getAndIncrement()
                        if (n == 0) {
                            assertTrue(request.getHeader("Authorization").orEmpty().startsWith("APPCODE "))
                            MockResponse().setResponseCode(500).setBody("server error")
                        } else {
                            assertTrue(request.getHeader("x-ca-signature").orEmpty().isNotBlank())
                            MockResponse().setBody(
                                """{"code":"success","data":{"centerTokenDto":{"token":"bearerHMAC_TOK","refreshToken":"bearerHMAC_RT","expireAt":1999999999999}}}"""
                            )
                        }
                    }
                    LynkCoApiClient.EP_MY_ENERGY -> {
                        energyNonces += request.getHeader("X-Ca-Nonce").orEmpty()
                        if (energyNonces.size == 1) {
                            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                        } else {
                            MockResponse().setBody("""{"code":"success","data":{"point":888}}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val client = LynkCoApiClient(
            httpClient = testClient(),
            secrets = ResolvedProtocolSecrets(
                nativeAppKey = "203900001",
                nativeAppSecret = "SyntheticTestSecretKey32Chars123",
                nativeAppCode = "SYNTH_APPCODE_01",
                loginAppCode = ""
            ),
            deviceId = "dev0011223344556",
            baseUrl = baseUrl,
            nativeBaseUrl = baseUrl,
            retries = 2,
            retryDelayMs = 0L,
            sleepFn = {}
        )

        val refreshed = client.refreshToken("bearerRT_001")
        assertEquals("bearerHMAC_TOK", refreshed.token)
        assertEquals(2, refreshAttempts.get())

        client.setToken(refreshed.token)
        val energy = client.getMyEnergy()
        assertEquals("888", ProtocolWorkflowEngine.extractPoint(energy))
        assertEquals(2, energyNonces.size)
        assertNotEquals("Retry must regenerate X-Ca-Nonce", energyNonces[0], energyNonces[1])
    }

    @Test
    fun cachedTokenKickoutTriggersForcedRefreshAndMarksAuthInvalid() = runTest {
        val refreshCalls = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    LynkCoApiClient.EP_MY_ENERGY -> MockResponse()
                        .setResponseCode(401)
                        .setBody("""{"code":"401","message":"登录已失效"}""")
                    LynkCoApiClient.EP_REFRESH -> {
                        refreshCalls.incrementAndGet()
                        MockResponse().setBody("""{"code":"fail","message":"refreshToken invalid"}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val cfgStore = EncryptedConfigStore(File(tempFolder.root, "cfg_kick.json"), fakeCipher)
        cfgStore.save(baseConfig())
        val stateStore = ProtocolStateStore(File(tempFolder.root, "pstate_kick.json"), fakeCipher)
        val nowMs = 1_797_400_000_000L
        stateStore.save(
            ProtocolRuntimeState(
                token = "bearerCACHED_KICKED_TOK",
                refreshToken = "bearerRT_INIT_001",
                deviceId = "dev0011223344556",
                tokenExpireAt = nowMs + 3_600_000L,
                lastConfigRefreshTokenHash = ProtocolCrypto.sha256Hex("bearerRT_INIT_001"),
                source = "login"
            )
        )
        val doneStore = DailyDoneStore(File(tempFolder.root, "done_kick.json"))
        val archiveStore = RunArchiveStore(File(tempFolder.root, "runs_kick"))
        val sink = RecordingLocalSink()
        val baseUrl = server.url("").toString().trimEnd('/')

        val engine = ProtocolWorkflowEngine(
            configStore = cfgStore,
            protocolStateStore = stateStore,
            dailyDoneStore = doneStore,
            runArchiveStore = archiveStore,
            notificationDispatcher = NotificationDispatcher(localSink = sink),
            apiClientFactory = { secrets, deviceId, token, retries ->
                LynkCoApiClient(
                    httpClient = testClient(),
                    secrets = secrets,
                    deviceId = deviceId,
                    token = token,
                    baseUrl = baseUrl,
                    nativeBaseUrl = baseUrl,
                    retries = retries,
                    retryDelayMs = 0L,
                    sleepFn = {}
                )
            },
            clockDate = { LocalDate.of(2026, 12, 16) },
            nowMillis = { nowMs },
            delayFn = {}
        )

        val record = engine.run(WorkflowRunOptions())
        assertEquals("failed", record.status)
        assertEquals(1, refreshCalls.get())
        assertTrue(stateStore.load().authInvalid)
        assertTrue("Expected kickout hint: ${record.error}", record.error.contains("登录态已失效") && record.error.contains("顶下线"))
        assertFalse(doneStore.isDoneToday(LocalDate.of(2026, 12, 16), requireShare = false).done)
        assertEquals(NotifyPriority.HIGH_ALERT, sink.events.first().third)
    }

    @Test
    fun postRefreshBusinessErrorDoesNotFalseAlarmKickout() = runTest {
        val energyCalls = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    LynkCoApiClient.EP_MY_ENERGY -> {
                        energyCalls.incrementAndGet()
                        MockResponse().setResponseCode(500).setBody("""{"code":"500","message":"上游服务繁忙"}""")
                    }
                    LynkCoApiClient.EP_REFRESH -> MockResponse().setBody(
                        """{"code":"success","data":{"centerTokenDto":{"token":"bearerFRESH_TOK","refreshToken":"bearerFRESH_RT","expireAt":1999999999999}}}"""
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val cfgStore = EncryptedConfigStore(File(tempFolder.root, "cfg_biz.json"), fakeCipher)
        cfgStore.save(baseConfig())
        val stateStore = ProtocolStateStore(File(tempFolder.root, "pstate_biz.json"), fakeCipher)
        val nowMs = 1_797_400_000_000L
        stateStore.save(
            ProtocolRuntimeState(
                token = "bearerCACHED_VALID_TOK",
                refreshToken = "bearerRT_INIT_001",
                deviceId = "dev0011223344556",
                tokenExpireAt = nowMs + 3_600_000L,
                lastConfigRefreshTokenHash = ProtocolCrypto.sha256Hex("bearerRT_INIT_001"),
                source = "login"
            )
        )
        val baseUrl = server.url("").toString().trimEnd('/')
        val engine = ProtocolWorkflowEngine(
            configStore = cfgStore,
            protocolStateStore = stateStore,
            dailyDoneStore = DailyDoneStore(File(tempFolder.root, "done_biz.json")),
            runArchiveStore = RunArchiveStore(File(tempFolder.root, "runs_biz")),
            notificationDispatcher = NotificationDispatcher(localSink = RecordingLocalSink()),
            apiClientFactory = { secrets, deviceId, token, retries ->
                LynkCoApiClient(
                    httpClient = testClient(),
                    secrets = secrets,
                    deviceId = deviceId,
                    token = token,
                    baseUrl = baseUrl,
                    nativeBaseUrl = baseUrl,
                    retries = retries,
                    retryDelayMs = 0L,
                    sleepFn = {}
                )
            },
            clockDate = { LocalDate.of(2026, 12, 16) },
            nowMillis = { nowMs },
            delayFn = {}
        )

        val record = engine.run(WorkflowRunOptions())
        assertEquals("failed", record.status)
        assertEquals(2, energyCalls.get())
        assertFalse("Business error after valid refresh must NOT mark authInvalid", stateStore.load().authInvalid)
        assertFalse("Must not report kickout: ${record.error}", record.error.contains("顶下线"))
    }

    @Test
    fun queryStatusOnlyNeverCallsSignOrWritesDailyLockAndSignOnlySkipsShare() = runTest {
        val calledPaths = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                calledPaths += path
                return when (path) {
                    LynkCoApiClient.EP_REFRESH -> MockResponse().setBody(
                        """{"code":"success","data":{"centerTokenDto":{"token":"bearerSTAT_TOK","refreshToken":"bearerSTAT_RT","expireAt":1999999999999}}}"""
                    )
                    LynkCoApiClient.EP_MY_ENERGY -> MockResponse().setBody("""{"code":"success","data":{"point":2048}}""")
                    LynkCoApiClient.EP_SIGN_DAY_INFO -> MockResponse().setBody("""{"success":true,"data":{"signStatus":1}}""")
                    LynkCoApiClient.EP_CONTINUE_DAYS -> MockResponse().setBody("""{"success":true,"data":{"continueDays":12}}""")
                    LynkCoApiClient.EP_MY_GROWTH -> MockResponse().setBody("""{"code":"success","data":{"accountLevelVo":{"name":"Lv4","growth":990}}}""")
                    LynkCoApiClient.EP_TASK_LIST -> MockResponse().setBody("""{"success":true,"data":[]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val cfgStore = EncryptedConfigStore(File(tempFolder.root, "cfg_ro.json"), fakeCipher)
        cfgStore.save(baseConfig(doShare = false))
        val stateStore = ProtocolStateStore(File(tempFolder.root, "pstate_ro.json"), fakeCipher)
        val doneStore = DailyDoneStore(File(tempFolder.root, "done_ro.json"))
        val baseUrl = server.url("").toString().trimEnd('/')
        val today = LocalDate.of(2026, 12, 16)

        val engine = ProtocolWorkflowEngine(
            configStore = cfgStore,
            protocolStateStore = stateStore,
            dailyDoneStore = doneStore,
            runArchiveStore = RunArchiveStore(File(tempFolder.root, "runs_ro")),
            notificationDispatcher = NotificationDispatcher(localSink = RecordingLocalSink()),
            apiClientFactory = { secrets, deviceId, token, retries ->
                LynkCoApiClient(
                    httpClient = testClient(),
                    secrets = secrets,
                    deviceId = deviceId,
                    token = token,
                    baseUrl = baseUrl,
                    nativeBaseUrl = baseUrl,
                    retries = retries,
                    retryDelayMs = 0L,
                    sleepFn = {}
                )
            },
            clockDate = { today },
            delayFn = {}
        )

        val snap = engine.queryStatusOnly()
        assertTrue(snap.alreadySigned)
        assertEquals("2048", snap.coPoints)
        assertEquals("Lv4", snap.growthLevel)
        assertEquals("990", snap.growthValue)
        assertEquals(12, snap.continueDays)
        assertFalse(calledPaths.contains(LynkCoApiClient.EP_SIGN_UPGRADE))
        assertFalse(doneStore.isDoneToday(today, requireShare = false).done)

        // Now run with doShare=false -> skips share endpoints
        val rec = engine.run(WorkflowRunOptions())
        assertEquals("success", rec.status)
        assertEquals("already_signed", rec.signStatus)
        assertEquals("skipped", rec.shareStatus)
        assertFalse(calledPaths.contains(LynkCoApiClient.EP_GET_SHARE_CODE))
        assertFalse(calledPaths.contains(LynkCoApiClient.EP_EXPLORE_SQUARE_INDEX))
    }

    @Test
    fun refreshHttp502GatewayErrorIsTransientAndDoesNotMarkAuthInvalid() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    LynkCoApiClient.EP_REFRESH -> MockResponse()
                        .setResponseCode(502)
                        .setBody("<html><body>502 Bad Gateway</body></html>")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val cfgStore = EncryptedConfigStore(File(tempFolder.root, "cfg_502.json"), fakeCipher)
        cfgStore.save(baseConfig())
        val stateStore = ProtocolStateStore(File(tempFolder.root, "pstate_502.json"), fakeCipher)
        val doneStore = DailyDoneStore(File(tempFolder.root, "done_502.json"))
        val archiveStore = RunArchiveStore(File(tempFolder.root, "runs_502"))
        val baseUrl = server.url("").toString().trimEnd('/')

        val engine = ProtocolWorkflowEngine(
            configStore = cfgStore,
            protocolStateStore = stateStore,
            dailyDoneStore = doneStore,
            runArchiveStore = archiveStore,
            notificationDispatcher = NotificationDispatcher(localSink = RecordingLocalSink()),
            apiClientFactory = { secrets, deviceId, token, retries ->
                LynkCoApiClient(
                    httpClient = testClient(),
                    secrets = secrets,
                    deviceId = deviceId,
                    token = token,
                    baseUrl = baseUrl,
                    nativeBaseUrl = baseUrl,
                    retries = retries,
                    retryDelayMs = 0L,
                    sleepFn = {}
                )
            },
            clockDate = { LocalDate.of(2026, 12, 16) },
            delayFn = {}
        )

        val rec = engine.run(WorkflowRunOptions())
        assertEquals("failed", rec.status)
        assertFalse("HTTP 502 must NOT mark authInvalid", stateStore.load().authInvalid)
        assertFalse("HTTP 502 must NOT report kickout: ${rec.error}", rec.error.contains("顶下线"))
        assertFalse("HTTP 502 must NOT report auth expired: ${rec.error}", rec.error.contains("登录态已失效"))
        assertFalse(
            "HTTP 502 must stay retryable: ${rec.error}",
            io.github.lkyauto.lynkco.scheduler.ServiceLifecyclePolicy.isNonRetryableError(rec.error)
        )
    }

    @Test
    fun queryStatusOnlyAcquiresExecutionMutexAndMarksAuthInvalidOnKickout() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    LynkCoApiClient.EP_MY_ENERGY -> MockResponse()
                        .setResponseCode(401)
                        .setBody("""{"code":"401","message":"登录已失效"}""")
                    LynkCoApiClient.EP_REFRESH -> MockResponse()
                        .setBody("""{"code":"fail","message":"refreshToken invalid"}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val cfgStore = EncryptedConfigStore(File(tempFolder.root, "cfg_qs.json"), fakeCipher)
        cfgStore.save(baseConfig())
        val stateStore = ProtocolStateStore(File(tempFolder.root, "pstate_qs.json"), fakeCipher)
        val nowMs = 1_797_400_000_000L
        stateStore.save(
            ProtocolRuntimeState(
                token = "bearerCACHED_QS_TOK",
                refreshToken = "bearerRT_INIT_001",
                deviceId = "dev0011223344556",
                tokenExpireAt = nowMs + 3_600_000L,
                lastConfigRefreshTokenHash = ProtocolCrypto.sha256Hex("bearerRT_INIT_001"),
                source = "login"
            )
        )
        val sharedMutex = kotlinx.coroutines.sync.Mutex()
        val baseUrl = server.url("").toString().trimEnd('/')
        val engine = ProtocolWorkflowEngine(
            configStore = cfgStore,
            protocolStateStore = stateStore,
            dailyDoneStore = DailyDoneStore(File(tempFolder.root, "done_qs.json")),
            runArchiveStore = RunArchiveStore(File(tempFolder.root, "runs_qs")),
            notificationDispatcher = NotificationDispatcher(localSink = RecordingLocalSink()),
            executionMutex = sharedMutex,
            apiClientFactory = { secrets, deviceId, token, retries ->
                LynkCoApiClient(
                    httpClient = testClient(),
                    secrets = secrets,
                    deviceId = deviceId,
                    token = token,
                    baseUrl = baseUrl,
                    nativeBaseUrl = baseUrl,
                    retries = retries,
                    retryDelayMs = 0L,
                    sleepFn = {}
                )
            },
            clockDate = { LocalDate.of(2026, 12, 16) },
            nowMillis = { nowMs },
            delayFn = {}
        )

        // Part A: when executionMutex is held, queryStatusOnly must fail fast with 0 HTTP requests
        sharedMutex.lock()
        try {
            var busyError: Throwable? = null
            try {
                engine.queryStatusOnly()
            } catch (e: Throwable) {
                busyError = e
            }
            assertTrue("Expected busy IllegalStateException, got $busyError", busyError is IllegalStateException)
            assertEquals("Must not issue HTTP requests while mutex is locked", 0, server.requestCount)
        } finally {
            sharedMutex.unlock()
        }

        // Part B: when unlocked and kicked offline, queryStatusOnly must persist authInvalid = true
        var authError: Throwable? = null
        try {
            engine.queryStatusOnly()
        } catch (e: Throwable) {
            authError = e
        }
        assertTrue("Expected ProtocolAuthExpiredException, got $authError", authError is ProtocolAuthExpiredException)
        assertTrue("queryStatusOnly kickout must mark authInvalid=true", stateStore.load().authInvalid)
    }

    @Test
    fun loginByMobileCodeWrongOtpThrowsIllegalStateInsteadOfKickoutAuthExpired() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.requestUrl?.encodedPath.orEmpty()) {
                    LynkCoApiClient.EP_MOBILE_CODE_LOGIN -> MockResponse()
                        .setBody("""{"code":"fail","message":"验证码错误"}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val client = LynkCoApiClient(
            httpClient = testClient(),
            secrets = ResolvedProtocolSecrets(
                nativeAppKey = "203900001",
                nativeAppSecret = "SyntheticTestSecretKey32Chars123",
                nativeAppCode = "",
                loginAppCode = ""
            ),
            deviceId = "dev0011223344556",
            baseUrl = baseUrl,
            nativeBaseUrl = baseUrl,
            retries = 0,
            retryDelayMs = 0L,
            sleepFn = {}
        )

        var caught: Throwable? = null
        try {
            client.loginByMobileCode("dev0011223344556", "13800138000", "000000")
        } catch (e: Throwable) {
            caught = e
        }
        assertTrue("Expected IllegalStateException, got $caught", caught is IllegalStateException)
        assertFalse("Wrong SMS OTP must NOT be ProtocolAuthExpiredException", caught is ProtocolAuthExpiredException)
        val msg = caught?.message.orEmpty()
        assertTrue("Expected SMS login failure text: $msg", msg.contains("短信登录失败") && msg.contains("验证码错误"))
        assertFalse("Wrong SMS OTP must NOT mention kickout: $msg", msg.contains("顶下线") || msg.contains("refreshToken"))
    }
}
