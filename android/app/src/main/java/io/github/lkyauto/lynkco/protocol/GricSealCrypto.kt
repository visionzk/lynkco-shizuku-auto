package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class UnsealedGricResult(
    val gricSecret: String,
    val apkVersion: String = "",
    val verifiedBy: String = "",
    val jobNonce: String = ""
)

/**
 * Pure Kotlin implementation of the `CCSEAL1.` end-to-end encrypted GRIC payload protocol,
 * providing exact wire parity with `src/lynkco/gric_seal.py`.
 */
object GricSealCrypto {
    const val SEAL_PREFIX: String = "CCSEAL1."
    const val SEAL_VERSION: Int = 1
    const val SEAL_INFO: String = "cloudcheck-gric-seal-v1"
    const val MAX_SEALED_LEN: Int = 4096
    val NONCE_REGEX: Regex = Regex("^[A-Za-z0-9_-]{8,64}$")
    private val SEALED_TOKEN_REGEX: Regex = Regex("CCSEAL1\\.[A-Za-z0-9_-]{20,4096}")

    private const val GCM_IV_BYTES: Int = 12
    private const val GCM_TAG_BITS: Int = 128

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /**
     * Extract a `CCSEAL1.<b64url>` envelope from raw text, a log line (`SEALED_ENVELOPE=CCSEAL1...`),
     * or a JSON snippet (`{"sealed_envelope":"CCSEAL1..."}`).
     */
    fun extractSealedToken(raw: String): String {
        val text = raw.trim()
        require(text.isNotEmpty()) { "加密信封内容为空" }
        val match = SEALED_TOKEN_REGEX.find(text)
        if (match != null) {
            return match.value
        }
        if (text.startsWith(SEAL_PREFIX)) {
            return text
        }
        throw IllegalArgumentException("未识别到有效的 $SEAL_PREFIX 加密信封")
    }

    fun validateNonce(jobNonce: String): String {
        val cleaned = jobNonce.trim()
        require(NONCE_REGEX.matches(cleaned)) {
            "job_nonce 格式非法（须为 8-64 位 URL 安全字符）"
        }
        return cleaned
    }

    fun validateGricSecret(raw: String): String {
        val cleaned = raw.trim()
        require(cleaned.length in 8..128) {
            "gricSecret 长度非法（须为 8-128 个字符）"
        }
        require(cleaned.all { ch -> ch.code in 33..126 }) {
            "gricSecret 包含空白或非可见 ASCII 字符"
        }
        SecretMasker.register(cleaned)
        return cleaned
    }

