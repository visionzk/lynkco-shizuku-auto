package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.EncryptedConfigStore
import io.github.lkyauto.lynkco.state.LynkCoClock
import io.github.lkyauto.lynkco.state.REMOTE_CONTROL_DISCLAIMER_VERSION
import io.github.lkyauto.lynkco.state.SecretCipher
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.contentOrNull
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class GricVehicleAndControlTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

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

    private lateinit var configStore: EncryptedConfigStore
    private lateinit var stateStore: ProtocolStateStore
    private lateinit var cacheStore: VehicleCacheStore

    @Before
    fun setUp() {
        SecretMasker.clear()
        configStore = EncryptedConfigStore(File(tempFolder.root, "config.json"), fakeCipher)
        stateStore = ProtocolStateStore(File(tempFolder.root, "protocol_state.json"), fakeCipher)
        cacheStore = VehicleCacheStore(File(tempFolder.root, "vehicle_cache.json"), fakeCipher)
    }

    @After
    fun tearDown() {
        SecretMasker.clear()
    }

    @Test
    fun resolveSafeTspHostEnforcesStrictSsrfAllowlist() {
        assertEquals("https://gric-hf-api.geely.com", GricCrypto.resolveSafeTspHost("gric-hf-api.geely.com"))
        assertEquals("https://gric-g-api.geely.com", GricCrypto.resolveSafeTspHost("https://GRIC-G-API.GEELY.COM:443/"))
        assertEquals("https://tsp.lynkco.com", GricCrypto.resolveSafeTspHost("https://tsp.lynkco.com"))
        assertEquals("https://tsp.lynkco.com.cn", GricCrypto.resolveSafeTspHost("https://tsp.lynkco.com.cn"))

        val blockedInputs = listOf(
            "",
            "   ",
            "http://gric-hf-api.geely.com",
            "https://geely.com",
            "https://evil-geely.com",
            "https://gric.geely.com.evil.com",
            "https://user:pass@gric-hf-api.geely.com",
            "https://gric-hf-api.geely.com:8443",
            "https://gric-hf-api.geely.com/evil",
            "https://gric-hf-api.geely.com?a=1",
            "https://gric-hf-api.geely.com#frag",
            "https://127.0.0.1",
            "https://169.254.169.254",
            "https://[::1]",
            "https://gric-hf-api.geely.com\nX-Inject: 1"
        )
        for (bad in blockedInputs) {
            assertEquals("Expected fallback for: $bad", GricCrypto.GRIC_BASE_URL, GricCrypto.resolveSafeTspHost(bad))
        }
    }

    @Test
    fun gricCryptoGoldenVectorsMatchPythonByteForByte() {
        assertEquals("230c7ef7f3304e0b1bfa4eb0290c349c", GricCrypto.buildGricDeviceId("short_dev"))
        assertEquals("0".repeat(32), GricCrypto.buildGricDeviceId(""))
        assertEquals("device_long_12345678", GricCrypto.buildGricDeviceId("device_long_12345678"))

        val vinEnc = GricCrypto.encryptVehicleIdentifier("L6T79999X9P000001")
        assertEquals("qmRJXu7YLGuAdRQGQCOg9ZJiVWr5Eo2y5RuVI89GEhs=", vinEnc)

        val headers = GricCrypto.buildGricCommonHeaders(
            authorization = "Bearer TEST_JWT_123",
            deviceId = "short_dev",
            vehicleIdentifier = vinEnc,
            vehicleSeries = "RENZMTEtQTI=",
            tsMs = 1797339909000L,
            nonce = "11111111-2222-4333-8444-555555555555"
        )
        val sigGet = GricCrypto.buildGricSignature(
            secret = "SyntheticGricSecretKey32Chars001",
            method = "GET",
            path = "/ms-vehicle-status/api/v2.0/vehicle/status/latest",
            query = "z=1&a=hello",
            headers = headers
        )
        assertEquals("dYu+ZKnT3HAbGwrIw+iIEvc0IvzxtHJ225XxUMqyPz8=", sigGet)

        val sigPost = GricCrypto.buildGricSignature(
            secret = "SyntheticGricSecretKey32Chars001",
            method = "POST",
            path = "/ms-remote-control/api/v1.0/remoteControl/control",
            body = """{"command":"start","serviceId":"RDL"}""",
            headers = headers
        )
        assertEquals("LgRPdyrerJbgc8HsaIFgrQaQE8blz20QW6EzhXcf4Z4=", sigPost)

        val fakeJwt = buildFakeJwt(expSec = 1_800_000_000L)
        assertEquals(1_800_000_000L, GricCrypto.parseJwtExpireAtSec("Bearer $fakeJwt"))
        assertEquals(0L, GricCrypto.parseJwtExpireAtSec("invalid.jwt"))
    }

    @Test
    fun normalizeGricLatLngHandlesDecimalAndMilliarcseconds() {
        assertEquals(30.123456 to 120.654321, GricCrypto.normalizeGricLatLng(30.123456, 120.654321))
        assertEquals(null to null, GricCrypto.normalizeGricLatLng(0.0, 0.0))
        // 30.25 * 3600000 = 108900000; 120.15 * 3600000 = 432540000
        assertEquals(30.25 to 120.15, GricCrypto.normalizeGricLatLng(108_900_000.0, 432_540_000.0))
        assertEquals(null to null, GricCrypto.normalizeGricLatLng(999_999_999.0, 999_999_999.0))
    }

    @Test
    fun statusParserSupportsBothNestedAndFlatSchemasPlusFridgeAndSentinelHelpers() {
        val nestedPayload = json.parseToJsonElement(
            """
            {
              "code": "success",
              "data": {
                "vehicleStatus": {
                  "updateTime": "1797339909000",
                  "basicVehicleStatus": {
                    "combinedDistanceToEmpty": "620",
                    "distanceToEmptyOnFuelOnly": "490",
                    "engineStatus": "0"
                  },
                  "additionalVehicleStatus": {
                    "electricVehicleStatus": {
                      "chargeLevel": "78",
                      "distanceToEmptyOnBatteryOnly": "130",
                      "chargerState": "1",
                      "chargePower": "7.2",
                      "timeToFullyCharged": "95"
                    },
                    "drivingSafetyStatus": {
                      "centralLockingStatus": "1",
                      "doorOpenStatusDriver": "0",
                      "doorOpenStatusPassenger": "1",
                      "trunkOpenStatus": "0",
                      "trunkLockStatus": "1"
                    },
                    "climateStatus": {
                      "interiorTemp": "23.5",
                      "exteriorTemp": "12.0",
                      "airBlowerActive": true,
                      "pm25": "18",
                      "winStatusDriver": "1"
                    },
                    "maintenanceStatus": {
                      "odometer": "12345.6",
                      "voltage": "12.6",
                      "tyreStatusDriver": "245",
                      "tyreTempDriver": "28",
                      "tyreStatusPassenger": "2.40",
                      "highBeam": "0",
                      "lowBeam": "1"
                    }
                  },
                  "position": {
                    "latitude": 108900000,
                    "longitude": 432540000,
                    "altitude": "32.5"
                  }
                }
              }
            }
            """.trimIndent()
        ).jsonObject

        val nested = GricStatusParser.parseGricVehicleStatus(nestedPayload)
        assertEquals(78.0, nested.energy.socPct!!, 0.01)
        assertEquals(130.0, nested.energy.evRangeKm!!, 0.01)
        assertEquals(620.0, nested.energy.totalRangeKm!!, 0.01)
        assertEquals(12345.6, nested.energy.odometerKm!!, 0.01)
        assertEquals(12.6, nested.energy.battery12v!!, 0.01)
        assertEquals(true, nested.charging.isCharging)
        assertEquals(7.2, nested.charging.powerKw!!, 0.01)
        assertEquals(95, nested.charging.timeToFullMin)
        assertEquals(true, nested.security.centralLocked)
        assertEquals(false, nested.security.engineRunning)
        assertEquals(1, nested.security.doorsOpenCount)
        assertEquals(1, nested.security.windowsOpenCount)
        assertEquals(2.45, nested.tires.fl.pressureBar!!, 0.01)
        assertEquals(245.0, nested.tires.fl.pressureKpa!!, 0.1)
        assertEquals(2.40, nested.tires.fr.pressureBar!!, 0.01)
        assertNull(nested.tires.fr.pressureKpa)
        assertEquals(23.5, nested.climate.interiorTempC!!, 0.01)
        assertEquals(true, nested.climate.acOn)
        assertEquals(false, nested.maintenance.highBeam)
        assertEquals(true, nested.maintenance.lowBeam)
        assertTrue(nested.position.located)
        assertEquals(30.25, nested.position.latitude!!, 0.0001)
        assertEquals(120.15, nested.position.longitude!!, 0.0001)

        // Flat tspPlatform=3 schema
        val flatPayload = json.parseToJsonElement(
            """
            {
              "vehicleStatus": {
                "electricVehicleStatus": { "chargeLevel": "85", "distanceToEmptyOnBatteryOnly": "410" },
                "bigdataVehicleStatus": { "soh": "98.5", "batteryTemperature": "25" },
                "runningStatus": { "fuelLevelPct": "40", "engineEnableRunning": false },
                "pollutionStatus": { "pm25": "11", "relHumSts": "46" },
                "drivingSafetyStatus": { "centralLockingStatus": "0" },
                "climateStatus": { "interiorTemp": "21.0" },
                "additionalMaintenanceStatus": { "odometer": "5000", "tyreStatusDriver": "250" }
              }
            }
            """.trimIndent()
        ).jsonObject

        val flat = GricStatusParser.parseGricVehicleStatus(flatPayload)
        assertEquals(85.0, flat.energy.socPct!!, 0.01)
        assertEquals(98.5, flat.energy.sohPct!!, 0.01)
        assertEquals(40.0, flat.energy.fuelLevelPct!!, 0.01)
        assertEquals(false, flat.security.centralLocked)
        assertEquals(11.0, flat.climate.pm25!!, 0.01)
        assertEquals(46.0, flat.climate.interiorHumidityPct!!, 0.01)
        assertEquals(2.50, flat.tires.fl.pressureBar!!, 0.01)

        // isEmptyFridgeSkeleton
        val emptySkeleton = json.parseToJsonElement(
            """{"activeStatus":"","bookingActive":null,"fridgeModel":{"setting":[{"duration":"","mode":null,"temp":"","timerDataList":[]}]}}"""
        )
        assertTrue(GricStatusParser.isEmptyFridgeSkeleton(emptySkeleton))
        val activeFridge = json.parseToJsonElement(
            """{"activeStatus":"1","bookingActive":null,"fridgeModel":{"setting":[{"duration":"30","mode":"cool","temp":"4"}]}}"""
        )
        assertFalse(GricStatusParser.isEmptyFridgeSkeleton(activeFridge))

        // extractSentinelMediaItems https-only validation
        val alarmEvents = json.parseToJsonElement(
            """{"events":[{"fileName":"alert1","alarmImageUrl":"http://insecure.example.com/1.jpg","alarmVideoUrl":"https://cdn.geely.com/v1.mp4"},{"fileName":"bad","alarmVideoUrl":"javascript:alert(1)"}]}"""
        )
        val media = GricStatusParser.extractSentinelMediaItems(alarmEvents = alarmEvents)
        assertEquals(2, media.size)
        assertEquals("", media[0].imgUrl) // http rejected
        assertEquals("https://cdn.geely.com/v1.mp4", media[0].videoUrl)
        assertEquals("", media[1].videoUrl) // javascript rejected
    }

    @Test
    fun gricApiClientCachesJwtReauthsOn401FetchesExtensionsTripsTrackpointsAndTravelPlan() = runTest {
        val server = MockWebServer()
        val accessCodeCalls = AtomicInteger(0)
        val getTokenCalls = AtomicInteger(0)
        val statusCallCount = AtomicInteger(0)
        val travelPlanEndpoints = mutableListOf<String>()
        val jwt1 = buildFakeJwt(expSec = 1_900_000_000L)
        val jwt2 = buildFakeJwt(expSec = 1_900_500_000L)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    GricApiClient.EP_GRIC_GET_TOKEN -> {
                        val idx = getTokenCalls.incrementAndGet()
                        val tok = if (idx == 1) jwt1 else jwt2
                        okJson("""{"code":"success","data":{"token":"$tok"}}""")
                    }
                    GricApiClient.EP_GRIC_FAVORITE_VEHICLES -> {
                        okJson("""{"code":"success","data":[{"vin":"L6T79999X9P000001","plateNo":"浙A12345","modelName":"领克07 EM-P","seriesCode":"DCY11","tspPlatform":"2","defaultCarFlag":true}]}""")
                    }
                    GricApiClient.EP_GRIC_VEHICLE_DETAIL -> {
                        okJson("""{"code":"success","data":{"modelName":"领克07 EM-P","colorName":"曜石黑"}}""")
                    }
                    GricApiClient.EP_GRIC_VEHICLE_STATUS_LATEST -> {
                        val c = statusCallCount.incrementAndGet()
                        if (c == 1) {
                            MockResponse().setResponseCode(401).setBody("""{"code":"401","message":"unauthorized"}""")
                        } else {
                            okJson("""{"code":"success","data":{"vehicleStatus":{"basicVehicleStatus":{"combinedDistanceToEmpty":"800"},"additionalVehicleStatus":{"electricVehicleStatus":{"chargeLevel":"90"}}}}}""")
                        }
                    }
                    GricApiClient.EP_GRIC_MESSAGE_COUNT_V2 -> MockResponse().setResponseCode(500).setBody("""{"code":"500","message":"err"}""")
                    GricApiClient.EP_GRIC_MESSAGE_COUNT -> okJson("""{"code":"success","data":{"unreadTotal":3}}""")
                    GricApiClient.EP_GRIC_FLOW_QUERY -> okJson("""{"code":"500","message":"not supported"}""")
                    GricApiClient.EP_GRIC_FLOW_QUERY_FALLBACK -> okJson("""{"code":"success","data":{"remainMb":2048}}""")
                    GricApiClient.EP_GRIC_POWER_MODE -> {
                        if (request.method == "GET") {
                            MockResponse().setResponseCode(405).setBody("Method Not Allowed")
                        } else {
                            okJson("""{"code":"success","data":{"powerMode":"OFF"}}""")
                        }
                    }
                    GricApiClient.EP_GRIC_TRIP_LIST -> {
                        okJson("""{"code":"success","data":{"total":1,"list":[{"tripId":"T100","reportTime":"1797339909000","traveledDistance":12.5,"avgSpeed":45.2,"startLatitude":108900000,"startLongitude":432540000}]}}""")
                    }
                    GricApiClient.EP_GRIC_TRACKPOINT_LIST -> {
                        okJson("""{"code":"success","data":{"trackpoints":[{"latitude":108900000,"longitude":432540000,"speed":50,"altitude":20}]}}""")
                    }
                    GricApiClient.EP_GRIC_CHARGE_RECORD_QUERY -> {
                        okJson("""{"code":"success","data":{"total":1,"records":[{"recordId":"C1","chargePower":28.5,"startSoc":20,"endSoc":80}]}}""")
                    }
                    GricApiClient.EP_GRIC_CHARGE_SET_TRAVEL_PLAN_V1 -> {
                        travelPlanEndpoints.add(path)
                        okJson("""{"code":"500","message":"v1 unsupported"}""")
                    }
                    GricApiClient.EP_GRIC_CHARGE_SET_TRAVEL_PLAN_V2 -> {
                        travelPlanEndpoints.add(path)
                        okJson("""{"code":"success","data":{}}""")
                    }
                    else -> okJson("""{"code":"success","data":{}}""")
                }
            }
        }
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val fixedClock = Clock.fixed(Instant.ofEpochSecond(1_797_339_909L), ZoneOffset.UTC)
            val sessionProvider = object : LynkCoSessionProvider {
                override suspend fun fetchGricAccessCode(lynkcoAppsecret: String): String {
                    accessCodeCalls.incrementAndGet()
                    return "AUTH_CODE_XYZ"
                }

                override fun currentDeviceId(): String = "dev-test-123"
            }
            val client = GricApiClient(
                httpClient = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).build(),
                sessionProvider = sessionProvider,
                stateStore = stateStore,
                baseUrl = baseUrl,
                apiBaseUrl = baseUrl,
                retries = 0,
                clock = fixedClock,
                useFixedBaseUrl = true
            )

            // 1. Fetch core + 40+ extensions (triggers JWT exchange + 401 re-exchange once on status/latest + 405 GET->POST + fallbacks)
            val snap = client.fetchCoreAndExtended(gricSecret = "SyntheticGricSecret12345")
            assertTrue(snap.ok)
            assertEquals("ok", snap.status)
            assertEquals(2, accessCodeCalls.get())
            assertEquals(2, getTokenCalls.get())
            assertEquals(jwt2, stateStore.load().gricJwt)
            assertEquals(90.0, snap.vehicleStatus?.energy?.socPct!!, 0.01)
            assertEquals(3, snap.unreadCarMessages)
            assertTrue(snap.endpointStatuses["gric_power_mode"]?.ok == true)
            assertTrue(snap.endpointStatuses["gric_flow"]?.ok == true)
            assertTrue(snap.endpointStatuses["gric_dkbs_key_list"]?.ok == true)
            assertTrue(snap.endpointStatuses["gric_rankings"] == null) // stored in extendedGric["rankings"]
            assertTrue(snap.extendedGric.containsKey("rankings"))
            assertTrue(snap.extendedGric.containsKey("sentinel"))
            assertTrue(snap.extendedGric.containsKey("cabin"))

            // 2. Cached JWT reused on trips, trackpoints, charge records (no extra get/token calls!)
            val trips = client.fetchTripsPage(1, 20, gricSecret = "SyntheticGricSecret12345")
            assertTrue(trips.ok)
            assertEquals(1, trips.trips.size)
            assertEquals(30.25, trips.trips[0].startLatitude!!, 0.0001)
            assertEquals(120.15, trips.trips[0].startLongitude!!, 0.0001)

            val pts = client.fetchTripTrackPoints("T100", "1797339909000", gricSecret = "SyntheticGricSecret12345")
            assertTrue(pts.ok)
            assertEquals(1, pts.trackPoints.size)
            assertEquals(30.25, pts.trackPoints[0].latitude!!, 0.0001)

            val charges = client.fetchChargeRecordsPage(1, 20, gricSecret = "SyntheticGricSecret12345")
            assertTrue(charges.ok)
            assertEquals(28.5, charges.records[0].chargeEnergyKwh!!, 0.01)

            assertEquals(2, getTokenCalls.get())

            // 3. setTravelPlan v1 -> v2 fallback
            val tpRes = client.setTravelPlan(
                vehicle = snap.selectedVehicle,
                plan = DeparturePlanConfig(enabled = true, time = "08:00", days = listOf(1, 2)),
                gricSecret = "SyntheticGricSecret12345"
            )
            assertTrue(tpRes.ok)
            assertEquals(
                listOf(GricApiClient.EP_GRIC_CHARGE_SET_TRAVEL_PLAN_V1, GricApiClient.EP_GRIC_CHARGE_SET_TRAVEL_PLAN_V2),
                travelPlanEndpoints
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun remoteControlEngineCoversActionRoutingFallbackAndStrictCmdTimeoutPrecedence() = runTest {
        assertEquals(25, RemoteControlEngine.REMOTE_CONTROL_ACTIONS.size)

        // Parameter validation boundaries
        val invalidTemp = runCatching {
            RemoteControlEngine.validateParams("climate_start", mapOf("temperature" to 31.0))
        }
        assertTrue(invalidTemp.isFailure)
        val invalidSeat = runCatching {
            RemoteControlEngine.validateParams("seat_heat", mapOf("seat" to "rear"))
        }
        assertTrue(invalidSeat.isFailure)

        // Candidate structure: NO top-level operationScheduling; tspPlatform=3 & tboxPlatform=0
        val v3Candidates = RemoteControlEngine.buildCandidates(
            action = "climate_start",
            normalizedParams = mapOf("temperature" to 22.5, "durationMin" to 15),
            tspPlatform = "3",
            tboxPlatform = "0"
        )
        assertEquals("ZAF", v3Candidates[0].serviceId)
        assertEquals("S0", v3Candidates[0].body["command"]?.jsonPrimitive?.contentOrNull)
        assertEquals("RCE_2", v3Candidates[1].serviceId)
        assertFalse(v3Candidates[1].body.containsKey("operationScheduling"))
        assertTrue(v3Candidates[1].body["setting"]!!.jsonObject.containsKey("operationScheduling"))

        val chargeCandidates = RemoteControlEngine.buildCandidates("charge_start", emptyMap())
        assertEquals(GricApiClient.EP_GRIC_CHARGE_CONTROL, chargeCandidates[0].endpoint)
        assertEquals("RCS", chargeCandidates[0].serviceId)
        val chargeStopCandidates = RemoteControlEngine.buildCandidates("charge_stop", emptyMap())
        assertEquals(GricApiClient.EP_GRIC_CHARGE_CONTROL, chargeStopCandidates[0].endpoint)
        assertEquals("stop", chargeStopCandidates[0].body["command"]?.jsonPrimitive?.contentOrNull)

        // MockWebServer: test 1000N001 sync-only fallback + CMD_TIMEOUT precedence over serviceProcessingFinished
        val server = MockWebServer()
        val dispatchedServiceIds = mutableListOf<String>()
        val dispatchedBodies = mutableListOf<String>()
        val queryCount = AtomicInteger(0)
        val jwt = buildFakeJwt(expSec = 1_900_000_000L)
        stateStore.save(ProtocolRuntimeState(gricJwt = jwt, gricJwtExpireAtSec = 1_900_000_000L))

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    GricApiClient.EP_GRIC_REMOTE_CONTROL -> {
                        val bodyStr = request.body.readUtf8()
                        dispatchedBodies.add(bodyStr)
                        val obj = json.parseToJsonElement(bodyStr).jsonObject
                        val sid = obj["serviceId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        dispatchedServiceIds.add(sid)
                        if (sid == "RCE") {
                            okJson("""{"code":"1000N001","message":"内部错误"}""")
                        } else {
                            okJson("""{"code":"success","data":{"sessionId":"SESS_999"}}""")
                        }
                    }
                    GricApiClient.EP_GRIC_REMOTE_CONTROL_QUERY -> {
                        val q = queryCount.incrementAndGet()
                        if (q == 1) {
                            okJson("""{"code":"success","data":{"serviceStatus":"serviceProcessingStarted"}}""")
                        } else {
                            okJson("""{"code":"success","data":{"serviceStatus":"serviceProcessingFinished","serviceResult":"CMD_TIMEOUT","message":"车辆唤醒超时"}}""")
                        }
                    }
                    GricApiClient.EP_GRIC_CHARGE_CONTROL -> {
                        okJson("""{"code":"success","data":{"sessionId":"CHG_1"}}""")
                    }
                    else -> okJson("""{"code":"success","data":{}}""")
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
            val sleepCalls = mutableListOf<Long>()
            val engine = RemoteControlEngine(
                gricApiClient = client,
                clock = Clock.fixed(Instant.ofEpochSecond(1_797_339_909L), ZoneOffset.UTC),
                sleepFn = { ms -> sleepCalls.add(ms) }
            )
            val vehicle = GricVehicleSummary(vin = "L6T79999X9P000001", tspPlatform = "2")

            val res = engine.execute(
                gricSecret = "SyntheticGricSecret12345",
                action = "climate_start",
                params = mapOf("temperature" to 23.0, "durationMin" to 15),
                pinCode = "246810",
                vehicle = vehicle,
                pollResult = true,
                pollAttempts = 3,
                pollIntervalMs = 2_000L
            )
            assertEquals(listOf("RCE", "RCE_2"), dispatchedServiceIds)
            assertTrue(dispatchedBodies[0].contains("246810"))
            assertFalse(res.ok)
            assertEquals("timeout", res.commandStatus) // CMD_TIMEOUT must beat serviceProcessingFinished
            assertEquals(listOf(2_000L), sleepCalls)
            assertEquals(2, res.pollHistory.size)

            // Sync-rejection-only: when response contains a sessionId, do NOT fallback/re-dispatch!
            assertFalse(
                RemoteControlEngine.isSyncDispatchRejection(
                    GricApiResponse(200, json.parseToJsonElement("""{"code":"1000N001","data":{"sessionId":"S1"}}""").jsonObject)
                )
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun vehicleControllerAndRemoteControlControllerEnforceSafetyGatesPinMaskingAndDepartureInvariants() = runTest {
        val server = MockWebServer()
        val travelPlanStopCalls = AtomicInteger(0)
        val remoteControlCalls = mutableListOf<String>()
        val jwt = buildFakeJwt(expSec = 1_900_000_000L)
        stateStore.save(ProtocolRuntimeState(gricJwt = jwt, gricJwtExpireAtSec = 1_900_000_000L))
        configStore.save(
            AppConfig(
                gricSecret = "SyntheticGricSecret12345",
                remoteControlDisclaimerVersion = "",
                remoteControlEnabledByUser = false
            )
        )

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    GricApiClient.EP_GRIC_FAVORITE_VEHICLES -> {
                        okJson("""{"code":"success","data":[{"vin":"L6T79999X9P000001","plateNo":"浙A12345","tspPlatform":"2","defaultCarFlag":true}]}""")
                    }
                    GricApiClient.EP_GRIC_VEHICLE_STATUS_LATEST -> {
                        okJson("""{"code":"success","data":{"vehicleStatus":{"additionalVehicleStatus":{"electricVehicleStatus":{"chargeLevel":"72"}}}}}""")
                    }
                    GricApiClient.EP_GRIC_CHARGE_SET_TRAVEL_PLAN_V1,
                    GricApiClient.EP_GRIC_CHARGE_SET_TRAVEL_PLAN_V2 -> {
                        val body = request.body.readUtf8()
                        if (body.contains(""""command":"stop"""")) {
                            travelPlanStopCalls.incrementAndGet()
                            okJson("""{"code":"success","data":{}}""")
                        } else {
                            okJson("""{"code":"500","message":"native unavailable"}""")
                        }
                    }
                    GricApiClient.EP_GRIC_REMOTE_CONTROL -> {
                        val body = request.body.readUtf8()
                        val obj = json.parseToJsonElement(body).jsonObject
                        val sid = obj["serviceId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        remoteControlCalls.add(sid)
                        okJson("""{"code":"success","data":{"sessionId":"S_${remoteControlCalls.size}"}}""")
                    }
                    GricApiClient.EP_GRIC_REMOTE_CONTROL_QUERY -> {
                        okJson("""{"code":"success","data":{"serviceStatus":"serviceProcessingFinished","serviceResult":"CMD_SUCCESS","message":"PIN=654321 成功"}}""")
                    }
                    else -> okJson("""{"code":"success","data":{}}""")
                }
            }
        }
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            var nowMs = 1_797_339_909_000L // 2026-12-15T13:05:09Z (Asia/Shanghai: 2026-12-15 21:05:09)
            class MutableZoneClock(private val zone: java.time.ZoneId) : Clock() {
                override fun getZone() = zone
                override fun withZone(zone: java.time.ZoneId): Clock = MutableZoneClock(zone)
                override fun instant(): Instant = Instant.ofEpochMilli(nowMs)
            }
            val mutableClock = MutableZoneClock(LynkCoClock.CHINA_ZONE)
            val gricClient = GricApiClient(
                httpClient = OkHttpClient(),
                sessionProvider = object : LynkCoSessionProvider {
                    override suspend fun fetchGricAccessCode(lynkcoAppsecret: String) = "CODE"
                    override fun currentDeviceId() = "dev123"
                },
                stateStore = stateStore,
                baseUrl = baseUrl,
                apiBaseUrl = baseUrl,
                retries = 0,
                clock = mutableClock,
                useFixedBaseUrl = true
            )

            // VehicleController refresh + cache
            val vehicleController = VehicleController(
                fetchLayer1Snapshot = {
                    VehicleSnapshot(ok = true, checkedAtIso = "2026-12-15T21:05:09+08:00")
                },
                gricApiClient = gricClient,
                configStore = configStore,
                stateStore = stateStore,
                vehicleCacheStore = cacheStore,
                clock = mutableClock
            )
            val snap = vehicleController.refreshSnapshot(forceRefresh = true)
            assertTrue(snap.ok)
            assertEquals(72.0, snap.gricVehicleStatus?.energy?.socPct!!, 0.01)
            assertEquals("ok", stateStore.load().lastVehicleCheckStatus)

            // RemoteControlController
            val scheduledPlans = mutableListOf<DeparturePlanConfig>()
            val sleepDelays = mutableListOf<Long>()
            val engine = RemoteControlEngine(gricClient, clock = mutableClock, sleepFn = { sleepDelays.add(it) })
            val rcController = RemoteControlController(
                gricApiClient = gricClient,
                remoteControlEngine = engine,
                configStore = configStore,
                stateStore = stateStore,
                vehicleCacheStore = cacheStore,
                onDepartureScheduleChanged = { scheduledPlans.add(it) },
                clock = mutableClock,
                sleepFn = { sleepDelays.add(it) },
                localDateZone = LynkCoClock.CHINA_ZONE
            )
            rcController.loadState()

            // Cannot accept disclaimer before 10s countdown finishes
            assertFalse(rcController.acceptDisclaimer())
            rcController.startDisclaimerCountdown(this)
            // After countdown finishes in virtual test time (runTest advances delay), accept succeeds
            testScheduler.advanceUntilIdle()
            assertEquals(0, rcController.uiState.value.disclaimerCountdownRemainingSec)
            assertTrue(rcController.acceptDisclaimer())

            // Execute manual control with PIN -> PIN must be masked & excluded from audit logs
            val manualRes = rcController.executeAction("lock_doors", pinCode = "654321")
            assertTrue(manualRes.ok)
            assertFalse(manualRes.message.contains("654321"))
            assertTrue(manualRes.message.contains("***"))
            val logs = cacheStore.load().remoteControlLogs
            assertEquals(1, logs.size)
            assertFalse(logs[0].message.contains("654321"))

            // Normal action cooldown (1s) blocks immediate second normal control
            val cooldownBlocked = rcController.executeAction("find_car_flash")
            assertFalse(cooldownBlocked.ok)
            assertTrue(cooldownBlocked.message.contains("频繁"))

            // Advance 1.5s -> normal action allowed
            nowMs += 1_500L
            assertTrue(rcController.executeAction("find_car_flash").ok)

            // Risky action (unlock_doors) has independent 3s cooldown
            assertTrue(rcController.executeAction("unlock_doors").ok)
            nowMs += 1_500L
            val riskyBlocked = rcController.executeAction("unlock_doors")
            assertFalse(riskyBlocked.ok)
            assertTrue(riskyBlocked.message.contains("频繁"))
            // Normal action is unaffected after 1.5s
            assertTrue(rcController.executeAction("lock_doors").ok)
            nowMs += 2_000L
            assertTrue(rcController.executeAction("unlock_doors").ok)
            nowMs += 4_000L

            // Departure plan: native_fallback with ONLY batteryWarm & NO local comfort action -> localFallbackActive MUST be false!
            val bwOnlySave = rcController.saveDeparturePlan(
                DeparturePlanConfig(
                    enabled = true,
                    mode = "native_fallback",
                    time = "07:30",
                    days = listOf(1, 2, 3),
                    acEnabled = false,
                    batteryWarm = true
                )
            )
            assertFalse(bwOnlySave.localFallbackActive)
            assertFalse(bwOnlySave.ok)

            // Departure plan: native_fallback with comfort actions -> localFallbackActive becomes true
            val comfortSave = rcController.saveDeparturePlan(
                DeparturePlanConfig(
                    enabled = true,
                    mode = "native_fallback",
                    time = "07:30",
                    days = listOf(1, 2, 3),
                    acEnabled = true,
                    steeringHeat = true,
                    defrost = true
                )
            )
            assertTrue(comfortSave.ok)
            assertTrue(comfortSave.localFallbackActive)
            assertTrue(scheduledPlans.last().localFallbackActive)

            // Scheduled departure run executes multi-action sequence 1.5s apart (exempt from 10s manual cooldown!)
            nowMs = ZonedDateTime.of(2026, 12, 15, 7, 15, 0, 0, LynkCoClock.CHINA_ZONE).toInstant().toEpochMilli()
            remoteControlCalls.clear()
            sleepDelays.clear()
            val depRes = rcController.runDeparturePlanActions(scheduled = true, interActionDelayMs = 1_500L)
            assertTrue(depRes.ok)
            assertEquals("ok", depRes.status)
            assertEquals(3, depRes.actionResults.size)
            assertEquals(listOf(1_500L, 1_500L), sleepDelays)
            assertEquals("2026-12-15", configStore.load().departurePlan.lastLocalRunDate)

            // Same-day second scheduled run is idempotent-skipped!
            val dupRes = rcController.runDeparturePlanActions(scheduled = true)
            assertEquals("skipped", dupRes.status)

            // Changing departure time clears lastLocalRunDate
            rcController.saveDeparturePlan(configStore.load().departurePlan.copy(time = "08:15"))
            assertEquals("", configStore.load().departurePlan.lastLocalRunDate)

            // Disabling plan invokes setTravelPlan(enabled=false)
            val disableRes = rcController.saveDeparturePlan(configStore.load().departurePlan.copy(enabled = false))
            assertTrue(disableRes.ok)
            assertFalse(disableRes.localFallbackActive)
            assertTrue(travelPlanStopCalls.get() >= 1)

            // Safety gate: loggedOut blocks scheduled run
            stateStore.update { it.copy(loggedOut = true) }
            configStore.update {
                it.copy(
                    departurePlan = it.departurePlan.copy(
                        enabled = true,
                        localFallbackActive = true,
                        lastLocalRunDate = ""
                    )
                )
            }
            val blockedLoggedOut = rcController.runDeparturePlanActions(scheduled = true)
            assertEquals("skipped", blockedLoggedOut.status)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun departurePlanUsesLocalTimezoneAcrossDstSpringForwardInsteadOfCst() = runTest {
        // 2026-03-08 02:00 is DST spring-forward in America/Los_Angeles (PST -08:00 -> PDT -07:00).
        // Saturday 2026-03-07 08:30 PST = 2026-03-07T16:30Z -> 2026-03-08 00:30 in Asia/Shanghai.
        // Sunday 2026-03-08 08:30 PDT   = 2026-03-08T15:30Z -> 2026-03-08 23:30 in Asia/Shanghai.
        // Both instants fall on 2026-03-08 in Asia/Shanghai, so using CST would wrongly skip Sunday!
        val laZone = ZoneId.of("America/Los_Angeles")
        val satMorning = ZonedDateTime.of(2026, 3, 7, 8, 30, 0, 0, laZone).toInstant()
        val sunMorning = ZonedDateTime.of(2026, 3, 8, 8, 30, 0, 0, laZone).toInstant()

        var currentInstant = satMorning
        class MutableTestClock(private val zone: ZoneId) : Clock() {
            override fun getZone() = zone
            override fun withZone(zone: ZoneId): Clock = MutableTestClock(zone)
            override fun instant(): Instant = currentInstant
        }
        val testClock = MutableTestClock(laZone)

        val server = MockWebServer()
        val controlCount = AtomicInteger(0)
        val jwt = buildFakeJwt(expSec = 1_900_000_000L)
        stateStore.save(ProtocolRuntimeState(gricJwt = jwt, gricJwtExpireAtSec = 1_900_000_000L))
        cacheStore.saveSnapshot(
            VehicleSnapshot(
                ok = true,
                gricVehicleDetail = GricVehicleSummary(vin = "L6T79999X9P000001", tspPlatform = "2")
            )
        )
        configStore.save(
            AppConfig(
                gricSecret = "SyntheticGricSecret12345",
                remoteControlDisclaimerVersion = REMOTE_CONTROL_DISCLAIMER_VERSION,
                remoteControlEnabledByUser = true,
                departurePlan = DeparturePlanConfig(
                    enabled = true,
                    mode = "cloud_only",
                    time = "08:45", // 15 minutes of preconditioning starts at 08:30
                    days = listOf(6, 7),
                    acEnabled = true,
                    localFallbackActive = true
                )
            )
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.requestUrl?.encodedPath) {
                    GricApiClient.EP_GRIC_REMOTE_CONTROL -> {
                        controlCount.incrementAndGet()
                        okJson("""{"code":"success","data":{"sessionId":"S_DST_${controlCount.get()}"}}""")
                    }
                    else -> okJson("""{"code":"success","data":{}}""")
                }
            }
        }
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val gricClient = GricApiClient(
                httpClient = OkHttpClient(),
                sessionProvider = object : LynkCoSessionProvider {
                    override suspend fun fetchGricAccessCode(lynkcoAppsecret: String) = "CODE"
                    override fun currentDeviceId() = "dev123"
                },
                stateStore = stateStore,
                baseUrl = baseUrl,
                apiBaseUrl = baseUrl,
                retries = 0,
                clock = testClock,
                useFixedBaseUrl = true
            )
            val engine = RemoteControlEngine(gricClient, clock = testClock, sleepFn = {})
            val rcController = RemoteControlController(
                gricApiClient = gricClient,
                remoteControlEngine = engine,
                configStore = configStore,
                stateStore = stateStore,
                vehicleCacheStore = cacheStore,
                clock = testClock,
                sleepFn = {},
                localDateZone = laZone
            )

            // Saturday 08:30 PST -> runs and records 2026-03-07
            val satRes = rcController.runDeparturePlanActions(scheduled = true)
            assertTrue(satRes.ok)
            assertEquals("ok", satRes.status)
            assertEquals("2026-03-07", configStore.load().departurePlan.lastLocalRunDate)
            assertEquals(1, controlCount.get())

            // Sunday 08:30 PDT (still 2026-03-08 in Asia/Shanghai!) -> must NOT be skipped
            currentInstant = sunMorning
            val sunRes = rcController.runDeparturePlanActions(scheduled = true)
            assertTrue("Sunday departure after DST spring-forward should not be skipped: ${sunRes.summary}", sunRes.ok)
            assertEquals("ok", sunRes.status)
            assertEquals("2026-03-08", configStore.load().departurePlan.lastLocalRunDate)
            assertEquals(2, controlCount.get())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun gricExtendedEndpointsReturningNullDoNotThrowConcurrentHashMapNpe() = runTest {
        val server = MockWebServer()
        val jwt = buildFakeJwt(expSec = 1_900_000_000L)
        stateStore.save(ProtocolRuntimeState(gricJwt = jwt, gricJwtExpireAtSec = 1_900_000_000L))

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.requestUrl?.encodedPath) {
                    GricApiClient.EP_GRIC_FAVORITE_VEHICLES -> {
                        okJson("""{"code":"success","data":[{"vin":"L6T79999X9P000001","plateNo":"浙A12345","tspPlatform":"2","defaultCarFlag":true}]}""")
                    }
                    GricApiClient.EP_GRIC_VEHICLE_STATUS_LATEST -> {
                        okJson("""{"code":"success","data":{"vehicleStatus":{"additionalVehicleStatus":{"electricVehicleStatus":{"chargeLevel":"88","distanceToEmptyOnBatteryOnly":"165"}}}}}""")
                    }
                    GricApiClient.EP_GRIC_VEHICLE_DETAIL -> {
                        okJson("""{"code":"success","data":{"vin":"L6T79999X9P000001","modelName":"领克07"}}""")
                    }
                    GricApiClient.EP_GRIC_MESSAGE_COUNT_V2 -> {
                        okJson("""{"code":"success","data":{"unreadTotal":1}}""")
                    }
                    else -> {
                        // Simulate every optional extended endpoint failing so safeExt returns null
                        MockResponse().setResponseCode(404).setHeader("Content-Type", "application/json")
                            .setBody("""{"code":"404","message":"not supported"}""")
                    }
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
            val snap = client.fetchCoreAndExtended(
                gricSecret = "SyntheticGricSecret12345",
                includeExtended = true
            )
            assertTrue("Expected snap.ok=true, got msg=${snap.message}", snap.ok)
            assertEquals("ok", snap.status)
            assertEquals(88.0, snap.vehicleStatus?.energy?.socPct ?: -1.0, 0.01)
            assertFalse(snap.message.contains("NullPointerException"))
            assertTrue(snap.extendedGric.containsKey("power_mode"))
            assertTrue(snap.endpointStatuses["gric_power_mode"]?.ok == false)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun layer1FormatsTenDigitMemberLevelExpireAtAndGricOkHandlesNonPrimitives() = runTest {
        // Non-primitive code/success fields must never throw IllegalArgumentException
        val nonPrimObj = json.parseToJsonElement("""{"code":{"nested":1},"success":[true]}""").jsonObject
        assertFalse(GricCrypto.isGricApiOk(nonPrimObj))

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.requestUrl?.encodedPath) {
                    LynkCoApiClient.EP_USER_INFO -> okJson("""{"code":"success","data":{"displayName":"tester"}}""")
                    LynkCoApiClient.EP_MEMBER_INFO -> okJson("""{"code":"success","data":{"accountLevelVo":{"name":"二级","num":2,"expiredAt":"8813871997","growth":"1598"}}}""")
                    LynkCoApiClient.EP_AFTERSALE_VEHICLE_FILE -> okJson("""{"code":"success","data":[]}""")
                    LynkCoApiClient.EP_SIM_CERT_RECORD -> okJson("""{"code":"success","data":[]}""")
                    else -> okJson("""{"code":"success","data":{}}""")
                }
            }
        }
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val api = LynkCoApiClient(
                httpClient = OkHttpClient(),
                secrets = ResolvedProtocolSecrets("203900001", "secret1234567890", "", ""),
                deviceId = "dev123",
                token = "tok123",
                baseUrl = baseUrl,
                nativeBaseUrl = baseUrl,
                retries = 0
            )
            val l1 = Layer1VehicleClient(apiClient = api, nativeBaseUrl = baseUrl, baseUrl = baseUrl)
            val snap = l1.fetchSnapshot(includeExtended = false)
            assertTrue(snap.ok)
            assertTrue(
                "Expected ISO date starting with 2249-04-, got ${snap.profile.memberLevelExpireAt}",
                snap.profile.memberLevelExpireAt.startsWith("2249-04-")
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun parseGricVehicleStatusAlignsStage1DrivingInferenceAndBoundaries() {
        // 1. 驻车远程启动：engineEnableRunning=1, electricParkBrakeStatus=1 -> isDriving == false, speedKmh == null
        val parkedRemoteStart = json.parseToJsonElement(
            """
            {
              "code": "0",
              "data": {
                "runningStatus": {"engineEnableRunning": "1"},
                "drivingSafetyStatus": {"electricParkBrakeStatus": "1"}
              }
            }
            """.trimIndent()
        ).jsonObject
        val resA = GricStatusParser.parseGricVehicleStatus(parkedRemoteStart)
        assertNull(resA.security.speedKmh)
        assertNull(resA.security.gearLabel)
        assertEquals(false, resA.security.isDriving)

        // 2. 无车速/挡位时，发动且未拉电子手刹安全推断为行驶中：engineEnableRunning=1, electricParkBrakeStatus=0 -> isDriving == true
        val fallbackDriving = json.parseToJsonElement(
            """
            {
              "code": "0",
              "data": {
                "runningStatus": {"engineEnableRunning": "1"},
                "drivingSafetyStatus": {"electricParkBrakeStatus": "0"}
              }
            }
            """.trimIndent()
        ).jsonObject
        val resB = GricStatusParser.parseGricVehicleStatus(fallbackDriving)
        assertNull(resB.security.speedKmh)
        assertNull(resB.security.gearLabel)
        assertEquals(true, resB.security.isDriving)

        // 3. 显式车速与挡位：vehicleSpeed="58.0", gearPosition="D" -> speedKmh == 58.0, gearLabel == "D", isDriving == true
        val explicitDriving = json.parseToJsonElement(
            """
            {
              "code": "0",
              "data": {
                "runningStatus": {"vehicleSpeed": "58.0", "gearPosition": "D"},
                "drivingSafetyStatus": {"electricParkBrakeStatus": "0"}
              }
            }
            """.trimIndent()
        ).jsonObject
        val resC1 = GricStatusParser.parseGricVehicleStatus(explicitDriving)
        assertEquals(58.0, resC1.security.speedKmh!!, 0.001)
        assertEquals("D", resC1.security.gearLabel)
        assertEquals(true, resC1.security.isDriving)

        // 4. 车速为 0 / P 挡优先于发动机+手刹回退
        val explicitParked = json.parseToJsonElement(
            """
            {
              "code": "0",
              "data": {
                "runningStatus": {"vehicleSpeed": "0", "gearPosition": "GEAR_PARK", "engineEnableRunning": "1"},
                "drivingSafetyStatus": {"electricParkBrakeStatus": "0"}
              }
            }
            """.trimIndent()
        ).jsonObject
        val resC2 = GricStatusParser.parseGricVehicleStatus(explicitParked)
        assertEquals(0.0, resC2.security.speedKmh!!, 0.001)
        assertEquals("P", resC2.security.gearLabel)
        assertEquals(false, resC2.security.isDriving)

        // 5. 越界车速丢弃，非 runningStatus 的 avgSpeedKmh 忽略，N 挡不判行驶
        val edgeInvalidSpeed = json.parseToJsonElement(
            """
            {
              "code": "0",
              "data": {
                "runningStatus": {"vehicleSpeed": "999", "gearPosition": "n", "engineEnableRunning": "1"},
                "drivingSafetyStatus": {"electricParkBrakeStatus": "0"},
                "additionalMaintenanceStatus": {"avgSpeedKmh": "65"}
              }
            }
            """.trimIndent()
        ).jsonObject
        val resEdge = GricStatusParser.parseGricVehicleStatus(edgeInvalidSpeed)
        assertNull(resEdge.security.speedKmh)
        assertEquals("N", resEdge.security.gearLabel)
        assertEquals(false, resEdge.security.isDriving)

        // 6. 挡位哨兵过滤与词表映射、runningStatus.avgSpeedKmh 兜底、live vehicleSpeed 优先于 avgSpeedKmh
        val liveOverAvg = json.parseToJsonElement(
            """
            {
              "vehicleStatus": {
                "runningStatus": {"avgSpeedKmh": "30.0", "gearPosition": "GEAR_UNKNOWN"},
                "drivingSafetyStatus": {"vehicleSpeed": "12.5", "gear": "REVERSE"}
              }
            }
            """.trimIndent()
        ).jsonObject
        val resLive = GricStatusParser.parseGricVehicleStatus(liveOverAvg)
        assertEquals(12.5, resLive.security.speedKmh!!, 0.001)
        // runningStatus.gearPosition was "GEAR_UNKNOWN" (present in runningStatus -> normalized to null, matching Stage 1)
        assertNull(resLive.security.gearLabel)
        assertEquals(true, resLive.security.isDriving)

        val avgFallbackAndSentinels = json.parseToJsonElement(
            """
            {
              "vehicleStatus": {
                "runningStatus": {"vehicleSpeed": "-1", "avgSpeedKmh": "24.5"},
                "drivingSafetyStatus": {"gearPosition": "REVERSE"},
                "basicVehicleStatus": {"engineStatus": "0"}
              }
            }
            """.trimIndent()
        ).jsonObject
        val resAvg = GricStatusParser.parseGricVehicleStatus(avgFallbackAndSentinels)
        assertEquals(24.5, resAvg.security.speedKmh!!, 0.001)
        assertEquals("R", resAvg.security.gearLabel)
        assertEquals(true, resAvg.security.isDriving)

        // 7. 哨兵挡位（UNKNOWN / 255 / -1 / N/A / 纯数字）与空报文
        for (sentinel in listOf("UNKNOWN", "255", "-1", "N/A", "3")) {
            val payload = json.parseToJsonElement(
                """{"vehicleStatus":{"runningStatus":{"gearPosition":"$sentinel"}}}"""
            ).jsonObject
            assertNull("Sentinel $sentinel should normalize to null", GricStatusParser.parseGricVehicleStatus(payload).security.gearLabel)
        }

        val emptyRes = GricStatusParser.parseGricVehicleStatus(json.parseToJsonElement("{}").jsonObject)
        assertNull(emptyRes.security.speedKmh)
        assertNull(emptyRes.security.gearLabel)
        assertNull(emptyRes.security.isDriving)
    }

    private class DirectClock(var local: ZonedDateTime) : Clock() {
        override fun instant(): Instant = local.toInstant()
        override fun getZone(): ZoneId = local.zone
        override fun withZone(zone: ZoneId): Clock = fixed(instant(), zone)
    }

    private suspend fun directScenario(
        reply: (String, RecordedRequest) -> String,
        onDelay: (DirectClock, Long) -> Unit = { _, _ -> },
        onClient: (GricApiClient) -> Unit = {},
        run: suspend (RemoteControlController, DirectClock, List<DeparturePlanConfig>) -> Unit
    ) {
        val clock = DirectClock(ZonedDateTime.of(2026, 12, 14, 7, 44, 0, 0, LynkCoClock.CHINA_ZONE))
        val schedule = mutableListOf<DeparturePlanConfig>()
        val jwt = buildFakeJwt(1_900_000_000L)
        stateStore.save(ProtocolRuntimeState(gricJwt = jwt, gricJwtExpireAtSec = 1_900_000_000L))
        cacheStore.saveSnapshot(
            VehicleSnapshot(ok = true, gricVehicles = listOf(GricVehicleSummary(vin = engineVin)),
                gricVehicleDetail = GricVehicleSummary(vin = engineVin, tspPlatform = "3"))
        )
        configStore.save(
            AppConfig(
                gricSecret = "SyntheticGricSecret12345",
                remoteControlDisclaimerVersion = REMOTE_CONTROL_DISCLAIMER_VERSION,
                remoteControlEnabledByUser = true
            )
        )
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    okJson(reply(request.requestUrl?.encodedPath.orEmpty(), request)).setHeader(
                        "Date", java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(clock.local.withZoneSameInstant(ZoneOffset.UTC))
                    )
            }
            server.start()
            val url = server.url("/").toString().trimEnd('/')
            val client = GricApiClient(
                httpClient = OkHttpClient(),
                sessionProvider = object : LynkCoSessionProvider {
                    override suspend fun fetchGricAccessCode(lynkcoAppsecret: String) = "local-test"
                    override fun currentDeviceId() = "local-test"
                },
                stateStore = stateStore, baseUrl = url, apiBaseUrl = url, retries = 0, clock = clock,
                useFixedBaseUrl = true, sleepFn = {}, engineNowMs = { clock.millis() }
            )
            onClient(client)
            val sleep: suspend (Long) -> Unit = { onDelay(clock, it) }
            val controller = RemoteControlController(
                gricApiClient = client, remoteControlEngine = RemoteControlEngine(client, clock = clock, sleepFn = sleep),
                configStore = configStore, stateStore = stateStore, vehicleCacheStore = cacheStore,
                onDepartureScheduleChanged = { schedule.add(it) }, clock = clock,
                localDateZone = clock.zone, sleepFn = sleep, bookingNowMs = { clock.millis() }
            )
            run(controller, clock, schedule)
        }
    }

    private val engineVin = "L6T79999X9P000001"
    private val supportedFlags = """{"C_RES_1":"Y","V_FUEL_2":"Y"}"""

    private fun seedEngineCar() {
        val snapshot = cacheStore.load().lastVehicleSnapshot!!
        cacheStore.saveSnapshot(snapshot.copy(
            gricVehicleDetail = snapshot.gricVehicleDetail!!.copy(engineStartSupported = true),
            extendedGric = mapOf("capabilities" to json.parseToJsonElement(supportedFlags))
        ))
    }

    private fun engineVehicleReply(vin: String = engineVin) =
        """{"code":"0","data":[{"vin":"$vin","tspFramework":5,"modelCode":"TEST","defaultCarFlag":true}]}"""

    private fun engineStatusReply(stamp: String, gear: String = "P") = """
        {"code":"0","data":{"vehicleStatus":{"updateTime":"$stamp",
          "runningStatus":{"engineEnableRunning":"0","gearPosition":"$gear","vehicleSpeed":"0"},
          "additionalVehicleStatus":{"drivingSafetyStatus":{"centralLockingStatus":"1","electricParkBrakeStatus":"1",
            "doorOpenStatusDriver":"0","doorOpenStatusPassenger":"0","doorOpenStatusDriverRear":"0",
            "doorOpenStatusPassengerRear":"0","trunkOpenStatus":"0","engineHoodOpenStatus":"0"}}}}}
    """.trimIndent()

    @Test
    fun cabinRefreshReplacesCachedEngineCapabilityIncludingOnReadFailure() = runTest {
        var capReply = """{"code":"0","data":$supportedFlags}"""
        val capabilityCalls = AtomicInteger()
        lateinit var client: GricApiClient
        directScenario(reply = { path, _ ->
            when (path) {
                GricApiClient.EP_GRIC_CAPABILITY_AVAILABLE -> {
                    capabilityCalls.incrementAndGet()
                    capReply
                }
                GricApiClient.EP_GRIC_VEHICLE_STATUS_LATEST -> engineStatusReply("2026-12-14T07:44:00+08:00")
                else -> """{"code":"0","data":{}}"""
            }
        }, onClient = { client = it }) { _, clock, _ ->
            val car = VehicleController({ VehicleSnapshot(ok = true) }, client, configStore, stateStore, cacheStore, clock)
            assertNull(car.refreshFastStatus().engineStartVehicle())
            assertEquals(0, capabilityCalls.get())
            assertEquals(engineVin, car.refreshFastStatus(refreshCapabilities = true).engineStartVehicle()?.vin)
            assertEquals(engineVin, car.refreshFastStatus().engineStartVehicle()?.vin)
            capReply = """{"code":"error"}"""
            assertNull(car.refreshFastStatus(refreshCapabilities = true).engineStartVehicle())
            assertNull(cacheStore.load().lastVehicleSnapshot?.engineStartVehicle())
            assertEquals(2, capabilityCalls.get())
        }
    }

    @Test
    fun manualEngineStartChecksLiveCarAndUsesOnlyOrdinaryStartWithReceipt() = runTest {
        val paths = mutableListOf<String>()
        var model: String? = null
        var body = ""
        var stamp = ""
        directScenario(reply = { path, request ->
            paths.add(path)
            when (path) {
                GricApiClient.EP_GRIC_FAVORITE_VEHICLES -> engineVehicleReply()
                GricApiClient.EP_GRIC_CAPABILITY_AVAILABLE -> {
                    model = request.getHeader("X-VEHICLE-MODEL")
                    """{"code":"0","data":$supportedFlags}"""
                }
                GricApiClient.EP_GRIC_VEHICLE_STATUS_LATEST -> engineStatusReply(stamp)
                GricApiClient.EP_GRIC_REMOTE_CONTROL -> {
                    body = request.body.readUtf8()
                    """{"code":"0","data":{"sessionId":"engine-test"}}"""
                }
                GricApiClient.EP_GRIC_REMOTE_CONTROL_QUERY -> """{"code":"0","data":{"cmdResult":"CMD_SUCCESS"}}"""
                else -> """{"code":"bad-path"}"""
            }
        }) { controller, clock, _ ->
            seedEngineCar()
            stamp = clock.instant().toString()
            assertTrue(RemoteControlController.isRiskyAction(ENGINE_START))
            assertEquals(RemoteControlRisk.HIGH, RemoteControlEngine.REMOTE_CONTROL_ACTIONS.getValue(ENGINE_START).risk)
            val res = controller.executeAction(ENGINE_START, confirmedEngineVin = engineVin)
            assertTrue(res.message, res.ok)
            assertEquals("success", res.commandStatus)
            assertEquals("TEST", model)
            assertEquals(json.parseToJsonElement("""{"serviceId":"RES","command":"start","setting":{
                "serviceParameters":[{"key":"engStrtType","value":"1"}]}}"""), json.parseToJsonElement(body))
            assertEquals(listOf(
                GricApiClient.EP_GRIC_FAVORITE_VEHICLES, GricApiClient.EP_GRIC_CAPABILITY_AVAILABLE,
                GricApiClient.EP_GRIC_VEHICLE_STATUS_LATEST, GricApiClient.EP_GRIC_REMOTE_CONTROL,
                GricApiClient.EP_GRIC_REMOTE_CONTROL_QUERY
            ), paths)
            clock.local = clock.local.plusSeconds(5)
            assertFalse(controller.executeAction(ENGINE_START, confirmedEngineVin = engineVin).ok)
            assertEquals(5, paths.size)
        }
    }

    @Test
    fun engineStartFailsClosedBeforeWriteWhenVehicleCapabilityOrSafetyChanges() = runTest {
        var vehicles = engineVehicleReply()
        var flags = supportedFlags
        var stamp = ""
        var gear = "P"
        var wrongReport = false
        var disable = false
        val calls = mutableListOf<String>()
        directScenario(reply = { path, _ ->
            calls.add(path)
            when (path) {
                GricApiClient.EP_GRIC_FAVORITE_VEHICLES -> vehicles
                GricApiClient.EP_GRIC_CAPABILITY_AVAILABLE -> """{"code":"0","data":$flags}"""
                GricApiClient.EP_GRIC_VEHICLE_STATUS_LATEST -> {
                    if (disable) configStore.update { it.copy(remoteControlEnabledByUser = false) }
                    val status = engineStatusReply(stamp, gear)
                    if (wrongReport) status.replace("\"vehicleStatus\":", "\"vin\":\"OTHER\",\"vehicleStatus\":") else status
                }
                else -> """{"code":"bad-path"}"""
            }
        }) { controller, clock, _ ->
            suspend fun blocked() {
                assertFalse(controller.executeAction(ENGINE_START, confirmedEngineVin = engineVin).ok)
                clock.local = clock.local.plusSeconds(5)
            }
            blocked() // no cached capability, even with a confirmed VIN
            seedEngineCar()
            assertFalse(controller.executeAction(ENGINE_START).ok)
            assertFalse(controller.executeAction(ENGINE_START, confirmedEngineVin = "OTHER").ok)
            assertFalse(controller.executeAction(ENGINE_START, mapOf("engStrtType" to "2"), confirmedEngineVin = engineVin).ok)
            assertTrue(calls.isEmpty())
            vehicles = engineVehicleReply("OTHER")
            blocked()
            assertEquals(listOf(GricApiClient.EP_GRIC_FAVORITE_VEHICLES), calls)
            vehicles = """{"code":"0","data":[{"vin":"$engineVin"},{"vin":"OTHER"}]}"""
            blocked()
            assertEquals(List(2) { GricApiClient.EP_GRIC_FAVORITE_VEHICLES }, calls)
            vehicles = engineVehicleReply()
            flags = """{"C_RES_1":"N","C_ZAT_1":"Y"}"""
            blocked()
            assertEquals(GricApiClient.EP_GRIC_CAPABILITY_AVAILABLE, calls.last())
            flags = supportedFlags
            for (time in listOf("", clock.instant().minusSeconds(121).toString(), clock.instant().plusSeconds(300).toString())) {
                stamp = time
                blocked()
            }
            stamp = clock.instant().toString()
            gear = "D"
            blocked()
            gear = "P"
            wrongReport = true
            blocked()
            wrongReport = false
            disable = true
            blocked()
            assertEquals(6, calls.count { it == GricApiClient.EP_GRIC_VEHICLE_STATUS_LATEST })
            assertFalse(GricApiClient.EP_GRIC_REMOTE_CONTROL in calls)
        }
    }

    @Test
    fun engineStartDoesNotRetryAnAmbiguousWrite() = runTest {
        var writes = 0
        var stamp = ""
        directScenario(reply = { path, _ ->
            when (path) {
                GricApiClient.EP_GRIC_FAVORITE_VEHICLES -> engineVehicleReply()
                GricApiClient.EP_GRIC_CAPABILITY_AVAILABLE -> """{"code":"0","data":$supportedFlags}"""
                GricApiClient.EP_GRIC_VEHICLE_STATUS_LATEST -> engineStatusReply(stamp)
                else -> { writes++; "invalid response" }
            }
        }) { controller, clock, _ ->
            seedEngineCar()
            stamp = clock.instant().toString()
            val result = controller.executeAction(ENGINE_START, confirmedEngineVin = engineVin)
            assertEquals("unconfirmed", result.commandStatus)
            assertFalse(result.ok)
            clock.local = clock.local.plusSeconds(10)
            assertFalse(controller.executeAction(ENGINE_START, confirmedEngineVin = engineVin).ok)
            assertEquals(1, writes)
        }
    }

    private fun runningReport(stamp: String) = engineStatusReply(stamp).replace(
        """"engineEnableRunning":"0"""", """"engineEnableRunning":"1","rmtEngStartFuncActive":"1""""
    )

    @Test
    fun engineStopRequiresOwnConfirmedStartAndSendsOnlyOneStop() = runTest {
        val writes = mutableListOf<JsonObject>()
        var report = ""
        var calls = 0
        directScenario(reply = { path, request ->
            calls++
            when (path) {
                GricApiClient.EP_GRIC_FAVORITE_VEHICLES -> engineVehicleReply()
                GricApiClient.EP_GRIC_CAPABILITY_AVAILABLE -> """{"code":"0","data":$supportedFlags}"""
                GricApiClient.EP_GRIC_VEHICLE_STATUS_LATEST -> report
                GricApiClient.EP_GRIC_REMOTE_CONTROL -> {
                    writes.add(json.parseToJsonElement(request.body.readUtf8()).jsonObject)
                    """{"code":"0","data":{"sessionId":"test-${writes.size}"}}"""
                }
                GricApiClient.EP_GRIC_REMOTE_CONTROL_QUERY -> """{"code":"0","data":{"cmdResult":"CMD_SUCCESS"}}"""
                else -> """{"code":"bad-path"}"""
            }
        }) { controller, clock, _ ->
            seedEngineCar()
            assertTrue(RemoteControlController.isRiskyAction(ENGINE_STOP))
            assertEquals(RemoteControlRisk.HIGH, RemoteControlEngine.REMOTE_CONTROL_ACTIONS.getValue(ENGINE_STOP).risk)
            assertFalse(controller.executeAction(ENGINE_STOP, confirmedEngineVin = engineVin).ok)
            assertEquals(0, calls)
            report = engineStatusReply(clock.instant().toString())
            assertTrue(controller.executeAction(ENGINE_START, confirmedEngineVin = engineVin).ok)
            clock.local = clock.local.plusSeconds(5)
            report = runningReport(clock.instant().toString())
            assertFalse(controller.executeAction(ENGINE_STOP).ok)
            assertFalse(controller.executeAction(ENGINE_STOP, confirmedEngineVin = "other").ok)
            assertFalse(controller.executeAction(ENGINE_STOP, mapOf("duration" to 10), confirmedEngineVin = engineVin).ok)
            val stop = controller.executeAction(ENGINE_STOP, confirmedEngineVin = engineVin)
            assertTrue(stop.message, stop.ok)
            assertEquals("success", stop.commandStatus)
            assertNull(controller.uiState.value.engineRun)
            assertEquals(json.parseToJsonElement("""{"serviceId":"RES","command":"stop","setting":{
                "serviceParameters":[{"key":"engStrtType","value":"1"}]}}"""), writes.last())
            clock.local = clock.local.plusSeconds(5)
            assertFalse(controller.executeAction(ENGINE_STOP, confirmedEngineVin = engineVin).ok)
            assertEquals(2, writes.size)
            assertEquals(10, calls)
        }
    }

    @Test
    fun engineStopWaitsForStartReceiptAndNeverReplaysAnUncertainStop() = runTest {
        var writes = 0
        var report = ""
        var complete = false
        directScenario(reply = { path, _ ->
            when (path) {
                GricApiClient.EP_GRIC_FAVORITE_VEHICLES -> engineVehicleReply()
                GricApiClient.EP_GRIC_CAPABILITY_AVAILABLE -> """{"code":"0","data":$supportedFlags}"""
                GricApiClient.EP_GRIC_VEHICLE_STATUS_LATEST -> report
                GricApiClient.EP_GRIC_REMOTE_CONTROL ->
                    if (++writes == 1) """{"code":"0","data":{"sessionId":"test-start"}}""" else "unreadable"
                GricApiClient.EP_GRIC_REMOTE_CONTROL_QUERY -> if (complete) """{"code":"0","data":{"cmdResult":"CMD_SUCCESS"}}"""
                    else """{"code":"0","data":{"commandStatus":"processing"}}"""
                else -> """{"code":"bad-path"}"""
            }
        }) { controller, clock, _ ->
            seedEngineCar()
            report = engineStatusReply(clock.instant().toString())
            assertEquals("processing", controller.executeAction(ENGINE_START, confirmedEngineVin = engineVin).commandStatus)
            clock.local = clock.local.plusSeconds(5)
            report = runningReport(clock.instant().toString())
            assertFalse(controller.executeAction(ENGINE_STOP, confirmedEngineVin = engineVin).ok)
            complete = true
            assertEquals("success", controller.pollPendingStatus("test-start").commandStatus)
            val stop = controller.executeAction(ENGINE_STOP, confirmedEngineVin = engineVin)
            assertEquals("unconfirmed", stop.commandStatus)
            assertTrue(stop.message.contains("熄火"))
            clock.local = clock.local.plusSeconds(5)
            assertFalse(controller.executeAction(ENGINE_STOP, confirmedEngineVin = engineVin).ok)
            assertEquals(2, writes)
        }
    }

    @Test
    fun engineStopRechecksReportAndRevokesRunOnTakeover() = runTest {
        var writes = 0
        var report = ""
        directScenario(reply = { path, _ ->
            when (path) {
                GricApiClient.EP_GRIC_FAVORITE_VEHICLES -> engineVehicleReply()
                GricApiClient.EP_GRIC_CAPABILITY_AVAILABLE -> """{"code":"0","data":$supportedFlags}"""
                GricApiClient.EP_GRIC_VEHICLE_STATUS_LATEST -> report
                GricApiClient.EP_GRIC_REMOTE_CONTROL -> {
                    writes++
                    """{"code":"0","data":{"cmdResult":"CMD_SUCCESS"}}"""
                }
                else -> """{"code":"bad-path"}"""
            }
        }) { controller, clock, _ ->
            seedEngineCar()
            report = engineStatusReply(clock.instant().toString())
            assertTrue(controller.executeAction(ENGINE_START, confirmedEngineVin = engineVin).ok)
            suspend fun blocked() {
                assertFalse(controller.executeAction(ENGINE_STOP, confirmedEngineVin = engineVin).ok)
                assertEquals(1, writes)
                clock.local = clock.local.plusSeconds(5)
            }
            clock.local = clock.local.plusSeconds(30)
            report = runningReport(clock.instant().minusSeconds(16).toString())
            blocked()
            assertTrue(controller.uiState.value.engineRun?.confirmed == true)
            report = runningReport(clock.instant().toString()).replace("Active\":\"1", "Active\":\"0")
            blocked()
            assertNull(controller.uiState.value.engineRun)
            report = runningReport(clock.instant().toString())
            blocked()
        }
    }

    private suspend fun engineStartScenario(
        receipt: String = """{"cmdResult":"CMD_SUCCESS"}""",
        checkRun: suspend (RemoteControlController, DirectClock) -> Unit
    ) {
        cacheStore.clearAll() // Each synthetic receipt belongs to an independent launch.
        var writes = 0
        var report = ""
        directScenario(reply = { path, _ ->
            when (path) {
                GricApiClient.EP_GRIC_FAVORITE_VEHICLES -> engineVehicleReply()
                GricApiClient.EP_GRIC_CAPABILITY_AVAILABLE -> """{"code":"0","data":$supportedFlags}"""
                GricApiClient.EP_GRIC_VEHICLE_STATUS_LATEST -> report
                GricApiClient.EP_GRIC_REMOTE_CONTROL -> {
                    writes++
                    """{"code":"0","data":$receipt}"""
                }
                else -> """{"code":"bad-path"}"""
            }
        }) { controller, clock, _ ->
            seedEngineCar()
            report = engineStatusReply(clock.instant().toString())
            val start = controller.executeAction(ENGINE_START, confirmedEngineVin = engineVin)
            assertEquals(start.message, 1, writes)
            clock.local = clock.local.plusSeconds(10)
            report = runningReport(clock.instant().toString())
            checkRun(controller, clock)
            assertNull(controller.uiState.value.engineRun)
            assertFalse(controller.executeAction(ENGINE_STOP, confirmedEngineVin = engineVin).ok)
            assertEquals(1, writes)
        }
    }

    @Test
    fun engineStopNeverAcceptsAnUnsuccessfulOrAmbiguousStart() = runTest {
        for (receipt in listOf(
            """{"cmdResult":"unsuccessful"}""", """{"commandStatus":"finished"}""",
            """{"cmdResult":"CMD_SUCCESS","vin":"other"}""",
            """{"cmdResult":"CMD_SUCCESS","commandStatus":"failed"}""",
            """{"cmdResult":"CMD_SUCCESS","serviceId":"OTHER"}""",
            """{"cmdResult":"CMD_SUCCESS","command":"stop"}""",
            """{"cmdResult":"CMD_FAILED","serviceResult":"success"}"""
        )) {
            engineStartScenario(receipt) { controller, _ ->
                assertEquals(receipt, "unconfirmed", controller.uiState.value.lastResult?.commandStatus)
                assertFalse(receipt, controller.uiState.value.lastResult?.ok == true)
            }
        }
    }

    @Test
    fun engineStopRemainsUnavailableAfterUnlockAndRelock() = runTest {
        engineStartScenario { controller, clock ->
            val parked = GricStatusParser.parseGricVehicleStatus(json.parseToJsonElement(runningReport(clock.instant().toString())).jsonObject)
            val snap = cacheStore.load().lastVehicleSnapshot!!
            assertTrue(controller.uiState.value.engineRun?.confirmed == true)
            controller.observeEngineSnapshot(snap.copy(gricVehicleStatus = parked.copy(security = parked.security.copy(centralLocked = false))))
            controller.observeEngineSnapshot(snap.copy(gricVehicleStatus = parked))
        }
    }

    @Test
    fun engineStopClearsReceiptWhenLoginChanges() = runTest {
        engineStartScenario { controller, _ ->
            assertTrue(controller.uiState.value.engineRun?.confirmed == true)
            val original = stateStore.load()
            stateStore.save(original.copy(deviceId = "other-login"))
            controller.loadState()
            stateStore.save(original)
            controller.loadState()
        }
    }

    @Test
    fun noticeCursorSurvivesEncryptedCacheReloadAndSnapshotWrites() {
        val file = File(tempFolder.root, "vehicle_cache.json")
        val since = 1710000000000L
        val empty = vehicleNotices(JsonArray(emptyList()), JsonArray(emptyList()), true, true, "A")
        cacheStore.advanceNotices(since, empty) { error("first read") }
        val incoming = vehicleNotices(
            json.parseToJsonElement("""[{"title":"车门未锁","messageId":"local-only-id","messageTimeStamp":"1710000001000"}]"""),
            null, true, false, "A"
        )
        val failed = runCatching { cacheStore.advanceNotices(since, incoming) { error("interrupted") } }
        assertTrue(failed.isFailure)
        val sent = mutableListOf<VehicleNotice>()
        cacheStore.advanceNotices(since, incoming) { sent.add(it) }
        assertEquals("车门未锁", sent.single().title)
        cacheStore.saveSnapshot(VehicleSnapshot(ok = true))
        assertFalse(file.readText().contains("local-only-id"))
        val reopened = VehicleCacheStore(file, fakeCipher)
        reopened.advanceNotices(since, incoming) { error("replayed after restart") }
        assertTrue(reopened.load().lastVehicleSnapshot?.ok == true)
        reopened.clearAll()
        assertEquals(VehicleNoticeCursor(), reopened.load().noticeCursor)
    }

    @Test
    fun noticeRefreshReadsOnlyBoundVehicleAndBothFeedsWithFallback() = runTest {
        lateinit var api: GricApiClient
        val paths = java.util.concurrent.ConcurrentLinkedQueue<String>()
        directScenario({ path, request ->
            paths.add(path)
            when (path) {
                GricApiClient.EP_GRIC_FAVORITE_VEHICLES ->
                    """{"code":"success","data":[{"vin":"TEST01"},{"vin":"TEST02","defaultCarFlag":true}]}"""
                GricApiClient.EP_GRIC_CAR_MESSAGE_LIST_V2, GricApiClient.EP_GRIC_SENTINEL_ALARM_EVENTS_V2 ->
                    """{"code":"404","message":"unavailable"}"""
                GricApiClient.EP_GRIC_CAR_MESSAGE_LIST_INDEX ->
                    """{"code":"success","data":{"records":[{"messageTimeStamp":"1710000000","title":"充电完成","read":false}]}}"""
                GricApiClient.EP_GRIC_SENTINEL_ALARM_EVENTS_V1 -> {
                    if (request.requestUrl?.queryParameter("alarmVin") == "TEST02") {
                        """{"code":"success","data":{"items":[{"alarmType":"震动","alarmTime":1710000300000}]}}"""
                    } else """{"code":"400"}"""
                }
                else -> """{"code":"500"}"""
            }
        }, onClient = { api = it }) { _, _, _ ->
            val result = api.fetchVehicleNotices(configStore.load().gricSecret, "")
            assertEquals("", result.message)
            assertEquals(listOf("震动", "充电完成"), result.items.map { it.title })
            assertEquals(false, result.items.last().read)
            assertEquals(5, paths.size)
        }
    }

    private val mondayAtEight = DeparturePlanConfig(
        enabled = true, mode = "native_fallback", time = "08:00", days = listOf(1),
        acEnabled = true, durationMin = 15, notifyOnRun = false
    )

    @Test
    fun inWindowHybridAt0049WaitsForNativeAndRetriesOnlyBusyRce() = runTest {
        val services = mutableListOf<String>()
        val commands = mutableListOf<String>()
        val waits = mutableListOf<Long>()
        val nativePosts = AtomicInteger()
        directScenario({ path, req ->
            when (path) {
                GricApiClient.EP_GRIC_CHARGE_SET_TRAVEL_PLAN_V1 -> {
                    nativePosts.incrementAndGet()
                    """{"code":"success","data":{}}"""
                }
                GricApiClient.EP_GRIC_REMOTE_CONTROL -> {
                    val command = req.body.readUtf8()
                    commands.add(command)
                    val service = json.parseToJsonElement(command).jsonObject.getValue("serviceId").jsonPrimitive.content
                    services.add(service)
                    when {
                        service == "ZAF" -> """{"code":"1000N001","message":"内部错误"}"""
                        services.size <= 4 -> """{"code":"1000B081","message":"当前已有指令在执行，请稍后再试"}"""
                        else -> """{"code":"success","data":{"sessionId":"ac-accepted"}}"""
                    }
                }
                else -> """{"code":"success","data":{"serviceResult":"CMD_SUCCESS"}}"""
            }
        }, onDelay = { clock, ms ->
            waits.add(ms)
            clock.local = clock.local.plusNanos(ms * 1_000_000L)
        }) { control, clock, alarms ->
            clock.local = clock.local.withHour(0).withMinute(49).withSecond(5)
            val saved = control.saveDeparturePlan(mondayAtEight.copy(time = "00:50"))
            assertTrue(saved.message, saved.ok)
            assertTrue(saved.nativeSynced)
            assertEquals(1, nativePosts.get())
            assertEquals(listOf("ZAF", "RCE", "RCE", "RCE", "RCE"), services)
            assertEquals(1, commands.drop(1).distinct().size)
            assertEquals(listOf(2_000L, 3_000L, 3_000L, 3_000L), waits)
            assertEquals("ok", saved.plan.lastLocalRunStatus)
            assertEquals("2026-12-14", alarms.single().lastLocalRunDate)
            assertEquals("success", cacheStore.load().remoteControlLogs.single().commandStatus)
            assertEquals("skipped", control.runScheduledDepartureIfDue().status)
            assertEquals(5, services.size)
        }
    }

    @Test
    fun busyDepartureRetriesAreBoundedNoProtocolHoppingOrDuplicateAlarm() = runTest {
        val services = mutableListOf<String>()
        val waits = mutableListOf<Long>()
        directScenario({ _, req ->
            services.add(json.parseToJsonElement(req.body.readUtf8()).jsonObject.getValue("serviceId").jsonPrimitive.content)
            """{"code":"1000B081","message":"当前已有指令在执行"}"""
        }, onDelay = { _, ms -> waits.add(ms) }) { control, clock, _ ->
            assertTrue(control.saveDeparturePlan(mondayAtEight.copy(mode = "cloud_only")).ok)
            clock.local = clock.local.withMinute(45)
            val run = control.runScheduledDepartureIfDue()
            assertFalse(run.ok)
            assertTrue(run.summary, run.summary.contains("1000B081"))
            assertTrue(run.summary, run.summary.contains("4 次"))
            assertEquals(List(4) { 3_000L }, waits)
            assertEquals(List(5) { "ZAF" }, services)
            assertEquals("skipped", control.runScheduledDepartureIfDue().status)
            assertEquals(5, services.size)
            assertEquals(1, cacheStore.load().remoteControlLogs.size)
        }
    }

    @Test
    fun departureRetriesStopWhenTheWindowEndsOrControlIsPaused() = runTest {
        for (change in listOf("time", "switch", "vehicle", "plan", "logout")) {
            val posts = AtomicInteger()
            directScenario({ _, _ ->
                posts.incrementAndGet()
                """{"code":"1000B081"}"""
            }, onDelay = { clock, _ ->
                when (change) {
                    "time" -> clock.local = clock.local.withHour(8).withMinute(0)
                    "switch" -> configStore.update { it.copy(remoteControlEnabledByUser = false) }
                    "vehicle" -> cacheStore.saveSnapshot(VehicleSnapshot(ok = true, gricVehicleDetail = GricVehicleSummary(vin = "OTHER")))
                    "plan" -> configStore.update { it.copy(departurePlan = it.departurePlan.copy(enabled = false)) }
                    "logout" -> stateStore.update { it.copy(loggedOut = true) }
                }
            }) { control, clock, _ ->
                clock.local = clock.local.withMinute(55)
                val save = control.saveDeparturePlan(mondayAtEight.copy(mode = "cloud_only"))
                assertFalse(change, save.ok)
                assertEquals(change, 1, posts.get())
                assertFalse(control.uiState.value.isRunningPlan)
                if (change == "plan") assertFalse(save.plan.enabled)
            }
        }
    }

    @Test
    fun busyResponseWithACommandReferenceNeverReplaysOrFallsBack() = runTest {
        for (reply in listOf(
            """{"code":"1000B081","data":{"sessionId":"accepted"}}""",
            """{"code":"1000B081","data":{"eventId":"accepted"}}""",
            """{"code":"1000B081","commandId":"accepted"}""",
            """{"code":"1000B081","data":"accepted"}""",
            """{"code":"1000N001","data":{"taskId":"accepted"}}"""
        )) {
            val posts = AtomicInteger()
            directScenario({ _, _ -> posts.incrementAndGet(); reply }) { control, clock, _ ->
                clock.local = clock.local.withMinute(46)
                assertFalse(control.saveDeparturePlan(mondayAtEight.copy(mode = "cloud_only")).ok)
                assertEquals(reply, 1, posts.get())
            }
        }
    }

    @Test
    fun seatActionReusesWorkingServiceDuringTheSameDepartureOnly() = runTest {
        val services = mutableListOf<String>()
        directScenario({ _, req ->
            val service = json.parseToJsonElement(req.body.readUtf8()).jsonObject.getValue("serviceId").jsonPrimitive.content
            services.add(service)
            if (service == "ZAF") """{"code":"1000N001"}""" else """{"code":"success","data":{}}"""
        }) { control, clock, _ ->
            clock.local = clock.local.withMinute(46)
            assertTrue(control.saveDeparturePlan(mondayAtEight.copy(mode = "cloud_only", seatHeatDriverLevel = 2)).ok)
            assertEquals(listOf("ZAF", "RCE", "RCE"), services)
            assertTrue(control.runDeparturePlanActions(scheduled = false).ok)
            assertEquals(listOf("ZAF", "RCE", "RCE", "ZAF", "RCE", "RCE"), services)
        }
    }

    @Test
    fun successfulNativeSaveStillArmsPhoneAndRunsExactlyOnceAtSevenFortyFive() = runTest {
        val controls = AtomicInteger()
        directScenario({ path, _ ->
            if (path == GricApiClient.EP_GRIC_REMOTE_CONTROL) controls.incrementAndGet()
            """{"code":"success","data":{}}"""
        }) { controller, clock, scheduled ->
            val save = controller.saveDeparturePlan(mondayAtEight)
            assertTrue(save.message, save.nativeSynced)
            assertTrue(save.localFallbackActive)
            assertTrue(scheduled.single().localFallbackActive)
            assertEquals("skipped", controller.runScheduledDepartureIfDue().status)
            assertEquals(0, controls.get())
            clock.local = clock.local.withMinute(45)
            assertTrue(controller.runScheduledDepartureIfDue().ok)
            assertEquals(1, controls.get())
            assertEquals("2026-12-14", configStore.load().departurePlan.lastLocalRunDate)
            assertEquals("skipped", controller.runScheduledDepartureIfDue().status)
            controller.saveDeparturePlan(mondayAtEight)
            assertEquals(1, controls.get())
            clock.local = clock.local.withHour(8).withMinute(0)
            assertEquals("skipped", controller.runScheduledDepartureIfDue().status)
            assertEquals(1, controls.get())
        }
    }

    @Test
    fun savingAfterSevenFortyFiveRunsImmediatelyAndTrialDoesNotConsumeAnOccurrence() = runTest {
        val controls = AtomicInteger()
        directScenario({ path, _ ->
            if (path == GricApiClient.EP_GRIC_REMOTE_CONTROL) controls.incrementAndGet()
            """{"code":"success","data":{}}"""
        }) { controller, clock, schedule ->
            val local = mondayAtEight.copy(mode = "cloud_only")
            assertTrue(controller.saveDeparturePlan(local).ok)
            assertTrue(controller.runDeparturePlanActions(scheduled = false).ok)
            assertEquals("", configStore.load().departurePlan.lastLocalRunDate)
            assertEquals(1, controls.get())
            clock.local = clock.local.withMinute(53)
            val inWindow = controller.saveDeparturePlan(local)
            assertTrue(inWindow.message, inWindow.ok)
            assertEquals(2, controls.get())
            assertEquals("2026-12-14", schedule.last().lastLocalRunDate)
            assertTrue(inWindow.plan.lastLocalRunSummary.isNotBlank())
            assertEquals("skipped", controller.runScheduledDepartureIfDue().status)
            assertTrue(controller.saveDeparturePlan(local).ok)
            assertEquals(2, controls.get())
            clock.local = clock.local.withHour(8).withMinute(10)
            assertTrue(controller.saveDeparturePlan(local.copy(time = "08:10")).ok)
            assertEquals(2, controls.get())
        }
    }

    @Test
    fun currentWindowHonorsNativeOnlyUnselectedDatesAndControlPause() = runTest {
        val controls = AtomicInteger()
        directScenario({ path, _ ->
            if (path == GricApiClient.EP_GRIC_REMOTE_CONTROL) controls.incrementAndGet()
            """{"code":"success","data":{}}"""
        }) { controller, clock, _ ->
            clock.local = clock.local.withMinute(50)
            assertTrue(controller.saveDeparturePlan(mondayAtEight.copy(mode = "native_only")).ok)
            assertEquals("skipped", controller.runScheduledDepartureIfDue().status)
            assertTrue(controller.saveDeparturePlan(mondayAtEight.copy(days = listOf(2))).ok)
            assertEquals("skipped", controller.runScheduledDepartureIfDue().status)
            configStore.update { it.copy(remoteControlEnabledByUser = false) }
            assertFalse(controller.saveDeparturePlan(mondayAtEight).ok)
            assertEquals(0, controls.get())
        }
    }

    @Test
    fun scheduledVehicleMustNotLookDisabledWhenOnlyAnEmptyOrInactiveGroupWasReturned() {
        val status = GricStatusParser.parseGricVehicleStatus(json.parseToJsonElement(
            """{"vehicleStatus":{"electricVehicleStatus":{"chargerState":"6","bookChargeSts":"1"}}}"""
        ).jsonObject)
        for (raw in listOf("""{"settings":[]}""", """{"bookingDetailSetting":null}""",
            """{"settings":[{"id":1,"sts":0,"startTime":"22:00","endTime":"06:00"}]}""")) {
            val charging = GricStatusParser.enrichChargingStatusWithMeta(
                status, bookingChargeData = json.parseToJsonElement(raw)
            ).charging
            assertTrue(charging.isScheduledCharging == true)
            assertTrue(raw, charging.bookingEnabled != false)
            assertEquals("", charging.scheduledStart)
            assertEquals("", charging.scheduledEnd)
        }
        val noSwitch = GricStatusParser.enrichChargingStatusWithMeta(
            VehicleGricStatus(), bookingChargeData = json.parseToJsonElement("""{"settings":[]}""")
        ).charging
        assertNull(noSwitch.bookingEnabled)
    }

    @Test
    fun fastRefreshPrefersDailyTimerOverInactiveV2AndReadsNestedHealthSwitch() = runTest {
        lateinit var client: GricApiClient
        val reads = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        directScenario({ path, _ ->
            reads.add(path)
            when (path) {
                GricApiClient.EP_GRIC_VEHICLE_STATUS_LATEST ->
                    """{"code":"success","data":{"vehicleStatus":{"electricVehicleStatus":{"chargerState":"6","chargeLevel":100}}}}"""
                GricApiClient.EP_GRIC_CHARGE_BOOKING ->
                    """{"code":"success","data":{"settings":[{"id":1,"sts":0,"startTime":"22:00","endTime":"06:00"}]}}"""
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW ->
                    """{"code":"success","data":{"timerId":"2","startTime":"21:00:00","endTime":"08:00:00","command":"start"}}"""
                GricApiClient.EP_GRIC_VEHICLE_STATUS_QRVS ->
                    """{"code":"success","data":{"vehicleStatus":{"additionalVehicleStatus":{"electricVehicleStatus":{"healthChargingActive":"ACTIVE"}}}}}"""
                else -> """{"code":"success","data":{}}"""
            }
        }, onClient = { client = it }) { _, _, _ ->
            val vehicle = cacheStore.load().lastVehicleSnapshot!!.gricVehicleDetail!!
            val result = client.fetchFastVehicleStatus(configStore.load().gricSecret, vehicle = vehicle)
            val chg = result.vehicleStatus!!.charging
            assertTrue(result.ok)
            assertTrue(reads.contains(GricApiClient.EP_GRIC_CHARGE_PLAN_NEW))
            assertTrue(reads.contains(GricApiClient.EP_GRIC_CHARGE_BOOKING))
            assertEquals(true, chg.bookingEnabled)
            assertEquals(true, chg.bookingRepeat)
            assertEquals("21:00", chg.scheduledStart)
            assertEquals("08:00", chg.scheduledEnd)
            assertEquals(true, chg.healthChargingActive)
            assertNull(chg.bookingGroupId)
            assertTrue(chg.chargeReadbackSummary.contains("21:00"))
            assertFalse(chg.chargeReadbackSummary.contains(vehicle.vin))
        }
    }

    @Test
    fun singleWindowDailyBookingRemainsSelectableAlongsideDuplicateDormantGroupTimes() = runTest {
        val groups = """{"settings":[{"id":1,"sts":0,"startTime":"22:00","endTime":"06:00"},{"id":2,"sts":0,"startTime":"22:00","endTime":"06:00"}]}"""
        val stopped = """{"model":"0","command":"stop","startTime":"22:00","endTime":"08:00"}"""
        val read = GricStatusParser.enrichChargingStatusWithMeta(VehicleGricStatus(),
            bookingChargeData = json.parseToJsonElement(groups), timerPlanData = json.parseToJsonElement(stopped)).charging
        val option = read.inactiveBookingOptions.single { !it.observedGroup }
        assertEquals("22:00", option.startTime)
        assertEquals("08:00", option.endTime)
        assertNull(option.observedTimerId)
        val writes = mutableListOf<Pair<String, JsonObject>>()
        var timer = stopped
        directScenario({ path, req ->
            when (path) {
                GricApiClient.EP_GRIC_CHARGE_BOOKING -> """{"code":"success","data":$groups}"""
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW -> if (req.requestUrl?.queryParameter("bizType") == "6")
                    """{"code":"success","data":$timer}""" else """{"code":"success","data":{"soc":850}}"""
                else -> {
                    writes.add(path to json.parseToJsonElement(req.body.readUtf8()).jsonObject)
                    timer = """{"model":"0","command":"start","startTime":"21:00","endTime":"08:00"}"""
                    """{"code":"success","data":{}}"""
                }
            }
        }) { control, _, _ ->
            val edit = option.copy(enabled = true, startTime = "21:00")
            for (changed in listOf("{}", stopped.replace("22:00","20:00"), stopped.replace("stop","start"),
                """{"timerDataList":[$stopped,$stopped]}""", """{"timerDataList":[$stopped,{}]}""")) {
                timer = changed
                val refused = control.setBookingCharge(edit)
                assertFalse(refused.message, refused.ok)
                assertTrue(refused.message, refused.message.contains("未下发"))
                assertTrue(writes.isEmpty())
            }
            timer = stopped
            val result = control.setBookingCharge(edit)
            assertEquals("verified", result.commandStatus)
            assertEquals("v1", result.protocolVersion)
            val (path, body) = writes.single()
            assertEquals(GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1, path)
            assertEquals("start", body.getValue("command").jsonPrimitive.content)
            assertEquals("6", body.getValue("bizType").jsonPrimitive.content)
            assertEquals("21:00", body.getValue("startTime").jsonPrimitive.content)
            assertEquals("08:00", body.getValue("endTime").jsonPrimitive.content)
            assertFalse(body.containsKey("bookingDetailSetting"))
        }
    }

    @Test
    fun bookingProcessingReceiptWithClosedReadbackWritesOnceWithoutProtocolFallback() = runTest {
        val writes = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val unexpectedCalls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val queriedSessionIds = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val progress = mutableListOf<String>()
        directScenario({ path, req ->
            when (path) {
                GricApiClient.EP_GRIC_CHARGE_BOOKING ->
                    """{"code":"success","data":{"settings":[{"id":1,"sts":0,"startTime":"22:00","endTime":"06:00"},{"id":2,"sts":0,"startTime":"22:00","endTime":"06:00"}]}}"""
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW ->
                    """{"code":"success","data":{"model":"0","command":"stop","startTime":"22:00","endTime":"08:00"}}"""
                GricApiClient.EP_GRIC_CHARGE_SET_BOOKING_V2 -> {
                    writes.add(json.parseToJsonElement(req.body.readUtf8()).jsonObject)
                    """{"code":"success","data":{"sessionId":"S1"}}"""
                }
                GricApiClient.EP_GRIC_REMOTE_CONTROL_QUERY -> {
                    queriedSessionIds.add(req.requestUrl?.queryParameter("sessionId"))
                    if (queriedSessionIds.size == 1) """{"code":"success","data":{"serviceResult":"CMD_PROCESSING"}}"""
                    else """{"code":"success","data":{}}"""
                }
                else -> {
                    unexpectedCalls.add(path)
                    """{"code":"fail","message":"unexpected path"}"""
                }
            }
        }) { controller, _, _ ->
            val config = BookingChargeConfig(groupId = 2, observedGroup = true, enabled = true,
                startTime = "20:00", endTime = "07:00")
            val result = controller.setBookingCharge(config) { progress.add(it) }
            assertEquals("processing", result.commandStatus)
            assertTrue(result.message.contains("执行"))
            assertFalse(result.message.contains("已关闭"))
            assertTrue(progress.single().contains("执行"))
            assertEquals("busy", controller.setBookingCharge(config).commandStatus)
            assertTrue(unexpectedCalls.isEmpty())
            assertEquals(8, queriedSessionIds.size)
            assertEquals(setOf("S1"), queriedSessionIds.toSet())
            val rows = writes.single().getValue("bookingDetailSetting").jsonObject.getValue("settings").jsonArray
            assertEquals(JsonPrimitive(0), rows.first().jsonObject["sts"])
            assertEquals(JsonPrimitive(2), rows.last().jsonObject["id"])
            assertEquals(JsonPrimitive(1), rows.last().jsonObject["sts"])
            assertEquals(JsonPrimitive("20:00"), rows.last().jsonObject["startTime"])
        }
    }

    @Test
    fun delayedBookingReadbackCanConfirmWithoutRepostingAndStopsAfterVehicleChange() = runTest {
        for (changeVehicle in listOf(false, true)) {
            val polls = AtomicInteger()
            val writes = AtomicInteger()
            val waits = mutableListOf<String>()
            directScenario({ path, _ ->
                when (path) {
                    GricApiClient.EP_GRIC_CHARGE_BOOKING -> {
                        val sts = if (polls.get() >= 6) 1 else 0
                        """{"code":"success","data":{"settings":[{"id":2,"sts":$sts,"startTime":"22:00","endTime":"08:00"}]}}"""
                    }
                    GricApiClient.EP_GRIC_CHARGE_PLAN_NEW -> """{"code":"success","data":{}}"""
                    GricApiClient.EP_GRIC_REMOTE_CONTROL_QUERY -> when (polls.incrementAndGet()) {
                        1 -> """{"code":"503","message":"temporarily unavailable"}"""
                        6 -> """{"code":"success","data":{"serviceResult":"CMD_SUCCESS"}}"""
                        else -> """{"code":"success","data":{"serviceResult":"CMD_PROCESSING"}}"""
                    }
                    else -> {
                        writes.incrementAndGet()
                        """{"code":"success","data":{"sessionId":"S1"}}"""
                    }
                }
            }) { control, _, _ ->
                val result = control.setBookingCharge(BookingChargeConfig(groupId = 2, observedGroup = true)) {
                    waits.add(it)
                    if (changeVehicle) cacheStore.saveSnapshot(VehicleSnapshot(ok = true,
                        gricVehicleDetail = GricVehicleSummary(vin = "OTHER")))
                }
                assertEquals(1, waits.size)
                assertEquals(if (changeVehicle) "interrupted" else "verified", result.commandStatus)
                assertEquals(if (changeVehicle) 5 else 6, polls.get())
                assertEquals(1, writes.get())
            }
        }
    }

    @Test
    fun bookingBusyRejectionNeverTriggersAnotherProtocolOrImmediateResubmission() = runTest {
        val writes = mutableListOf<String>()
        directScenario({ path, _ ->
            when (path) {
                GricApiClient.EP_GRIC_CHARGE_BOOKING -> """{"code":"success","data":{"settings":[]}}"""
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW -> """{"code":"success","data":{}}"""
                else -> {
                    writes.add(path)
                    """{"code":"400","message":"当前已经有指令在执行"}"""
                }
            }
        }) { control, clock, _ ->
            val result = control.setBookingCharge(BookingChargeConfig())
            assertEquals("busy", result.commandStatus)
            assertFalse(result.ok)
            assertTrue(result.message.contains("指令"))
            val retry = control.setBookingCharge(BookingChargeConfig())
            assertFalse(retry.ok)
            assertEquals(listOf(GricApiClient.EP_GRIC_CHARGE_SET_BOOKING_V2), writes)
            val first = cacheStore.load().lastVehicleSnapshot!!
            cacheStore.saveSnapshot(VehicleSnapshot(ok = true, gricVehicleDetail = GricVehicleSummary(vin = "OTHER")))
            assertEquals("busy", control.setBookingCharge(BookingChargeConfig()).commandStatus)
            assertEquals(2, writes.size)
            cacheStore.saveSnapshot(first)
            assertEquals("busy", control.setBookingCharge(BookingChargeConfig()).commandStatus)
            assertEquals(2, writes.size)
            clock.local = clock.local.plusSeconds(31)
            control.setBookingCharge(BookingChargeConfig())
            assertEquals(3, writes.size)
        }
    }

    @Test
    fun bookingReadFailureStopsWritesAndParameterRejectionAllowsCorrection() = runTest {
        val writes = java.util.concurrent.CopyOnWriteArrayList<String>()
        var readCode = "503"
        directScenario({ path, _ ->
            when (path) {
                GricApiClient.EP_GRIC_CHARGE_BOOKING -> """{"code":"$readCode","data":{"settings":[]}}"""
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW -> """{"code":"success","data":{}}"""
                else -> {
                    writes.add(path)
                    if (writes.size == 1) """{"code":"400","message":"该时段不支持"}"""
                    else """{"code":"503","message":"temporarily unavailable"}"""
                }
            }
        }) { control, _, _ ->
            val config = BookingChargeConfig()
            for (code in listOf("503", "400", "1000B081")) {
                readCode = code
                assertTrue(control.setBookingCharge(config).message.contains("未下发"))
            }
            assertTrue(writes.isEmpty())
            readCode = "success"
            assertEquals("failed", control.setBookingCharge(config).commandStatus)
            val corrected = config.copy(startTime = "21:00")
            assertEquals("unconfirmed", control.setBookingCharge(corrected).commandStatus)
            assertEquals("busy", control.setBookingCharge(corrected).commandStatus)
            assertEquals(List(2) { GricApiClient.EP_GRIC_CHARGE_SET_BOOKING_V2 }, writes)
        }
    }

    @Test
    fun bookingBusyWithReferenceDoesNotFallBackOrRetry() = runTest {
        val writes = AtomicInteger()
        directScenario({ path, _ ->
            when (path) {
                GricApiClient.EP_GRIC_CHARGE_BOOKING -> """{"code":"success","data":{"settings":[]}}"""
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW -> """{"code":"success","data":{}}"""
                else -> {
                    writes.incrementAndGet()
                    """{"code":"1000B081","data":{"sessionId":"OTHER"}}"""
                }
            }
        }) { control, _, _ ->
            repeat(2) { assertEquals("busy", control.setBookingCharge(BookingChargeConfig()).commandStatus) }
            assertEquals(1, writes.get())
        }
    }

    @Test
    fun reopeningAfterRefreshKeepsTheSameDailyTimerEvenWithAnInactiveGroup() = runTest {
        lateinit var client: GricApiClient
        val writes = mutableListOf<Pair<String, JsonObject>>()
        var command = "start"
        directScenario({ path, req ->
            when (path) {
                GricApiClient.EP_GRIC_VEHICLE_STATUS_LATEST ->
                    """{"code":"success","data":{"vehicleStatus":{"electricVehicleStatus":{"chargerState":"0","isPluggedIn":false}}}}"""
                GricApiClient.EP_GRIC_CHARGE_BOOKING ->
                    """{"code":"success","data":{"settings":[{"id":1,"sts":0,"startTime":"22:00","endTime":"06:00"}]}}"""
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW -> if (req.requestUrl?.queryParameter("bizType") == "6")
                    """{"code":"success","data":{"timerId":"5","command":"$command","startTime":"21:30","endTime":"08:00","target":85}}"""
                else """{"code":"success","data":{"targetSoc":85}}"""
                GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1, GricApiClient.EP_GRIC_CHARGE_SET_BOOKING_V2 -> {
                    val body = json.parseToJsonElement(req.body.readUtf8()).jsonObject
                    writes.add(path to body)
                    command = body["command"]?.jsonPrimitive?.content ?: command
                    """{"code":"success","data":{}}"""
                }
                else -> """{"code":"success","data":{}}"""
            }
        }, onClient = { client = it }) { control, clock, _ ->
            fun controller() = VehicleController({ VehicleSnapshot(ok = true) }, client, configStore,
                stateStore, cacheStore, clock)
            val car = controller()
            val first = car.refreshFastStatus(ChargeReadMode.DAILY_V1).gricVehicleStatus!!.charging
            assertEquals("5", first.bookingTimerId)
            val stop = control.setBookingCharge(BookingChargeConfig(enabled = false,
                startTime = first.scheduledStart, endTime = first.scheduledEnd, observedTimerId = first.bookingTimerId))
            assertEquals("verified", stop.commandStatus)
            val afterStop = car.refreshFastStatus(ChargeReadMode.DAILY_V1).gricVehicleStatus!!.charging
            val restarted = controller().apply { loadCached() }
            val afterRefresh = restarted.refreshFastStatus().gricVehicleStatus!!.charging
            for (read in listOf(afterStop, afterRefresh)) {
                assertEquals(false, read.bookingEnabled)
                assertEquals("5", read.bookingTimerId)
                assertNull(read.bookingGroupId)
                assertEquals("21:30", read.scheduledStart)
                assertEquals("08:00", read.scheduledEnd)
            }
            val start = control.setBookingCharge(BookingChargeConfig(enabled = true,
                startTime = afterRefresh.scheduledStart, endTime = afterRefresh.scheduledEnd,
                observedTimerId = afterRefresh.bookingTimerId))
            assertEquals("verified", start.commandStatus)
            assertTrue(start.message, start.message.contains("开启"))
            assertTrue(stop.message, stop.message.contains("关闭"))
            assertEquals(listOf("stop", "start"), writes.map { it.second["command"]?.jsonPrimitive?.content })
            for ((path, body) in writes) {
                assertEquals(GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1, path)
                assertEquals("5", body["timerId"]?.jsonPrimitive?.content)
                assertEquals("85", body["target"]?.jsonPrimitive?.content)
                assertEquals("21:30", body["startTime"]?.jsonPrimitive?.content)
            }
        }
    }

    @Test
    fun reopeningInactiveGroupDoesNotChangeTheFirstGroupInstead() = runTest {
        lateinit var client: GricApiClient
        val writes = mutableListOf<JsonObject>()
        var settings = """[{"id":1,"sts":0,"startTime":"13:00","endTime":"14:00"},{"id":7,"sts":1,"startTime":"22:00","endTime":"06:00"}]"""
        directScenario({ path, req ->
            when (path) {
                GricApiClient.EP_GRIC_CHARGE_BOOKING -> """{"code":"success","data":{"settings":$settings}}"""
                GricApiClient.EP_GRIC_CHARGE_SET_BOOKING_V2 -> {
                    val body = json.parseToJsonElement(req.body.readUtf8()).jsonObject
                    writes.add(body)
                    settings = body.getValue("bookingDetailSetting").jsonObject.getValue("settings").toString()
                    """{"code":"success","data":{}}"""
                }
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW ->
                    """{"code":"success","data":{"timerId":"5","command":"stop","startTime":"21:30","endTime":"08:00"}}"""
                else -> """{"code":"success","data":{}}"""
            }
        }, onClient = { client = it }) { control, clock, _ ->
            val car = VehicleController({ VehicleSnapshot(ok = true) }, client, configStore, stateStore, cacheStore, clock)
            for (enable in listOf(false, true)) {
                val read = car.refreshFastStatus().gricVehicleStatus!!.charging
                assertEquals(!enable, read.bookingEnabled)
                assertEquals(7, read.bookingGroupId)
                val saved = control.setBookingCharge(BookingChargeConfig(enabled = enable, groupId = read.bookingGroupId!!,
                    observedGroup = true, startTime = read.scheduledStart, endTime = read.scheduledEnd))
                assertEquals("verified", saved.commandStatus)
            }
            assertEquals(listOf(0, 1), writes.map { body ->
                val groups = body.getValue("bookingDetailSetting").jsonObject.getValue("settings").jsonArray
                assertEquals(JsonPrimitive(0), groups.first().jsonObject["sts"])
                assertEquals(JsonPrimitive(7), groups.last().jsonObject["id"])
                groups.last().jsonObject.getValue("sts").jsonPrimitive.content.toInt()
            })
        }
    }

    @Test
    fun reopeningAnExplicitlyChosenTimerCannotBeVerifiedByAnAcknowledgementAlone() = runTest {
        val groups = """{"priorityToSoc":true,"settings":[{"id":7,"sts":0,"startTime":"13:00","endTime":"14:00"}]}"""
        val timers = """{"timerDataList":[{"timerId":"2","command":"stop","startTime":"21:30","endTime":"07:00"},{"timerId":"5","command":"stop","startTime":"22:00","endTime":"06:00"}]}"""
        val read = GricStatusParser.enrichChargingStatusWithMeta(VehicleGricStatus(),
            bookingChargeData = json.parseToJsonElement(groups), timerPlanData = json.parseToJsonElement(timers)).charging
        assertEquals(3, read.inactiveBookingOptions.size)
        val group = read.inactiveBookingOptions.single { it.observedGroup }
        assertEquals(7, group.groupId)
        assertTrue(group.priorityToSoc)
        val option = read.inactiveBookingOptions.single { it.observedTimerId == "5" }
        assertEquals(false, option.enabled)
        assertEquals("22:00", option.startTime)
        val writes = mutableListOf<Pair<String, JsonObject>>()
        directScenario({ path, req ->
            when (path) {
                GricApiClient.EP_GRIC_CHARGE_BOOKING -> """{"code":"success","data":$groups}"""
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW -> """{"code":"success","data":$timers}"""
                GricApiClient.EP_GRIC_REMOTE_CONTROL_QUERY -> """{"code":"success","data":{"serviceResult":"CMD_SUCCESS"}}"""
                else -> {
                    writes.add(path to json.parseToJsonElement(req.body.readUtf8()).jsonObject)
                    """{"code":"success","data":{"sessionId":"S1"}}"""
                }
            }
        }) { control, _, _ ->
            val result = control.setBookingCharge(option.copy(enabled = true))
            assertFalse(result.ok)
            assertEquals("unconfirmed", result.commandStatus)
            assertTrue(result.message, result.message.contains("每日定时器 5"))
            assertTrue(result.message, result.message.contains("已请求开启预约 22:00–06:00"))
            assertTrue(result.message, result.message.contains("预约已关闭"))
            val (path, body) = writes.single()
            assertEquals(GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1, path)
            assertEquals("start", body["command"]?.jsonPrimitive?.content)
            assertEquals("5", body["timerId"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun reopeningNeverUsesAnotherVehiclesHistoryOrOverridesANewActivePlan() {
        val cache = VehicleSnapshot(gricVehicleDetail = GricVehicleSummary(vin = "CAR_A"),
            gricVehicleStatus = VehicleGricStatus(charging = VehicleChargingStatus(bookingTimerId = "5")))
        fun read(vin: String, sts: Int) = GricStatusParser.enrichChargingStatusWithMeta(VehicleGricStatus(),
            bookingChargeData = json.parseToJsonElement("""{"settings":[{"id":7,"sts":$sts,"startTime":"13:00","endTime":"14:00"}]}"""),
            timerPlanData = json.parseToJsonElement("""{"timerId":"5","command":"stop"}"""),
            previousBooking = cache.bookingForVehicle(vin)).charging
        val stopped = read("CAR_A", 0)
        assertEquals("5", stopped.bookingTimerId)
        assertEquals("", stopped.scheduledStart)
        assertEquals(7, read("CAR_B", 0).bookingGroupId)
        val active = read("CAR_A", 1)
        assertTrue(active.inactiveBookingOptions.isEmpty())
        assertEquals(7, active.bookingGroupId)
        assertNull(active.bookingTimerId)
        assertEquals(true, active.bookingEnabled)
    }

    @Test
    fun reopeningCannotGuessWhenATimerIsMissingDuplicatedOrReplaced() = runTest {
        val writes = AtomicInteger()
        var slots = ""
        directScenario({ path, _ ->
            when (path) {
                GricApiClient.EP_GRIC_CHARGE_BOOKING -> """{"code":"success","data":{"settings":[{"id":1,"sts":0}]}}"""
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW -> """{"code":"success","data":{"timerDataList":[$slots]}}"""
                else -> {
                    writes.incrementAndGet()
                    """{"code":"success","data":{}}"""
                }
            }
        }) { control, _, _ ->
            val timer = """{"timerId":"5","command":"stop","startTime":"22:00","endTime":"06:00"}"""
            for (rows in listOf("", "$timer,$timer", timer.replace("5", "3"))) {
                slots = rows
                val result = control.setBookingCharge(BookingChargeConfig(enabled = true, observedTimerId = "5"))
                assertFalse(result.ok)
                assertTrue(result.message, result.message.contains("未下发"))
            }
            assertEquals(0, writes.get())
        }
    }

    @Test
    fun reopeningKeepsGroupAndTimerNumbersSeparateAndRejectsCompetingEdits() = runTest {
        var groupOn = 0
        var timerCommand = "stop"
        fun groups() = """{"settings":[{"id":5,"sts":$groupOn,"startTime":"20:00","endTime":"08:00"}]}"""
        fun timer() = """{"timerId":"5","command":"$timerCommand","startTime":"22:00","endTime":"06:00"}"""
        val read = GricStatusParser.enrichChargingStatusWithMeta(VehicleGricStatus(),
            bookingChargeData = json.parseToJsonElement(groups()), timerPlanData = json.parseToJsonElement(timer())).charging
        val group = read.inactiveBookingOptions.single { it.observedGroup }.copy(enabled = true)
        val daily = read.inactiveBookingOptions.single { it.observedTimerId != null }.copy(enabled = true)
        assertEquals("5", daily.observedTimerId)
        assertNull(group.observedTimerId)
        val writes = mutableListOf<String>()
        directScenario({ path, _ ->
            when (path) {
                GricApiClient.EP_GRIC_CHARGE_BOOKING -> """{"code":"success","data":${groups()}}"""
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW -> """{"code":"success","data":${timer()}}"""
                else -> {
                    writes.add(path)
                    if (path == GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1) timerCommand = "start" else groupOn = 1
                    """{"code":"success","data":{}}"""
                }
            }
        }) { control, _, _ ->
            groupOn = 1
            assertTrue(control.setBookingCharge(daily).message.contains("未下发"))
            groupOn = 0
            timerCommand = "start"
            assertTrue(control.setBookingCharge(group).message.contains("未下发"))
            assertTrue(writes.isEmpty())
            timerCommand = "stop"
            assertEquals("verified", control.setBookingCharge(daily).commandStatus)
            timerCommand = "stop"
            assertEquals("verified", control.setBookingCharge(group).commandStatus)
            assertEquals(listOf(GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1, GricApiClient.EP_GRIC_CHARGE_SET_BOOKING_V2), writes)
        }
    }

    @Test
    fun reopeningUsesTheStoppedTimersOwnReadbackInsteadOfItsOldMirror() {
        val read = GricStatusParser.enrichChargingStatusWithMeta(VehicleGricStatus(),
            chargingPlanData = json.parseToJsonElement("""{"timerId":"5","command":"start","startTime":"20:00","endTime":"06:00"}"""),
            timerPlanData = json.parseToJsonElement("""{"timerId":"5","command":"stop","startTime":"22:00","endTime":"07:00"}""")).charging
        assertEquals(false, read.bookingEnabled)
        assertEquals("5", read.bookingTimerId)
        assertEquals("22:00", read.scheduledStart)
        assertEquals("07:00", read.scheduledEnd)
    }

    @Test
    fun reopeningAGroupNeedsTheSameUniqueGroupIdOnReadback() = runTest {
        val writes = AtomicInteger()
        val reads = AtomicInteger()
        val group = """{"id":7,"sts":1,"startTime":"22:00","endTime":"08:00"}"""
        directScenario({ path, _ ->
            when (path) {
                GricApiClient.EP_GRIC_CHARGE_BOOKING -> when (reads.getAndIncrement()) {
                    0 -> """{"code":"success","data":{"settings":[{"id":7,"sts":0}]}}"""
                    1 -> """{"code":"success","data":{"settings":[{"sts":1,"startTime":"22:00","endTime":"08:00"}]}}"""
                    else -> """{"code":"success","data":{"settings":[$group,$group]}}"""
                }
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW -> """{"code":"success","data":{}}"""
                else -> {
                    writes.incrementAndGet()
                    """{"code":"success","data":{}}"""
                }
            }
        }) { control, _, _ ->
            val result = control.setBookingCharge(BookingChargeConfig(groupId = 7, observedGroup = true))
            assertEquals("unconfirmed", result.commandStatus)
            assertTrue(result.message.contains("未读到同一条预约"))
            assertTrue(reads.get() >= 3)
            assertEquals(1, writes.get())
        }
    }

    @Test
    fun reopeningFromColdStartCanSelectTheOnlyIdentifiablePlanDespiteMalformedGroups() = runTest {
        val group = """{"id":1,"sts":0,"startTime":"13:00","endTime":"14:00"}"""
        for (rows in listOf("$group,$group", """{"sts":0,"startTime":"13:00","endTime":"14:00"}""")) {
            lateinit var client: GricApiClient
            val writes = mutableListOf<Pair<String, JsonObject>>()
            directScenario({ path, req ->
                when (path) {
                    GricApiClient.EP_GRIC_VEHICLE_STATUS_LATEST ->
                        """{"code":"success","data":{"vehicleStatus":{"electricVehicleStatus":{"chargerState":"0","isPluggedIn":false}}}}"""
                    GricApiClient.EP_GRIC_CHARGE_BOOKING -> """{"code":"success","data":{"settings":[$rows]}}"""
                    GricApiClient.EP_GRIC_CHARGE_PLAN_NEW -> if (req.requestUrl?.queryParameter("bizType") == "6") {
                        val command = if (writes.isEmpty()) "stop" else "start"
                        """{"code":"success","data":{"timerId":"5","command":"$command","startTime":"22:00","endTime":"06:00"}}"""
                    } else """{"code":"success","data":{}}"""
                    GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1, GricApiClient.EP_GRIC_CHARGE_SET_BOOKING_V2 -> {
                        writes.add(path to json.parseToJsonElement(req.body.readUtf8()).jsonObject)
                        """{"code":"success","data":{}}"""
                    }
                    else -> """{"code":"success","data":{}}"""
                }
            }, onClient = { client = it }) { control, _, _ ->
                val vehicle = cacheStore.load().lastVehicleSnapshot!!.gricVehicleDetail!!
                val read = client.fetchFastVehicleStatus(configStore.load().gricSecret, vehicle = vehicle)
                val option = read.vehicleStatus!!.charging.inactiveBookingOptions.single()
                assertEquals("5", option.observedTimerId)
                assertFalse(option.observedGroup)
                assertEquals("22:00", option.startTime)
                assertTrue(writes.isEmpty())
                val saved = control.setBookingCharge(option.copy(enabled = true))
                assertEquals("verified", saved.commandStatus)
                assertEquals(GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1, writes.single().first)
                assertEquals("5", writes.single().second["timerId"]?.jsonPrimitive?.content)
            }
        }
    }

    @Test
    fun writeTargetsActiveDailyTimerOncePreservingTimerAndSocThenVerifiesIt() = runTest {
        val calls = mutableListOf<Pair<String, String>>()
        val dailyReads = AtomicInteger()
        directScenario({ path, req ->
            when (path) {
                GricApiClient.EP_GRIC_CHARGE_BOOKING ->
                    """{"code":"success","data":{"settings":[{"id":1,"sts":0,"startTime":"22:00","endTime":"06:00"}]}}"""
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW -> {
                    val old = dailyReads.incrementAndGet() <= 2
                    val start = if (old) "21:00" else "22:00"
                    val end = if (old) "08:00" else "06:00"
                    """{"code":"success","data":{"timerId":"5","target":"90","startTime":"$start","endTime":"$end","command":"start"}}"""
                }
                GricApiClient.EP_GRIC_REMOTE_CONTROL_QUERY -> """{"code":"success","data":{"serviceResult":"CMD_SUCCESS"}}"""
                else -> {
                    calls.add(path to req.body.readUtf8())
                    """{"code":"success","data":{"sessionId":"timer-saved"}}"""
                }
            }
        }) { control, _, _ ->
            val result = control.setBookingCharge(BookingChargeConfig(startTime = "22:00", endTime = "06:00"))
            assertTrue(result.message, result.ok)
            assertEquals("verified", result.commandStatus)
            assertEquals("v1", result.protocolVersion)
            assertEquals(3, dailyReads.get())
            val (path, body) = calls.single()
            assertEquals(GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1, path)
            val payload = json.parseToJsonElement(body).jsonObject
            for ((k, v) in mapOf("timerId" to "5", "command" to "start", "target" to "90",
                "startTime" to "22:00", "endTime" to "06:00")) assertEquals(v, payload[k]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun whenTypeOneOnlyHasSocUseTheTimerReadForFastStatusWriteAndConfirmation() = runTest {
        lateinit var client: GricApiClient
        val writes = mutableListOf<Pair<String, String>>()
        val types = mutableListOf<String?>()
        directScenario({ path, req ->
            when (path) {
                GricApiClient.EP_GRIC_VEHICLE_STATUS_LATEST ->
                    """{"code":"success","data":{"vehicleStatus":{"electricVehicleStatus":{"chargerState":"6"}}}}"""
                GricApiClient.EP_GRIC_CHARGE_BOOKING ->
                    """{"code":"success","data":{"settings":[{"id":1,"sts":0,"startTime":"22:00","endTime":"06:00"}]}}"""
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW -> {
                    val type = req.requestUrl?.queryParameter("bizType")
                    types.add(type)
                    when {
                        type == "1" -> """{"code":"success","data":{"bizType":1,"soc":1000,"active":true}}"""
                        writes.isEmpty() -> """{"code":"success","data":{"bizType":6,"isHealthChargeOpen":1,"timerId":"4","command":"start","startTime":"2100","endTime":"0800"}}"""
                        else -> """{"code":"success","data":{"bizType":6,"isHealthChargeOpen":1,"timerId":"4","command":"start","startTime":"22:00","endTime":"06:00"}}"""
                    }
                }
                GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1, GricApiClient.EP_GRIC_CHARGE_SET_BOOKING_V2 -> {
                    writes.add(path to req.body.readUtf8())
                    """{"code":"success","data":{}}"""
                }
                else -> """{"code":"success","data":{}}"""
            }
        }, onClient = { client = it }) { controller, _, _ ->
            val vehicle = cacheStore.load().lastVehicleSnapshot!!.gricVehicleDetail!!
            val snap = client.fetchFastVehicleStatus(configStore.load().gricSecret, vehicle = vehicle)
            val chg = snap.vehicleStatus!!.charging
            assertEquals(true, chg.healthChargingActive)
            assertEquals(true, chg.bookingEnabled)
            assertEquals("21:00", chg.scheduledStart)
            assertEquals("08:00", chg.scheduledEnd)
            assertTrue(chg.chargeReadbackSummary.contains("22:00–06:00 关闭"))
            assertTrue(chg.chargeReadbackSummary.contains("21:00–08:00 开启"))
            assertTrue(writes.isEmpty())
            val result = controller.setBookingCharge(BookingChargeConfig(startTime = "22:00", endTime = "06:00"))
            assertEquals("verified", result.commandStatus)
            assertEquals(listOf("1", "6", "1", "6", "6"), types)
            assertEquals(GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1, writes.single().first)
            val body = json.parseToJsonElement(writes.single().second).jsonObject
            assertEquals("4", body["timerId"]?.jsonPrimitive?.content)
            assertEquals("6", body["bizType"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun pullRefreshCacheReloadAndUnpluggedFastRefreshKeepAnActiveDailyWindow() = runTest {
        lateinit var client: GricApiClient
        val writeCount = AtomicInteger()
        val timerReads = AtomicInteger()
        directScenario({ path, req ->
            when (path) {
                GricApiClient.EP_GRIC_FAVORITE_VEHICLES ->
                    """{"code":"success","data":[{"vin":"L6T79999X9P000001","defaultCarFlag":true,"tspPlatform":"3"}]}"""
                GricApiClient.EP_GRIC_VEHICLE_DETAIL ->
                    """{"code":"success","data":{"vin":"L6T79999X9P000001","modelName":"领克07 EM-P"}}"""
                GricApiClient.EP_GRIC_VEHICLE_STATUS_LATEST ->
                    """{"code":"success","data":{"vehicleStatus":{"additionalVehicleStatus":{"electricVehicleStatus":{"chargerState":"0","isPluggedIn":false}}}}}"""
                GricApiClient.EP_GRIC_VEHICLE_STATUS_QRVS ->
                    """{"code":"success","data":{"chargerState":"31","chargePower":45}}"""
                GricApiClient.EP_GRIC_CHARGE_BOOKING ->
                    """{"code":"success","data":{"bookingDetailSetting":{"settings":[]}}}"""
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW -> if (req.requestUrl?.queryParameter("bizType") == "6") {
                    timerReads.incrementAndGet()
                    """{"code":"success","data":{"chargingPlan":{"healthChargingActive":true,"timerId":"3","command":"start","startTime":"21:00","endTime":"08:00"}}}"""
                } else """{"code":"success","data":{"targetSoc":100}}"""
                GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1, GricApiClient.EP_GRIC_CHARGE_SET_BOOKING_V2,
                GricApiClient.EP_GRIC_REMOTE_CONTROL -> {
                    writeCount.incrementAndGet()
                    """{"code":"success","data":{}}"""
                }
                else -> """{"code":"success","data":{}}"""
            }
        }, onClient = { client = it }) { _, clock, _ ->
            fun controller() = VehicleController(
                fetchLayer1Snapshot = { VehicleSnapshot(ok = true) },
                gricApiClient = client, configStore = configStore, stateStore = stateStore,
                vehicleCacheStore = VehicleCacheStore(File(tempFolder.root, "vehicle_cache.json"), fakeCipher),
                clock = clock
            )
            val first = controller().refreshSnapshot(forceRefresh = true)
            assertTrue(first.errorMessage, first.ok)
            assertEquals("ok", first.gricStatus)
            val restarted = controller()
            restarted.loadCached()
            val cached = restarted.uiState.value.snapshot!!
            val fast = restarted.refreshFastStatus()
            for (stage in listOf(first, cached, fast)) {
                assertTrue(stage.errorMessage, stage.ok)
                val charging = stage.gricVehicleStatus!!.charging
                assertEquals(true, charging.bookingEnabled)
                assertEquals(true, charging.healthChargingActive)
                assertEquals(false, charging.isPluggedIn)
                assertEquals(false, charging.isCharging)
                assertEquals(false, charging.isScheduledCharging)
                assertEquals("unplugged", charging.chargePhaseCode)
                assertEquals("未插枪", charging.chargeStatusLabel)
                assertNull(charging.powerKw)
                assertEquals("21:00", charging.scheduledStart)
                assertEquals("08:00", charging.scheduledEnd)
                assertTrue(charging.chargeReadbackSummary.contains("健康充电 · 开启"))
            }
            assertEquals(2, timerReads.get())
            assertEquals(0, writeCount.get())
        }
    }

    @Test
    fun contradictoryHealthReadbacksDoNotForceTheSwitchOff() {
        val status = VehicleGricStatus(charging = VehicleChargingStatus(healthChargingActive = false))
        val actual = GricStatusParser.enrichChargingStatusWithMeta(
            status, qrvsData = json.parseToJsonElement("""{"isHealthChargeOpen":1,"vin":"PRIVATE","phone":"DUMMY"}""")
        ).charging
        assertNull(actual.healthChargingActive)
        assertTrue(actual.chargeReadbackSummary.contains("不一致"))
        assertFalse(actual.chargeReadbackSummary.contains("PRIVATE"))
        assertFalse(actual.chargeReadbackSummary.contains("DUMMY"))
    }

    @Test
    fun vehicleChangeBetweenBookingReadAndWriteDoesNotModifyAnotherVehicle() = runTest {
        val posts = AtomicInteger()
        directScenario({ path, _ ->
            if (path == GricApiClient.EP_GRIC_CHARGE_BOOKING) {
                cacheStore.saveSnapshot(VehicleSnapshot(ok = true, gricVehicleDetail = GricVehicleSummary(vin = "OTHER")))
                """{"code":"success","data":{"settings":[{"id":1,"sts":1,"startTime":"21:00","endTime":"08:00"}]}}"""
            } else {
                posts.incrementAndGet()
                """{"code":"success","data":{}}"""
            }
        }) { controller, _, _ ->
            val result = controller.setBookingCharge(BookingChargeConfig(startTime = "22:00", endTime = "06:00"))
            assertFalse(result.ok)
            assertTrue(result.message.contains("车辆"))
            assertEquals(0, posts.get())
        }
    }

    @Test
    fun capabilityAndSocPriorityDoNotImplyAnEnabledHealthSwitch() {
        val charging = GricStatusParser.enrichChargingStatusWithMeta(
            status = VehicleGricStatus(),
            chargingPlanData = json.parseToJsonElement("""{"healthChargingSupported":true,"active":true}"""),
            bookingChargeData = json.parseToJsonElement("""{"priorityToSoc":true,"settings":[]}""")
        ).charging
        assertNull(charging.healthChargingActive)
        assertTrue(charging.healthChargingSupported == true)
        val read = GricStatusParser.enrichChargingStatusWithMeta(
            status = VehicleGricStatus(),
            chargingPlanData = json.parseToJsonElement("""{"chargingPlan":{"isHealthChargeOpen":{"value":"1"}}}""")
        ).charging
        assertEquals(true, read.healthChargingActive)
    }

    @Test
    fun bookingReadsExistingGroupAndVerifiesAfterDelayedPropagationWithoutReposting() = runTest {
        val requests = mutableListOf<String>()
        val reads = AtomicInteger()
        directScenario({ path, request ->
            when (path) {
                GricApiClient.EP_GRIC_CHARGE_BOOKING -> {
                    val start = if (reads.incrementAndGet() >= 3) "23:20:00" else "21:00:00"
                    """{"code":"success","data":{"bookingDetailSetting":{"priorityToSoc":true,"settings":[{"id":1,"startTime":"00:00","endTime":"01:00","sts":0},{"id":7,"startTime":"$start","endTime":"06:30:00","sts":"1"}]}}}"""
                }
                GricApiClient.EP_GRIC_CHARGE_SET_BOOKING_V2, GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1 -> {
                    requests.add(request.body.readUtf8())
                    """{"code":"success","data":{"sessionId":"S1"}}"""
                }
                else -> """{"code":"success","data":{"serviceResult":"CMD_SUCCESS"}}"""
            }
        }) { controller, _, _ ->
            val result = controller.setBookingCharge(BookingChargeConfig(startTime = "23:20", endTime = "06:30", priorityToSoc = true))
            assertTrue(result.message, result.ok)
            assertEquals("verified", result.commandStatus)
            assertEquals(3, reads.get())
            assertTrue(requests.single().contains(""""id":7,"startTime":"23:20""""))
            assertTrue(requests.single().contains(""""id":1,"startTime":"00:00","endTime":"01:00","sts":0"""))
        }
    }

    @Test
    fun bookingDoesNotCallAnOldWindowSuccessEvenIfSessionFinished() = runTest {
        val writes = AtomicInteger()
        directScenario({ path, _ ->
            when (path) {
                GricApiClient.EP_GRIC_CHARGE_BOOKING ->
                    """{"code":"success","data":{"settings":[{"id":4,"startTime":"22:00","endTime":"06:00","sts":1}]}}"""
                GricApiClient.EP_GRIC_REMOTE_CONTROL_QUERY -> """{"code":"success","data":{"serviceResult":"CMD_SUCCESS"}}"""
                else -> {
                    writes.incrementAndGet()
                    """{"code":"success","data":{"sessionId":"S1"}}"""
                }
            }
        }) { controller, _, _ ->
            val result = controller.setBookingCharge(BookingChargeConfig(startTime = "23:00", endTime = "06:00"))
            assertFalse(result.ok)
            assertEquals("unconfirmed", result.commandStatus)
            assertTrue(result.message.contains("22:00"))
            assertEquals(1, writes.get())
        }
    }

    @Test
    fun singleReservationUsesOnlyOneOffApiAndReportsExplicitRejection() = runTest {
        val writes = mutableListOf<Pair<String, String>>()
        directScenario({ path, request ->
            if (path == GricApiClient.EP_GRIC_REMOTE_CONTROL_QUERY) {
                """{"code":"success","data":{"serviceResult":"CMD_FAIL","message":"车辆未就绪"}}"""
            } else {
                writes.add(path to request.body.readUtf8())
                """{"code":"success","data":{"taskId":"S2"}}"""
            }
        }) { controller, _, _ ->
            val result = controller.setBookingCharge(BookingChargeConfig(repeat = false))
            assertFalse(result.ok)
            assertEquals("failed", result.commandStatus)
            assertTrue(result.message.contains("车辆未就绪"))
            assertEquals(GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1, writes.single().first)
            assertTrue(writes.single().second.contains(""""scheduledTime":"22:00""""))
        }
    }

    @Test
    fun readsActualHealthStatusAcrossDifferentVehicleBlocksWithoutGuessingAFlag() {
        for ((raw, expected) in listOf("1.0" to true, "0.0" to false, "HEALTH_CHARGING_ACTIVE" to true,
            "HEALTH_CHARGING_INACTIVE" to false, "2" to null, "255" to null)) {
            val data = json.parseToJsonElement(
                """{"data":{"vehicleStatus":{"additionalVehicleStatus":{"powerManagement":{"healthChargingActive":{"value":"$raw"}}}}}}"""
            ).jsonObject
            val chg = GricStatusParser.parseGricVehicleStatus(data).charging
            assertEquals(raw, expected, chg.healthChargingActive)
        }
        val result = GricStatusParser.enrichChargingStatusWithMeta(
            VehicleGricStatus(), qrvsData = json.parseToJsonElement(
                """{"nested":{"parts":[{"healthChargingActive":0}]}}"""
            )
        )
        assertEquals(false, result.charging.healthChargingActive)
        val unsupported = GricStatusParser.parseGricVehicleStatus(json.parseToJsonElement(
            """{"vehicleStatus":{"commands":[{"healthChargingActive":true}],"settings":{"active":1},"healthChargingSupported":true}}"""
        ).jsonObject)
        assertNull(unsupported.charging.healthChargingActive)
    }

    @Test
    fun plugInReservationMustNotConfirmAnOldClockOrExposeItAsFixed() {
        val raw = json.parseToJsonElement(
            """{"command":"start","timerId":"3","isPlugInGunCharging":true,"startTime":"21:00","endTime":"08:00"}"""
        )
        val active = GricStatusParser.enrichChargingStatusWithMeta(
            VehicleGricStatus(), chargingPlanData = raw
        ).charging
        assertEquals(true, active.bookingEnabled)
        assertEquals("", active.scheduledStart)
        assertEquals("08:00", active.scheduledEnd)
        assertTrue(active.chargeReadbackSummary.contains("插枪"))
        assertFalse(ChargeBookings.parsePlan(raw)!!.primary!!.matches(
            BookingChargeConfig(startTime = "21:00", endTime = "08:00")
        ))
        val midnight = ChargeBookings.parsePlan(json.parseToJsonElement(
            """{"command":"start","startTime":"00:00","endTime":"08:00"}"""
        ))
        assertEquals("00:00", midnight?.primary?.start)
    }

    @Test
    fun editingTheTimerAt2130UsesItsOwnFieldsAndWaitsForAnActualFixedStart() = runTest {
        val written = mutableListOf<String>()
        val after = AtomicInteger()
        lateinit var client: GricApiClient
        directScenario({ path, req ->
            when (path) {
                GricApiClient.EP_GRIC_VEHICLE_STATUS_LATEST ->
                    """{"code":"success","data":{"vehicleStatus":{"electricVehicleStatus":{"chargerState":"6"}}}}"""
                GricApiClient.EP_GRIC_CHARGE_BOOKING ->
                    """{"code":"success","data":{"settings":[{"id":1,"sts":0,"startTime":"22:00","endTime":"06:00"}]}}"""
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW -> when {
                    req.requestUrl?.queryParameter("bizType") == "1" ->
                        """{"code":"success","data":{"timerId":"2","startTime":"21:00","endTime":"08:00","command":"start"}}"""
                    written.isEmpty() ->
                        """{"code":"success","data":{"bizType":6,"timerId":"4","target":"85","command":"start","startTime":"21:00:00","endTime":"08:00:00","isPlugInGunCharging":true,"vin":"PRIVATE","phone":"DUMMY"}}"""
                    after.incrementAndGet() <= 3 ->
                        """{"code":"success","data":{"timerId":"4","command":"start","isPlugInGunCharging":true,"startTime":"21:30:00","endTime":"08:00:00"}}"""
                    else ->
                        """{"code":"success","data":{"timerId":"4","command":"start","isPlugInGunCharging":false,"startTime":"21:30:00","endTime":"08:00:00"}}"""
                }
                GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1, GricApiClient.EP_GRIC_CHARGE_SET_BOOKING_V2 -> {
                    written.add(req.body.readUtf8())
                    """{"code":"success","data":{}}"""
                }
                else -> """{"code":"success","data":{}}"""
            }
        }, onClient = { client = it }) { control, _, _ ->
            val car = cacheStore.load().lastVehicleSnapshot!!.gricVehicleDetail!!
            val first = client.fetchFastVehicleStatus(configStore.load().gricSecret, vehicle = car).vehicleStatus!!.charging
            assertTrue(first.bookingStartOnPlug)
            assertEquals("", first.scheduledStart)
            assertTrue(first.chargeReadbackSummary.contains("插枪后开始"))
            assertTrue(first.chargeReadbackSummary.contains("21:00"))
            assertFalse(first.chargeReadbackSummary.contains("PRIVATE"))
            assertFalse(first.chargeReadbackSummary.contains("DUMMY"))
            val saved = control.setBookingCharge(BookingChargeConfig(startTime = "21:30", endTime = "08:00"))
            assertEquals("verified", saved.commandStatus)
            assertEquals(4, after.get())
            val payload = json.parseToJsonElement(written.single()).jsonObject
            assertEquals("4", payload["timerId"]?.jsonPrimitive?.content)
            assertEquals("85", payload["target"]?.jsonPrimitive?.content)
            assertEquals("21:30:00", payload["startTime"]?.jsonPrimitive?.content)
            assertEquals("08:00:00", payload["endTime"]?.jsonPrimitive?.content)
            assertEquals(JsonPrimitive(false), payload["isPlugInGunCharging"])
            assertFalse(payload.containsKey("vin"))
            assertFalse(payload.containsKey("phone"))
        }
    }

    @Test
    fun aDifferentTimerWithTheRequestedClockCannotConfirmTheWrite() = runTest {
        val writes = mutableListOf<String>()
        directScenario({ path, req ->
            when (path) {
                GricApiClient.EP_GRIC_CHARGE_BOOKING -> """{"code":"success","data":{"settings":[]}}"""
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW -> if (writes.isEmpty()) {
                    """{"code":"success","data":{"timerId":"5","model":"2","command":"start","startTime":"2100","endTime":"0800"}}"""
                } else {
                    """{"code":"success","data":{"timerId":"3","command":"start","startTime":"2130","endTime":"0800"}}"""
                }
                else -> {
                    writes.add(req.body.readUtf8())
                    """{"code":"success","data":{}}"""
                }
            }
        }) { control, _, _ ->
            val saved = control.setBookingCharge(BookingChargeConfig(startTime = "21:30", endTime = "08:00"))
            assertFalse(saved.ok)
            assertEquals("unconfirmed", saved.commandStatus)
            assertTrue(saved.message.contains("21:30"))
            val body = json.parseToJsonElement(writes.single()).jsonObject
            assertEquals("2", body["model"]?.jsonPrimitive?.content)
            assertEquals("2130", body["startTime"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun v2PlugInSwitchAndOtherWindowsSurviveFixedStartEditsOrDisabling() {
        val raw = json.parseToJsonElement(
            """{"settings":[{"id":7,"sts":1,"startTime":"21:00","endTime":"08:00","isPlugInGunCharging":"1"},{"id":3,"sts":0,"startTime":"13:00","endTime":"14:00"}]}"""
        )
        val groups = ChargeBookings.parse(raw)!!
        fun first(config: BookingChargeConfig): JsonObject {
            val payload = json.parseToJsonElement(groups.v2Payload(config)).jsonObject
            val slots = payload["bookingDetailSetting"]!!.jsonObject["settings"]!!.jsonArray
            assertEquals(raw.jsonObject["settings"]!!.jsonArray.last(), slots.last())
            return slots.first().jsonObject
        }
        val edit = first(BookingChargeConfig(startTime = "21:30", endTime = "08:00"))
        assertEquals("21:30", edit["startTime"]?.jsonPrimitive?.content)
        assertEquals(JsonPrimitive("0"), edit["isPlugInGunCharging"])
        val stop = first(BookingChargeConfig(enabled = false, startTime = "", endTime = "08:00"))
        assertEquals(JsonPrimitive("1"), stop["isPlugInGunCharging"])
        assertEquals(JsonPrimitive("21:00"), stop["startTime"])
        assertEquals(JsonPrimitive(0), stop["sts"])
    }

    @Test
    fun aTimerWithOnlyAnEndMustNotBeReplacedByAnOldStartOrAnInactiveV2Group() = runTest {
        val standard = """{"timerId":"2","command":"start","startTime":"21:00","endTime":"08:00"}"""
        val partial = """{"chargingPlan":null,"cycleChargingPlan":{"timerId":"4","command":"start","startTime":"","endTime":"08:00"}}"""
        val first = GricStatusParser.enrichChargingStatusWithMeta(VehicleGricStatus(),
            chargingPlanData = json.parseToJsonElement(standard),
            timerPlanData = json.parseToJsonElement(partial)).charging
        assertEquals("4", first.bookingTimerId)
        assertEquals("", first.scheduledStart)
        assertEquals("08:00", first.scheduledEnd)
        assertFalse(first.bookingStartOnPlug)
        assertTrue(first.chargeReadbackSummary.contains("开始方式待确认"))
        val writes = mutableListOf<String>()
        directScenario({ path, req ->
            when (path) {
                GricApiClient.EP_GRIC_CHARGE_BOOKING ->
                    """{"code":"success","data":{"settings":[{"id":1,"sts":0,"startTime":"22:00","endTime":"06:00"}]}}"""
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW -> when {
                    req.requestUrl?.queryParameter("bizType") == "1" -> """{"code":"success","data":$standard}"""
                    writes.isEmpty() -> """{"code":"success","data":$partial}"""
                    else -> """{"code":"success","data":{"timerId":"4","command":"start","startTime":"21:30","endTime":"08:00"}}"""
                }
                GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1 -> {
                    writes.add(req.body.readUtf8())
                    """{"code":"success","data":{}}"""
                }
                else -> """{"code":"500","message":"unexpected route"}"""
            }
        }) { control, _, _ ->
            val result = control.setBookingCharge(BookingChargeConfig(
                startTime = "21:30", endTime = "08:00", observedTimerId = first.bookingTimerId
            ))
            assertEquals("verified", result.commandStatus)
            val body = json.parseToJsonElement(writes.single()).jsonObject
            assertEquals("4", body["timerId"]?.jsonPrimitive?.content)
            assertEquals("21:30", body["startTime"]?.jsonPrimitive?.content)
            assertFalse(body.containsKey("isPlugInGunCharging"))
        }
    }

    @Test
    fun changingAPlanOnAnotherPhoneCannotRedirectThePendingEdit() = runTest {
        for (daily in listOf(true, false)) {
            val writes = AtomicInteger()
            directScenario({ path, _ ->
                when (path) {
                    GricApiClient.EP_GRIC_CHARGE_BOOKING -> if (daily) """{"code":"success","data":{"settings":[]}}"""
                    else """{"code":"success","data":{"settings":[{"id":7,"sts":1,"startTime":"21:00","endTime":"08:00"}]}}"""
                    GricApiClient.EP_GRIC_CHARGE_PLAN_NEW ->
                        """{"code":"success","data":{"timerId":"5","command":"start","startTime":"21:00","endTime":"08:00"}}"""
                    else -> {
                        writes.incrementAndGet()
                        """{"code":"success","data":{}}"""
                    }
                }
            }) { control, _, _ ->
                val edit = BookingChargeConfig(startTime = "21:30", endTime = "08:00", groupId = 2,
                    observedGroup = !daily, observedTimerId = if (daily) "4" else null)
                val result = control.setBookingCharge(edit)
                assertFalse(result.ok)
                assertTrue(result.message.contains("未下发"))
                assertEquals(0, writes.get())
            }
        }
    }

    @Test
    fun disablingEndOnlyPlugInTimerDoesNotManufactureAStartOrEnableAnotherGroup() = runTest {
        val writes = mutableListOf<String>()
        directScenario({ path, req ->
            when (path) {
                GricApiClient.EP_GRIC_CHARGE_BOOKING -> """{"code":"success","data":{"settings":[]}}"""
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW -> {
                    val mode = if (writes.isEmpty()) "start" else "stop"
                    """{"code":"success","data":{"timerId":"5","command":"$mode","isPlugInGunCharging":1,"endTime":"08:00"}}"""
                }
                GricApiClient.EP_GRIC_CHARGE_SET_PLAN_V1 -> {
                    writes.add(req.body.readUtf8())
                    """{"code":"success","data":{}}"""
                }
                else -> """{"code":"500","message":"unexpected request"}"""
            }
        }) { control, _, _ ->
            val result = control.setBookingCharge(BookingChargeConfig(
                enabled = false, startTime = "", endTime = "08:00", observedTimerId = "5"
            ))
            assertEquals("verified", result.commandStatus)
            val sent = json.parseToJsonElement(writes.single()).jsonObject
            assertEquals(JsonPrimitive(1), sent["isPlugInGunCharging"])
            assertEquals("stop", sent["command"]?.jsonPrimitive?.content)
            assertFalse(sent.containsKey("startTime"))
            assertFalse(sent.containsKey("scheduledTime"))
        }
    }

    @Test
    fun plugInTimerCreatedOnWriteOverridesAnApparentlyConfirmedStandardClock() = runTest {
        val writes = AtomicInteger()
        directScenario({ path, req ->
            when (path) {
                GricApiClient.EP_GRIC_CHARGE_BOOKING -> """{"code":"success","data":{"settings":[]}}"""
                GricApiClient.EP_GRIC_CHARGE_PLAN_NEW -> when {
                    req.requestUrl?.queryParameter("bizType") == "6" && writes.get() == 0 ->
                        """{"code":"success","data":{}}"""
                    req.requestUrl?.queryParameter("bizType") == "6" ->
                        """{"code":"success","data":{"timerId":"5","command":"start","isPlugInGunCharging":1,"endTime":"08:00"}}"""
                    writes.get() == 0 ->
                        """{"code":"success","data":{"timerId":"5","command":"start","startTime":"21:00","endTime":"08:00"}}"""
                    else ->
                        """{"code":"success","data":{"timerId":"5","command":"start","startTime":"21:30","endTime":"08:00"}}"""
                }
                else -> {
                    writes.incrementAndGet()
                    """{"code":"success","data":{}}"""
                }
            }
        }) { control, _, _ ->
            val result = control.setBookingCharge(BookingChargeConfig(startTime = "21:30", endTime = "08:00", observedTimerId = "5"))
            assertFalse(result.ok)
            assertEquals("unconfirmed", result.commandStatus)
            assertTrue(result.message.contains("插枪后开始"))
            assertTrue(result.message.contains("21:30"))
            assertEquals(1, writes.get())
        }
    }

    @Test
    fun healthSignalsFromWidgetAndSameBlockConflictsAreReportedWithoutIdentifiers() {
        val widget = json.parseToJsonElement("""{"data":{"power":{"isHealthChargeOpen":"0","phone":"DUMMY"}}}""")
        val fromWidget = GricStatusParser.enrichChargingStatusWithMeta(VehicleGricStatus(), widgetStatusData = widget).charging
        assertEquals(false, fromWidget.healthChargingActive)
        assertFalse(fromWidget.chargeReadbackSummary.contains("DUMMY"))
        val conflict = GricStatusParser.enrichChargingStatusWithMeta(VehicleGricStatus(), widgetStatusData =
            json.parseToJsonElement("""{"healthChargingActive":true,"isHealthChargeOpen":false}""")).charging
        assertNull(conflict.healthChargingActive)
        assertTrue(conflict.healthChargingSignal.contains("不一致"))
    }

    @Test
    fun pendingHealthReceiptRetainsActionAndOnlyQueriesTheSameSession() = runTest {
        val posts = AtomicInteger()
        val sessions = mutableListOf<String?>()
        directScenario({ path, req ->
            if (path == GricApiClient.EP_GRIC_REMOTE_CONTROL_QUERY) {
                sessions += req.requestUrl?.queryParameter("sessionId")
                when (sessions.size) {
                    in 1..5 -> """{"code":"success","data":{"serviceStatus":"serviceProcessingStarted"}}"""
                    6 -> """{"code":"500","message":"temporary error"}"""
                    else -> """{"code":"success","data":{"serviceResult":"CMD_SUCCESS"}}"""
                }
            } else {
                posts.incrementAndGet()
                """{"code":"success","data":{},"sessionId":"health-job"}"""
            }
        }) { controller, _, _ ->
            val initial = controller.executeAction("health_charge_start")
            assertTrue(initial.ok)
            assertEquals("processing", initial.commandStatus)
            assertEquals(5, sessions.size)
            val transient = controller.pollPendingStatus(initial.sessionId)
            assertEquals("processing", transient.commandStatus)
            assertEquals("health-job", controller.uiState.value.pendingSessionId)
            val final = controller.pollPendingStatus(initial.sessionId)
            assertEquals("success", final.commandStatus)
            assertEquals("health_charge_start", final.action)
            assertEquals("RSM", final.serviceId)
            assertEquals(initial.actionLabel, final.actionLabel)
            assertEquals(initial.vin, final.vin)
            assertEquals(initial.executedAtIso, final.executedAtIso)
            assertEquals(7, final.pollHistory.size)
            assertEquals("", controller.uiState.value.pendingSessionId)
            assertFalse(controller.uiState.value.isPolling)
            assertEquals(1, controller.uiState.value.dailyCountUsed)
            assertEquals(List(7) { "health-job" }, sessions)
            assertEquals(1, posts.get())
        }
    }

    @Test
    fun lateHealthReceiptIsReadWithoutAnotherCommandAndManualRefreshStaysAvailable() = runTest {
        val queries = AtomicInteger()
        val writes = AtomicInteger()
        directScenario({ path, req ->
            if (path == GricApiClient.EP_GRIC_REMOTE_CONTROL_QUERY) {
                assertEquals("slow-health", req.requestUrl?.queryParameter("sessionId"))
                if (queries.incrementAndGet() < 10)
                    """{"code":"success","data":{"serviceStatus":"serviceProcessingStarted"}}"""
                else """{"code":"success","data":{"serviceResult":"CMD_SUCCESS"}}"""
            } else {
                writes.incrementAndGet()
                """{"code":"success","data":{},"sessionId":"slow-health"}"""
            }
        }) { controller, _, _ ->
            val initial = controller.executeAction("health_charge_stop")
            assertEquals("processing", initial.commandStatus)
            val late = controller.followHealthReceipt(initial)
            assertEquals(8, queries.get())
            assertEquals("unconfirmed", late?.commandStatus)
            assertEquals("health_charge_stop", controller.uiState.value.lastHealthResult?.action)
            assertEquals("slow-health", controller.uiState.value.pendingSessionId)
            assertEquals("unconfirmed", controller.pollPendingStatus(initial.sessionId).commandStatus)
            assertEquals("success", controller.pollPendingStatus(initial.sessionId).commandStatus)
            assertEquals("success", controller.uiState.value.lastHealthResult?.commandStatus)
            assertEquals("", controller.uiState.value.pendingSessionId)
            assertEquals(1, controller.uiState.value.dailyCountUsed)
            assertEquals(1, writes.get())
        }
    }

    @Test
    fun healthFollowUpStopsOnSuccessAndOnVehicleChange() = runTest {
        for (change in listOf(false, true)) {
            val queries = AtomicInteger()
            val writes = AtomicInteger()
            directScenario({ path, _ ->
                if (path == GricApiClient.EP_GRIC_REMOTE_CONTROL_QUERY) {
                    if (queries.incrementAndGet() < 7)
                        """{"code":"success","data":{"serviceStatus":"serviceProcessingStarted"}}"""
                    else """{"code":"success","data":{"serviceResult":"CMD_SUCCESS"}}"""
                } else {
                    writes.incrementAndGet()
                    """{"code":"success","data":{"sessionId":"read-health"}}"""
                }
            }, onDelay = { _, ms ->
                if (change && ms == 4_000L) {
                    cacheStore.saveSnapshot(VehicleSnapshot(ok = true, gricVehicleDetail = GricVehicleSummary(vin = "other")))
                }
            }) { controller, _, _ ->
                val initial = controller.executeAction("health_charge_start")
                val done = controller.followHealthReceipt(initial)
                assertEquals(if (change) null else "success", done?.commandStatus)
                assertEquals(if (change) 5 else 7, queries.get())
                assertEquals(1, writes.get())
                assertFalse(controller.uiState.value.isPolling)
            }
        }
    }

    @Test
    fun explicitImmediateHealthResultWithNoIdIsTerminal() = runTest {
        val posts = AtomicInteger()
        directScenario({ _, _ ->
            posts.incrementAndGet()
            """{"code":"success","data":{"serviceResult":"CMD_SUCCESS"}}"""
        }) { controller, _, _ ->
            val done = controller.executeAction("health_charge_stop")
            assertEquals("success", done.commandStatus)
            assertTrue(done.ok)
            assertEquals("", controller.uiState.value.pendingSessionId)
            assertEquals(1, posts.get())
        }
    }

    @Test
    fun cancelledBusyWaitReleasesControlsWithoutAnotherSend() = runTest {
        val posts = AtomicInteger()
        directScenario({ _, _ -> posts.incrementAndGet(); """{"code":"1000B081"}""" },
            onDelay = { _, _ -> throw kotlinx.coroutines.CancellationException("cancel in flight") }
        ) { controller, _, _ ->
            val error = runCatching { controller.executeAction("health_charge_start") }.exceptionOrNull()
            assertTrue(error is kotlinx.coroutines.CancellationException)
            assertFalse(controller.uiState.value.isExecuting)
            assertEquals(1, posts.get())
        }
    }

    @Test
    fun healthChargeHandlesExplicitBusyThenChecksSessionAndNestedResult() = runTest {
        val commands = mutableListOf<String>()
        directScenario({ path, request ->
            if (path == GricApiClient.EP_GRIC_REMOTE_CONTROL) {
                commands.add(request.body.readUtf8())
                if (commands.size == 1) """{"code":"1000B081","message":"已有指令在执行"}"""
                else """{"code":"success","data":{"sessionId":"S3"}}"""
            } else """{"code":"success","data":{"serviceResult":"CMD_SUCCESS"}}"""
        }) { controller, _, _ ->
            val result = controller.executeAction("health_charge_start")
            assertTrue(result.message, result.ok)
            assertEquals("success", result.commandStatus)
            assertEquals(2, commands.size)
            assertEquals(commands.first(), commands.last())
            assertTrue(commands.first().contains(""""serviceId":"RSM""""))
            assertTrue(commands.first().contains(""""key":"rsm","value":"44""""))
        }
    }

    @Test
    fun acceptedEnvelopeWithFailedCommandOrBusySessionIsNotReplayed() = runTest {
        val commands = AtomicInteger()
        directScenario({ _, _ ->
            if (commands.incrementAndGet() == 1) """{"code":"success","data":{"serviceResult":"CMD_FAIL","message":"拒绝"}}"""
            else """{"code":"1000B081","data":{"sessionId":"existing"}}"""
        }) { controller, clock, _ ->
            assertFalse(controller.executeAction("health_charge_start").ok)
            clock.local = clock.local.plusSeconds(2)
            assertFalse(controller.executeAction("health_charge_start").ok)
            assertEquals(2, commands.get())
        }
    }

    @Test
    fun readsDisabledBookingAndHealthSwitchWithoutConfusingThemWithChargingPhase() {
        val raw = json.parseToJsonElement("""{"data":{"vehicleStatus":{"isHealthChargeOpen":"1","healthChargingSupported":true}}}""").jsonObject
        val parsed = GricStatusParser.parseGricVehicleStatus(raw)
        assertEquals(true, parsed.charging.healthChargingActive)
        val enriched = GricStatusParser.enrichChargingStatusWithMeta(
            status = parsed,
            bookingChargeData = json.parseToJsonElement("""{"settings":[{"id":8,"startTime":"8:05:00","endTime":"10:30","sts":0}]}""")
        )
        assertEquals(false, enriched.charging.bookingEnabled)
        assertEquals(8, enriched.charging.bookingGroupId)
        assertEquals("08:05", enriched.charging.scheduledStart)
        assertEquals("10:30", enriched.charging.scheduledEnd)
        assertTrue(enriched.charging.isScheduledCharging != true)
        val qr = GricStatusParser.enrichChargingStatusWithMeta(
            status = VehicleGricStatus(),
            qrvsData = json.parseToJsonElement("""{"data":{"isHealthChargeOpen":0}}""")
        )
        assertEquals(false, qr.charging.healthChargingActive)
    }

    private fun okJson(body: String): MockResponse =
        MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(body)

    private fun buildFakeJwt(expSec: Long): String {
        val header = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"sub":"user1","exp":$expSec}""".toByteArray())
        return "$header.$payload.sig"
    }
}
