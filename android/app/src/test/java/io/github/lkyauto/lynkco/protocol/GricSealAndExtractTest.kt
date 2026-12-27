package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.EncryptedConfigStore
import io.github.lkyauto.lynkco.state.SecretCipher
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.test.runTest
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class GricSealAndExtractTest {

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

    @Before
    fun setUp() {
        SecretMasker.clear()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        SecretMasker.clear()
        runCatching { server.shutdown() }
    }

    private fun testHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0)
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private fun buildZipBytes(entryName: String, content: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry(entryName))
            zos.write(content)
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    @Test
    fun x25519Rfc7748Section61AliceBobAndIteratedVectors() {
        // RFC 7748 Section 6.1 official test vectors
        val alicePriv = hexToBytes("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val alicePubExpected = hexToBytes("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a")
        val bobPriv = hexToBytes("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        val bobPubExpected = hexToBytes("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f")
        val sharedExpected = hexToBytes("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742")

        val alicePub = X25519Pure.publicFromPrivate(alicePriv)
        val bobPub = X25519Pure.publicFromPrivate(bobPriv)
        assertArrayEquals(alicePubExpected, alicePub)
        assertArrayEquals(bobPubExpected, bobPub)

        val sharedAB = X25519Pure.x25519(alicePriv, bobPub)
        val sharedBA = X25519Pure.x25519(bobPriv, alicePub)
        assertArrayEquals(sharedExpected, sharedAB)
        assertArrayEquals(sharedExpected, sharedBA)

        // RFC 7748 Section 5.2 iterated test vector (1 and 1000 iterations)
        var k = ByteArray(32).apply { this[0] = 9 }
        var u = ByteArray(32).apply { this[0] = 9 }
        val r1 = X25519Pure.scalarMult(k, u)
        assertEquals(
            "422c8e7a6227d7bca1350b3e2bb7279f7897b87bb6854b783c60e80311ae3079",
            bytesToHex(r1)
        )
        u = k
        k = r1
        for (i in 1 until 1000) {
            val next = X25519Pure.scalarMult(k, u)
            u = k
            k = next
        }
        assertEquals(
            "684cf59ba83309552800ef566f2f4d3c1c3887c49360e3875f2eb94d99532c51",
            bytesToHex(k)
        )
    }

    @Test
    fun x25519RejectsLowOrderPoints() {
        val (priv, _) = X25519Pure.generateKeyPair()
        val lowOrderPoints = listOf(
            ByteArray(32), // 0
            ByteArray(32).apply { this[0] = 1 }, // 1 (order 2)
            hexToBytes("e0eb7a7c3b41b8ae1656e3faf19fc46ada098deb9c32b1fd866205165f49b800"),
            hexToBytes("5f9c95bca3508c24b1d0b1559c83ef5b04445cc4581c8e86d8224eddd09f1157"),
            hexToBytes("edffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f") // p
        )
        for (pt in lowOrderPoints) {
            try {
                X25519Pure.x25519(priv, pt)
                fail("Expected low-order point ${bytesToHex(pt)} to be rejected")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun ccseal1CrossLanguagePythonVectorAndTamperRejection() {
        // Fixed vector generated directly by Python src/lynkco/gric_seal.py using Alice RFC 7748 key
        val alicePriv = hexToBytes("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val alicePubB64 = "hSDwCYkwp1R0i33ctD73Wg2_Og0mOBr066SpjqqbTmo"
        val nonce = "a1b2c3d4e5f60718"
        val pySealed = "CCSEAL1.eyJ2IjoxLCJuIjoiYTFiMmMzZDRlNWY2MDcxOCIsImVwayI6IjgwaVUxdFQ3N096VkNTY2FpUHc3RnZ1cE5fTXpFY0xCRlN5SzdFc3ZaeUEiLCJpdiI6Imtna1Fvb1JiV25hYnlnYVYiLCJjdCI6Im85a1Y5d3FsR0d3ZWx6NGVRUF83eHk4MVBfVlhMSTNIWXZER1dOcWVjNHVsbllaU3E5dGdnTXViR0xkemNxc2d1dlNiS09uSlFEUkprQi1lN0NkVGQxbG9WWW5ZSVVYc1JIbVFMNGJnMGFEaTFTSExLd3V5SFRvckVhRVpVODJHSGxsUnlBZmQ1ODhjUGZzaE1UOGh3XzVwR0dGRHcySmd5a09fOUNxYmZuZ0VoR2YyeWp6TjFrazczNG0xM1ZDbHRPQXgzYjJ3In0"

        assertEquals("300c9c9603b9", GricSealCrypto.fingerprintPublicKey(alicePubB64))

        val unsealedPy = GricSealCrypto.unsealGricPayload(pySealed, alicePriv, nonce)
        assertEquals("cross_lang_test_secret_9876543210", unsealedPy.gricSecret)
        assertEquals("4.3.3", unsealedPy.apkVersion)
        assertEquals("python_gric_seal", unsealedPy.verifiedBy)
        assertEquals("secret=***", SecretMasker.redact("secret=cross_lang_test_secret_9876543210"))

        // Kotlin round-trip
        val (rxPriv, rxPub) = X25519Pure.generateKeyPair()
        val rxPubB64 = GricSealCrypto.encodeBase64UrlNoPad(rxPub)
        val ktSealed = GricSealCrypto.sealGricPayload(
            recipientPubB64Url = rxPubB64,
            jobNonce = "deadbeefcafebabe",
            gricSecret = "kt_roundtrip_secret_0123456789",
            apkVersion = "4.3.4",
            verifiedBy = "kotlin_test"
        )
        val ktOpened = GricSealCrypto.unsealGricPayload(ktSealed, rxPriv, "deadbeefcafebabe")
        assertEquals("kt_roundtrip_secret_0123456789", ktOpened.gricSecret)
        assertEquals("4.3.4", ktOpened.apkVersion)
        assertEquals("kotlin_test", ktOpened.verifiedBy)

        // Wrong nonce
        assertThrowsIllegalArg {
            GricSealCrypto.unsealGricPayload(ktSealed, rxPriv, "0000000000000000")
        }

        // Wrong prefix & > 4096 length
        assertThrowsIllegalArg {
            GricSealCrypto.unsealGricPayload("CCSEAL2.abc", rxPriv, "deadbeefcafebabe")
        }
        assertThrowsIllegalArg {
            GricSealCrypto.unsealGricPayload("CCSEAL1." + "A".repeat(4100), rxPriv, "deadbeefcafebabe")
        }

        // Tamper envelope fields (n, epk, iv, ct)
        val rawEnv = String(GricSealCrypto.decodeBase64UrlNoPad(ktSealed.removePrefix("CCSEAL1.")), Charsets.UTF_8)
        val envObj = json.parseToJsonElement(rawEnv).jsonObject

        val tamperedN = buildJsonObject {
            put("v", 1)
            put("n", "1111111111111111")
            put("epk", envObj["epk"]!!.jsonPrimitive.content)
            put("iv", envObj["iv"]!!.jsonPrimitive.content)
            put("ct", envObj["ct"]!!.jsonPrimitive.content)
        }
        assertThrowsIllegalArg {
            GricSealCrypto.unsealGricPayload(
                "CCSEAL1." + GricSealCrypto.encodeBase64UrlNoPad(json.encodeToString(tamperedN).toByteArray()),
                rxPriv,
                "deadbeefcafebabe"
            )
        }

        val epkBytes = GricSealCrypto.decodeBase64UrlNoPad(envObj["epk"]!!.jsonPrimitive.content)
        epkBytes[0] = (epkBytes[0].toInt() xor 0x01).toByte()
        val tamperedEpk = buildJsonObject {
            put("v", 1)
            put("n", envObj["n"]!!.jsonPrimitive.content)
            put("epk", GricSealCrypto.encodeBase64UrlNoPad(epkBytes))
            put("iv", envObj["iv"]!!.jsonPrimitive.content)
            put("ct", envObj["ct"]!!.jsonPrimitive.content)
        }
        assertThrowsIllegalArg {
            GricSealCrypto.unsealGricPayload(
                "CCSEAL1." + GricSealCrypto.encodeBase64UrlNoPad(json.encodeToString(tamperedEpk).toByteArray()),
                rxPriv,
                "deadbeefcafebabe"
            )
        }

        val ivBytes = GricSealCrypto.decodeBase64UrlNoPad(envObj["iv"]!!.jsonPrimitive.content)
        ivBytes[0] = (ivBytes[0].toInt() xor 0x01).toByte()
        val tamperedIv = buildJsonObject {
            put("v", 1)
            put("n", envObj["n"]!!.jsonPrimitive.content)
            put("epk", envObj["epk"]!!.jsonPrimitive.content)
            put("iv", GricSealCrypto.encodeBase64UrlNoPad(ivBytes))
            put("ct", envObj["ct"]!!.jsonPrimitive.content)
        }
        assertThrowsIllegalArg {
            GricSealCrypto.unsealGricPayload(
                "CCSEAL1." + GricSealCrypto.encodeBase64UrlNoPad(json.encodeToString(tamperedIv).toByteArray()),
                rxPriv,
                "deadbeefcafebabe"
            )
        }

        val ctBytes = GricSealCrypto.decodeBase64UrlNoPad(envObj["ct"]!!.jsonPrimitive.content)
        ctBytes[0] = (ctBytes[0].toInt() xor 0x01).toByte()
        val tamperedCt = buildJsonObject {
            put("v", 1)
            put("n", envObj["n"]!!.jsonPrimitive.content)
            put("epk", envObj["epk"]!!.jsonPrimitive.content)
            put("iv", envObj["iv"]!!.jsonPrimitive.content)
            put("ct", GricSealCrypto.encodeBase64UrlNoPad(ctBytes))
        }
        assertThrowsIllegalArg {
            GricSealCrypto.unsealGricPayload(
                "CCSEAL1." + GricSealCrypto.encodeBase64UrlNoPad(json.encodeToString(tamperedCt).toByteArray()),
                rxPriv,
                "deadbeefcafebabe"
            )
        }

        // Invalid gricSecret format rejected
        assertThrowsIllegalArg {
            GricSealCrypto.validateGricSecret("short")
        }
        assertThrowsIllegalArg {
            GricSealCrypto.validateGricSecret("has space secret 123")
        }

        // Tamper inner job_nonce while encrypting with outer nonce
        val (ephPriv, ephPub) = X25519Pure.generateKeyPair()
        val shared = X25519Pure.x25519(ephPriv, rxPub)
        val aesKey = GricSealCrypto.deriveAesKey(shared, "deadbeefcafebabe")
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD("cloudcheck-gric-seal-v1:deadbeefcafebabe".toByteArray(Charsets.UTF_8))
        val badInnerCt = cipher.doFinal(
            """{"gricSecret":"validsecret12345","job_nonce":"wronginnernonce"}""".toByteArray(Charsets.UTF_8)
        )
        val innerMismatchEnv = "CCSEAL1." + GricSealCrypto.encodeBase64UrlNoPad(
            """{"v":1,"n":"deadbeefcafebabe","epk":"${GricSealCrypto.encodeBase64UrlNoPad(ephPub)}","iv":"${GricSealCrypto.encodeBase64UrlNoPad(iv)}","ct":"${GricSealCrypto.encodeBase64UrlNoPad(badInnerCt)}"}""".toByteArray()
        )
        assertThrowsIllegalArg {
            GricSealCrypto.unsealGricPayload(innerMismatchEnv, rxPriv, "deadbeefcafebabe")
        }

        // Explicit JSON null for apkVersion & verifiedBy must yield "" (not "null")
        val nullIv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val nullCipher = Cipher.getInstance("AES/GCM/NoPadding")
        nullCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, nullIv))
        nullCipher.updateAAD("cloudcheck-gric-seal-v1:deadbeefcafebabe".toByteArray(Charsets.UTF_8))
        val nullFieldsCt = nullCipher.doFinal(
            """{"gricSecret":"null_fields_secret_12345","apkVersion":null,"verifiedBy":null,"job_nonce":"deadbeefcafebabe"}""".toByteArray(Charsets.UTF_8)
        )
        val nullFieldsEnv = "CCSEAL1." + GricSealCrypto.encodeBase64UrlNoPad(
            """{"v":1,"n":"deadbeefcafebabe","epk":"${GricSealCrypto.encodeBase64UrlNoPad(ephPub)}","iv":"${GricSealCrypto.encodeBase64UrlNoPad(nullIv)}","ct":"${GricSealCrypto.encodeBase64UrlNoPad(nullFieldsCt)}"}""".toByteArray(Charsets.UTF_8)
        )
        val nullOpened = GricSealCrypto.unsealGricPayload(nullFieldsEnv, rxPriv, "deadbeefcafebabe")
        assertEquals("null_fields_secret_12345", nullOpened.gricSecret)
        assertEquals("", nullOpened.apkVersion)
        assertEquals("", nullOpened.verifiedBy)
    }

    @Test
    fun l1ManualSessionUnsealsSavesEncryptedAndZeroesPrivateKey() = runTest {
        val cfgFile = File(tempFolder.root, "config_l1.json")
        val store = EncryptedConfigStore(cfgFile, fakeCipher)
        val client = GricExtractClient(testHttpClient(), server.url("/").toString())
        val nowSec = AtomicLong(1_700_000_000L)
        val controller = GricExtractController(
            configStore = store,
            extractClient = client,
            scope = this,
            nowSecProvider = { nowSec.get() }
        )

        val snap = controller.startManualSession(repo = "owner/repo", ref = "main")
        assertEquals(GricExtractSessionState.AWAITING_PASTE, controller.uiState.value.sessionState)
        assertTrue(controller.hasLivePrivateKeyForTest())
        assertEquals(12, snap.pubKeyFingerprint.length)
        assertTrue(snap.jobNonce.matches(Regex("^[0-9a-f]{16}$")))

        val testSecret = "l1_extracted_gric_secret_998877"
        val sealed = GricSealCrypto.sealGricPayload(
            recipientPubB64Url = snap.sealedPubKey,
            jobNonce = snap.jobNonce,
            gricSecret = testSecret,
            apkVersion = "4.3.3",
            verifiedBy = "l1_test"
        )

        val opened = controller.unsealAndSave(sealed)
        assertEquals(testSecret, opened.gricSecret)
        assertFalse(controller.hasLivePrivateKeyForTest())
        assertEquals(GricExtractSessionState.COMPLETED, controller.uiState.value.sessionState)
        assertTrue(controller.uiState.value.hasGricSecret)
        assertEquals(testSecret, store.load().gricSecret)
        assertFalse(cfgFile.readText().contains(testSecret))
        assertEquals("***", SecretMasker.redact(testSecret))

        // Replay must fail because private key was zeroed
        try {
            controller.unsealAndSave(sealed)
            fail("Expected replay to fail after private key zeroing")
        } catch (_: IllegalStateException) {
            // expected
        }
    }

    @Test
    fun l1SessionTtlExpiryZeroesPrivateKey() = runTest {
        val store = EncryptedConfigStore(File(tempFolder.root, "config_ttl.json"), fakeCipher)
        val client = GricExtractClient(testHttpClient(), server.url("/").toString())
        val nowSec = AtomicLong(1_700_000_000L)
        val controller = GricExtractController(
            configStore = store,
            extractClient = client,
            scope = this,
            nowSecProvider = { nowSec.get() }
        )

        val snap = controller.startManualSession()
        val sealed = GricSealCrypto.sealGricPayload(
            recipientPubB64Url = snap.sealedPubKey,
            jobNonce = snap.jobNonce,
            gricSecret = "ttl_secret_123456"
        )

        nowSec.addAndGet(GricExtractController.SESSION_TTL_SEC + 1L)
        try {
            controller.unsealAndSave(sealed)
            fail("Expected expired session to reject unseal")
        } catch (_: IllegalStateException) {
            // expected
        }
        assertFalse(controller.hasLivePrivateKeyForTest())
        assertEquals(GricExtractSessionState.EXPIRED, controller.uiState.value.sessionState)
    }

    @Test
    fun l2AutoExtractDispatchesPollsDownloadsUnsealsAndDeletesArtifact() = runTest {
        val pat = "github_pat_UNIT_TEST_SECRET_1234567890"
        val extractedSecret = "l2_auto_extracted_secret_abcdef012345"
        val store = EncryptedConfigStore(File(tempFolder.root, "config_l2.json"), fakeCipher)
        val client = GricExtractClient(testHttpClient(), server.url("/").toString())
        val nowSec = AtomicLong(1_700_000_000L)
        val createdIso = Instant.ofEpochSecond(nowSec.get()).toString()

        val pollStep = AtomicInteger(0)
        val deletedArtifact = AtomicInteger(0)
        val capturedPub = AtomicReference("")
        val capturedNonce = AtomicReference("")

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val auth = request.getHeader("Authorization").orEmpty()
                assertEquals("Bearer $pat", auth)

                return when {
                    request.method == "POST" && path.endsWith("/actions/workflows/extract-gric-secret.yml/dispatches") -> {
                        val bodyJson = json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        assertEquals("master", bodyJson["ref"]!!.jsonPrimitive.content)
                        val inputs = bodyJson["inputs"]!!.jsonObject
                        capturedPub.set(inputs["sealed_pub_key"]!!.jsonPrimitive.content)
                        capturedNonce.set(inputs["job_nonce"]!!.jsonPrimitive.content)
                        assertEquals("34", inputs["sysimg_api"]!!.jsonPrimitive.content)
                        assertEquals("4.3.3", inputs["apk_version"]!!.jsonPrimitive.content)
                        MockResponse().setResponseCode(204)
                    }

                    request.method == "GET" && path.contains("/actions/workflows/extract-gric-secret.yml/runs") -> {
                        val step = pollStep.incrementAndGet()
                        val status = if (step == 1) "in_progress" else "completed"
                        val conclusion = if (step == 1) "" else "success"
                        MockResponse().setResponseCode(200).setBody(
                            """{"workflow_runs":[{"id":99001,"status":"$status","conclusion":"$conclusion","created_at":"$createdIso","html_url":"https://github.com/o/r/actions/runs/99001"}]}"""
                        )
                    }

                    request.method == "GET" && path.endsWith("/actions/runs/99001") -> {
                        pollStep.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(
                            """{"id":99001,"status":"completed","conclusion":"success","created_at":"$createdIso","html_url":"https://github.com/o/r/actions/runs/99001"}"""
                        )
                    }

                    request.method == "GET" && path.endsWith("/actions/runs/99001/artifacts") -> {
                        val nonceVal = capturedNonce.get()
                        val sealed = GricSealCrypto.sealGricPayload(
                            recipientPubB64Url = capturedPub.get(),
                            jobNonce = nonceVal,
                            gricSecret = extractedSecret,
                            apkVersion = "4.3.3",
                            verifiedBy = "online_dual_probe_no_har"
                        )
                        val zipBytes = buildZipBytes(
                            "gric-sealed-$nonceVal.json",
                            """{"sealed_envelope":"$sealed"}""".toByteArray(Charsets.UTF_8)
                        )
                        MockResponse().setResponseCode(200).setBody(
                            """{"artifacts":[{"id":771,"name":"gric-sealed-$nonceVal","size_in_bytes":${zipBytes.size}}]}"""
                        )
                    }

                    request.method == "GET" && path.endsWith("/actions/artifacts/771/zip") -> {
                        val nonceVal = capturedNonce.get()
                        val sealed = GricSealCrypto.sealGricPayload(
                            recipientPubB64Url = capturedPub.get(),
                            jobNonce = nonceVal,
                            gricSecret = extractedSecret,
                            apkVersion = "4.3.3",
                            verifiedBy = "online_dual_probe_no_har"
                        )
                        val zipBytes = buildZipBytes(
                            "gric-sealed-$nonceVal.json",
                            """{"sealed_envelope":"$sealed"}""".toByteArray(Charsets.UTF_8)
                        )
                        MockResponse().setResponseCode(200).setBody(Buffer().write(zipBytes))
                    }

                    request.method == "DELETE" && path.endsWith("/actions/artifacts/771") -> {
                        deletedArtifact.incrementAndGet()
                        MockResponse().setResponseCode(204)
                    }

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val controller = GricExtractController(
            configStore = store,
            extractClient = client,
            scope = this,
            nowSecProvider = { nowSec.get() },
            sleepFn = { /* instant test poll */ },
            pollIntervalMs = 1L
        )

        val snap = controller.startAutoExtract(
            repo = "zimiaonei/lynkco-shizuku-auto",
            ref = "master",
            pat = pat,
            sysimgApi = "34",
            apkVersion = "4.3.3"
        )
        assertNotEquals("", snap.sealedPubKey)

        controller.awaitPollingForTest()

        val ui = controller.uiState.value
        assertEquals(GricExtractSessionState.COMPLETED, ui.sessionState)
        assertFalse(ui.polling)
        assertTrue(ui.hasGricSecret)
        assertEquals("4.3.3", ui.apkVersion)
        assertEquals(1, deletedArtifact.get())
        assertFalse(controller.hasLivePrivateKeyForTest())
        assertEquals(extractedSecret, store.load().gricSecret)
        assertEquals(pat, store.load().gricExtractGithubPat)
        assertFalse(File(tempFolder.root, "config_l2.json").readText().contains(extractedSecret))
        assertFalse(File(tempFolder.root, "config_l2.json").readText().contains(pat))
        assertEquals("s=*** p=***", SecretMasker.redact("s=$extractedSecret p=$pat"))
    }

    @Test
    fun l2RejectsZipBombAbove256KbAndZeroesPrivateKey() = runTest {
        val pat = "github_pat_ZIPBOMB_TEST_0123456789"
        val store = EncryptedConfigStore(File(tempFolder.root, "config_bomb.json"), fakeCipher)
        val client = GricExtractClient(testHttpClient(), server.url("/").toString())
        val nowSec = AtomicLong(1_700_000_000L)
        val createdIso = Instant.ofEpochSecond(nowSec.get()).toString()
        val capturedNonce = AtomicReference("")

        // Highly compressible payload > 256 KB uncompressed, < 2 KB compressed
        val bombJson = ("{\"sealed_envelope\":\"" + "A".repeat(270 * 1024) + "\"}").toByteArray(Charsets.UTF_8)
        val bombZip = buildZipBytes("bomb.json", bombJson)
        assertTrue(bombZip.size < GricExtractClient.MAX_ARTIFACT_ZIP_BYTES)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    request.method == "POST" && path.endsWith("/dispatches") -> {
                        val bodyJson = json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        capturedNonce.set(bodyJson["inputs"]!!.jsonObject["job_nonce"]!!.jsonPrimitive.content)
                        MockResponse().setResponseCode(204)
                    }
                    path.contains("/runs") && path.endsWith("/artifacts") -> {
                        MockResponse().setResponseCode(200).setBody(
                            """{"artifacts":[{"id":55,"name":"gric-sealed-${capturedNonce.get()}","size_in_bytes":${bombZip.size}}]}"""
                        )
                    }
                    path.contains("/runs") -> {
                        MockResponse().setResponseCode(200).setBody(
                            """{"workflow_runs":[{"id":88,"status":"completed","conclusion":"success","created_at":"$createdIso","html_url":"https://github.com/o/r/actions/runs/88"}]}"""
                        )
                    }
                    path.endsWith("/artifacts/55/zip") -> {
                        MockResponse().setResponseCode(200).setBody(Buffer().write(bombZip))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val controller = GricExtractController(
            configStore = store,
            extractClient = client,
            scope = this,
            nowSecProvider = { nowSec.get() },
            sleepFn = {},
            pollIntervalMs = 1L
        )
        controller.startAutoExtract(
            repo = "zimiaonei/lynkco-shizuku-auto",
            ref = "master",
            pat = pat,
            sysimgApi = "31",
            apkVersion = ""
        )
        controller.awaitPollingForTest()

        assertEquals(GricExtractSessionState.FAILED, controller.uiState.value.sessionState)
        assertFalse(controller.hasLivePrivateKeyForTest())
        assertEquals("", store.load().gricSecret)

        // Metadata size_in_bytes > 256 KB must reject without even requesting /zip
        try {
            client.downloadAndExtractEnvelopeFromZip(
                repo = "zimiaonei/lynkco-shizuku-auto",
                pat = pat,
                artifactId = 999L,
                expectedSizeBytes = (GricExtractClient.MAX_ARTIFACT_ZIP_BYTES + 1).toLong()
            )
            fail("Expected oversized artifact metadata to be rejected")
        } catch (_: IllegalStateException) {
            // expected
        }
    }

    @Test
    fun l2WorkflowFailureZeroesPrivateKey() = runTest {
        val pat = "github_pat_FAILURE_TEST_0123456789"
        val store = EncryptedConfigStore(File(tempFolder.root, "config_fail.json"), fakeCipher)
        val client = GricExtractClient(testHttpClient(), server.url("/").toString())
        val nowSec = AtomicLong(1_700_000_000L)
        val createdIso = Instant.ofEpochSecond(nowSec.get()).toString()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    request.method == "POST" && path.endsWith("/dispatches") -> MockResponse().setResponseCode(204)
                    path.contains("/runs") -> MockResponse().setResponseCode(200).setBody(
                        """{"workflow_runs":[{"id":123,"status":"completed","conclusion":"failure","created_at":"$createdIso","html_url":"https://github.com/o/r/actions/runs/123"}]}"""
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val controller = GricExtractController(
            configStore = store,
            extractClient = client,
            scope = this,
            nowSecProvider = { nowSec.get() },
            sleepFn = {},
            pollIntervalMs = 1L
        )
        controller.startAutoExtract(
            repo = "zimiaonei/lynkco-shizuku-auto",
            ref = "master",
            pat = pat
        )
        controller.awaitPollingForTest()

        assertEquals(GricExtractSessionState.FAILED, controller.uiState.value.sessionState)
        assertEquals("https://github.com/o/r/actions/runs/123", controller.uiState.value.runUrl)
        assertFalse(controller.hasLivePrivateKeyForTest())
    }

    @Test
    fun l3SaveManualSecretsAndCancelZeroesPrivateKey() = runTest {
        val store = EncryptedConfigStore(File(tempFolder.root, "config_l3.json"), fakeCipher)
        val client = GricExtractClient(testHttpClient(), server.url("/").toString())
        val controller = GricExtractController(
            configStore = store,
            extractClient = client,
            scope = this
        )

        controller.startManualSession()
        assertTrue(controller.hasLivePrivateKeyForTest())
        controller.cancelSession()
        assertFalse(controller.hasLivePrivateKeyForTest())
        assertEquals(GricExtractSessionState.IDLE, controller.uiState.value.sessionState)

        controller.saveManualGricSecret(
            secret = "manual_gric_secret_12345678",
            lynkcoAppsecret = "manual_app_secret_abcdefgh"
        )
        assertTrue(controller.uiState.value.hasGricSecret)
        assertTrue(controller.uiState.value.hasLynkcoAppsecret)
        assertEquals("manual_gric_secret_12345678", store.load().gricSecret)
        assertEquals("manual_app_secret_abcdefgh", store.load().lynkcoAppsecret)
        assertEquals("a=*** b=***", SecretMasker.redact("a=manual_gric_secret_12345678 b=manual_app_secret_abcdefgh"))

        val reloaded = AppConfig()
        assertEquals("", reloaded.gricSecret)
    }

    private inline fun assertThrowsIllegalArg(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
