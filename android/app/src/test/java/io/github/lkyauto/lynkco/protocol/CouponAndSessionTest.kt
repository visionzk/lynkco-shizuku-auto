package io.github.lkyauto.lynkco.protocol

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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class CouponAndSessionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val json = Json { ignoreUnknownKeys = true }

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

    private fun baseUrl(): String = server.url("").toString().trimEnd('/')

    private fun baseConfig(): AppConfig = AppConfig(
        executionMode = ExecutionMode.PROTOCOL_API,
        legalConsentVersion = 1,
        protocolNativeAppKey = "203900001",
        protocolNativeAppSecret = "SyntheticTestSecretKey32Chars123",
        protocolManualRefreshToken = "bearerRT_INIT_001",
        protocolManualDeviceId = "dev0011223344556",
        gricSecret = "SyntheticGricSecretValue01",
        lynkcoAppsecret = "SyntheticAppSecret01",
        barkKey = "TestBarkKey123",
        unlockPin = "135790",
        protocolRetries = 0
    )

    private fun apiFactory(): (ResolvedProtocolSecrets, String, String, Int) -> LynkCoApiClient =
        { secrets, deviceId, token, retries ->
            LynkCoApiClient(
                httpClient = testClient(),
                secrets = secrets,
                deviceId = deviceId,
                token = token,
                baseUrl = baseUrl(),
                nativeBaseUrl = baseUrl(),
                retries = retries,
                retryDelayMs = 0L,
                sleepFn = {}
            )
        }

    private fun seededState(nowMs: Long = 1_800_000_000_000L): ProtocolRuntimeState =
        ProtocolRuntimeState(
            token = "bearerCACHED_TOK_001",
            refreshToken = "bearerRT_INIT_001",
            deviceId = "dev0011223344556",
            tokenExpireAt = nowMs + 3_600_000L,
            refreshExpireAt = nowMs + 86_400_000L,
            lastConfigRefreshTokenHash = ProtocolCrypto.sha256Hex("bearerRT_INIT_001"),
            source = "login"
        )

    @Test
    fun couponEvaluationEnforcesAftersaleFreeOnlyAnd30DayIneligibleCache() {
        val nowSec = 1_800_000_000L
        val freeItem = json.parseToJsonElement(
            """
            {
              "id": "101",
              "couponCode": "CODE_FREE",
              "couponProductName": "冬季空调检测券",
              "showInterestsDesc": "免费检测",
              "effectiveDay": 30,
              "couponGetType": 1,
              "integralNumber": 0,
              "realReceFlag": true,
              "couponDisplayModel": {
                "buttonText": "立即领取",
                "buttonType": 1,
                "buttonEnabled": true,
                "badgeType": 0,
                "displayStatus": 2,
                "remainCount": 5
              }
            }
            """.trimIndent()
        ).jsonObject
        val evalFree = CouponClient.evaluateCouponItem(freeItem, nowSec = nowSec)
        assertEquals(CouponDecision.CLAIMABLE_FREE, evalFree.decision)

        // Paid / integral coupons MUST be blocked
        val paidCases = listOf(
            """{"id":"201","couponCode":"C1","couponProductName":"积分洗车","couponGetType":2,"integralNumber":0,"couponDisplayModel":{"buttonText":"立即领取","buttonType":1,"buttonEnabled":true}}""",
            """{"id":"202","couponCode":"C2","couponProductName":"积分券","couponGetType":1,"integralNumber":500,"couponDisplayModel":{"buttonText":"立即领取","buttonType":1,"buttonEnabled":true}}""",
            """{"id":"203","couponCode":"C3","couponProductName":"兑换券","couponGetType":1,"integralNumber":0,"couponDisplayModel":{"buttonText":"500积分兑换","buttonType":1,"buttonEnabled":true}}""",
            """{"id":"204","couponCode":"C4","couponProductName":"一元购","couponGetType":1,"integralNumber":0,"couponDisplayModel":{"buttonText":"1元购买","buttonType":1,"buttonEnabled":true}}"""
        )
        for (raw in paidCases) {
            val evalPaid = CouponClient.evaluateCouponItem(json.parseToJsonElement(raw).jsonObject, nowSec = nowSec)
            assertEquals("Paid coupon must be SKIPPED_PAID: $raw", CouponDecision.SKIPPED_PAID, evalPaid.decision)
        }

        // 30-day ineligible cooldown
        val recentIneligible = mapOf(
            "101" to CouponSeenRecord(status = "ineligible", tsSec = nowSec - 10 * 86400L)
        )
        assertEquals(
            CouponDecision.INELIGIBLE_CACHED,
            CouponClient.evaluateCouponItem(freeItem, seenIds = recentIneligible, nowSec = nowSec).decision
        )
        val expiredIneligible = mapOf(
            "101" to CouponSeenRecord(status = "ineligible", tsSec = nowSec - 31 * 86400L)
        )
        assertEquals(
            CouponDecision.CLAIMABLE_FREE,
            CouponClient.evaluateCouponItem(freeItem, seenIds = expiredIneligible, nowSec = nowSec).decision
        )
    }

    @Test
    fun couponControllerDryRunZeroWritesAndClaimUpdatesArchiveWithoutDailyLock() = runTest {
        val receiveCalls = mutableListOf<String>()
        val sleepDurations = mutableListOf<Long>()
        val couponHeaders = mutableListOf<String?>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    CouponClient.EP_COUPON_TYPE_LIST -> {
                        couponHeaders += request.getHeader("acl-app")
                        MockResponse().setBody(
                            """
                            {
                              "code": "success",
                              "data": [
                                {"id": 1, "categoryName": "维保精选", "couponCount": 5, "isDelete": 0},
                                {"id": 2, "categoryName": "售后服务", "couponCount": 1, "isDelete": 1},
                                {"id": 3, "categoryName": "售后服务", "couponCount": 4, "isDelete": 0}
                              ]
                            }
                            """.trimIndent()
                        )
                    }
                    CouponClient.EP_COUPON_LIST -> {
                        assertEquals("3", request.requestUrl?.queryParameter("couponType"))
                        MockResponse().setBody(
                            """
                            {
                              "code": "success",
                              "data": {
                                "displayModelSwitch": true,
                                "total": 3,
                                "data": [
                                  {
                                    "id": "C_FREE_1",
                                    "couponCode": "CODE_F1",
                                    "couponProductName": "雨刮片免费检查券",
                                    "showInterestsDesc": "免费检查",
                                    "effectiveDay": 15,
                                    "couponGetType": 1,
                                    "integralNumber": 0,
                                    "realReceFlag": true,
                                    "couponDisplayModel": {"buttonText": "免费领取", "buttonType": 1, "buttonEnabled": true, "displayStatus": 2}
                                  },
                                  {
                                    "id": "C_FREE_2",
                                    "couponCode": "CODE_F2",
                                    "couponProductName": "底盘检查券",
                                    "showInterestsDesc": "免费",
                                    "couponGetType": 1,
                                    "integralNumber": 0,
                                    "realReceFlag": true,
                                    "couponDisplayModel": {"buttonText": "立即领取", "buttonType": 1, "buttonEnabled": true, "displayStatus": 2}
                                  },
                                  {
                                    "id": "C_PAID_1",
                                    "couponCode": "CODE_P1",
                                    "couponProductName": "积分保养券",
                                    "couponGetType": 1,
                                    "integralNumber": 800,
                                    "couponDisplayModel": {"buttonText": "800积分兑换", "buttonType": 1, "buttonEnabled": true}
                                  }
                                ]
                              }
                            }
                            """.trimIndent()
                        )
                    }
                    CouponClient.EP_COUPON_RECEIVE -> {
                        val cid = request.requestUrl?.queryParameter("couponId").orEmpty()
                        receiveCalls += cid
                        MockResponse().setBody("""{"code":"success","data":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val nowSec = 1_800_000_000L
        val cfgStore = EncryptedConfigStore(File(tempFolder.root, "cfg.json"), fakeCipher)
        cfgStore.save(baseConfig())
        val stateStore = ProtocolStateStore(File(tempFolder.root, "pstate.json"), fakeCipher)
        stateStore.save(seededState(nowSec * 1000L))
        val archiveStore = RunArchiveStore(File(tempFolder.root, "runs"))
        val doneStore = DailyDoneStore(File(tempFolder.root, "done.json"))
        val sink = RecordingLocalSink()
        val notifier = NotificationDispatcher(localSink = sink)

        val controller = CouponController(
            configStore = cfgStore,
            protocolStateStore = stateStore,
            runArchiveStore = archiveStore,
            notificationDispatcher = notifier,
            apiClientFactory = apiFactory(),
            sleepFn = { ms -> sleepDurations += ms },
            nowSec = { nowSec },
            nowIso = { "2026-12-25T12:00:00+08:00" }
        )

        // 1. Dry-run: zero receive calls, zero notifications, zero archive records
        val dryRes = controller.checkAftersaleCoupons()
        assertTrue(dryRes.ok)
        assertTrue(dryRes.dryRun)
        assertEquals(2, dryRes.claimable.size)
        assertEquals(1, dryRes.counts.skippedPaid)
        assertEquals(0, dryRes.writeCalls)
        assertTrue(receiveCalls.isEmpty())
        assertTrue(archiveStore.listRecent().isEmpty())
        assertTrue(sink.events.isEmpty())
        assertEquals(listOf("BUYER"), couponHeaders)

        // 2. Claim: claims both free coupons with 1500ms interval, archives AFTERSALE_COUPON, never touches DailyDoneStore
        val claimRes = controller.claimAftersaleCoupons(scheduled = true)
        assertTrue(claimRes.ok)
        assertEquals("claimed", claimRes.status)
        assertEquals(listOf("C_FREE_1", "C_FREE_2"), receiveCalls)
        assertEquals(listOf(1500L), sleepDurations)
        assertEquals(2, claimRes.claimed.size)
        assertEquals(2, stateStore.load().aftersaleCouponState.totalClaimedCount)
        assertEquals("claimed", stateStore.load().lastCouponCheckStatus)
        assertFalse(doneStore.isDoneToday(LocalDate.of(2026, 12, 25), requireShare = false).done)

        val runs = archiveStore.listRecent()
        assertEquals(1, runs.size)
        assertEquals(CouponController.ENGINE_MODE_AFTERSALE_COUPON, runs.first().engineMode)
        assertEquals("claimed", runs.first().signStatus)
        assertEquals("claimed=2", runs.first().shareStatus)
        assertEquals(1, sink.events.size)

        // 3. Re-run scheduled -> all seen as claimed -> no_new silent (no new archive, no new notify)
        val noNewRes = controller.claimAftersaleCoupons(scheduled = true)
        assertTrue(noNewRes.ok)
        assertEquals("no_new", noNewRes.status)
        assertEquals(2, receiveCalls.size)
        assertEquals(1, archiveStore.listRecent().size)
        assertEquals(1, sink.events.size)
    }

    @Test
    fun couponControllerRiskStopsImmediatelyAndGateway502SetsRetryBackoffWithoutAuthInvalid() = runTest {
        val receiveAttempts = AtomicInteger(0)
        var return502 = false

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (return502) {
                    return MockResponse().setResponseCode(502).setBody("Bad Gateway")
                }
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    CouponClient.EP_COUPON_TYPE_LIST -> MockResponse().setBody(
                        """{"code":"success","data":[{"id":3,"categoryName":"售后服务","couponCount":2,"isDelete":0}]}"""
                    )
                    CouponClient.EP_COUPON_LIST -> MockResponse().setBody(
                        """
                        {
                          "code": "success",
                          "data": {
                            "displayModelSwitch": true,
                            "total": 2,
                            "data": [
                              {"id":"R1","couponCode":"RC1","couponProductName":"券1","couponGetType":1,"integralNumber":0,"realReceFlag":true,"couponDisplayModel":{"buttonText":"领","buttonType":1,"buttonEnabled":true}},
                              {"id":"R2","couponCode":"RC2","couponProductName":"券2","couponGetType":1,"integralNumber":0,"realReceFlag":true,"couponDisplayModel":{"buttonText":"领","buttonType":1,"buttonEnabled":true}}
                            ]
                          }
                        }
                        """.trimIndent()
                    )
                    CouponClient.EP_COUPON_RECEIVE -> {
                        receiveAttempts.incrementAndGet()
                        MockResponse().setBody("""{"code":"need.validate.check","message":"请完成安全验证"}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val nowSec = 1_800_000_000L
        val cfgStore = EncryptedConfigStore(File(tempFolder.root, "cfg_r.json"), fakeCipher)
        cfgStore.save(baseConfig())
        val stateStore = ProtocolStateStore(File(tempFolder.root, "pstate_r.json"), fakeCipher)
        stateStore.save(seededState(nowSec * 1000L))
        val archiveStore = RunArchiveStore(File(tempFolder.root, "runs_r"))
        val sink = RecordingLocalSink()

        val controller = CouponController(
            configStore = cfgStore,
            protocolStateStore = stateStore,
            runArchiveStore = archiveStore,
            notificationDispatcher = NotificationDispatcher(localSink = sink),
            apiClientFactory = apiFactory(),
            sleepFn = {},
            nowSec = { nowSec },
            nowIso = { "2026-12-25T12:00:00+08:00" }
        )

        val riskRes = controller.claimAftersaleCoupons(scheduled = true)
        assertTrue(riskRes.riskStopped)
        assertEquals("risk_stopped", riskRes.status)
        assertEquals(1, receiveAttempts.get())
        assertEquals("risk_stopped", stateStore.load().lastCouponCheckStatus)
        assertEquals(1, archiveStore.listRecent().size)
        assertEquals(NotifyPriority.HIGH_ALERT, sink.events.first().third)

        // Gateway 502 must set retryAfterEpochSec = now + 1800 and NEVER mark authInvalid
        return502 = true
        val gwRes = controller.claimAftersaleCoupons(scheduled = true)
        assertFalse(gwRes.ok)
        assertEquals("gateway_error", gwRes.errorKind)
        val afterGw = stateStore.load()
        assertFalse(afterGw.authInvalid)
        assertEquals("failed", afterGw.lastCouponCheckStatus)
        assertEquals(nowSec + 1800L, afterGw.aftersaleCouponState.retryAfterEpochSec)
    }

    @Test
    fun couponControllerScheduledConfigMissingSetsIntervalRetryAndNonJson401MarksAuthInvalid() = runTest {
        val nowSec = 1_800_000_000L
        val nowIso = "2026-12-26T10:00:00+08:00"
        val cfgStore = EncryptedConfigStore(File(tempFolder.root, "cfg_cm.json"), fakeCipher)
        cfgStore.save(
            baseConfig().copy(
                protocolNativeAppKey = "",
                protocolNativeAppSecret = "",
                aftersaleCouponIntervalHours = 12
            )
        )
        val stateStore = ProtocolStateStore(File(tempFolder.root, "pstate_cm.json"), fakeCipher)
        stateStore.save(seededState(nowSec * 1000L))
        val archiveStore = RunArchiveStore(File(tempFolder.root, "runs_cm"))
        val sink = RecordingLocalSink()

        val controller = CouponController(
            configStore = cfgStore,
            protocolStateStore = stateStore,
            runArchiveStore = archiveStore,
            notificationDispatcher = NotificationDispatcher(localSink = sink),
            apiClientFactory = apiFactory(),
            sleepFn = {},
            nowSec = { nowSec },
            nowIso = { nowIso }
        )

        // 1. Scheduled config_missing must persist retryAfterEpochSec = now + intervalHours * 3600
        val missingRes = controller.claimAftersaleCoupons(scheduled = true)
        assertFalse(missingRes.ok)
        assertEquals("config_missing", missingRes.errorKind)
        assertEquals("failed", missingRes.status)
        val expectedRetry = nowSec + 12 * 3600L
        assertEquals(expectedRetry, missingRes.updatedState.retryAfterEpochSec)
        val storedAfterMissing = stateStore.load()
        assertEquals("failed", storedAfterMissing.lastCouponCheckStatus)
        assertEquals(nowIso, storedAfterMissing.lastCouponCheckAtIso)
        assertEquals(expectedRetry, storedAfterMissing.aftersaleCouponState.retryAfterEpochSec)
        assertFalse(storedAfterMissing.authInvalid)
        assertEquals(0, server.requestCount)

        // 2. Non-JSON HTTP 401 during scheduled claim must be treated as auth_invalid (after refresh fails/repeats 401)
        cfgStore.save(baseConfig())
        stateStore.save(seededState(nowSec * 1000L))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.requestUrl?.encodedPath.orEmpty()) {
                    LynkCoApiClient.EP_REFRESH -> MockResponse().setResponseCode(401).setBody("Unauthorized")
                    CouponClient.EP_COUPON_TYPE_LIST -> MockResponse().setResponseCode(401).setBody("Unauthorized")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val authRes = controller.claimAftersaleCoupons(scheduled = true)
        assertFalse(authRes.ok)
        assertTrue(authRes.authError)
        assertEquals("auth_invalid", authRes.errorKind)
        assertEquals("auth_invalid", authRes.status)
        val storedAfter401 = stateStore.load()
        assertTrue(storedAfter401.authInvalid)
        assertEquals("auth_invalid", storedAfter401.lastCouponCheckStatus)
        assertNull(storedAfter401.aftersaleCouponState.retryAfterEpochSec)
        assertEquals(1, archiveStore.listRecent().size)
        assertEquals(NotifyPriority.HIGH_ALERT, sink.events.first().third)
    }

    @Test
    fun accountSessionControllerProbesRefreshesIgnores502AndLogsOutCleanly() = runTest {
        val probeCalls = AtomicInteger(0)
        val refreshCalls = AtomicInteger(0)
        var mode = "valid"

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    LynkCoApiClient.EP_SIGN_DAY_INFO -> {
                        val n = probeCalls.incrementAndGet()
                        when (mode) {
                            "valid" -> MockResponse().setBody("""{"success":true,"data":{"signStatus":1}}""")
                            "kick_once_then_ok" -> if (n == 1) {
                                MockResponse().setResponseCode(401).setBody("""{"code":"401","message":"登录失效"}""")
                            } else {
                                MockResponse().setBody("""{"success":true,"data":{"signStatus":0}}""")
                            }
                            "gateway_403" -> MockResponse()
                                .setResponseCode(403)
                                .setHeader("X-Ca-Error-Message", "InvalidSignature")
                                .setBody("""{"code":"403","message":"InvalidSignature"}""")
                            "gateway_502" -> MockResponse().setResponseCode(502).setBody("502 Bad Gateway")
                            "kick_forever" -> MockResponse().setResponseCode(401).setBody("""{"code":"401","message":"登录失效"}""")
                            else -> MockResponse().setResponseCode(404)
                        }
                    }
                    LynkCoApiClient.EP_OAUTH2_ACCESS_CODE -> {
                        when (mode) {
                            "access_401_then_ok" -> {
                                val auth = request.getHeader("token").orEmpty()
                                if (auth == "bearerCACHED_TOK_001") {
                                    MockResponse().setResponseCode(401).setBody("""{"code":"401","message":"token expired"}""")
                                } else {
                                    assertEquals("SyntheticAppSecret01", request.getHeader("appsecret"))
                                    MockResponse().setBody("""{"code":"success","data":{"accessCode":"AC_GRIC_999"}}""")
                                }
                            }
                            "access_502" -> MockResponse().setResponseCode(502).setBody("502")
                            else -> MockResponse().setBody("""{"code":"success","data":{"accessCode":"AC_GRIC_111"}}""")
                        }
                    }
                    LynkCoApiClient.EP_REFRESH -> {
                        refreshCalls.incrementAndGet()
                        if (mode == "kick_forever") {
                            MockResponse().setBody("""{"code":"fail","message":"refreshToken invalid"}""")
                        } else {
                            MockResponse().setBody(
                                """{"code":"success","data":{"centerTokenDto":{"token":"bearerREFRESHED_TOK","refreshToken":"bearerREFRESHED_RT","expireAt":1999999999999}}}"""
                            )
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val nowMs = 1_800_000_000_000L
        val cfgStore = EncryptedConfigStore(File(tempFolder.root, "cfg_s.json"), fakeCipher)
        cfgStore.save(baseConfig())
        val stateStore = ProtocolStateStore(File(tempFolder.root, "pstate_s.json"), fakeCipher)
        stateStore.save(seededState(nowMs))
        val cacheStore = VehicleCacheStore(File(tempFolder.root, "vcache.json"), fakeCipher)
        cacheStore.saveSnapshot(VehicleSnapshot(ok = true, checkedAtIso = "2026-12-25T10:00:00+08:00"))
        val archiveStore = RunArchiveStore(File(tempFolder.root, "runs_s"))
        archiveStore.saveRecord(RunRecord(runId = "r1", startedAtIso = "2026-12-25T06:30:00+08:00", status = "success"))

        val controller = AccountSessionController(
            configStore = cfgStore,
            protocolStateStore = stateStore,
            vehicleCacheStore = cacheStore,
            apiClientFactory = apiFactory(),
            nowMillis = { nowMs },
            nowIso = { "2026-12-25T12:00:00+08:00" }
        )

        // 1. Valid cached token probe -> no refresh
        val rValid = controller.probeLynkcoSession()
        assertEquals(ProbeSessionState.VALID, rValid.state)
        assertFalse(rValid.tokenRefreshed)
        assertEquals(true, rValid.alreadySigned)
        assertEquals(0, refreshCalls.get())

        // 2. Gateway 403(X-Ca-Error-Message) & 502 -> CHECK_FAILED, NEVER authInvalid
        mode = "gateway_403"
        val r403 = controller.probeLynkcoSession()
        assertEquals(ProbeSessionState.CHECK_FAILED, r403.state)
        assertFalse(stateStore.load().authInvalid)

        mode = "gateway_502"
        val r502 = controller.probeLynkcoSession()
        assertEquals(ProbeSessionState.CHECK_FAILED, r502.state)
        assertFalse(stateStore.load().authInvalid)

        // 3. Cached 401 -> 1-time refresh + retry -> VALID
        mode = "kick_once_then_ok"
        probeCalls.set(0)
        val rRecovered = controller.probeLynkcoSession()
        assertEquals(ProbeSessionState.VALID, rRecovered.state)
        assertTrue(rRecovered.tokenRefreshed)
        assertEquals(1, refreshCalls.get())

        // 4. fetchGricAccessCode: 401 with cached token refreshes once and retries
        stateStore.save(seededState(nowMs))
        mode = "access_401_then_ok"
        val code = controller.fetchGricAccessCode("SyntheticAppSecret01")
        assertEquals("AC_GRIC_999", code)
        assertEquals("***", SecretMasker.redact("AC_GRIC_999"))

        // 5. fetchGricAccessCode: 502 does NOT mark authInvalid
        mode = "access_502"
        try {
            controller.fetchGricAccessCode()
            fail("Expected ProtocolHttpStatusException on 502")
        } catch (_: ProtocolHttpStatusException) {
            // expected
        }
        assertFalse(stateStore.load().authInvalid)

        // 6. Real kickout -> marks authInvalid, subsequent probe is zero-network AUTH_INVALID
        mode = "kick_forever"
        val reqBeforeKick = server.requestCount
        val rKick = controller.probeLynkcoSession()
        assertEquals(ProbeSessionState.AUTH_INVALID, rKick.state)
        assertTrue(stateStore.load().authInvalid)
        val reqAfterKick = server.requestCount
        assertTrue(reqAfterKick > reqBeforeKick)
        assertEquals(ProbeSessionState.AUTH_INVALID, controller.probeLynkcoSession().state)
        assertEquals(reqAfterKick, server.requestCount)

        // 7. logoutLynkco clears session & VehicleCacheStore, preserves secrets/push/archive/legal, probe is zero-network LOGGED_OUT
        controller.logoutLynkco()
        val postLogoutState = stateStore.load()
        assertTrue(postLogoutState.loggedOut)
        assertEquals("", postLogoutState.token)
        assertEquals("", postLogoutState.refreshToken)
        assertEquals("", postLogoutState.gricJwt)
        val postLogoutCfg = cfgStore.load()
        assertEquals("", postLogoutCfg.protocolManualToken)
        assertEquals("", postLogoutCfg.protocolManualRefreshToken)
        assertEquals("", postLogoutCfg.protocolManualDeviceId)
        assertEquals("203900001", postLogoutCfg.protocolNativeAppKey)
        assertEquals("SyntheticGricSecretValue01", postLogoutCfg.gricSecret)
        assertEquals("TestBarkKey123", postLogoutCfg.barkKey)
        assertEquals("135790", postLogoutCfg.unlockPin)
        assertEquals(1, postLogoutCfg.legalConsentVersion)
        assertNull(cacheStore.load().lastVehicleSnapshot)
        assertEquals(1, archiveStore.listRecent().size)

        val reqBeforeLogoutProbe = server.requestCount
        assertEquals(ProbeSessionState.LOGGED_OUT, controller.probeLynkcoSession().state)
        assertEquals(reqBeforeLogoutProbe, server.requestCount)
    }

    @Test
    fun layer1VehicleClientCoversAll14Endpoints405FallbackAuthRetryAndIsolation() = runTest {
        val userInfoAttempts = AtomicInteger(0)
        val seenMethods = linkedMapOf<String, MutableList<String>>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                seenMethods.getOrPut(path) { mutableListOf() }.add(request.method.orEmpty())
                return when (path) {
                    LynkCoApiClient.EP_USER_INFO -> {
                        if (userInfoAttempts.getAndIncrement() == 0) {
                            MockResponse().setResponseCode(401).setBody("""{"code":"401","message":"expired"}""")
                        } else {
                            assertEquals("bearerFRESH_L1_TOK", request.getHeader("token"))
                            MockResponse().setBody("""{"code":"success","data":{"displayName":"领克车主","brandCode":"LYNKCO"}}""")
                        }
                    }
                    LynkCoApiClient.EP_MEMBER_INFO -> MockResponse().setBody(
                        """{"code":"success","data":{"accountLevelVo":{"name":"钻石","num":5,"growth":"1200"}}}"""
                    )
                    LynkCoApiClient.EP_ENERGY_EXPIRE -> MockResponse().setBody(
                        """{"code":"success","data":{"point":300,"expriedDate":"2026-12-31"}}"""
                    )
                    LynkCoApiClient.EP_ALL_COUNT -> MockResponse().setBody(
                        """{"code":"success","data":{"pointBalance":"1500","couponCount":4}}"""
                    )
                    LynkCoApiClient.EP_CHECK_CAR_OWNER -> MockResponse().setBody(
                        """{"code":"success","data":true}"""
                    )
                    LynkCoApiClient.EP_AFTERSALE_VEHICLE_FILE -> MockResponse().setBody(
                        """{"code":"success","data":[{"vin":"L6T79999999991234","plateNo":"浙A88888","vehicleTypeName":"领克08 EM-P"}]}"""
                    )
                    LynkCoApiClient.EP_VEHICLE_FILE -> {
                        assertEquals("L6T79999999991234", request.requestUrl?.queryParameter("vin"))
                        MockResponse().setBody(
                            """{"code":"success","data":{"colorName":"暮光紫","itemName":"245超长续航Halo","firstCategoryName":"新能源"}}"""
                        )
                    }
                    LynkCoApiClient.EP_SIM_CERT_RECORD -> MockResponse().setBody(
                        """{"code":"success","data":[{"vin":"L6T79999999991234","authStatus":"1","authResult":"已实名","iccid":"ICCID001"}]}"""
                    )
                    // #9: GET -> 405 -> POST fallback succeeds
                    LynkCoApiClient.EP_SIM_CERT_RECORD_DETAIL -> if (request.method == "GET") {
                        MockResponse().setResponseCode(405).setBody("Method Not Allowed")
                    } else {
                        MockResponse().setBody("""{"code":"success","data":{"detailStatus":"OK"}}""")
                    }
                    // #10: isolated failure must NOT fail snapshot
                    LynkCoApiClient.EP_MALL_MESSAGE_PAGING -> MockResponse().setResponseCode(500).setBody("Internal Error")
                    // #11: succeeds
                    LynkCoApiClient.EP_MALL_MESSAGE_UNREAD_COUNT -> MockResponse().setBody("""{"code":"success","data":3}""")
                    // #12: JSON "Method not supported" -> POST fallback succeeds
                    LynkCoApiClient.EP_MEMBER_BIRTHDAY_REMINDER -> if (request.method == "GET") {
                        MockResponse().setBody("""{"code":"500","message":"Request method 'GET' not supported"}""")
                    } else {
                        MockResponse().setBody("""{"code":"success","data":{"gift":true}}""")
                    }
                    // #13: succeeds
                    LynkCoApiClient.EP_ORDER_DEALER_LIST -> MockResponse().setBody("""{"code":"success","data":[{"dealerName":"杭州领克中心"}]}""")
                    // #14: POST -> 405 -> GET fallback succeeds
                    LynkCoApiClient.EP_HCHARGER_MY_RECORDS -> if (request.method == "POST") {
                        MockResponse().setResponseCode(405).setBody("""{"code":"405","message":"Method Not Allowed"}""")
                    } else {
                        MockResponse().setBody("""{"code":"success","data":{"records":[{"kwh":22.5}]}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val apiClient = apiFactory()(
            ResolvedProtocolSecrets("203900001", "SyntheticTestSecretKey32Chars123", "", ""),
            "dev0011223344556",
            "bearerOLD_L1_TOK",
            0
        )
        val layer1 = Layer1VehicleClient(
            apiClient = apiClient,
            nativeBaseUrl = baseUrl(),
            baseUrl = baseUrl(),
            nowIso = { "2026-12-25T12:00:00+08:00" }
        )

        val snapshot = layer1.fetchSnapshot(
            includeExtended = true,
            onAuthFailureRefresh = { "bearerFRESH_L1_TOK" }
        )
        assertTrue(snapshot.ok)
        assertEquals("领克车主", snapshot.profile.displayName)
        assertEquals(true, snapshot.profile.isCarOwner)
        assertEquals("钻石", snapshot.profile.memberLevel)
        assertEquals(300, snapshot.profile.expiringEnergy.point)
        assertEquals("1500", snapshot.profile.counts.pointBalance)

        assertEquals(1, snapshot.vehicles.size)
        val veh = snapshot.vehicles.first()
        assertEquals("L6T79999999991234", veh.vin)
        assertEquals("L6T7*********1234", veh.vinMasked)
        assertEquals("浙A****8", veh.plateMasked)
        assertEquals("暮光紫", veh.colorName)
        assertEquals("ICCID001", veh.iccid)
        assertEquals("已实名", veh.simCert?.authResult)

        // Check 405 GET/POST fallbacks
        assertEquals(listOf("GET", "POST"), seenMethods[LynkCoApiClient.EP_SIM_CERT_RECORD_DETAIL])
        assertEquals(listOf("GET", "POST"), seenMethods[LynkCoApiClient.EP_MEMBER_BIRTHDAY_REMINDER])
        assertEquals(listOf("POST", "GET"), seenMethods[LynkCoApiClient.EP_HCHARGER_MY_RECORDS])

        // Check isolated failure on #10 and success on #9,#11,#12,#13,#14
        assertFalse(snapshot.endpointStatuses["mall_message_paging"]?.ok ?: true)
        assertTrue(snapshot.endpointStatuses["sim_cert_record_detail"]?.ok == true)
        assertTrue(snapshot.endpointStatuses["mall_message_unread_count"]?.ok == true)
        assertTrue(snapshot.endpointStatuses["member_birthday_reminder"]?.ok == true)
        assertTrue(snapshot.endpointStatuses["order_dealer_list"]?.ok == true)
        assertTrue(snapshot.endpointStatuses["hcharger_records"]?.ok == true)
        assertNotNull(snapshot.extendedDirect["hcharger_records"])
        assertNotNull(snapshot.extendedDirect["order_dealers"])
    }
}