    fun encodeBase64UrlNoPad(data: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(data)

    fun decodeBase64UrlNoPad(text: String): ByteArray {
        val cleaned = text.trim()
        require(cleaned.isNotEmpty()) { "Base64URL 数据不能为空" }
        return Base64.getUrlDecoder().decode(cleaned)
    }

    fun fingerprintPublicKey(pubB64Url: String): String {
        val raw = decodeBase64UrlNoPad(pubB64Url)
        require(raw.size == X25519Pure.KEY_SIZE) { "公钥必须解码为 32 字节" }
        val digest = MessageDigest.getInstance("SHA-256").digest(raw)
        val sb = StringBuilder(12)
        for (i in 0 until 6) {
            val b = digest[i].toInt() and 0xff
            sb.append(HEX_CHARS[(b ushr 4) and 0x0f])
            sb.append(HEX_CHARS[b and 0x0f])
        }
        return sb.toString()
    }

    internal fun deriveAesKey(sharedSecret: ByteArray, jobNonce: String): ByteArray {
        require(sharedSecret.size == X25519Pure.KEY_SIZE) { "共享密钥长度必须为 32 字节" }
        val nonceBytes = jobNonce.toByteArray(Charsets.UTF_8)
        // RFC 5869 HKDF-Extract: PRK = HMAC-SHA256(salt = nonceBytes, ikm = sharedSecret)
        val prkMac = Mac.getInstance("HmacSHA256")
        prkMac.init(SecretKeySpec(nonceBytes, "HmacSHA256"))
        val prk = prkMac.doFinal(sharedSecret)
        try {
            // RFC 5869 HKDF-Expand (32 bytes = 1 block): OKM = HMAC-SHA256(PRK, info || 0x01)
            val infoBytes = SEAL_INFO.toByteArray(Charsets.UTF_8)
            val okmInput = ByteArray(infoBytes.size + 1)
            System.arraycopy(infoBytes, 0, okmInput, 0, infoBytes.size)
            okmInput[infoBytes.size] = 0x01
            val okmMac = Mac.getInstance("HmacSHA256")
            okmMac.init(SecretKeySpec(prk, "HmacSHA256"))
            return okmMac.doFinal(okmInput)
        } finally {
            prk.fill(0)
        }
    }

    fun sealGricPayload(
        recipientPubB64Url: String,
        jobNonce: String,
        gricSecret: String,
        apkVersion: String = "",
        verifiedBy: String = "",
        random: SecureRandom = SecureRandom()
    ): String {
        val nonce = validateNonce(jobNonce)
        val validSecret = validateGricSecret(gricSecret)
        val recPubRaw = decodeBase64UrlNoPad(recipientPubB64Url)
        require(recPubRaw.size == X25519Pure.KEY_SIZE) {
            "recipientPubB64Url 必须解码为 32 字节 X25519 公钥"
        }

        val (ephPriv, ephPub) = X25519Pure.generateKeyPair(random)
        var shared = ByteArray(0)
        var aesKey = ByteArray(0)
        try {
            shared = X25519Pure.x25519(ephPriv, recPubRaw)
            aesKey = deriveAesKey(shared, nonce)
            val iv = ByteArray(GCM_IV_BYTES)
            random.nextBytes(iv)
            val aad = "$SEAL_INFO:$nonce".toByteArray(Charsets.UTF_8)

            val innerObj = buildJsonObject {
                put("gricSecret", validSecret)
                if (apkVersion.isNotBlank()) put("apkVersion", apkVersion.trim())
                if (verifiedBy.isNotBlank()) put("verifiedBy", verifiedBy.trim())
                put("job_nonce", nonce)
            }
            val plaintext = json.encodeToString(innerObj).toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(aad)
            val ct = cipher.doFinal(plaintext)
            plaintext.fill(0)

            val envelope = buildJsonObject {
                put("v", SEAL_VERSION)
                put("n", nonce)
                put("epk", encodeBase64UrlNoPad(ephPub))
                put("iv", encodeBase64UrlNoPad(iv))
                put("ct", encodeBase64UrlNoPad(ct))
            }
            val encoded = json.encodeToString(envelope).toByteArray(Charsets.UTF_8)
            return "$SEAL_PREFIX${encodeBase64UrlNoPad(encoded)}"
        } finally {
            ephPriv.fill(0)
            shared.fill(0)
            aesKey.fill(0)
        }
    }

    fun unsealJsonPayload(
        privRaw: ByteArray,
        sealedEnvelope: String,
        expectedNonce: String
    ): JsonObject {
        val expNonce = validateNonce(expectedNonce)
        require(privRaw.size == X25519Pure.KEY_SIZE) { "privRaw 必须为 32 字节 X25519 私钥" }
        val token = extractSealedToken(sealedEnvelope)
        require(token.isNotEmpty() && token.length <= MAX_SEALED_LEN) {
            "加密信封长度非法"
        }
        require(token.startsWith(SEAL_PREFIX)) {
            "加密信封前缀非法（须以 $SEAL_PREFIX 开头）"
        }

        val envelope: JsonObject = try {
            val envBytes = decodeBase64UrlNoPad(token.removePrefix(SEAL_PREFIX))
            json.parseToJsonElement(String(envBytes, Charsets.UTF_8)).jsonObject
        } catch (exc: Exception) {
            throw IllegalArgumentException("加密信封格式损坏，无法解析", exc)
        }

        val version = envelope["v"]?.jsonPrimitive?.intOrNull
        require(version == SEAL_VERSION) { "不支持的加密信封版本" }

        val envNonce = envelope["n"]?.jsonPrimitive?.contentOrNull.orEmpty()
        require(constantTimeEquals(envNonce, expNonce)) {
            "加密信封 job_nonce 与当前会话不匹配"
        }

        val epkRaw: ByteArray
        val iv: ByteArray
        val ct: ByteArray
        try {
            epkRaw = decodeBase64UrlNoPad(envelope["epk"]?.jsonPrimitive?.contentOrNull.orEmpty())
            iv = decodeBase64UrlNoPad(envelope["iv"]?.jsonPrimitive?.contentOrNull.orEmpty())
            ct = decodeBase64UrlNoPad(envelope["ct"]?.jsonPrimitive?.contentOrNull.orEmpty())
        } catch (exc: Exception) {
            throw IllegalArgumentException("加密信封 Base64 字段损坏", exc)
        }
        require(epkRaw.size == X25519Pure.KEY_SIZE && iv.size == GCM_IV_BYTES && ct.size >= 16) {
            "加密信封密文或公钥长度非法"
        }

        var shared = ByteArray(0)
        var aesKey = ByteArray(0)
        var plaintext = ByteArray(0)
        try {
            shared = X25519Pure.x25519(privRaw, epkRaw)
            aesKey = deriveAesKey(shared, expNonce)
            val aad = "$SEAL_INFO:$expNonce".toByteArray(Charsets.UTF_8)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(aad)
            plaintext = cipher.doFinal(ct)

            val data = json.parseToJsonElement(String(plaintext, Charsets.UTF_8)).jsonObject
            val innerNonce = data["job_nonce"]?.jsonPrimitive?.contentOrNull.orEmpty()
            require(constantTimeEquals(innerNonce, expNonce)) {
                "解密载荷中的 job_nonce 校验失败"
            }
            return data
        } catch (exc: IllegalArgumentException) {
            throw exc
        } catch (exc: Exception) {
            throw IllegalArgumentException("加密信封解密失败（密钥不匹配或内容已被篡改）", exc)
        } finally {
            shared.fill(0)
            aesKey.fill(0)
            plaintext.fill(0)
        }
    }

    fun unsealGricPayload(
        sealedEnvelope: String,
        privRaw: ByteArray,
        expectedNonce: String
    ): UnsealedGricResult {
        val expNonce = validateNonce(expectedNonce)
        val data = unsealJsonPayload(
            privRaw = privRaw,
            sealedEnvelope = sealedEnvelope,
            expectedNonce = expNonce
        )
        val rawSecret = data["gricSecret"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val validSecret = validateGricSecret(rawSecret)
        val apkVersion = data["apkVersion"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val verifiedBy = data["verifiedBy"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        return UnsealedGricResult(
            gricSecret = validSecret,
            apkVersion = apkVersion,
            verifiedBy = verifiedBy,
            jobNonce = expNonce
        )
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
