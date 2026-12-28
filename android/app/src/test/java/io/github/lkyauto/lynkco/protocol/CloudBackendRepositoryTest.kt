package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class CloudBackendRepositoryTest {

    private lateinit var server: MockWebServer
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        SecretMasker.clear()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        SecretMasker.clear()
    }

    private fun sealJsonPayloadForTest(
        recipientPubB64Url: String,
        nonce: String,
        payload: JsonObject
    ): String {
        val random = SecureRandom()
        val recPubRaw = GricSealCrypto.decodeBase64UrlNoPad(recipientPubB64Url)
        val (ephPriv, ephPub) = X25519Pure.generateKeyPair(random)
        try {
            val shared = X25519Pure.x25519(ephPriv, recPubRaw)
            val aesKey = GricSealCrypto.deriveAesKey(shared, nonce)
            val iv = ByteArray(12).also { random.nextBytes(it) }
            val aad = "${GricSealCrypto.SEAL_INFO}:$nonce".toByteArray(Charsets.UTF_8)

            val innerMap = payload.toMutableMap()
            innerMap["job_nonce"] = JsonPrimitive(nonce)
            val plaintext = json.encodeToString(JsonObject(innerMap)).toByteArray(Charsets.UTF_8)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            val ct = cipher.doFinal(plaintext)

            val envelope = buildJsonObject {
                put("v", GricSealCrypto.SEAL_VERSION)
                put("n", nonce)
                put("epk", GricSealCrypto.encodeBase64UrlNoPad(ephPub))
                put("iv", GricSealCrypto.encodeBase64UrlNoPad(iv))
                put("ct", GricSealCrypto.encodeBase64UrlNoPad(ct))
            }
            val envBytes = json.encodeToString(envelope).toByteArray(Charsets.UTF_8)
            return "${GricSealCrypto.SEAL_PREFIX}${GricSealCrypto.encodeBase64UrlNoPad(envBytes)}"
        } finally {
            ephPriv.fill(0)
        }
    }

    private fun serverBaseUrl(): String = server.url("").toString().trimEnd('/')

    private fun makeClient(
        baseUrl: String = serverBaseUrl(),
        deviceToken: String = "ccm_TestDeviceToken_0123456789abcdef01234567890",
        vaultToken: String = "vlt_TestVaultToken_9876543210fedcba",
        clockMs: () -> Long = { 1_700_000_000_000L }
    ): CloudBackendClient {
        return CloudBackendClient(
            baseUrl = baseUrl,
            deviceToken = deviceToken,
            vaultToken = vaultToken,
            clockMs = clockMs
        )
    }

    @Test
    fun cloudNotificationFeedKeepsAvailableMessagesAndReportsPartialFailure() = runBlocking {
        server.enqueue(MockResponse().setBody("""
            {"ok":true,
                "gric":{"status":"ok","extended":{
                    "car_messages":{"list":[{"messageType":"ALARM","title":"胎压异常","messageTimeStamp":"1710000000000"}]},
                    "sentinel":{"parking_pics":[{"title":"驻车照片"}],"alarm_events":null}
                }},
                "endpoint_statuses":{"gric_car_message_list":{"ok":true},"gric_sentinel_events":{"ok":false}}
            }
        """.trimIndent()))
        val response = makeClient().fetchVehicleNotices() as CloudApiResult.Success
        val request = server.takeRequest()
        assertEquals("{}", request.body.readUtf8())
        assertEquals("/api/account/vehicle/notices", request.path)
        assertTrue(request.getHeader(CloudBackendClient.HEADER_VAULT) != null)
        val feed = response.data
        assertTrue(feed.message.contains("哨兵报警暂不可用"))
        val only = feed.items.single()
        assertEquals("胎压异常", only.title)
        assertEquals(VehicleNoticeKind.ALARM, only.kind)
        assertEquals(1710000000000L, only.timeMillis)
    }

    @Test
    fun test_url_whitelist_allows_lan_and_tailscale_blocks_public_http() {
        val allowed = listOf(
            "http://localhost:8100" to "http://localhost:8100",
            "http://localhost:8100/" to "http://localhost:8100",
            "http://127.0.0.1:8100" to "http://127.0.0.1:8100",
            "http://[::1]:8100" to "http://[::1]:8100",
            "http://192.168.1.10:8100" to "http://192.168.1.10:8100",
            "http://10.0.0.5:8100" to "http://10.0.0.5:8100",
            "http://172.16.0.1:8100" to "http://172.16.0.1:8100",
            "http://172.31.255.254:8100" to "http://172.31.255.254:8100",
            "http://100.64.0.1:8100" to "http://100.64.0.1:8100",
            "http://100.88.1.2:8100" to "http://100.88.1.2:8100",
            "http://100.127.255.254:8100" to "http://100.127.255.254:8100",
            "https://mybox.ts.net" to "https://mybox.ts.net",
            "https://mybox.ts.net/" to "https://mybox.ts.net",
            "https://example.com:8443" to "https://example.com:8443"
        )
        for ((input, expected) in allowed) {
            assertEquals("Expected allowed: $input", expected, MobileLinkCrypto.validateServerBaseUrl(input))
        }

        val blocked = listOf(
            "",
            "http://example.com",
            "http://mybox.ts.net",
            "http://mybox.ts.net:8100",
            "http://8.8.8.8:8100",
            "http://100.63.255.255:8100",
            "http://100.128.0.0:8100",
            "http://172.15.255.255:8100",
            "http://172.32.0.1:8100",
            "http://192.168.1.10.nip.io:8100",
            "http://169.254.169.254",
            "https://169.254.169.254",
            "https://169.254.169.254/latest/meta-data",
            "http://169.254.169.254.",
            "https://metadata.google.internal.",
            "https://metadata.goog.",
            "http://[::ffff:169.254.169.254]",
            "https://[::ffff:169.254.169.254.]",
            "http://[::ffff:a9fe:a9fe]",
            "https://[0:0:0:0:0:ffff:a9fe:a9fe]",
            "https://[0:0:0:0:0:ffff:169.254.169.254]",
            "http://[fe80::a9fe:a9fe]",
            "ftp://192.168.1.10:8100",
            "https://user:pass@mybox.ts.net",
            "https://mybox.ts.net?foo=bar",
            "https://mybox.ts.net#frag",
            "https://mybox.ts.net\\evil"
        )
        for (input in blocked) {
            try {
                MobileLinkCrypto.validateServerBaseUrl(input)
                fail("Expected IllegalArgumentException for blocked URL: $input")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }

        // Ruling 3: OkHttp interceptor must reject outbound cleartext public HTTP even if baseUrl were mutated
        runBlocking {
            val interceptorClient = CloudBackendClient(
                baseUrl = "http://127.0.0.1:8100",
                deviceToken = "ccm_SecretBearerToken_123456789012345678901234",
                vaultToken = "vlt_SecretVaultToken_1234567890",
                httpClient = OkHttpClient()
            )
            val blockedRes = interceptorClient.executeOutboundGetForTest("http://mybox.ts.net/api/account/me")
            assertTrue("Expected blocked network/policy error for http://mybox.ts.net", blockedRes is CloudApiResult.NetworkError)
            assertFalse(
                "Error must not leak bearer token",
                (blockedRes as CloudApiResult.NetworkError).message.contains("ccm_SecretBearerToken")
            )
        }

        // Old query parameter names (url/sid/p) must be rejected; only u/id/k accepted
        val validSecret = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 0x42 })
        val encodedBase = URLEncoder.encode("https://mybox.ts.net", "UTF-8")
        try {
            MobileLinkCrypto.parseLinkUri("cclink://v1?url=$encodedBase&sid=0123456789abcdef&p=$validSecret")
            fail("Expected parseLinkUri to reject legacy url/sid/p query params")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun test_claim_link_unseals_ccseal1_and_sends_bearer_plus_vault_header() = runBlocking {
        val sessionId = "0123456789abcdef"
        val secretBytes = ByteArray(32) { (it + 7).toByte() }
        val secretB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(secretBytes)
        val encodedUrl = URLEncoder.encode(serverBaseUrl(), "UTF-8")
        val linkUri = "cclink://v1?u=$encodedUrl&id=$sessionId&k=$secretB64"

        val issuedDeviceToken = "ccm_LiveClaimedDeviceToken_ABCDEFGHIJKLMNOPQRSTUV"
        val issuedVaultToken = "vlt_LiveClaimedVaultToken_1234567890"
        val reauthNonce = "fedcba9876543210"
        val reauthDeviceToken = "ccm_ReauthDeviceToken_ZYXWVUTSRQPONMLKJIHGFEDCB"
        val reauthVaultToken = "vlt_ReauthVaultToken_0987654321"
        val unlockedVaultToken = "vlt_UnlockedFreshVaultToken_5555555555"

        val recorded = mutableListOf<RecordedRequest>()
        val nextMeRevoked = AtomicBoolean(false)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                recorded += request
                val path = request.path ?: ""
                return when {
                    request.method == "POST" && path == "/api/public/mobile-link/claim" -> {
                        val body = json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        assertEquals(sessionId, body["session_id"]?.jsonPrimitive?.content)
                        val clientPub = body["client_pub_x25519"]?.jsonPrimitive?.content.orEmpty()
                        val proof = body["proof"]?.jsonPrimitive?.content.orEmpty()
                        val expectedProof = MobileLinkCrypto.computeLinkProof(secretB64, sessionId, clientPub)
                        assertEquals(expectedProof, proof)
                        assertEquals("Pixel 9 Pro XL", body["device_name"]?.jsonPrimitive?.content)

                        val inner = buildJsonObject {
                            put("device_token", issuedDeviceToken)
                            put("vault_token", issuedVaultToken)
                            put("account_id", "acc-001")
                            put("account_label", "Pilot")
                            put("server_base_url", serverBaseUrl())
                            put("api_version", 2)
                            put("device_id", "dev-0001")
                            put("device_name", "Pixel 9 Pro XL")
                        }
                        val sealed = sealJsonPayloadForTest(clientPub, sessionId, inner)
                        val resp = buildJsonObject {
                            put("ok", true)
                            put("session_id", sessionId)
                            put("device_id", "dev-0001")
                            put("sealed_envelope", sealed)
                            put("api_version", 2)
                        }
                        MockResponse().setResponseCode(200).setBody(json.encodeToString(resp))
                    }

                    request.method == "POST" && path == "/api/public/mobile-link/reauth" -> {
                        val body = json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        assertEquals("pilot_user", body["identifier"]?.jsonPrimitive?.content)
                        assertEquals("NewPass_12345", body["password"]?.jsonPrimitive?.content)
                        val clientPub = body["client_pub_x25519"]?.jsonPrimitive?.content.orEmpty()
                        val inner = buildJsonObject {
                            put("device_token", reauthDeviceToken)
                            put("vault_token", reauthVaultToken)
                            put("account_id", "acc-001")
                            put("account_label", "Pilot")
                            put("server_base_url", serverBaseUrl())
                            put("api_version", 2)
                            put("device_id", "dev-002")
                            put("device_name", "Pixel 9 Pro XL")
                        }
                        val sealed = sealJsonPayloadForTest(clientPub, reauthNonce, inner)
                        val resp = buildJsonObject {
                            put("ok", true)
                            put("nonce", reauthNonce)
                            put("device_id", "dev-002")
                            put("sealed_envelope", sealed)
                            put("api_version", 2)
                        }
                        MockResponse().setResponseCode(200).setBody(json.encodeToString(resp))
                    }

                    request.method == "GET" && path == "/api/account/me" -> {
                        if (nextMeRevoked.get()) {
                            MockResponse().setResponseCode(401).setBody(
                                """{"code":"session_revoked","message":"令牌已吊销"}"""
                            )
                        } else {
                            MockResponse().setResponseCode(200).setBody(
                                """{"account_id":"acc-001","display_label":"Pilot"}"""
                            )
                        }
                    }

                    request.method == "POST" && path == "/api/account/vault/unlock" -> {
                        MockResponse().setResponseCode(200).setBody(
                            """{"ok":true,"vault_token":"$unlockedVaultToken"}"""
                        )
                    }

                    request.method == "PUT" && path == "/api/account/settings" -> {
                        MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                    }

                    request.method == "POST" && path == "/api/account/vehicle/trips" -> {
                        MockResponse().setResponseCode(200).setBody("""{"ok":true,"trips":[]}""")
                    }

                    request.method == "POST" && path == "/api/account/vehicle/trips/trackpoints" -> {
                        MockResponse().setResponseCode(200).setBody("""{"ok":true,"points":[]}""")
                    }

                    request.method == "POST" && path == "/api/account/vehicle/charging-records" -> {
                        MockResponse().setResponseCode(200).setBody("""{"ok":true,"records":[]}""")
                    }

                    request.method == "POST" && path == "/api/account/vehicle/control/poll" -> {
                        MockResponse().setResponseCode(200).setBody("""{"ok":true,"status":"success"}""")
                    }

                    request.method == "POST" && path == "/api/account/vehicle/departure-plan" -> {
                        MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                    }

                    request.method == "POST" && path == "/api/account/run-now" -> {
                        MockResponse().setResponseCode(200).setBody("""{"ok":true,"mode":"run_now"}""")
                    }

                    request.method == "POST" && path == "/api/account/coupons/aftersale/check" -> {
                        MockResponse().setResponseCode(200).setBody("""{"ok":true,"items":[]}""")
                    }

                    request.method == "POST" && path == "/api/account/coupons/aftersale/claim" -> {
                        MockResponse().setResponseCode(200).setBody("""{"ok":true,"claimed":[]}""")
                    }

                    request.method == "GET" && path == "/api/account/mobile-devices" -> {
                        MockResponse().setResponseCode(200).setBody("""{"devices":[]}""")
                    }

                    request.method == "DELETE" && path == "/api/account/mobile-devices/dev-0001" -> {
                        MockResponse().setResponseCode(200).setBody("""{"ok":true,"device_id":"dev-0001"}""")
                    }

                    request.method == "GET" && path == "/api/account/redirect-leak" -> {
                        MockResponse()
                            .setResponseCode(302)
                            .setHeader("Location", "http://example.com/steal")
                    }

                    else -> MockResponse().setResponseCode(404).setBody("""{"code":"not_found"}""")
                }
            }
        }

        val parsed = MobileLinkCrypto.parseLinkUri(linkUri)
        assertEquals(serverBaseUrl(), parsed.baseUrl)
        assertEquals(sessionId, parsed.sessionId)
        assertEquals(secretB64, parsed.secretB64Url)

        val unauthClient = CloudBackendClient(baseUrl = parsed.baseUrl)
        val claimRes = unauthClient.claimLink(parsed, deviceName = "Pixel 9 Pro XL")
        assertTrue("Expected claim success, got $claimRes", claimRes is CloudApiResult.Success)
        val payload = (claimRes as CloudApiResult.Success).data
        assertEquals(issuedDeviceToken, payload.deviceToken)
        assertEquals(issuedVaultToken, payload.vaultToken)
        assertEquals("acc-001", payload.accountId)
        assertEquals("Pilot", payload.accountLabel)
        assertEquals(2, payload.apiVersion)
        assertEquals("dev-0001", payload.deviceId)

        // SecretMasker must redact both device_token and vault_token
        assertEquals("***", SecretMasker.redact(issuedDeviceToken))
        assertEquals("***", SecretMasker.redact(issuedVaultToken))

        // Authenticated calls send exact case-sensitive "Bearer ccm_..." + X-CloudCheck-Vault + zero Cookie
        val client = CloudBackendClient.fromClaimedPayload(payload)
        assertTrue(client.fetchMe() is CloudApiResult.Success)
        val meReq = recorded.last()
        assertEquals("Bearer $issuedDeviceToken", meReq.getHeader("Authorization"))
        assertTrue(meReq.getHeader("Authorization")!!.startsWith("Bearer ccm_"))
        assertEquals(issuedVaultToken, meReq.getHeader("X-CloudCheck-Vault"))
        assertNull(meReq.getHeader("Cookie"))

        // Redirects must NOT be followed to an external URL
        val redirRes = client.executeOutboundGetForTest("${serverBaseUrl()}/api/account/redirect-leak")
        assertTrue(redirRes is CloudApiResult.HttpError && redirRes.httpCode == 302)

        // Verify vault unlock updates token
        val unlockRes = client.unlockVault("NewPass_12345")
        assertTrue(unlockRes is CloudApiResult.Success)
        assertEquals(unlockedVaultToken, (unlockRes as CloudApiResult.Success).data)
        assertEquals("***", SecretMasker.redact(unlockedVaultToken))

        // Verify email settings keys match server/models.py verbatim
        val settingsRes = client.updateCloudSettings(
            CloudSettingsUpdate(
                emailPreset = "qq",
                emailHost = "smtp.qq.com",
                emailPort = 465,
                emailSecurity = "ssl",
                emailUsername = "pilot@qq.com",
                emailPassword = "auth_code_secret_xyz",
                emailRecipients = "pilot@qq.com",
                clearEmail = false
            )
        )
        assertTrue(settingsRes is CloudApiResult.Success)
        val settingsBody = json.parseToJsonElement(recorded.last().body.readUtf8()).jsonObject
        assertEquals("qq", settingsBody["email_preset"]?.jsonPrimitive?.content)
        assertEquals("smtp.qq.com", settingsBody["email_host"]?.jsonPrimitive?.content)
        assertEquals(465, settingsBody["email_port"]?.jsonPrimitive?.intOrNull)
        assertEquals("ssl", settingsBody["email_security"]?.jsonPrimitive?.content)
        assertEquals("pilot@qq.com", settingsBody["email_username"]?.jsonPrimitive?.content)
        assertEquals("auth_code_secret_xyz", settingsBody["email_password"]?.jsonPrimitive?.content)
        assertEquals("pilot@qq.com", settingsBody["email_recipients"]?.jsonPrimitive?.content)
        assertEquals(false, settingsBody["clear_email"]?.jsonPrimitive?.booleanOrNull)

        // Verify exact Stage 1 endpoint paths for all remaining account operations
        assertTrue(client.fetchTrips(1, 20) is CloudApiResult.Success)
        assertTrue(client.fetchTrackpoints("trip-1", "2026-12-26") is CloudApiResult.Success)
        assertTrue(client.fetchChargingRecords(1, 20) is CloudApiResult.Success)
        assertTrue(client.pollRemoteControl("sess-1") is CloudApiResult.Success)
        assertTrue(client.saveDeparturePlan(DeparturePlanConfig(), confirmAck = true) is CloudApiResult.Success)
        assertTrue(client.runNow() is CloudApiResult.Success)
        assertTrue(client.checkCoupons() is CloudApiResult.Success)
        assertTrue(client.claimCoupons() is CloudApiResult.Success)
        assertTrue(client.listMobileDevices() is CloudApiResult.Success)
        assertTrue(client.revokeMobileDevice("dev-0001") is CloudApiResult.Success)

        // Verify 401 session_revoked maps to typed SessionRevoked
        nextMeRevoked.set(true)
        val revokedRes = client.fetchMe()
        assertTrue("Expected SessionRevoked, got $revokedRes", revokedRes is CloudApiResult.SessionRevoked)

        // Verify reauth unseals with response.nonce
        val reauthRes = client.reauthDevice("pilot_user", "NewPass_12345", "Pixel 9 Pro XL")
        assertTrue("Expected reauth success, got $reauthRes", reauthRes is CloudApiResult.Success)
        val reauthData = (reauthRes as CloudApiResult.Success).data
        assertEquals(reauthDeviceToken, reauthData.deviceToken)
        assertEquals(reauthVaultToken, reauthData.vaultToken)
        assertEquals("dev-002", reauthData.deviceId)
    }

    @Test
    fun test_offline_network_returns_cached_snapshot_and_429_falls_back_silently() = runBlocking {
        val nowMs = AtomicLong(java.time.OffsetDateTime.parse("2026-12-26T10:00:00+08:00").toInstant().toEpochMilli())
        var responseMode = "ok"

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (responseMode) {
                    "ok" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "mode": "vehicle_snapshot",
                          "outcome_kind": "success",
                          "checked_at": "2026-12-26T10:00:00+08:00",
                          "snapshot": {
                            "ok": true,
                            "checked_at": "2026-12-26T10:00:00+08:00",
                            "vehicles": [{"vin": "L6T79H2S9PN000042", "plate_no": "浙A88888"}],
                            "gric": {
                              "status": "ok",
                              "vehicle_status": {
                                "energy": {"soc_pct": 82.0, "total_range_km": 610.0, "odometer_km": 12345.0},
                                "security": {"central_locked": true}
                              }
                            }
                          }
                        }
                        """.trimIndent()
                    )
                    "429" -> MockResponse().setResponseCode(429).setBody(
                        """{"code":"manual_cooldown","message":"查询冷却中","detail":{"retry_after":42}}"""
                    )
                    else -> MockResponse().setResponseCode(500)
                }
            }
        }

        val client = makeClient(clockMs = { nowMs.get() })
        val repo = CloudBackendRepository(client = client, clockMs = { nowMs.get() })

        // 1. Fresh snapshot fetched and cached
        val fresh = repo.fetchSnapshot(forceRefresh = true)
        assertTrue("Expected Fresh, got $fresh", fresh is BackendResult.Fresh)
        val snap = (fresh as BackendResult.Fresh).data
        assertEquals(82.0, snap.gricVehicleStatus?.energy?.socPct)
        assertEquals(true, snap.gricVehicleStatus?.security?.centralLocked)
        assertNull(snap.gricVehicleStatus?.security?.speedKmh)
        assertNull(snap.gricVehicleStatus?.security?.gearLabel)
        assertNull(snap.gricVehicleStatus?.security?.isDriving)

        // 2. 429 manual_cooldown falls back silently to cached snapshot (5 min later)
        nowMs.addAndGet(5 * 60_000L)
        responseMode = "429"
        val cooldownFallback = repo.fetchSnapshot(forceRefresh = true)
        assertTrue("Expected CachedOffline on 429, got $cooldownFallback", cooldownFallback is BackendResult.CachedOffline)
        val cdData = cooldownFallback as BackendResult.CachedOffline
        assertEquals(5L, cdData.ageMinutes)
        assertEquals(82.0, cdData.data.gricVehicleStatus?.energy?.socPct)
        assertTrue(cdData.reason.contains("42"))

        // 3. Offline network returns cached snapshot with updated ageMinutes (12 min later)
        nowMs.addAndGet(7 * 60_000L)
        server.shutdown()
        val offlineFallback = repo.fetchSnapshot(forceRefresh = true)
        assertTrue("Expected CachedOffline on network drop, got $offlineFallback", offlineFallback is BackendResult.CachedOffline)
        val offData = offlineFallback as BackendResult.CachedOffline
        assertEquals(12L, offData.ageMinutes)
        assertEquals(82.0, offData.data.gricVehicleStatus?.energy?.socPct)
    }

    @Test
    fun test_optimistic_lock_overlay_persists_15s_without_flicker() = runBlocking {
        val nowMs = AtomicLong(1_700_000_000_000L)
        var serverLocked = false
        var snapshotStatus = 200
        var controlBody = """{"ok":true,"action":"lock_doors","session_id":"rc-sess-1","status":"submitted"}"""

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when {
                    request.method == "POST" && request.path == "/api/account/vehicle/snapshot" -> {
                        if (snapshotStatus == 429) {
                            MockResponse().setResponseCode(429).setBody(
                                """{"code":"manual_cooldown","message":"查询冷却中","detail":{"retry_after":30}}"""
                            )
                        } else {
                            MockResponse().setResponseCode(200).setBody(
                                """
                                {
                                  "mode": "vehicle_snapshot",
                                  "outcome_kind": "success",
                                  "checked_at": "2026-12-26T10:00:00+08:00",
                                  "snapshot": {
                                    "ok": true,
                                    "checked_at": "2026-12-26T10:00:00+08:00",
                                    "gric": {
                                      "status": "ok",
                                      "vehicle_status": {
                                        "energy": {
                                          "soc_pct": 76.5,
                                          "ev_range_100_km": 120.0,
                                          "ev_range_20_km": 24.0,
                                          "fuel_level_l": 32.5,
                                          "ev_odometer_km": 5432.1,
                                          "avg_power_consumption": 15.8,
                                          "soh_pct": 98.5,
                                          "hv_battery_temp_c": 26.0
                                        },
                                        "security": {
                                          "central_locked": $serverLocked,
                                          "speed_kmh": 58.0,
                                          "gear_label": "D",
                                          "is_driving": true,
                                          "door_locks": {"fl": "locked", "fr": "locked"},
                                          "door_positions": {"fl": "closed", "fr": "open"},
                                          "slide_door_left": "closed",
                                          "slide_door_right": "open"
                                        },
                                        "climate": {
                                          "interior_humidity_pct": 48.0,
                                          "pm25": 12.0,
                                          "aqi": 35.0,
                                          "sunroof_pos": "tilted",
                                          "sunshade": "half",
                                          "window_positions": {"fl": "0", "fr": "50"}
                                        },
                                        "maintenance": {
                                          "service_warning": "none",
                                          "high_beam": false,
                                          "low_beam": true
                                        },
                                        "position": {
                                          "located": true,
                                          "latitude": 30.2741,
                                          "longitude": 120.1551,
                                          "altitude": 18.5,
                                          "direction": 135.0
                                        }
                                      }
                                    }
                                  }
                                }
                                """.trimIndent()
                            )
                        }
                    }
                    request.method == "POST" && request.path == "/api/account/vehicle/control/execute" -> {
                        MockResponse().setResponseCode(200).setBody(controlBody)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val client = makeClient(clockMs = { nowMs.get() })
        var savedSnapshot: VehicleSnapshot? = null
        val repo = CloudBackendRepository(
            client = client,
            cachedSnapshotProvider = { savedSnapshot },
            saveSnapshot = { savedSnapshot = it },
            clockMs = { nowMs.get() }
        )

        // Before command: server says unlocked; verify all ProtocolModels fields parsed
        val before = repo.fetchSnapshot() as BackendResult.Fresh
        val status = before.data.gricVehicleStatus!!
        assertEquals(false, status.security.centralLocked)
        assertEquals(58.0, status.security.speedKmh!!, 0.001)
        assertEquals("D", status.security.gearLabel)
        assertEquals(true, status.security.isDriving)
        assertEquals("locked", status.security.doorLocks["fl"])
        assertEquals("open", status.security.doorPositions["fr"])
        assertEquals("closed", status.security.slideDoorLeft)
        assertEquals("open", status.security.slideDoorRight)
        assertEquals(120.0, status.energy.evRange100Km)
        assertEquals(24.0, status.energy.evRange20Km)
        assertEquals(32.5, status.energy.fuelLevelL)
        assertEquals(5432.1, status.energy.evOdometerKm)
        assertEquals(15.8, status.energy.avgPowerConsumption)
        assertEquals(98.5, status.energy.sohPct)
        assertEquals(26.0, status.energy.hvBatteryTempC)
        assertEquals(48.0, status.climate.interiorHumidityPct)
        assertEquals(12.0, status.climate.pm25)
        assertEquals(35.0, status.climate.aqi)
        assertEquals("tilted", status.climate.sunroofPos)
        assertEquals("half", status.climate.sunshade)
        assertEquals("50", status.climate.windowPositions["fr"])
        assertEquals("none", status.maintenance.serviceWarning)
        assertEquals(false, status.maintenance.highBeam)
        assertEquals(true, status.maintenance.lowBeam)
        assertEquals(18.5, status.position.altitude)
        assertEquals(135.0, status.position.direction)

        // HTTP 200 with ok:false must NOT trigger optimistic overlay
        controlBody = """{"ok":false,"action":"lock_doors","message":"车辆未响应"}"""
        val failedCtrl = repo.executeRemoteControl("lock_doors", confirmAck = true)
        assertTrue(failedCtrl is BackendResult.Fresh)
        val afterFailed = repo.fetchSnapshot() as BackendResult.Fresh
        assertEquals(false, afterFailed.data.gricVehicleStatus?.security?.centralLocked)

        // Issue real Stage 1 lock_doors command -> triggers 15s optimistic overlay
        controlBody = """{"ok":true,"action":"lock_doors","session_id":"rc-sess-1","status":"submitted"}"""
        val lockCtrl = repo.executeRemoteControl("lock_doors", confirmAck = true)
        assertTrue(lockCtrl is BackendResult.Fresh)

        // At t + 5s: server still says false, overlay keeps true (no flicker) and cache retains raw false
        nowMs.addAndGet(5_000L)
        val at5s = repo.fetchSnapshot() as BackendResult.Fresh
        assertEquals(true, at5s.data.gricVehicleStatus?.security?.centralLocked)
        assertEquals(false, savedSnapshot?.gricVehicleStatus?.security?.centralLocked)

        // At t + 14.999s: overlay still active
        nowMs.addAndGet(9_999L)
        val at14s = repo.fetchSnapshot() as BackendResult.Fresh
        assertEquals(true, at14s.data.gricVehicleStatus?.security?.centralLocked)

        // At t + 15.001s: overlay expired -> 429 fallback returns raw cached false (not expired optimistic true)
        nowMs.addAndGet(2L)
        snapshotStatus = 429
        val at15sFallback = repo.fetchSnapshot() as BackendResult.CachedOffline
        assertEquals(false, at15sFallback.data.gricVehicleStatus?.security?.centralLocked)

        // Verify unlock_doors action triggers optimistic unlocked overlay when server still reports locked
        snapshotStatus = 200
        serverLocked = true
        val lockedFresh = repo.fetchSnapshot() as BackendResult.Fresh
        assertEquals(true, lockedFresh.data.gricVehicleStatus?.security?.centralLocked)
        controlBody = """{"ok":true,"action":"unlock_doors","session_id":"rc-sess-2","status":"submitted"}"""
        assertTrue(repo.executeRemoteControl("unlock_doors", confirmAck = true) is BackendResult.Fresh)
        nowMs.addAndGet(3_000L)
        val unlockedOverlay = repo.fetchSnapshot() as BackendResult.Fresh
        assertEquals(false, unlockedOverlay.data.gricVehicleStatus?.security?.centralLocked)
        assertEquals(true, savedSnapshot?.gricVehicleStatus?.security?.centralLocked)
        nowMs.addAndGet(13_000L)
        val afterUnlockExpiry = repo.fetchSnapshot() as BackendResult.Fresh
        assertEquals(true, afterUnlockExpiry.data.gricVehicleStatus?.security?.centralLocked)

        // Verify camelCase driving-state parity in parseVehicleSnapshot
        val camelSnap = client.parseVehicleSnapshot(
            json.parseToJsonElement(
                """
                {
                  "ok": true,
                  "gricVehicleStatus": {
                    "security": {
                      "speedKmh": 33.5,
                      "gearLabel": "S",
                      "isDriving": true
                    }
                  }
                }
                """.trimIndent()
            ).jsonObject
        )
        assertEquals(33.5, camelSnap.gricVehicleStatus?.security?.speedKmh!!, 0.001)
        assertEquals("S", camelSnap.gricVehicleStatus?.security?.gearLabel)
        assertEquals(true, camelSnap.gricVehicleStatus?.security?.isDriving)
    }

    @Test
    fun test_switch_to_cloud_linked_cancels_all_3_alarms_stops_service_and_blocks_frozen_local_protocol() = runBlocking {
        val tmpDir = kotlin.io.path.createTempDirectory("lky_cloud_switch_test").toFile()
        try {
            val testCipher = object : io.github.lkyauto.lynkco.state.SecretCipher {
                override fun encrypt(plaintext: String): String =
                    if (plaintext.isEmpty()) "" else "enc:" + Base64.getEncoder().encodeToString(plaintext.toByteArray())
                override fun decrypt(ciphertext: String): String =
                    if (ciphertext.startsWith("enc:")) String(Base64.getDecoder().decode(ciphertext.removePrefix("enc:"))) else ciphertext
            }
            val configStore = io.github.lkyauto.lynkco.state.EncryptedConfigStore(
                file = java.io.File(tmpDir, "config.json"),
                cipher = testCipher
            )
            val protoStateStore = ProtocolStateStore(
                file = java.io.File(tmpDir, "protocol_state.json"),
                cipher = testCipher
            )
            val vehicleCacheStore = VehicleCacheStore(
                file = java.io.File(tmpDir, "vehicle_cache.json"),
                cipher = testCipher
            )
            val dailyDoneStore = io.github.lkyauto.lynkco.state.DailyDoneStore(java.io.File(tmpDir, "daily_done.json"))
            val runArchiveStore = io.github.lkyauto.lynkco.state.RunArchiveStore(java.io.File(tmpDir, "runs"))

            // Seed legacy standalone local credentials & active schedules
            configStore.save(
                io.github.lkyauto.lynkco.state.AppConfig(
                    onboardingCompleted = true,
                    legalConsentVersion = io.github.lkyauto.lynkco.state.CURRENT_LEGAL_CONSENT_VERSION,
                    executionMode = io.github.lkyauto.lynkco.state.ExecutionMode.PROTOCOL_API,
                    scheduleEnabled = true,
                    keepAliveEnabled = true,
                    aftersaleCouponAutoEnabled = true,
                    remoteControlDisclaimerVersion = io.github.lkyauto.lynkco.state.REMOTE_CONTROL_DISCLAIMER_VERSION,
                    remoteControlEnabledByUser = true,
                    protocolNativeAppKey = "legacy_app_key_123",
                    protocolNativeAppSecret = "legacy_app_secret_456",
                    protocolManualRefreshToken = "legacy_manual_rt_789",
                    protocolManualDeviceId = "legacy_dev_001",
                    gricSecret = "legacy_gric_secret_abc",
                    lynkcoAppsecret = "legacy_lynk_secret_def",
                    departurePlan = DeparturePlanConfig(enabled = true, localFallbackActive = true)
                )
            )
            protoStateStore.save(
                ProtocolRuntimeState(
                    token = "Bearer legacy_access_token_xyz",
                    refreshToken = "legacy_state_rt_999",
                    deviceId = "legacy_dev_001",
                    tokenExpireAt = 1_000L // expired -> would force refreshToken if not blocked!
                )
            )

            var dailyCancelled = 0
            var couponCancelled = 0
            var departureCancelled = 0
            var serviceStopped = 0
            var localProtocolApiCalls = 0

            val sessionId = "abcdef0123456789"
            val secretB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 3).toByte() })
            val parsedLink = MobileLinkCrypto.parseLinkUri(
                "cclink://v1?u=${URLEncoder.encode(serverBaseUrl(), "UTF-8")}&id=$sessionId&k=$secretB64"
            )

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return if (request.method == "POST" && request.path == "/api/public/mobile-link/claim") {
                        val body = json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        val clientPub = body["client_pub_x25519"]!!.jsonPrimitive.content
                        val inner = buildJsonObject {
                            put("device_token", "ccm_FrozenSwitchDeviceToken_1234567890ABCDEF")
                            put("vault_token", "vlt_FrozenSwitchVaultToken_1234567890")
                            put("account_id", "acc-freeze")
                            put("account_label", "FrozenPilot")
                            put("server_base_url", serverBaseUrl())
                            put("api_version", 2)
                            put("device_id", "dev-freeze")
                            put("device_name", "Pixel 9 Pro XL")
                        }
                        val sealed = sealJsonPayloadForTest(clientPub, sessionId, inner)
                        MockResponse().setResponseCode(200).setBody(
                            json.encodeToString(
                                buildJsonObject {
                                    put("ok", true)
                                    put("session_id", sessionId)
                                    put("device_id", "dev-freeze")
                                    put("sealed_envelope", sealed)
                                    put("api_version", 2)
                                }
                            )
                        )
                    } else {
                        MockResponse().setResponseCode(404)
                    }
                }
            }

            val coordinator = CloudLinkSwitchCoordinator(
                configStore = configStore,
                protocolStateStore = protoStateStore,
                cancelDailyAlarms = { dailyCancelled += 1 },
                cancelCouponAlarms = { couponCancelled += 1 },
                cancelDepartureAlarms = { departureCancelled += 1 },
                stopAutomationService = { serviceStopped += 1 }
            )

            assertTrue("Should detect existing legacy local credentials", coordinator.hasLegacyLocalCredentials())

            val switchRes = coordinator.bindAndSwitchToCloudLinked(
                parsedLink = parsedLink,
                deviceName = "Pixel 9 Pro XL",
                wipeOrFreezeLocal = LocalCredentialPolicy.FREEZE
            )
            assertTrue("Expected switch success, got $switchRes", switchRes is CloudApiResult.Success)

            // 1. All 3 AlarmManager schedulers cancelled & ForegroundService stopped immediately
            assertEquals(1, dailyCancelled)
            assertEquals(1, couponCancelled)
            assertEquals(1, departureCancelled)
            assertEquals(1, serviceStopped)

            // 2. Config switched to CLOUD_LINKED with cloudCredentialsFrozen = true and local secrets untouched!
            val updatedCfg = configStore.load()
            assertEquals(io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED, updatedCfg.connectionMode)
            assertTrue(updatedCfg.cloudCredentialsFrozen)
            assertEquals("ccm_FrozenSwitchDeviceToken_1234567890ABCDEF", updatedCfg.cloudDeviceToken)
            assertEquals("vlt_FrozenSwitchVaultToken_1234567890", updatedCfg.cloudVaultToken)
            assertEquals("FrozenPilot", updatedCfg.cloudAccountLabel)
            assertEquals("legacy_app_key_123", updatedCfg.protocolNativeAppKey)
            assertEquals("legacy_manual_rt_789", updatedCfg.protocolManualRefreshToken)
            assertEquals("legacy_gric_secret_abc", updatedCfg.gricSecret)

            val frozenProtoState = protoStateStore.load()
            assertEquals("Bearer legacy_access_token_xyz", frozenProtoState.token)
            assertEquals("legacy_state_rt_999", frozenProtoState.refreshToken)

            // 3. Background scheduling & FGS policy must reject arming/running in CLOUD_LINKED mode
            assertFalse(io.github.lkyauto.lynkco.state.LegalConsentCoordinator.shouldArmBackgroundScheduling(updatedCfg))
            assertFalse(io.github.lkyauto.lynkco.state.LegalConsentCoordinator.shouldAutoArmOnAppLaunch(updatedCfg))
            assertFalse(io.github.lkyauto.lynkco.scheduler.CouponAlarmScheduler.shouldSchedule(updatedCfg, frozenProtoState))
            assertEquals(
                io.github.lkyauto.lynkco.scheduler.ServiceLifecyclePolicy.CommandMode.STOP_IMMEDIATELY,
                io.github.lkyauto.lynkco.scheduler.ServiceLifecyclePolicy.resolveCommandMode(
                    action = io.github.lkyauto.lynkco.scheduler.AutomationForegroundService.ACTION_RUN_DAILY,
                    keepAliveEnabled = true,
                    activeJobCount = 0,
                    isCloudLinked = true
                )
            )

            // 4. Local protocol engines/controllers MUST make ZERO local API calls even with frozen creds present
            val dummyHttp = OkHttpClient()
            val spyFactory: (ResolvedProtocolSecrets, String, String, Int) -> LynkCoApiClient = { sec, dev, tok, ret ->
                localProtocolApiCalls += 1
                LynkCoApiClient(httpClient = dummyHttp, secrets = sec, deviceId = dev, token = tok, retries = ret)
            }
            val noopNotifier = io.github.lkyauto.lynkco.notify.NotificationDispatcher(
                localSink = object : io.github.lkyauto.lynkco.notify.LocalNotificationSink {
                    override fun post(
                        title: String,
                        body: String,
                        priority: io.github.lkyauto.lynkco.notify.NotifyPriority
                    ) = Unit
                }
            )
            val protoEngine = ProtocolWorkflowEngine(
                configStore = configStore,
                protocolStateStore = protoStateStore,
                dailyDoneStore = dailyDoneStore,
                runArchiveStore = runArchiveStore,
                notificationDispatcher = noopNotifier,
                apiClientFactory = spyFactory
            )
            val runRec = protoEngine.run()
            assertEquals("skipped", runRec.status)

            val couponCtrl = CouponController(
                configStore = configStore,
                protocolStateStore = protoStateStore,
                apiClientFactory = spyFactory
            )
            val couponRes = couponCtrl.claimAftersaleCoupons(scheduled = true)
            assertFalse(couponRes.ok)

            val sessionCtrl = AccountSessionController(
                configStore = configStore,
                protocolStateStore = protoStateStore,
                vehicleCacheStore = vehicleCacheStore,
                apiClientFactory = spyFactory
            )
            try {
                sessionCtrl.fetchGricAccessCode()
                fail("Expected fetchGricAccessCode to block in CLOUD_LINKED mode")
            } catch (_: IllegalStateException) {
                // expected
            }

            val gricClient = GricApiClient(httpClient = dummyHttp, sessionProvider = sessionCtrl, stateStore = protoStateStore)
            val rcCtrl = RemoteControlController(
                gricApiClient = gricClient,
                remoteControlEngine = RemoteControlEngine(gricClient),
                configStore = configStore,
                stateStore = protoStateStore,
                vehicleCacheStore = vehicleCacheStore
            )
            val rcExec = rcCtrl.executeAction("find_car_flash")
            assertFalse(rcExec.ok)
            val depExec = rcCtrl.runDeparturePlanActions(scheduled = true)
            assertEquals("skipped", depExec.status)

            var layer1Calls = 0
            val vehCtrl = VehicleController(
                fetchLayer1Snapshot = {
                    layer1Calls += 1
                    VehicleSnapshot(ok = true)
                },
                gricApiClient = gricClient,
                configStore = configStore,
                stateStore = protoStateStore,
                vehicleCacheStore = vehicleCacheStore
            )
            val vehSnap = vehCtrl.refreshSnapshot(forceRefresh = true)
            assertFalse(vehSnap.ok)

            assertEquals("Zero local LynkCoApiClient instances may be created in CLOUD_LINKED", 0, localProtocolApiCalls)
            assertEquals("Zero local Layer1 snapshot calls may run in CLOUD_LINKED", 0, layer1Calls)
            // Frozen credentials remain completely untouched after blocked attempts
            assertEquals("legacy_state_rt_999", protoStateStore.load().refreshToken)

            // 5. Also verify WIPE policy clears all local tokens & secrets
            coordinator.applyLocalCredentialPolicy(LocalCredentialPolicy.WIPE)
            val wipedCfg = configStore.load()
            assertFalse(wipedCfg.cloudCredentialsFrozen)
            assertEquals("", wipedCfg.protocolNativeAppKey)
            assertEquals("", wipedCfg.protocolManualRefreshToken)
            assertEquals("", wipedCfg.gricSecret)
            assertEquals("", protoStateStore.load().refreshToken)
            assertEquals("", protoStateStore.load().token)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun test_parse_cloud_account_summary_matches_stage1_me_schema() {
        val acceptedMeJson = json.parseToJsonElement(
            """
            {
              "account_id": "acc-100",
              "display_label": "Pilot 07",
              "status": "active",
              "remote_control": {
                "admin_enabled": true,
                "disclaimer_version": "2026-12-25-rc-v1",
                "disclaimer_wait_sec": 50,
                "disclaimer_accepted": true,
                "disclaimer_accepted_at": "2026-12-26T20:00:00+08:00",
                "disclaimer_started_at": 1798286350,
                "disclaimer_remaining_sec": 0,
                "user_enabled": true,
                "ready": true,
                "departure_plan": {
                  "enabled": true,
                  "mode": "native_fallback",
                  "time": "08:15",
                  "days": [1, 2, 3, 4, 5],
                  "ac_enabled": true,
                  "ac_mode": "normal",
                  "temperature": 23.5,
                  "duration_min": 20,
                  "native_status": "synced",
                  "native_message": "原车预约已同步",
                  "cloud_fallback_active": true
                }
              },
              "last_point": 1280,
              "last_continue_days": 42,
              "last_growth_value": "1598",
              "last_growth_level": "二级",
              "cooldowns": {
                "remote_control_daily_used": 3,
                "remote_control_daily_limit": 30
              }
            }
            """.trimIndent()
        ).jsonObject

        val acceptedSummary = parseCloudAccountSummary(acceptedMeJson)
        assertEquals("Pilot 07", acceptedSummary.displayLabel)
        assertTrue(acceptedSummary.disclaimerAccepted)
        assertEquals("2026-12-25-rc-v1", acceptedSummary.disclaimerVersion)
        assertEquals(0, acceptedSummary.disclaimerRemainingSec)
        assertEquals(true, acceptedSummary.userEnabled)
        assertEquals("1280", acceptedSummary.lastPoint)
        assertEquals("42", acceptedSummary.lastContinueDays)
        assertEquals("1598", acceptedSummary.lastGrowthValue)
        assertEquals("二级", acceptedSummary.lastGrowthLevel)
        assertEquals(3, acceptedSummary.remoteControlDailyUsed)
        assertEquals(30, acceptedSummary.remoteControlDailyLimit)
        assertNotNull(acceptedSummary.departurePlan)
        assertEquals("08:15", acceptedSummary.departurePlan!!.time)
        assertEquals("synced", acceptedSummary.departurePlan!!.nativeStatus)
        assertTrue(acceptedSummary.departurePlan!!.localFallbackActive)

        // CRITICAL: disclaimer_version is ALWAYS present as server constant even when disclaimer_accepted == false!
        val unacceptedMeJson = json.parseToJsonElement(
            """
            {
              "account_id": "acc-101",
              "display_label": "Fresh User",
              "remote_control": {
                "admin_enabled": true,
                "disclaimer_version": "2026-12-25-rc-v1",
                "disclaimer_wait_sec": 50,
                "disclaimer_accepted": false,
                "disclaimer_accepted_at": null,
                "disclaimer_started_at": null,
                "disclaimer_remaining_sec": 50,
                "user_enabled": false
              },
              "last_point": null,
              "last_continue_days": null,
              "last_growth_value": null,
              "last_growth_level": null
            }
            """.trimIndent()
        ).jsonObject

        val unacceptedSummary = parseCloudAccountSummary(unacceptedMeJson)
        assertFalse("disclaimer_version constant must NOT be treated as acceptance", unacceptedSummary.disclaimerAccepted)
        assertEquals(50, unacceptedSummary.disclaimerRemainingSec)
        assertEquals(false, unacceptedSummary.userEnabled)
        assertEquals("", unacceptedSummary.lastPoint)
        assertEquals("", unacceptedSummary.lastContinueDays)
        assertEquals("", unacceptedSummary.lastGrowthValue)
        assertEquals("", unacceptedSummary.lastGrowthLevel)
    }

    @Test
    fun test_remote_control_controller_isolates_cloud_50s_disclaimer_from_standalone_10s() = runBlocking {
        val tmpDir = kotlin.io.path.createTempDirectory("lky_rc_disclaimer_isolation").toFile()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined)
        try {
            val testCipher = object : io.github.lkyauto.lynkco.state.SecretCipher {
                override fun encrypt(plaintext: String): String = plaintext
                override fun decrypt(ciphertext: String): String = ciphertext
            }
            val configStore = io.github.lkyauto.lynkco.state.EncryptedConfigStore(java.io.File(tmpDir, "config.json"), testCipher)
            val protoStateStore = ProtocolStateStore(java.io.File(tmpDir, "protocol_state.json"), testCipher)
            val vehicleCacheStore = VehicleCacheStore(java.io.File(tmpDir, "vehicle_cache.json"), testCipher)
            val dummyHttp = OkHttpClient()
            val sessionCtrl = AccountSessionController(
                configStore = configStore,
                protocolStateStore = protoStateStore,
                vehicleCacheStore = vehicleCacheStore,
                apiClientFactory = { sec, dev, tok, ret ->
                    LynkCoApiClient(httpClient = dummyHttp, secrets = sec, deviceId = dev, token = tok, retries = ret)
                }
            )
            val gricClient = GricApiClient(dummyHttp, sessionCtrl, protoStateStore)

            val tickChannel = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val rcCtrl = RemoteControlController(
                gricApiClient = gricClient,
                remoteControlEngine = RemoteControlEngine(gricClient),
                configStore = configStore,
                stateStore = protoStateStore,
                vehicleCacheStore = vehicleCacheStore,
                sleepFn = { tickChannel.receive() }
            )

            // 1. Standalone user previously accepted 10s disclaimer
            configStore.save(
                io.github.lkyauto.lynkco.state.AppConfig(
                    connectionMode = io.github.lkyauto.lynkco.state.ConnectionMode.STANDALONE_LOCAL,
                    remoteControlDisclaimerVersion = io.github.lkyauto.lynkco.state.REMOTE_CONTROL_DISCLAIMER_VERSION,
                    remoteControlEnabledByUser = true
                )
            )
            rcCtrl.loadState()
            assertTrue(rcCtrl.uiState.value.disclaimerAccepted)

            // 2. Switch to CLOUD_LINKED -> loadState() MUST NOT leak local 10s disclaimer acceptance!
            configStore.update { it.copy(connectionMode = io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) }
            rcCtrl.loadState()
            assertFalse("Standalone local disclaimer must NOT leak into CLOUD_LINKED", rcCtrl.uiState.value.disclaimerAccepted)

            // 3. Switch back to unaccepted STANDALONE_LOCAL, start 10s timer and tick down to 8s
            configStore.update {
                it.copy(
                    connectionMode = io.github.lkyauto.lynkco.state.ConnectionMode.STANDALONE_LOCAL,
                    remoteControlDisclaimerVersion = ""
                )
            }
            rcCtrl.loadState()
            rcCtrl.startDisclaimerCountdown(scope)
            assertEquals(10, rcCtrl.uiState.value.disclaimerCountdownRemainingSec)
            tickChannel.trySend(Unit)
            tickChannel.trySend(Unit)
            assertEquals(8, rcCtrl.uiState.value.disclaimerCountdownRemainingSec)

            // 4. Switch to CLOUD_LINKED while 10s timer is active at 8s -> startExternalDisclaimerCountdown(50) MUST override to 50s!
            configStore.update { it.copy(connectionMode = io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED) }
            rcCtrl.startExternalDisclaimerCountdown(scope, waitSec = 50, alreadyAccepted = false)
            assertEquals("50s cloud countdown must override active 10s countdown at 8s", 50, rcCtrl.uiState.value.disclaimerCountdownRemainingSec)
            assertFalse(rcCtrl.uiState.value.disclaimerCanAccept)
            tickChannel.trySend(Unit)
            assertEquals(49, rcCtrl.uiState.value.disclaimerCountdownRemainingSec)

            // Recomposition with same waitSec=50 must NOT restart 49s back to 50s
            rcCtrl.startExternalDisclaimerCountdown(scope, waitSec = 50, alreadyAccepted = false)
            assertEquals(49, rcCtrl.uiState.value.disclaimerCountdownRemainingSec)

            // 5. Server fetchMe syncs accepted=true -> loadState() in CLOUD_LINKED preserves cloud acceptance
            rcCtrl.applyExternalDisclaimerState(accepted = true, enabledByUser = true)
            assertTrue(rcCtrl.uiState.value.disclaimerAccepted)
            rcCtrl.loadState()
            assertTrue("loadState() in CLOUD_LINKED must preserve synced cloud disclaimer state", rcCtrl.uiState.value.disclaimerAccepted)
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun test_in_screen_remote_control_safety_switch_preserves_dock_feature_tab() {
        val tmpDir = kotlin.io.path.createTempDirectory("lky_rc_dock_preserve").toFile()
        try {
            val testCipher = object : io.github.lkyauto.lynkco.state.SecretCipher {
                override fun encrypt(plaintext: String): String = plaintext
                override fun decrypt(ciphertext: String): String = ciphertext
            }
            val configStore = io.github.lkyauto.lynkco.state.EncryptedConfigStore(java.io.File(tmpDir, "config.json"), testCipher)
            val protoStateStore = ProtocolStateStore(java.io.File(tmpDir, "protocol_state.json"), testCipher)
            val vehicleCacheStore = VehicleCacheStore(java.io.File(tmpDir, "vehicle_cache.json"), testCipher)
            val dummyHttp = OkHttpClient()
            val sessionCtrl = AccountSessionController(
                configStore = configStore,
                protocolStateStore = protoStateStore,
                vehicleCacheStore = vehicleCacheStore,
                apiClientFactory = { sec, dev, tok, ret ->
                    LynkCoApiClient(httpClient = dummyHttp, secrets = sec, deviceId = dev, token = tok, retries = ret)
                }
            )
            val gricClient = GricApiClient(dummyHttp, sessionCtrl, protoStateStore)
            val rcCtrl = RemoteControlController(
                gricApiClient = gricClient,
                remoteControlEngine = RemoteControlEngine(gricClient),
                configStore = configStore,
                stateStore = protoStateStore,
                vehicleCacheStore = vehicleCacheStore
            )

            // Simulate finished countdown and accept disclaimer in standalone mode
            configStore.save(io.github.lkyauto.lynkco.state.AppConfig(gricSecret = "gric_ok"))
            rcCtrl.startExternalDisclaimerCountdown(
                scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
                waitSec = 0,
                alreadyAccepted = false
            )
            assertTrue(rcCtrl.acceptDisclaimer())
            val afterAccept = configStore.load()
            assertEquals(true, afterAccept.featureRemoteControlEnabled)
            assertTrue(afterAccept.remoteControlEnabledByUser)

            // Turn OFF in-screen safety Switch -> remoteControlEnabledByUser becomes false, but featureRemoteControlEnabled stays true!
            assertTrue(rcCtrl.setEnabledByUser(false))
            val afterPauseLocal = configStore.load()
            assertFalse(afterPauseLocal.remoteControlEnabledByUser)
            assertEquals(true, afterPauseLocal.featureRemoteControlEnabled)
            val localFeatures = io.github.lkyauto.lynkco.state.resolveEffectiveFeatures(afterPauseLocal)
            assertTrue("Dock CONTROL tab must remain visible when in-screen safety switch is paused", localFeatures.remoteControl)
            assertTrue(
                io.github.lkyauto.lynkco.ui.MainDockTab.CONTROL in io.github.lkyauto.lynkco.ui.resolveDockTabs(
                    gricEnabled = localFeatures.gric,
                    remoteControlEnabled = localFeatures.remoteControl,
                    serviceEnabled = localFeatures.service
                )
            )

            // Also verify cloud config helper preserves featureRemoteControlEnabled = true when pausing safety switch
            val cloudPaused = applyRemoteControlSafetySwitchToConfig(
                afterAccept.copy(connectionMode = io.github.lkyauto.lynkco.state.ConnectionMode.CLOUD_LINKED, featureRemoteControlEnabled = null),
                enabled = false
            )
            assertFalse(cloudPaused.remoteControlEnabledByUser)
            assertEquals(true, cloudPaused.featureRemoteControlEnabled)
            assertTrue(io.github.lkyauto.lynkco.state.resolveEffectiveFeatures(cloudPaused).remoteControl)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun test_cloud_http_200_ok_false_and_json_null_raw_data_handled_cleanly() {
        // 1. Trips ok:false with raw_data:null must surface error
        val tripsFail = parseCloudTripsPayload(
            json.parseToJsonElement(
                """{"ok":false,"message":"未查询到绑定车辆","trips":[],"raw_data":null}"""
            ).jsonObject
        )
        assertTrue(tripsFail.isFailure)
        assertEquals("未查询到绑定车辆", tripsFail.exceptionOrNull()?.message)

        // Trips ok:true with raw_data:null must fall back to root object instead of choking on JsonNull
        val tripsOkNullRaw = parseCloudTripsPayload(
            json.parseToJsonElement(
                """{"ok":true,"total":1,"trips":[{"trip_id":"t-01","distance":18.4}],"raw_data":null}"""
            ).jsonObject
        )
        assertTrue(tripsOkNullRaw.isSuccess)
        assertEquals(1, tripsOkNullRaw.getOrThrow().first.size)
        assertEquals("t-01", tripsOkNullRaw.getOrThrow().first.first().tripId)

        // 2. Trackpoints ok:false with raw_data:null must surface error (never silently swallow)
        val trackFail = parseCloudTrackpointsPayload(
            data = json.parseToJsonElement(
                """{"ok":false,"message":"00A01: 轨迹点查询失败","trackpoints":[],"raw_data":null}"""
            ).jsonObject,
            fallbackPoints = listOf(DrivingTrackPoint(latitude = 30.0, longitude = 120.0))
        )
        assertTrue(trackFail.isFailure)
        assertEquals("00A01: 轨迹点查询失败", trackFail.exceptionOrNull()?.message)

        // 3. Charging records ok:false with raw_data:null must surface error
        val chargeFail = parseCloudChargingPayload(
            json.parseToJsonElement(
                """{"ok":false,"message":"充电记录服务暂不可用","records":[],"raw_data":null}"""
            ).jsonObject
        )
        assertTrue(chargeFail.isFailure)
        assertEquals("充电记录服务暂不可用", chargeFail.exceptionOrNull()?.message)

        // 4. Departure plan save: ok:false must read nested departure_plan.native_status and NEVER mark "synced"
        val basePlan = DeparturePlanConfig(enabled = true, mode = "native_only", time = "07:30")
        val depFail = parseCloudDepartureSavePayload(
            inputPlan = basePlan,
            data = json.parseToJsonElement(
                """
                {
                  "ok": false,
                  "departure_plan": {
                    "native_status": "failed",
                    "native_message": "v1: timeout",
                    "cloud_fallback_active": false
                  },
                  "native_synced": false,
                  "cloud_fallback_active": false,
                  "message": "原车预约出行同步失败：v1: timeout"
                }
                """.trimIndent()
            ).jsonObject
        )
        assertFalse(depFail.ok)
        assertEquals("failed", depFail.updatedPlan.nativeStatus)
        assertFalse(depFail.updatedPlan.localFallbackActive)
        assertEquals("原车预约出行同步失败：v1: timeout", depFail.message)

        // Even if departure_plan object were omitted on an ok:false response, nativeStatus must NEVER default to "synced"
        val depFailMinimal = parseCloudDepartureSavePayload(
            inputPlan = basePlan,
            data = json.parseToJsonElement("""{"ok":false,"message":"同步异常"}""").jsonObject
        )
        assertFalse(depFailMinimal.ok)
        assertEquals("failed", depFailMinimal.updatedPlan.nativeStatus)

        // ok:true cloud_only reads nested departure_plan.native_status = "skipped" & cloud_fallback_active = true
        val depCloudOnly = parseCloudDepartureSavePayload(
            inputPlan = basePlan.copy(mode = "cloud_only"),
            data = json.parseToJsonElement(
                """
                {
                  "ok": true,
                  "departure_plan": {
                    "native_status": "skipped",
                    "native_message": "已选择云端定时模式",
                    "cloud_fallback_active": true
                  },
                  "native_synced": false,
                  "cloud_fallback_active": true,
                  "message": "已启用云端定时出发准备"
                }
                """.trimIndent()
            ).jsonObject
        )
        assertTrue(depCloudOnly.ok)
        assertEquals("skipped", depCloudOnly.updatedPlan.nativeStatus)
        assertTrue(depCloudOnly.updatedPlan.localFallbackActive)
    }

    @Test
    fun test_cloud_client_webhook_redaction_device_id_validation_and_non_object_http_200() = runBlocking {
        val feishuHook = "https://open.feishu.cn/open-apis/bot/v2/hook/secret_feishu_12345"
        val dingHook = "https://oapi.dingtalk.com/robot/send?access_token=secret_ding_67890"
        val wecomHook = "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=secret_wecom_abcde"
        var respBody = """{"ok":true}"""

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody(respBody)
        }

        val client = makeClient()

        // 1. Webhook URLs are registered in SecretMasker when updating cloud settings
        val updRes = client.updateCloudSettings(
            CloudSettingsUpdate(
                feishuWebhook = feishuHook,
                dingtalkWebhook = dingHook,
                wecomWebhook = wecomHook
            )
        )
        assertTrue(updRes is CloudApiResult.Success)
        assertEquals("***", SecretMasker.redact(feishuHook))
        assertEquals("***", SecretMasker.redact(dingHook))
        assertEquals("***", SecretMasker.redact(wecomHook))

        // 2. revokeMobileDevice enforces ^[A-Za-z0-9_-]{8,64}$
        val badIds = listOf("", "dev-001", "../admin", "dev/00001", "dev 00001", "dev$00001", "a".repeat(65))
        for (badId in badIds) {
            try {
                client.revokeMobileDevice(badId)
                fail("Expected IllegalArgumentException for invalid deviceId: '$badId'")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
        assertTrue(client.revokeMobileDevice("dev_valid-01") is CloudApiResult.Success)

        // 3. Non-blank HTTP 200 HTML / JSON array bodies must return HttpError(200, "invalid_json", ...)
        for (nonObj in listOf("<html><body>bad gateway</body></html>", "[1,2,3]", "\"plain\"")) {
            respBody = nonObj
            val badJsonRes = client.fetchMe()
            assertTrue("Expected HttpError for body '$nonObj', got $badJsonRes", badJsonRes is CloudApiResult.HttpError)
            val err = badJsonRes as CloudApiResult.HttpError
            assertEquals(200, err.httpCode)
            assertEquals("invalid_json", err.code)
        }

        // Blank HTTP 200 still succeeds with empty JsonObject
        respBody = ""
        assertTrue(client.fetchMe() is CloudApiResult.Success)
    }
}
