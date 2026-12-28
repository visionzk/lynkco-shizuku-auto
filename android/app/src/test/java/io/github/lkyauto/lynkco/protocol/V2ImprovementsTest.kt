package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.scheduler.DailyAlarmScheduler
import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.EncryptedConfigStore
import io.github.lkyauto.lynkco.state.ExecutionMode
import io.github.lkyauto.lynkco.state.ScheduleWindowMode
import io.github.lkyauto.lynkco.state.SecretCipher
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.Random

class V2ImprovementsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }

    private val fakeCipher = object : SecretCipher {
        override fun encrypt(plain: String): String =
            Base64.getEncoder().encodeToString(plain.toByteArray(Charsets.UTF_8))

        override fun decrypt(cipherText: String): String =
            String(Base64.getDecoder().decode(cipherText), Charsets.UTF_8)
    }

    @Before
    fun setUp() {
        SecretMasker.clear()
    }

    @After
    fun tearDown() {
        SecretMasker.clear()
    }

    @Test
    fun chargingStatusStateMachineAndMetaEnrichmentMatchApkEnums() {
        // Plugged idle
        val pluggedIdle = GricStatusParser.parseGricVehicleStatus(
            json.parseToJsonElement(
                """{"vehicleStatus":{"electricVehicleStatus":{"statusOfChargerConnection":"2","chargerState":"0","isPluggedIn":true}}}"""
            ).jsonObject
        )
        assertEquals(true, pluggedIdle.charging.isPluggedIn)
        assertEquals(false, pluggedIdle.charging.isCharging)
        assertEquals(false, pluggedIdle.charging.isScheduledCharging)
        assertEquals("plugged_idle", pluggedIdle.charging.chargePhaseCode)

        // Scheduled via chargeSts=1
        val scheduled = GricStatusParser.parseGricVehicleStatus(
            json.parseToJsonElement(
                """{"vehicleStatus":{"electricVehicleStatus":{"statusOfChargerConnection":"2","chargeSts":"1","chargerState":"0"}}}"""
            ).jsonObject
        )
        assertEquals(true, scheduled.charging.isScheduledCharging)
        assertEquals("scheduled", scheduled.charging.chargePhaseCode)

        // Scheduled via chargerState=6
        val scheduledState6 = GricStatusParser.parseGricVehicleStatus(
            json.parseToJsonElement(
                """{"vehicleStatus":{"electricVehicleStatus":{"chargerState":"6"}}}"""
            ).jsonObject
        )
        assertEquals(true, scheduledState6.charging.isScheduledCharging)
        assertEquals("scheduled", scheduledState6.charging.chargePhaseCode)

        // Super charging (31)
        val superChg = GricStatusParser.parseGricVehicleStatus(
            json.parseToJsonElement(
                """{"vehicleStatus":{"electricVehicleStatus":{"chargerState":"31","chargePower":68.5}}}"""
            ).jsonObject
        )
        assertEquals(true, superChg.charging.isCharging)
        assertEquals("super_charging", superChg.charging.chargePhaseCode)
        assertEquals(68.5, superChg.charging.powerKw!!, 0.01)

        // Heating (5), Completed (3), Fault (14), Discharging (8)
        assertEquals(
            "heating",
            GricStatusParser.parseGricVehicleStatus(
                json.parseToJsonElement("""{"vehicleStatus":{"electricVehicleStatus":{"chargerState":"5"}}}""").jsonObject
            ).charging.chargePhaseCode
        )
        assertEquals(
            "completed",
            GricStatusParser.parseGricVehicleStatus(
                json.parseToJsonElement("""{"vehicleStatus":{"electricVehicleStatus":{"chargerState":"3"}}}""").jsonObject
            ).charging.chargePhaseCode
        )
        assertEquals(
            "fault",
            GricStatusParser.parseGricVehicleStatus(
                json.parseToJsonElement("""{"vehicleStatus":{"electricVehicleStatus":{"chargerState":"14"}}}""").jsonObject
            ).charging.chargePhaseCode
        )
        assertEquals(
            "discharging",
            GricStatusParser.parseGricVehicleStatus(
                json.parseToJsonElement("""{"vehicleStatus":{"electricVehicleStatus":{"chargerState":"8"}}}""").jsonObject
            ).charging.chargePhaseCode
        )

        // Meta enrichment: targetSoc / 10 when > 100, booking window merge
        val enrichedStatus = GricStatusParser.enrichChargingStatusWithMeta(
            pluggedIdle,
            latestSocData = json.parseToJsonElement("""{"data": {"soc": 850}}"""),
            bookingChargeData = json.parseToJsonElement(
                """{"data": {"bookingDetailSetting": {"settings": [{"id": 1, "startTime": "22:00", "endTime": "06:00", "sts": 1}]}}}"""
            )
        )
        val enriched = enrichedStatus.charging
        assertEquals(85, enriched.targetSoc)
        assertEquals("22:00", enriched.scheduledStart)
        assertEquals("06:00", enriched.scheduledEnd)
        assertEquals(true, enriched.bookingEnabled)
        assertEquals(false, enriched.isScheduledCharging)
        assertEquals("plugged_idle", enriched.chargePhaseCode)

        // Mars coordinates parsing
        val pos = GricStatusParser.parseGricVehicleStatus(
            json.parseToJsonElement(
                """{"vehicleStatus":{"position":{"latitude":30250000,"longitude":120150000,"marsCoordinates":true}}}"""
            ).jsonObject
        ).position
        assertEquals(true, pos.marsCoordinates)
    }

    private fun vehicleWithCharging(fields: String): VehicleGricStatus =
        GricStatusParser.parseGricVehicleStatus(
            json.parseToJsonElement("""{"vehicleStatus":{"electricVehicleStatus":{$fields}}}""").jsonObject
        )

    @Test
    fun bookingAndWaitingFlagsDoNotProveChargingOrConnection() {
        val planOnly = vehicleWithCharging(""""bookChargeSts":true,"chargeSts":1""").charging
        assertEquals(true, planOnly.bookingEnabled)
        assertNull(planOnly.isPluggedIn)
        assertNull(planOnly.isCharging)
        assertEquals(false, planOnly.isScheduledCharging)
        assertEquals("unknown", planOnly.chargePhaseCode)
        for ((fields, expected) in listOf(
            """"isPluggedIn":false,"chargerState":6""" to "unplugged",
            """"statusOfChargerConnection":0,"stateOfCharge":6""" to "unplugged",
            """"isPluggedIn":false,"chargerState":31,"isCharging":true""" to "unplugged",
            """"dcDcConnectStatus":0,"chargerState":6""" to "unplugged",
            """"chargerState":0,"stateOfCharge":1""" to "idle",
            """"isPluggedIn":true,"chargerState":0""" to "plugged_idle",
            """"isPluggedIn":true,"chargeSts":1""" to "scheduled",
            """"chargerState":6,"stateOfCharge":1""" to "scheduled",
            """"chargerState":1,"dcDcConnectStatus":0""" to "charging",
            """"chargerState":31""" to "super_charging"
        )) {
            val chg = vehicleWithCharging(""""bookChargeSts":1,$fields""").charging
            assertEquals(fields, expected, chg.chargePhaseCode)
            assertEquals(fields, expected == "scheduled", chg.isScheduledCharging)
            assertEquals(fields, expected in setOf("charging", "super_charging"), chg.isCharging)
            assertEquals(fields, true, chg.bookingEnabled)
        }
    }

    @Test
    fun confirmedDisconnectionWinsOverWaitingAndSavedPlanOnEitherRead() {
        val plan = json.parseToJsonElement("""{"startTime":"21:00","endTime":"08:00","command":"start"}""")
        val latest = vehicleWithCharging(""""bookChargeSts":1,"chargerState":6,"chargeSts":1""")
        assertNull(latest.charging.isPluggedIn)
        val disconnected = GricStatusParser.enrichChargingStatusWithMeta(
            latest, qrvsData = json.parseToJsonElement("""{"statusOfChargerConnection":"0"}"""), chargingPlanData = plan
        ).charging
        assertEquals("未插枪", disconnected.chargeStatusLabel)
        assertEquals(false, disconnected.isScheduledCharging)
        assertEquals(true, disconnected.bookingEnabled)
        assertEquals("21:00", disconnected.scheduledStart)
        assertEquals("08:00", disconnected.scheduledEnd)
        assertTrue(disconnected.chargeReadbackSummary.contains("连接码 0"))
        val explicit = GricStatusParser.enrichChargingStatusWithMeta(
            vehicleWithCharging(""""isPluggedIn":false,"bookChargeSts":1,"chargerState":"PRIVATE","chargeSts":1"""),
            qrvsData = json.parseToJsonElement("""{"chargerState":2}"""), chargingPlanData = plan
        ).charging
        assertEquals("未插枪", explicit.chargeStatusLabel)
        assertEquals(false, explicit.isCharging)
        assertTrue(explicit.chargeReadbackSummary.contains("预约开关已开启"))
        assertFalse(explicit.chargeReadbackSummary.contains("PRIVATE"))
    }

    @Test
    fun specificPhasesSurviveOverlappingFlagsAndSecondaryReadings() {
        val plan = json.parseToJsonElement("""{"startTime":"21:00","endTime":"08:00","command":"start"}""")
        val stale = json.parseToJsonElement("""{"chargerState":31,"chargePower":68.5}""")
        for ((state, expected) in mapOf(3 to "completed", 5 to "heating", 8 to "discharging", 14 to "fault")) {
            val status = vehicleWithCharging(
                """"chargerState":$state,"isPluggedIn":true,"chargeSts":1,"bookChargeSts":1,"isCharging":true"""
            )
            val chg = GricStatusParser.enrichChargingStatusWithMeta(
                status, qrvsData = stale, chargingPlanData = plan
            ).charging
            assertEquals(expected, chg.chargePhaseCode)
            assertEquals(false, chg.isScheduledCharging)
            assertEquals(false, chg.isCharging)
            assertEquals(true, chg.bookingEnabled)
            assertEquals("21:00", chg.scheduledStart)
            assertEquals("08:00", chg.scheduledEnd)
            assertFalse(chg.chargeReadbackSummary.contains("预约待充"))
        }
    }

    @Test
    fun secondaryStatusCanSupplyMissingPhasesAndCommandsClearStaleWaitingFlags() {
        val plugged = vehicleWithCharging(""""isPluggedIn":true,"bookChargeSts":1""")
        val completed = GricStatusParser.enrichChargingStatusWithMeta(
            plugged, qrvsData = json.parseToJsonElement("""{"data":{"vehicleStatus":{"electricVehicleStatus":{"chargerState":4}}}}""")
        ).charging
        assertEquals("completed", completed.chargePhaseCode)
        val waiting = vehicleWithCharging(""""isPluggedIn":true,"chargerState":6,"bookChargeSts":1""").charging
        val charging = waiting.withChargingCommand(start = true)
        assertEquals("charging", charging.chargePhaseCode)
        assertEquals(false, charging.isScheduledCharging)
        val stopped = charging.withChargingCommand(start = false)
        assertEquals("plugged_idle", stopped.chargePhaseCode)
        assertEquals(false, stopped.isScheduledCharging)
        assertEquals(true, stopped.bookingEnabled)
    }

    @Test
    fun manualRefreshBurstLimiterAllowsThreeThenLocksFiveSeconds() {
        var nowMs = 1_000_000L
        val limiter = ManualRefreshBurstLimiter(
            burstLimit = 3,
            burstWindowMs = 15_000L,
            cooldownMs = 5_000L,
            clockMs = { nowMs }
        )
        val d1 = limiter.checkAndHit()
        val d2 = limiter.checkAndHit()
        val d3 = limiter.checkAndHit()
        assertTrue(d1.allowed && d1.retryAfterSec == 0 && d1.burstUsed == 1)
        assertTrue(d2.allowed && d2.retryAfterSec == 0 && d2.burstUsed == 2)
        assertTrue(d3.allowed && d3.burstUsed == 3 && d3.retryAfterSec == 5)

        val d4 = limiter.checkAndHit()
        assertFalse(d4.allowed)
        assertTrue(d4.retryAfterSec in 1..5)

        nowMs += 5_001L
        val d5 = limiter.checkAndHit()
        assertTrue(d5.allowed && d5.retryAfterSec == 0 && d5.burstUsed == 1)
    }

    @Test
    fun healthChargeAndTargetSocCandidatesMatchApkContracts() {
        val healthOn = RemoteControlEngine.buildCandidates("health_charge_start", emptyMap())
        assertEquals("RSM", healthOn[0].serviceId)
        assertEquals("start", healthOn[0].body["command"]?.jsonPrimitive?.content)
        val healthOff = RemoteControlEngine.buildCandidates("health_charge_stop", emptyMap())
        assertEquals("RSM", healthOff[0].serviceId)
        assertEquals("stop", healthOff[0].body["command"]?.jsonPrimitive?.content)

        val socCands = RemoteControlEngine.buildCandidates(
            "charge_target_soc",
            RemoteControlEngine.validateParams("charge_target_soc", mapOf("soc" to 80))
        )
        assertEquals(GricApiClient.EP_GRIC_CHARGE_CONTROL, socCands[0].endpoint)
        assertEquals("RCS", socCands[0].serviceId)
        val socParams = socCands[0].body["setting"]!!.jsonObject["serviceParameters"]!!.jsonArray
        assertTrue(socParams.any { it.jsonObject["key"]?.jsonPrimitive?.content == "soc" && it.jsonObject["value"]?.jsonPrimitive?.content == "800" })
        assertTrue(socCands.size >= 2)
        assertEquals(GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1, socCands[1].endpoint)
    }

    @Test
    fun vehicleControllerOptimisticOverlayUpdatesLockClimateChargeHealthAndTargetSoc() {
        val configStore = EncryptedConfigStore(File(tempFolder.root, "cfg.json"), fakeCipher)
        val stateStore = ProtocolStateStore(File(tempFolder.root, "state.json"), fakeCipher)
        val cacheStore = VehicleCacheStore(File(tempFolder.root, "cache.json"), fakeCipher)
        val client = GricApiClient(
            httpClient = OkHttpClient(),
            sessionProvider = object : LynkCoSessionProvider {
                override suspend fun fetchGricAccessCode(lynkcoAppsecret: String) = ""
                override fun currentDeviceId() = "dev1"
            },
            stateStore = stateStore,
            useFixedBaseUrl = true
        )
        val vc = VehicleController(
            fetchLayer1Snapshot = { VehicleSnapshot(ok = true) },
            gricApiClient = client,
            configStore = configStore,
            stateStore = stateStore,
            vehicleCacheStore = cacheStore
        )
        val base = VehicleSnapshot(
            ok = true,
            gricVehicleStatus = VehicleGricStatus(
                security = VehicleSecurityStatus(centralLocked = true),
                climate = VehicleClimateStatus(acOn = false),
                charging = VehicleChargingStatus(isCharging = false, healthChargingActive = false, targetSoc = 90)
            )
        )
        vc.applyExternalSnapshot(base)

        vc.applyOptimisticActionOverlay("unlock_doors")
        assertEquals(false, vc.uiState.value.snapshot?.gricVehicleStatus?.security?.centralLocked)

        vc.applyOptimisticActionOverlay("lock_doors")
        assertEquals(true, vc.uiState.value.snapshot?.gricVehicleStatus?.security?.centralLocked)

        vc.applyOptimisticActionOverlay("climate_start")
        assertEquals(true, vc.uiState.value.snapshot?.gricVehicleStatus?.climate?.acOn)

        vc.applyOptimisticActionOverlay("charge_start")
        assertEquals(true, vc.uiState.value.snapshot?.gricVehicleStatus?.charging?.isCharging)

        vc.applyOptimisticActionOverlay("health_charge_start")
        assertEquals(true, vc.uiState.value.snapshot?.gricVehicleStatus?.charging?.healthChargingActive)

        vc.applyOptimisticActionOverlay("charge_target_soc", mapOf("soc" to 80))
        assertEquals(80, vc.uiState.value.snapshot?.gricVehicleStatus?.charging?.targetSoc)

        // Expanded cabin & window overlays
        vc.applyOptimisticActionOverlay("open_windows")
        assertEquals(4, vc.uiState.value.snapshot?.gricVehicleStatus?.security?.windowsOpenCount)
        vc.applyOptimisticActionOverlay("close_windows")
        assertEquals(0, vc.uiState.value.snapshot?.gricVehicleStatus?.security?.windowsOpenCount)
        vc.applyOptimisticActionOverlay("steering_heat", mapOf("enable" to true))
        assertEquals(true, vc.uiState.value.snapshot?.gricVehicleStatus?.climate?.steeringHeatActive)
        vc.applyOptimisticActionOverlay("defrost", mapOf("enable" to true))
        assertEquals(true, vc.uiState.value.snapshot?.gricVehicleStatus?.climate?.defrostActive)
        vc.applyOptimisticActionOverlay("cabin_ventilation", mapOf("enable" to true))
        assertEquals(true, vc.uiState.value.snapshot?.gricVehicleStatus?.climate?.cabinVentActive)
        vc.applyOptimisticActionOverlay("rapid_warm", mapOf("enable" to true))
        assertEquals(true, vc.uiState.value.snapshot?.gricVehicleStatus?.climate?.rapidWarmActive)
        vc.applyOptimisticActionOverlay("rapid_cool", mapOf("enable" to true))
        assertEquals(false, vc.uiState.value.snapshot?.gricVehicleStatus?.climate?.rapidWarmActive)
        assertEquals(true, vc.uiState.value.snapshot?.gricVehicleStatus?.climate?.rapidCoolActive)
        vc.applyOptimisticActionOverlay("seat_heat", mapOf("level" to 2))
        assertEquals(true, vc.uiState.value.snapshot?.gricVehicleStatus?.climate?.seatHeatActive)
        assertEquals("2", vc.uiState.value.snapshot?.gricVehicleStatus?.climate?.seatHeatLevel)
        vc.applyOptimisticActionOverlay("seat_ventilation", mapOf("level" to 3))
        assertEquals(false, vc.uiState.value.snapshot?.gricVehicleStatus?.climate?.seatHeatActive)
        assertEquals(true, vc.uiState.value.snapshot?.gricVehicleStatus?.climate?.seatVentActive)
        assertEquals("3", vc.uiState.value.snapshot?.gricVehicleStatus?.climate?.seatVentLevel)
    }

    @Test
    fun remoteControlScreenUsesMistStudio21VectorStagesAndDropsIndirectToggles() {
        val rcFile = File("src/main/java/io/github/lkyauto/lynkco/ui/RemoteControlScreen.kt")
            .takeIf { it.exists() }
            ?: File("android/app/src/main/java/io/github/lkyauto/lynkco/ui/RemoteControlScreen.kt")
        assertTrue(rcFile.exists())
        val rcSrc = rcFile.readText(Charsets.UTF_8)
        assertTrue(rcSrc.contains("MistHairlineSwitch"))
        assertTrue(rcSrc.contains("RemoteCabinVectorStage"))
        assertTrue(rcSrc.contains("RemoteBatteryVectorStage"))
        assertTrue(rcSrc.contains("ValleyTimelineRuler"))
        assertTrue(rcSrc.contains("ControlConfirmationDialog("))
        val confirmSrc = File(rcFile.parentFile, "ControlConfirmationDialog.kt").readText()
        assertTrue(confirmSrc.contains("BiometricRingVectorIcon"))
        assertTrue(confirmSrc.contains("safeDrawingPadding()"))
        assertTrue(confirmSrc.contains("imePadding()"))
        assertFalse(rcSrc.contains("开关项: 开启"))
        assertFalse(rcSrc.contains("座椅: 主驾"))
    }

    @Test
    fun gricApiClientValleyChargeAndBookingV2WithV1Fallback() = runTest {
        val stateStore = ProtocolStateStore(File(tempFolder.root, "state.json"), fakeCipher)
        val jwt = buildFakeJwt(1_900_000_000L)
        stateStore.save(ProtocolRuntimeState(gricJwt = jwt, gricJwtExpireAtSec = 1_900_000_000L))

        val bookingCalls = mutableListOf<String>()
        var failV2 = false
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    GricApiClient.EP_GRIC_VALLEY_CHARGE ->
                        MockResponse().setResponseCode(200).setBody(
                            """{"code":"success","data":{"province":"浙江省","city":"杭州市","adcode":"330100","month":"12","optimalTime":"22:00-08:00"}}"""
                        )
                    GricApiClient.EP_GRIC_CHARGE_SET_BOOKING_V2 -> {
                        bookingCalls.add("v2:${request.body.readUtf8()}")
                        if (failV2) {
                            MockResponse().setResponseCode(200).setBody("""{"code":"500","message":"unsupported"}""")
                        } else {
                            MockResponse().setResponseCode(200).setBody("""{"code":"success","data":{"sessionId":"BK2"}}""")
                        }
                    }
                    GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1 -> {
                        bookingCalls.add("v1:${request.body.readUtf8()}")
                        MockResponse().setResponseCode(200).setBody("""{"code":"success","data":{"sessionId":"BK1"}}""")
                    }
                    else -> MockResponse().setResponseCode(200).setBody("""{"code":"success","data":{}}""")
                }
            }
        }
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val client = GricApiClient(
                httpClient = OkHttpClient(),
                sessionProvider = object : LynkCoSessionProvider {
                    override suspend fun fetchGricAccessCode(lynkcoAppsecret: String) = "CODE"
                    override fun currentDeviceId() = "dev123"
                },
                stateStore = stateStore,
                baseUrl = baseUrl,
                apiBaseUrl = baseUrl,
                retries = 0,
                clock = Clock.fixed(Instant.ofEpochSecond(1_797_339_909L), ZoneOffset.UTC),
                useFixedBaseUrl = true
            )
            val veh = GricVehicleSummary(vin = "L6T79999X9P000001")

            val valley = client.queryValleyCharge(
                gricSecret = "SyntheticGricSecret12345",
                vehicle = veh,
                latitude = 30.25,
                longitude = 120.15,
                month = 12,
                coordType = 1
            )
            assertTrue(valley.ok)
            assertEquals("22:00", valley.startTime)
            assertEquals("08:00", valley.endTime)

            val bkV2 = client.setBookingCharge(
                gricSecret = "SyntheticGricSecret12345",
                vehicle = veh,
                config = BookingChargeConfig(enabled = true, startTime = "22:00", endTime = "08:00")
            )
            assertTrue(bkV2.ok)
            assertEquals("v2", bkV2.protocolVersion)
            assertTrue(bookingCalls.last().contains("ZAZ"))

            failV2 = true
            val bkV1 = client.setBookingCharge(
                gricSecret = "SyntheticGricSecret12345",
                vehicle = veh,
                config = BookingChargeConfig(enabled = true, startTime = "23:00", endTime = "07:00", repeat = true)
            )
            assertTrue(bkV1.ok)
            assertEquals("v1", bkV1.protocolVersion)
            assertTrue(bookingCalls.last().startsWith("v1:"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun dailyAlarmDynamicWindowsAreStrictlyTokenOnlyAndBounded() {
        val tokenCfg = AppConfig(
            executionMode = ExecutionMode.PROTOCOL_API,
            connectionMode = ConnectionMode.STANDALONE_LOCAL,
            scheduleWindowMode = ScheduleWindowMode.EARLY_MORNING
        )
        val shizukuCfg = tokenCfg.copy(executionMode = ExecutionMode.SHIZUKU_UI)
        val cloudCfg = tokenCfg.copy(connectionMode = ConnectionMode.CLOUD_LINKED)

        assertTrue(DailyAlarmScheduler.isDynamicScheduleEffective(tokenCfg))
        assertFalse(DailyAlarmScheduler.isDynamicScheduleEffective(shizukuCfg))
        assertFalse(DailyAlarmScheduler.isDynamicScheduleEffective(cloudCfg))

        val rng = Random(42L)
        for (mode in listOf(ScheduleWindowMode.EARLY_MORNING, ScheduleWindowMode.MORNING, ScheduleWindowMode.NOON)) {
            repeat(50) {
                val m = DailyAlarmScheduler.pickRandomMinuteInWindow(mode, rng)
                assertTrue("$mode minute $m out of range", m in mode.startMinute..mode.endMinute)
            }
        }
        assertEquals(7 to 15, DailyAlarmScheduler.resolveEffectiveHourMinute(tokenCfg.copy(nextDynamicTriggerMinuteOfDay = 435)))
        assertEquals(6 to 30, DailyAlarmScheduler.resolveEffectiveHourMinute(shizukuCfg.copy(scheduleHour = 6, scheduleMinute = 30, nextDynamicTriggerMinuteOfDay = 499)))
    }

    @Test
    fun backwardCompatAndNoInteractiveDoorOverridesInCarStage() {
        val oldAppCfg = json.decodeFromString<AppConfig>("""{"scheduleHour":7,"scheduleMinute":15}""")
        assertEquals(ScheduleWindowMode.FIXED, oldAppCfg.scheduleWindowMode)
        assertNull(oldAppCfg.nextDynamicTriggerMinuteOfDay)

        val oldChg = json.decodeFromString<VehicleChargingStatus>("""{"isCharging":true}""")
        assertEquals("", oldChg.chargePhaseCode)
        assertNull(oldChg.isPluggedIn)
        assertNull(oldChg.targetSoc)

        val oldPos = json.decodeFromString<VehiclePositionStatus>("""{"located":true}""")
        assertNull(oldPos.marsCoordinates)

        val stageFile = File("src/main/java/io/github/lkyauto/lynkco/ui/LynkVectorCarStage.kt")
            .takeIf { it.exists() }
            ?: File("android/app/src/main/java/io/github/lkyauto/lynkco/ui/LynkVectorCarStage.kt")
        assertTrue(stageFile.exists())
        val stageSource = stageFile.readText(Charsets.UTF_8)
        assertFalse(stageSource.contains("doorOverrides"))
        assertFalse(stageSource.contains("handleDoorTap"))
    }

    @Test
    fun customCarCoverAlwaysImportsLocalJpegAndUsesImageDecoder() {
        val sampleUri = "file:///data/user/0/io.github.lkyauto.lynkco/files/custom_car_cover_123.jpg"
        val encoded = json.encodeToString(AppConfig.serializer(), AppConfig(customCarCoverUri = sampleUri))
        val decoded = json.decodeFromString<AppConfig>(encoded)
        assertEquals(sampleUri, decoded.customCarCoverUri)

        val mainActFile = File("src/main/java/io/github/lkyauto/lynkco/ui/MainActivity.kt")
            .takeIf { it.exists() }
            ?: File("android/app/src/main/java/io/github/lkyauto/lynkco/ui/MainActivity.kt")
        val mainActSrc = mainActFile.readText(Charsets.UTF_8)
        assertTrue(mainActSrc.contains("custom_car_cover_"))
        assertTrue(mainActSrc.contains(".jpg"))
        assertTrue(mainActSrc.contains("ImageDecoder.decodeBitmap"))
        assertFalse(mainActSrc.contains("takePersistableUriPermission"))

        val stageFile = File("src/main/java/io/github/lkyauto/lynkco/ui/LynkVectorCarStage.kt")
            .takeIf { it.exists() }
            ?: File("android/app/src/main/java/io/github/lkyauto/lynkco/ui/LynkVectorCarStage.kt")
        assertTrue(stageFile.readText(Charsets.UTF_8).contains("ImageDecoder.decodeBitmap"))
    }

    @Test
    fun overheadTirePressureLocksScrollAndAllowsFullScreenSwipeUp() {
        val stageFile = File("src/main/java/io/github/lkyauto/lynkco/ui/LynkVectorCarStage.kt")
            .takeIf { it.exists() }
            ?: File("android/app/src/main/java/io/github/lkyauto/lynkco/ui/LynkVectorCarStage.kt")
        val stageSrc = stageFile.readText(Charsets.UTF_8)
        assertTrue(stageSrc.contains("class LynkCarStageDragState"))
        assertTrue(stageSrc.contains("fun rememberLynkCarStageDragState"))

        val homeFile = File("src/main/java/io/github/lkyauto/lynkco/ui/CarHomeScreen.kt")
            .takeIf { it.exists() }
            ?: File("android/app/src/main/java/io/github/lkyauto/lynkco/ui/CarHomeScreen.kt")
        val homeSrc = homeFile.readText(Charsets.UTF_8)
        assertTrue(homeSrc.contains("verticalScroll(scrollState, enabled = belowControlsInteractive)"))
        assertTrue(homeSrc.contains("scrollState.scrollTo(0)"))
        assertTrue(homeSrc.contains("stageDragState = stageDragState"))
        assertTrue(homeSrc.contains("overheadFullScreenDragEnabled"))
        assertTrue(homeSrc.contains(".pointerInput(belowControlsInteractive)"))
        assertFalse(homeSrc.contains(".pointerInput(Unit)"))
    }

    private fun buildFakeJwt(expSec: Long): String {
        val header = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"sub":"u","exp":$expSec}""".toByteArray())
        return "$header.$payload.sig"
    }
}
