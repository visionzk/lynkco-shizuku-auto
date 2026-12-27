package io.github.lkyauto.lynkco.state

import io.github.lkyauto.lynkco.protocol.AftersaleCouponState
import io.github.lkyauto.lynkco.protocol.DeparturePlanConfig
import io.github.lkyauto.lynkco.protocol.DrivingTripItem
import io.github.lkyauto.lynkco.protocol.ProtocolRuntimeState
import io.github.lkyauto.lynkco.protocol.ProtocolStateStore
import io.github.lkyauto.lynkco.protocol.RemoteControlAuditEntry
import io.github.lkyauto.lynkco.protocol.VehicleCacheData
import io.github.lkyauto.lynkco.protocol.VehicleCacheStore
import io.github.lkyauto.lynkco.protocol.VehicleSnapshot
import io.github.lkyauto.lynkco.ui.LegalConsentContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class V111BackwardCompatTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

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

    @Before
    fun setUp() {
        SecretMasker.clear()
    }

    @After
    fun tearDown() {
        SecretMasker.clear()
    }

    @Test
    fun v111AppConfigJsonWithoutV1115FieldsDeserializesWithExactDefaults() {
        val encPin = "enc:v1:" + fakeCipher.encrypt("246810")
        val encBark = "enc:v1:" + fakeCipher.encrypt("V111BarkKey01")
        val encAppSecret = "enc:v1:" + fakeCipher.encrypt("V111NativeSecret1234567890")
        val encManualRt = "enc:v1:" + fakeCipher.encrypt("bearerV111RefreshToken")

        val v111Json = """
            {
              "onboardingCompleted": true,
              "executionMode": "PROTOCOL_API",
              "legalConsentVersion": 1,
              "legalConsentAcceptedAtIso": "2026-12-20T08:00:00+08:00",
              "upgradeConsentDeclined": false,
              "scheduleEnabled": true,
              "scheduleHour": 7,
              "scheduleMinute": 15,
              "keepAliveEnabled": false,
              "retryOnceOnTransientError": true,
              "retryDelayMinutes": 30,
              "unlockMode": "PIN",
              "unlockPin": "$encPin",
              "bouncerTrigger": "SWIPE_UP",
              "pressEnterAfterPin": true,
              "lockAfterRun": true,
              "shareMode": "SMART_OCR_FIRST",
              "wechatTargetChat": "文件传输助手",
              "barkKey": "$encBark",
              "barkGroup": "lynkco",
              "barkTtl": 600,
              "barkMethod": "GET",
              "protocolDoShare": true,
              "protocolEnergyDelaySec": 5,
              "protocolTimeoutSec": 30,
              "protocolRetries": 2,
              "protocolNativeAppKey": "203900001",
              "protocolNativeAppSecret": "$encAppSecret",
              "protocolManualRefreshToken": "$encManualRt",
              "protocolManualDeviceId": "devV111000001",
              "legacyUnusedFlag": true,
              "oldSdkBannerVersion": 42,
              "deprecatedCloudSyncUrl": "https://example.invalid/legacy"
            }
        """.trimIndent()

        val cfgFile = File(tempFolder.root, "v111_config.json")
        cfgFile.writeText(v111Json, Charsets.UTF_8)

        val loaded = EncryptedConfigStore(cfgFile, fakeCipher).load()

        // Preserved v1.1.1 fields + decrypted secrets
        assertTrue(loaded.onboardingCompleted)
        assertEquals(ExecutionMode.PROTOCOL_API, loaded.executionMode)
        assertEquals(1, loaded.legalConsentVersion)
        assertEquals("2026-12-20T08:00:00+08:00", loaded.legalConsentAcceptedAtIso)
        assertEquals(7, loaded.scheduleHour)
        assertEquals(15, loaded.scheduleMinute)
        assertEquals("246810", loaded.unlockPin)
        assertEquals("V111BarkKey01", loaded.barkKey)
        assertEquals("V111NativeSecret1234567890", loaded.protocolNativeAppSecret)
        assertEquals("bearerV111RefreshToken", loaded.protocolManualRefreshToken)
        assertEquals("devV111000001", loaded.protocolManualDeviceId)

        // Exact v1.1.15 defaults
        assertEquals("", loaded.gricSecret)
        assertEquals("", loaded.lynkcoAppsecret)
        assertEquals("zimiaonei/lynkco-shizuku-auto", loaded.gricExtractGithubRepo)
        assertEquals("master", loaded.gricExtractGithubRef)
        assertEquals("", loaded.gricExtractGithubPat)
        assertFalse(loaded.aftersaleCouponAutoEnabled)
        assertEquals(24, loaded.aftersaleCouponIntervalHours)
        assertFalse(loaded.vehicleAutoRefreshEnabled)
        assertEquals(6, loaded.vehicleRefreshIntervalHours)
        assertEquals("", loaded.remoteControlDisclaimerVersion)
        assertEquals("", loaded.remoteControlDisclaimerAcceptedAtIso)
        assertFalse(loaded.remoteControlEnabledByUser)
        assertEquals(DeparturePlanConfig(), loaded.departurePlan)

        // Legal consent continuity from v1.1.1 -> v1.1.15
        assertEquals(1, CURRENT_LEGAL_CONSENT_VERSION)
        assertEquals("2026-12-25-rc-v1", REMOTE_CONTROL_DISCLAIMER_VERSION)
        assertFalse(LegalConsentContent.needsUpgradeLegalGate(loaded))
        assertTrue(LegalConsentCoordinator.shouldArmBackgroundScheduling(loaded))
        assertTrue(LegalConsentCoordinator.shouldAutoArmOnAppLaunch(loaded))
    }

    @Test
    fun v111ProtocolRuntimeStateJsonDeserializesWithExactV1115Defaults() {
        val encTok = "enc:v1:" + fakeCipher.encrypt("bearerV111AccessToken")
        val encRt = "enc:v1:" + fakeCipher.encrypt("bearerV111RuntimeRt")

        val v111StateJson = """
            {
              "schemaVersion": 1,
              "token": "$encTok",
              "refreshToken": "$encRt",
              "deviceId": "devV111State01",
              "tokenExpireAt": 1900000000000,
              "refreshExpireAt": 1905000000000,
              "lastConfigRefreshTokenHash": "abc123hash",
              "source": "android_login",
              "updatedAtIso": "2026-12-20T06:30:00+08:00",
              "authInvalid": false,
              "authInvalidReason": "",
              "lastContinueDays": 18,
              "lastPointAfter": "1520",
              "lastGrowthAfter": "340",
              "lastGrowthLevel": "LV4",
              "loggedOut": false,
              "legacyTelemetryMarker": "old_v111_marker",
              "legacyCounter": 99
            }
        """.trimIndent()

        val stateFile = File(tempFolder.root, "v111_protocol_state.json")
        stateFile.writeText(v111StateJson, Charsets.UTF_8)

        val loaded = ProtocolStateStore(stateFile, fakeCipher).load()

        // Preserved v1.1.1 state
        assertEquals(1, loaded.schemaVersion)
        assertEquals("bearerV111AccessToken", loaded.token)
        assertEquals("bearerV111RuntimeRt", loaded.refreshToken)
        assertEquals("devV111State01", loaded.deviceId)
        assertEquals(18, loaded.lastContinueDays)
        assertEquals("1520", loaded.lastPointAfter)
        assertEquals("LV4", loaded.lastGrowthLevel)
        assertFalse(loaded.loggedOut)

        // Exact v1.1.15 defaults
        assertEquals("", loaded.gricJwt)
        assertEquals(0L, loaded.gricJwtExpireAtSec)
        assertEquals("", loaded.lastCouponCheckAtIso)
        assertEquals("", loaded.lastCouponCheckStatus)
        assertEquals("", loaded.lastCouponCheckSummary)
        assertEquals(AftersaleCouponState(), loaded.aftersaleCouponState)
        assertEquals("", loaded.lastVehicleCheckAtIso)
        assertEquals("", loaded.lastVehicleCheckStatus)
    }

    @Test
    fun androidKeystoreCipherDefaultAliasIsPreserved() {
        val cipher = AndroidKeystoreCipher()
        val aliasField = AndroidKeystoreCipher::class.java.getDeclaredField("alias")
        aliasField.isAccessible = true
        assertEquals("lky_config_aes_gcm", aliasField.get(cipher))
    }

    @Test
    fun vehicleCacheStoreUsesDekEnvelopeScrubsCredentialsAndCapsAuditLogsAt30() {
        SecretMasker.register("SENSITIVE_VIN_123456")
        val cacheFile = File(tempFolder.root, "vehicle_cache.json")
        val store = VehicleCacheStore(cacheFile, fakeCipher)

        val forbiddenPairs = mapOf(
            "token" to JsonPrimitive("secret_tok"),
            "access_token" to JsonPrimitive("secret_at"),
            "refreshToken" to JsonPrimitive("secret_rt"),
            "gric_secret" to JsonPrimitive("secret_gric"),
            "gricJwt" to JsonPrimitive("secret_jwt"),
            "Access-Code" to JsonPrimitive("secret_ac"),
            "lynkcoAppsecret" to JsonPrimitive("secret_la"),
            "native_app_secret" to JsonPrimitive("secret_nas"),
            "nativeAppCode" to JsonPrimitive("secret_nac"),
            "loginAppCode" to JsonPrimitive("secret_lac"),
            "pinCode" to JsonPrimitive("123456"),
            "password" to JsonPrimitive("hunter2"),
            "Authorization" to JsonPrimitive("Bearer xyz"),
            "x-signature" to JsonPrimitive("sig1"),
            "X-Ca-Signature" to JsonPrimitive("sig2")
        )

        val nestedWithSecrets = JsonObject(
            mapOf(
                "safeNested" to JsonPrimitive("ok"),
                "Authorization" to JsonPrimitive("nested_auth_secret")
            )
        )
        val arrayWithSecrets = JsonArray(
            listOf(
                JsonObject(mapOf("safeElem" to JsonPrimitive(42), "refresh_token" to JsonPrimitive("arr_rt")))
            )
        )

        val snapshot = VehicleSnapshot(
            ok = true,
            checkedAtIso = "2026-12-26T08:00:00+08:00",
            errorMessage = "err vin=SENSITIVE_VIN_123456",
            extendedDirect = forbiddenPairs + mapOf(
                "model" to JsonPrimitive("LYNKCO_MODEL_Z10"),
                "nested" to nestedWithSecrets,
                "items" to arrayWithSecrets
            ),
            extendedGric = mapOf(
                "gric_secret" to JsonPrimitive("should_drop"),
                "rangeKm" to JsonPrimitive(512)
            )
        )
        store.saveSnapshot(snapshot)

        store.saveTrips(
            listOf(
                DrivingTripItem(
                    tripId = "trip_01",
                    startAddress = "Origin SENSITIVE_VIN_123456",
                    endAddress = "Hangzhou West Lake",
                    distanceKm = 18.4,
                    rawExtra = mapOf(
                        "token" to JsonPrimitive("trip_secret_tok"),
                        "weather" to JsonPrimitive("sunny")
                    )
                )
            )
        )

        for (i in 1..35) {
            store.appendRemoteControlLog(
                RemoteControlAuditEntry(
                    action = "pre_climate",
                    actionLabel = "预热车厢",
                    sessionId = "sess_%02d".format(i),
                    commandStatus = "SUCCEEDED",
                    ok = true,
                    message = "cmd_%02d vin=SENSITIVE_VIN_123456".format(i),
                    executedAtIso = "2026-12-26T08:%02d:00+08:00".format(i % 60)
                )
            )
        }

        // Verify disk envelope hides plaintext & wraps DEK with enc:v1:
        val rawOnDisk = cacheFile.readText(Charsets.UTF_8)
        assertTrue(rawOnDisk.contains("\"wrappedDek\": \"enc:v1:"))
        assertFalse(rawOnDisk.contains("LYNKCO_MODEL_Z10"))
        assertFalse(rawOnDisk.contains("Hangzhou West Lake"))
        assertFalse(rawOnDisk.contains("SENSITIVE_VIN_123456"))
        assertFalse(rawOnDisk.contains("secret_tok"))

        // Fresh store instance reloads using wrapped DEK from disk
        val reloaded = VehicleCacheStore(cacheFile, fakeCipher).load()
        val loadedSnap = reloaded.lastVehicleSnapshot
        assertNotNull(loadedSnap)
        assertEquals("err vin=***", loadedSnap!!.errorMessage)

        for (k in forbiddenPairs.keys) {
            assertFalse("Top-level key $k must be scrubbed", loadedSnap.extendedDirect.containsKey(k))
        }
        assertEquals(JsonPrimitive("LYNKCO_MODEL_Z10"), loadedSnap.extendedDirect["model"])
        val reloadedNested = loadedSnap.extendedDirect["nested"]!!.jsonObject
        assertEquals(JsonPrimitive("ok"), reloadedNested["safeNested"])
        assertFalse(reloadedNested.containsKey("Authorization"))
        val reloadedElem = loadedSnap.extendedDirect["items"]!!.jsonArray[0].jsonObject
        assertEquals(JsonPrimitive(42), reloadedElem["safeElem"])
        assertFalse(reloadedElem.containsKey("refresh_token"))

        assertFalse(loadedSnap.extendedGric.containsKey("gric_secret"))
        assertEquals(JsonPrimitive(512), loadedSnap.extendedGric["rangeKm"])

        assertEquals(1, reloaded.cachedTrips.size)
        assertEquals("Origin ***", reloaded.cachedTrips[0].startAddress)
        assertFalse(reloaded.cachedTrips[0].rawExtra.containsKey("token"))
        assertEquals(JsonPrimitive("sunny"), reloaded.cachedTrips[0].rawExtra["weather"])

        // Audit log capped at 30 newest-first
        assertEquals(30, reloaded.remoteControlLogs.size)
        assertEquals("sess_35", reloaded.remoteControlLogs.first().sessionId)
        assertEquals("sess_06", reloaded.remoteControlLogs.last().sessionId)
        assertEquals("cmd_35 vin=***", reloaded.remoteControlLogs.first().message)
    }

    @Test
    fun explicitJsonNullsInMigratedConfigProtocolStateAndVehicleCachePreserveExistingFields() {
        val encPin = "enc:v1:" + fakeCipher.encrypt("246810")
        val cfgFile = File(tempFolder.root, "v111_nulls_config.json")
        cfgFile.writeText(
            """
            {
              "onboardingCompleted": true,
              "executionMode": "PROTOCOL_API",
              "legalConsentVersion": 1,
              "scheduleHour": 7,
              "unlockPin": "$encPin",
              "barkKey": null,
              "gricSecret": null,
              "lynkcoAppsecret": null,
              "aftersaleCouponAutoEnabled": null,
              "aftersaleCouponIntervalHours": null,
              "vehicleAutoRefreshEnabled": null,
              "vehicleRefreshIntervalHours": null,
              "remoteControlDisclaimerVersion": null,
              "remoteControlEnabledByUser": null,
              "departurePlan": null
            }
            """.trimIndent(),
            Charsets.UTF_8
        )
        val loadedCfg = EncryptedConfigStore(cfgFile, fakeCipher).load()
        assertTrue(loadedCfg.onboardingCompleted)
        assertEquals(ExecutionMode.PROTOCOL_API, loadedCfg.executionMode)
        assertEquals(1, loadedCfg.legalConsentVersion)
        assertEquals(7, loadedCfg.scheduleHour)
        assertEquals("246810", loadedCfg.unlockPin)
        assertEquals("", loadedCfg.barkKey)
        assertEquals("", loadedCfg.gricSecret)
        assertEquals("", loadedCfg.lynkcoAppsecret)
        assertFalse(loadedCfg.aftersaleCouponAutoEnabled)
        assertEquals(24, loadedCfg.aftersaleCouponIntervalHours)
        assertEquals(DeparturePlanConfig(), loadedCfg.departurePlan)

        val encRt = "enc:v1:" + fakeCipher.encrypt("bearerV111NullRt")
        val stateFile = File(tempFolder.root, "v111_nulls_state.json")
        stateFile.writeText(
            """
            {
              "schemaVersion": 1,
              "refreshToken": "$encRt",
              "deviceId": "devV111Null01",
              "lastContinueDays": 21,
              "gricJwt": null,
              "gricJwtExpireAtSec": null,
              "lastCouponCheckAtIso": null,
              "lastCouponCheckStatus": null,
              "lastCouponCheckSummary": null,
              "aftersaleCouponState": null,
              "lastVehicleCheckAtIso": null,
              "lastVehicleCheckStatus": null
            }
            """.trimIndent(),
            Charsets.UTF_8
        )
        val loadedState = ProtocolStateStore(stateFile, fakeCipher).load()
        assertEquals("bearerV111NullRt", loadedState.refreshToken)
        assertEquals("devV111Null01", loadedState.deviceId)
        assertEquals(21, loadedState.lastContinueDays)
        assertEquals("", loadedState.gricJwt)
        assertEquals(0L, loadedState.gricJwtExpireAtSec)
        assertEquals("", loadedState.lastCouponCheckAtIso)
        assertEquals(AftersaleCouponState(), loadedState.aftersaleCouponState)

        // VehicleCacheStore envelope with explicit JSON nulls inside decrypted VehicleCacheData
        val cacheFile = File(tempFolder.root, "v111_nulls_cache.json")
        val dek = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val innerJson = """
            {
              "schemaVersion": 1,
              "lastVehicleSnapshot": {
                "ok": true,
                "checkedAtIso": "2026-12-26T09:00:00+08:00",
                "errorMessage": null,
                "gricMessage": null,
                "gricVehicleDetail": null
              },
              "cachedTrips": null,
              "remoteControlLogs": null
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val jca = Cipher.getInstance("AES/GCM/NoPadding")
        jca.init(Cipher.ENCRYPT_MODE, SecretKeySpec(dek, "AES"), GCMParameterSpec(128, iv))
        jca.updateAAD("vehicle_cache_v1".toByteArray(Charsets.UTF_8))
        val ct = jca.doFinal(innerJson)
        val wrappedDek = "enc:v1:" + fakeCipher.encrypt(Base64.getEncoder().encodeToString(dek))
        cacheFile.writeText(
            """
            {
              "wrappedDek": "$wrappedDek",
              "iv": "${Base64.getEncoder().encodeToString(iv)}",
              "ct": "${Base64.getEncoder().encodeToString(ct)}"
            }
            """.trimIndent(),
            Charsets.UTF_8
        )
        val loadedCache = VehicleCacheStore(cacheFile, fakeCipher).load()
        assertNotNull(loadedCache.lastVehicleSnapshot)
        assertTrue(loadedCache.lastVehicleSnapshot!!.ok)
        assertEquals("2026-12-26T09:00:00+08:00", loadedCache.lastVehicleSnapshot!!.checkedAtIso)
        assertEquals("", loadedCache.lastVehicleSnapshot!!.errorMessage)
        assertTrue(loadedCache.cachedTrips.isEmpty())
        assertTrue(loadedCache.remoteControlLogs.isEmpty())
    }

    @Test
    fun secretMaskerHandlesSpacedBearerRegistrationAndUnregisteredAuthorizationHeader() {
        SecretMasker.register("Bearer jwt_abc123456")
        assertEquals("jwt=***", SecretMasker.redact("jwt=jwt_abc123456"))

        val headerRedacted = SecretMasker.redact("Authorization: Bearer unregistered_jwt_123456")
        assertFalse("Unregistered bearer JWT leaked: $headerRedacted", headerRedacted.contains("unregistered_jwt_123456"))
        assertTrue("Expected redaction placeholder in: $headerRedacted", headerRedacted.contains("***"))
    }

    @Test
    fun vehicleCacheStoreRejectsTamperedIvCtOrWrappedDekWithoutThrowing() {
        val cacheFile = File(tempFolder.root, "tamper_cache.json")
        val writerStore = VehicleCacheStore(cacheFile, fakeCipher)
        writerStore.saveSnapshot(
            VehicleSnapshot(
                ok = true,
                checkedAtIso = "2026-12-26T09:30:00+08:00",
                gricStatus = "ONLINE"
            )
        )
        writerStore.appendRemoteControlLog(
            RemoteControlAuditEntry(action = "lock", ok = true, message = "locked")
        )
        val originalEnvelopeText = cacheFile.readText(Charsets.UTF_8)
        assertTrue(VehicleCacheStore(cacheFile, fakeCipher).load().lastVehicleSnapshot?.ok == true)

        fun tamperFieldAndVerifyEmpty(field: String) {
            val obj = Json.parseToJsonElement(originalEnvelopeText).jsonObject
            val origBytes = Base64.getDecoder().decode(
                obj[field]!!.jsonPrimitive.content.removePrefix("enc:v1:")
            )
            origBytes[0] = (origBytes[0].toInt() xor 0xFF).toByte()
            val encoded = Base64.getEncoder().encodeToString(origBytes)
            val newVal = if (field == "wrappedDek") "enc:v1:$encoded" else encoded
            val tampered = JsonObject(obj.toMutableMap().apply { put(field, JsonPrimitive(newVal)) })
            cacheFile.writeText(tampered.toString(), Charsets.UTF_8)

            val loaded = VehicleCacheStore(cacheFile, fakeCipher).load()
            assertEquals("Tampering $field must return empty VehicleCacheData", VehicleCacheData(), loaded)
        }

        tamperFieldAndVerifyEmpty("iv")
        tamperFieldAndVerifyEmpty("ct")
        tamperFieldAndVerifyEmpty("wrappedDek")
    }
}
