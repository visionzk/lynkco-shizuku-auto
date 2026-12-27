package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.EncryptedConfigStore
import io.github.lkyauto.lynkco.state.SecretCipher
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MobilePairAndDeviceFlowTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val fakeCipher = object : SecretCipher {
        override fun encrypt(plain: String): String {
            val bytes = plain.toByteArray(Charsets.UTF_8).map { (it.toInt() xor 0x33).toByte() }.toByteArray()
            return Base64.getEncoder().encodeToString(bytes)
        }

        override fun decrypt(cipherText: String): String {
            val bytes = Base64.getDecoder().decode(cipherText).map { (it.toInt() xor 0x33).toByte() }.toByteArray()
            return String(bytes, Charsets.UTF_8)
        }
    }

    private lateinit var configStore: EncryptedConfigStore
    private lateinit var configFile: File

    @Before
    fun setUp() {
        SecretMasker.clear()
        configFile = File(tempFolder.root, "config.json")
        configStore = EncryptedConfigStore(configFile, fakeCipher)
    }

    @After
    fun tearDown() {
        SecretMasker.clear()
    }

    @Test
    fun pythonCrossLanguageOfflineEnvelopeUnsealsByteForByte() {
        val pyToken = "CCPAIR1.eyJ2IjoxLCJrZGYiOiJwYmtkZjItc2hhMjU2IiwiaXRlciI6MjAwMDAwLCJzIjoiZ0dBUExZRTZYRl9PUTZ1d2QteHhiZyIsIml2IjoibzFXSDB2QUNHdUFKNTFEcSIsImN0IjoiSThhSGI4Y29pc0hfeXB6VEp1aHlSTmtOWXhoQTVjSVJzdDVJVFJCMktqbjlkbjBxbTI4bEExYkNtMUVQNnJpLUx0cUxEN1h1TXpnZzBuTlJMcUt2UTBZNHZJYmdnTFBIZVAyZm5LaEhOX2NOckQzTEtNX3VfSmtIbE94X1U5NzdlOFhEOUtwTm9sLU9CbUNmSWg2LV9DQjFIXzNlRElCeTdqdU9ydWplVjhlQ2VaWGdCS1VXV200bnZVN2U3c1p3TnJJOXBXY1NfUkZZZXdlUk1tdnFTb24wbFhfX043aW0wcEp4In0"
        val pyPin = "482913"

        val unsealed = MobilePairCrypto.unsealOfflinePairingToken("噪声前缀 $pyToken 噪声后缀", pyPin)
        assertEquals("CrossLangGricSecret99", unsealed.gricSecret)
        assertEquals("203900099", unsealed.nativeAppKey)
        assertEquals("CrossLangNativeSecret99", unsealed.nativeAppSecret)

        // Wrong PIN rejected
        try {
            MobilePairCrypto.unsealOfflinePairingToken(pyToken, "000000")
            fail("Expected failure on wrong PIN")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // Invalid PIN length rejected
        try {
            MobilePairCrypto.unsealOfflinePairingToken(pyToken, "12345")
            fail("Expected failure on 5-digit PIN")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun pythonCrossLanguageOnlineProofAndQrMatrixDecodeWithZxing() {
        val secret = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        val pairId = "0123456789abcdef"
        val pub = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"
        val expectedProof = "tRZfe6Fb8p6mWZPjks5iBuJE-FSWP8lXcHqmwSzw5H0"

        assertEquals(expectedProof, MobilePairCrypto.computeOnlineProof(secret, pairId, pub))

        // Real 45x45 Version 7 QR matrix produced by pure-stdlib server/qr_svg.py
        val pyQrRows = listOf(
            "#######.#....##....#....##...###.#..#.#######",
            "#.....#.#.#.#..#.#...##...#..###.#.#..#.....#",
            "#.###.#...#..###.#.#..#.#.##..##...#..#.###.#",
            "#.###.#.#...##..###.#.#.#.##.###...##.#.###.#",
            "#.###.#..#.#.#..##.#######..#..##.###.#.###.#",
            "#.....#....##..##..##...##..#.##......#.....#",
            "#######.#.#.#.#.#.#.#.#.#.#.#.#.#.#.#.#######",
            "........#.......#...#...###.##..####.........",
            "#.##.###.####.#.....#####...##...#....##.##.#",
            "....##..##.###..####.#..#...####...###...##.#",
            ".##.#.#.##.#..####..##..##...#..###..#..#..##",
            ".####..#...###.####.###.##.##..####..#..##..#",
            "#...#.#..#...##.###.##.#.###.###.#.#.....#...",
            "#..###......#....###...#..##.....#...###....#",
            "####..##...##.#....#.###..#.#.......###.#.#..",
            "....##....##..####.#.#.##..#...###.#...#..##.",
            "..######..#######..###.#.###.#..##.#####.##.#",
            "####.#.#....####..##.####..###...##....##..##",
            "###.#.#.#.####....#.###.#..#.#.#.#.#....####.",
            "...#.#.....#..##...##..##.###...#...#.###..##",
            "##.######.#.##.#.#..#####...#....##.#####....",
            "#####...#..#......#.#...#.....##....#...#.#.#",
            "#.###.#.##.#...##.#.#.#.###...#.#...#.#.#.###",
            ".####...#.###..##.###...##.#...#.##.#...##.##",
            ".##.#####.#.#.##.#..#######..###.#########.##",
            ".#.#...###..######....#..##....##..#.###.##..",
            "####.##.#.#..##..#.#...###..#..#.#.....##....",
            "..####..###..##.##.#.#..##.#..#.#.......####.",
            ".#.####..#.##.###.........###...##.##.#.####.",
            "###.##...###....#..#.#.#.#...#.#.##..#####.#.",
            "#.###.#######....##.##.####.#.##..#.#......#.",
            "####.#.#....#..#....##.#..#....#.....#.....##",
            ".#.#..#######.##.#.#.###...##....##.#.#.#.##.",
            "##.##..###...#.#..#.##..##...####.........#.#",
            "....#.#.###..#..##...###..#...##...#.###...##",
            ".####..#..###.#..#.#...#..##.###..##.##.##.#.",
            "#..##.#.#.#..##...#.#####.##.###....#####.##.",
            "........##...#..#...#...##...#.###.##...##...",
            "#######.####.#.####.#.#.##..####..###.#.#..#.",
            "#.....#..###....#.###...#...#.#..#..#...#####",
            "#.###.#...###.#.###.########...###..#######.#",
            "#.###.#.#.##.........#.#.#..##....#..#.#...##",
            "#.###.#..#..#####.#.##..#.#...#...####.#.###.",
            "#.....#.###..##.#..#.#..###..#.#.....####...#",
            "#######.#.#.#.#.#.##.##.....##...#...#....#.."
        )
        val decoded = MobilePairCrypto.decodeQrFromMatrixForTest(pyQrRows)
        assertEquals(
            "ccpair://v1?u=https%3A%2F%2Fcc.example.test&id=$pairId&k=$secret",
            decoded
        )
    }

    @Test
    fun parseOnlinePairingUriRejectsInsecureHttpAndUserinfo() {
        val secret = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        val valid = MobilePairCrypto.parseOnlinePairingUri(
            "ccpair://v1?u=https%3A%2F%2Fcc.example.test&id=0123456789abcdef&k=$secret"
        )
        assertEquals("https://cc.example.test", valid.baseUrl)
        assertEquals("0123456789abcdef", valid.pairId)

        val badCases = listOf(
            "ccpair://v1?u=http%3A%2F%2F127.0.0.1%3A8100&id=0123456789abcdef&k=$secret",
            "ccpair://v1?u=https%3A%2F%2Fuser%3Apass%40cc.example.test&id=0123456789abcdef&k=$secret",
            "ccpair://v1?u=https%3A%2F%2Fcc.example.test&id=BAD&k=$secret",
            "https://cc.example.test/foo"
        )
        for (bad in badCases) {
            try {
                MobilePairCrypto.parseOnlinePairingUri(bad)
                fail("Expected rejection for $bad")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun onlineClaimAndMergePreservesExistingAndroidConfig() = runBlocking {
        configStore.save(
            AppConfig(
                barkKey = "ExistingBarkKey123",
                unlockPin = "654321",
                protocolManualRefreshToken = "ExistingRefreshToken"
            )
        )
        val pairSecret = GricSealCrypto.encodeBase64UrlNoPad(ByteArray(32) { 0x22 })
        val pairId = "fedcba9876543210"
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == MobilePairClient.CLAIM_ENDPOINT_PATH && request.method == "POST") {
                    val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    val pub = body["client_pub_key"]!!.jsonPrimitive.content
                    val proof = body["proof"]!!.jsonPrimitive.content
                    val expected = MobilePairCrypto.computeOnlineProof(pairSecret, pairId, pub)
                    if (proof != expected) {
                        return MockResponse().setResponseCode(403).setBody("""{"ok":false,"message":"bad proof"}""")
                    }
                    val sealed = GricSealCrypto.sealGricPayload(
                        recipientPubB64Url = pub,
                        jobNonce = pairId,
                        gricSecret = "OnlineClaimedGricSecret77",
                        apkVersion = "4.3.3",
                        verifiedBy = "online_pair"
                    )
                    val resp = buildJsonObject {
                        put("ok", true)
                        put("pair_id", pairId)
                        put("sealed_envelope", sealed)
                    }
                    return MockResponse().setResponseCode(200).setBody(Json.encodeToString(resp))
                }
                return MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            val baseUrl = server.url("").toString().trimEnd('/')
            val client = MobilePairClient(
                httpClient = OkHttpClient(),
                allowInsecureForTest = true
            )
            val controller = MobilePairController(configStore, client)
            val saved = controller.executeOnlinePairing(
                "ccpair://v1?u=${java.net.URLEncoder.encode(baseUrl, "UTF-8")}&id=$pairId&k=$pairSecret"
            )
            assertTrue(saved.contains("gricSecret"))

            val reloaded = configStore.load()
            assertEquals("OnlineClaimedGricSecret77", reloaded.gricSecret)
            assertEquals("ExistingBarkKey123", reloaded.barkKey)
            assertEquals("654321", reloaded.unlockPin)
            assertEquals("ExistingRefreshToken", reloaded.protocolManualRefreshToken)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun smartCcsealExtractionWorksOnRawLogsAndJson() {
        val (priv, pub) = X25519Pure.generateKeyPair()
        val pubB64 = GricSealCrypto.encodeBase64UrlNoPad(pub)
        val sealed = GricSealCrypto.sealGricPayload(
            recipientPubB64Url = pubB64,
            jobNonce = "nonce12345678",
            gricSecret = "SmartExtractGric999",
            apkVersion = "4.3.3",
            verifiedBy = "online_dual_probe_no_har"
        )
        assertEquals(sealed, GricSealCrypto.extractSealedToken("INFO line\nSEALED_ENVELOPE=$sealed\nEND"))
        assertEquals(sealed, GricSealCrypto.extractSealedToken("""{"sealed_envelope":"$sealed","job_nonce":"nonce12345678"}"""))

        val unsealed = GricSealCrypto.unsealGricPayload("SEALED_ENVELOPE=$sealed", priv, "nonce12345678")
        assertEquals("SmartExtractGric999", unsealed.gricSecret)
    }

    @Test
    fun deviceFlowAutoForkExtractsAndNeverPersistsEphemeralGithubToken() = runBlocking {
        val server = MockWebServer()
        val oauthPollCount = AtomicInteger(0)
        val dispatchedNonce = arrayOf("")
        val dispatchedPub = arrayOf("")
        val dispatchedRepo = arrayOf("")
        val artifactDeleted = AtomicInteger(0)
        val ephemeralToken = "ghu_EPHEMERAL_MEMORY_ONLY_TOKEN_987654"

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/login/device/code" && request.method == "POST" -> {
                        MockResponse().setResponseCode(200).setBody(
                            """{"device_code":"dev_code_abc123","user_code":"ABCD-EFGH","verification_uri":"https://github.com/login/device","expires_in":900,"interval":1}"""
                        )
                    }
                    path == "/login/oauth/access_token" && request.method == "POST" -> {
                        when (oauthPollCount.incrementAndGet()) {
                            1 -> MockResponse().setResponseCode(200).setBody("""{"error":"authorization_pending"}""")
                            2 -> MockResponse().setResponseCode(200).setBody("""{"error":"slow_down","interval":5}""")
                            else -> MockResponse().setResponseCode(200).setBody("""{"access_token":"$ephemeralToken","token_type":"bearer"}""")
                        }
                    }
                    path == "/repos/zimiaonei/lynkco-shizuku-auto" && request.method == "GET" -> {
                        MockResponse().setResponseCode(200).setBody("""{"full_name":"zimiaonei/lynkco-shizuku-auto","permissions":{"push":false,"admin":false}}""")
                    }
                    path == "/user" && request.method == "GET" -> {
                        MockResponse().setResponseCode(200).setBody("""{"login":"newowner"}""")
                    }
                    path == "/repos/newowner/lynkco-shizuku-auto" && request.method == "GET" -> {
                        val exists = dispatchedRepo[0].isNotEmpty() || oauthPollCount.get() >= 3
                        if (artifactDeleted.get() == 0 && request.headers["Authorization"] == "Bearer $ephemeralToken") {
                            // First call returns 404 before fork, then 200 after fork
                            if (dispatchedRepo[0] == "forked") {
                                MockResponse().setResponseCode(200).setBody("""{"full_name":"newowner/lynkco-shizuku-auto"}""")
                            } else {
                                dispatchedRepo[0] = "fork_checked"
                                MockResponse().setResponseCode(404)
                            }
                        } else {
                            MockResponse().setResponseCode(404)
                        }
                    }
                    path == "/repos/zimiaonei/lynkco-shizuku-auto/forks" && request.method == "POST" -> {
                        dispatchedRepo[0] = "forked"
                        MockResponse().setResponseCode(202).setBody("""{"full_name":"newowner/lynkco-shizuku-auto"}""")
                    }
                    path == "/repos/newowner/lynkco-shizuku-auto/actions/permissions" && request.method == "PUT" -> {
                        MockResponse().setResponseCode(204)
                    }
                    path.endsWith("/actions/workflows/extract-gric-secret.yml/dispatches") && request.method == "POST" -> {
                        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        val inputs = body["inputs"]!!.jsonObject
                        dispatchedPub[0] = inputs["sealed_pub_key"]!!.jsonPrimitive.content
                        dispatchedNonce[0] = inputs["job_nonce"]!!.jsonPrimitive.content
                        MockResponse().setResponseCode(204)
                    }
                    path.contains("/actions/workflows/extract-gric-secret.yml/runs") -> {
                        MockResponse().setResponseCode(200).setBody(
                            """{"workflow_runs":[{"id":9001,"status":"completed","conclusion":"success","html_url":"https://github.com/newowner/lynkco-shizuku-auto/actions/runs/9001","created_at":"2030-01-01T00:00:00Z"}]}"""
                        )
                    }
                    path == "/repos/newowner/lynkco-shizuku-auto/actions/runs/9001/artifacts" -> {
                        MockResponse().setResponseCode(200).setBody(
                            """{"artifacts":[{"id":701,"name":"gric-sealed-${dispatchedNonce[0]}","size_in_bytes":512}]}"""
                        )
                    }
                    path == "/repos/newowner/lynkco-shizuku-auto/actions/artifacts/701/zip" -> {
                        val sealed = GricSealCrypto.sealGricPayload(
                            recipientPubB64Url = dispatchedPub[0],
                            jobNonce = dispatchedNonce[0],
                            gricSecret = "DeviceFlowGricSecret2026",
                            apkVersion = "4.3.3",
                            verifiedBy = "online_dual_probe_no_har"
                        )
                        val zipBytes = buildArtifactZip("gric-sealed.json", """{"sealed_envelope":"$sealed"}""")
                        MockResponse().setResponseCode(200).setBody(Buffer().write(zipBytes))
                    }
                    path == "/repos/newowner/lynkco-shizuku-auto/actions/artifacts/701" && request.method == "DELETE" -> {
                        artifactDeleted.incrementAndGet()
                        MockResponse().setResponseCode(204)
                    }
                    else -> MockResponse().setResponseCode(404).setBody("""{"path":"$path"}""")
                }
            }
        }
        server.start()
        try {
            val base = server.url("").toString().trimEnd('/')
            val extractClient = GricExtractClient(
                httpClient = OkHttpClient(),
                apiBaseUrl = base,
                oauthBaseUrl = base
            )
            val controller = GricExtractController(
                configStore = configStore,
                extractClient = extractClient,
                scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default),
                sleepFn = {},
                pollIntervalMs = 10L
            )

            controller.startDeviceFlowExtract(
                clientId = "Iv23liTestClientId999",
                upstreamRepo = "zimiaonei/lynkco-shizuku-auto",
                ref = "master"
            )
            assertEquals("ABCD-EFGH", controller.uiState.value.deviceUserCode)

            controller.awaitPollingForTest()

            val state = controller.uiState.value
            assertEquals(GricExtractSessionState.COMPLETED, state.sessionState)
            assertEquals("newowner/lynkco-shizuku-auto", state.targetRepoResolved)
            assertTrue(state.hasGricSecret)
            assertEquals("DeviceFlowGricSecret2026", configStore.load().gricSecret)
            assertEquals(1, artifactDeleted.get())
            assertFalse("Ephemeral private key must be zeroed", controller.hasLivePrivateKeyForTest())
            assertFalse("Ephemeral GitHub token must be wiped from memory", controller.hasLiveDeviceTokenForTest())
            assertFalse(
                "Ephemeral GitHub token must NEVER be persisted to disk",
                configFile.readText(Charsets.UTF_8).contains(ephemeralToken)
            )
            assertTrue(configStore.load().gricExtractGithubPat.isEmpty())
        } finally {
            server.shutdown()
        }
    }

    private fun buildArtifactZip(entryName: String, content: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            zos.putNextEntry(ZipEntry(entryName))
            zos.write(content.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return out.toByteArray()
    }
}
