package io.github.lkyauto.lynkco.protocol

import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.URLDecoder
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

data class OnlinePairingDescriptor(
    val baseUrl: String,
    val pairId: String,
    val pairSecretB64Url: String
)

data class MobilePairSecretsPayload(
    val gricSecret: String = "",
    val lynkcoAppsecret: String = "",
    val nativeAppKey: String = "",
    val nativeAppSecret: String = "",
    val nativeAppCode: String = "",
    val loginAppCode: String = "",
    val createdAt: String = ""
) {
    fun includedLabels(): List<String> {
        val out = mutableListOf<String>()
        if (gricSecret.isNotBlank()) out += "gricSecret"
        if (lynkcoAppsecret.isNotBlank()) out += "lynkcoAppsecret"
        if (nativeAppKey.isNotBlank()) out += "nativeAppKey"
        if (nativeAppSecret.isNotBlank()) out += "nativeAppSecret"
        if (nativeAppCode.isNotBlank()) out += "nativeAppCode"
        if (loginAppCode.isNotBlank()) out += "loginAppCode"
        return out
    }

    fun isEmpty(): Boolean = includedLabels().isEmpty()
}

/**
 * Pure Kotlin cryptographic and QR decoding helpers for CloudCheck Server / Windows <-> Android pairing.
 * Provides byte-for-byte wire parity with `server/services/mobile_pair.py`.
 */
object MobilePairCrypto {
    const val PAIR_OFFLINE_PREFIX: String = "CCPAIR1."
    const val PAIR_OFFLINE_VERSION: Int = 1
    const val PAIR_OFFLINE_KDF: String = "pbkdf2-sha256"
    const val PAIR_OFFLINE_ITERATIONS: Int = 200_000
    const val PAIR_OFFLINE_AAD: String = "cloudcheck-mobile-pair-v1"
    const val PAIR_MAX_OFFLINE_TOKEN_LEN: Int = 8192

    const val PAIR_ONLINE_SCHEME: String = "ccpair"
    const val PAIR_ONLINE_HOST: String = "v1"

    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val SALT_BYTES = 16

    private val PIN_REGEX = Regex("^\\d{6}$")
    private val PAIR_ID_REGEX = Regex("^[0-9a-f]{16}$")
    private val OFFLINE_TOKEN_REGEX = Regex("CCPAIR1\\.[A-Za-z0-9_-]{20,8192}")

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val qrReaderHints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.CHARACTER_SET to "UTF-8",
        DecodeHintType.TRY_HARDER to true
    )

    fun extractOfflinePairToken(raw: String): String {
        val text = raw.trim()
        require(text.isNotEmpty()) { "离线配对内容为空" }
        val match = OFFLINE_TOKEN_REGEX.find(text)
            ?: throw IllegalArgumentException("未识别到有效的 $PAIR_OFFLINE_PREFIX 离线配对令牌")
        return match.value
    }

    fun looksLikeOnlinePairingUri(raw: String): Boolean =
        raw.trim().startsWith("$PAIR_ONLINE_SCHEME://$PAIR_ONLINE_HOST", ignoreCase = true)

    fun looksLikeOfflinePairingToken(raw: String): Boolean =
        OFFLINE_TOKEN_REGEX.containsMatchIn(raw)

    fun parseOnlinePairingUri(raw: String, allowInsecureForTest: Boolean = false): OnlinePairingDescriptor {
        val cleaned = raw.trim()
        require(cleaned.isNotEmpty()) { "配对链接为空" }
        val uri = try {
            URI(cleaned)
        } catch (exc: Exception) {
            throw IllegalArgumentException("配对二维码链接格式非法", exc)
        }
        require(uri.scheme.equals(PAIR_ONLINE_SCHEME, ignoreCase = true) &&
            uri.host.equals(PAIR_ONLINE_HOST, ignoreCase = true)
        ) {
            "不支持的配对协议（须为 ccpair://v1）"
        }

        val queryMap = parseQuery(uri.rawQuery.orEmpty())
        val rawUrl = queryMap["u"].orEmpty().trim().trimEnd('/')
        val pairId = queryMap["id"].orEmpty().trim().lowercase()
        val pairSecret = queryMap["k"].orEmpty().trim()

        val validBaseUrl = validateHttpsBaseUrl(rawUrl, allowInsecureForTest = allowInsecureForTest)
        require(PAIR_ID_REGEX.matches(pairId)) { "配对会话 ID 格式非法" }
        val secretBytes = decodeBase64UrlNoPad(pairSecret)
        require(secretBytes.size == 32) { "配对会话密钥长度非法" }
        SecretMasker.register(pairSecret)

        return OnlinePairingDescriptor(
            baseUrl = validBaseUrl,
            pairId = pairId,
            pairSecretB64Url = pairSecret
        )
    }

    fun validateHttpsBaseUrl(rawUrl: String, allowInsecureForTest: Boolean = false): String {
        val cleaned = rawUrl.trim().trimEnd('/')
        require(cleaned.isNotEmpty()) { "配对站点地址为空" }
        require(cleaned.none { it.isWhitespace() || it.code < 32 || it == '\\' }) {
            "配对站点地址包含非法字符"
        }
        val parsed = try {
            URI(cleaned)
        } catch (exc: Exception) {
            throw IllegalArgumentException("配对站点地址格式非法", exc)
        }
        val schemeOk = parsed.scheme.equals("https", ignoreCase = true) ||
            (allowInsecureForTest && parsed.scheme.equals("http", ignoreCase = true))
        require(schemeOk) {
            "在线免输码配对仅支持 HTTPS 站点；本地 HTTP / Windows 桌面版请改用离线加密二维码"
        }
        require(!parsed.host.isNullOrBlank() && parsed.rawUserInfo == null) {
            "配对站点地址格式非法（禁止包含 userinfo@）"
        }
        require(parsed.rawQuery == null && parsed.rawFragment == null) {
            "配对站点地址不能包含查询参数或片段"
        }
        return cleaned
    }

    fun computeOnlineProof(
        pairSecretB64Url: String,
        pairId: String,
        clientPubKeyB64Url: String
    ): String {
        val secretBytes = decodeBase64UrlNoPad(pairSecretB64Url)
        require(secretBytes.size == 32) { "pair_secret 长度非法" }
        try {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secretBytes, "HmacSHA256"))
            val msg = "$pairId:$clientPubKeyB64Url".toByteArray(Charsets.UTF_8)
            val digest = mac.doFinal(msg)
            return GricSealCrypto.encodeBase64UrlNoPad(digest)
        } finally {
            secretBytes.fill(0)
        }
    }

    fun unsealOfflinePairingToken(token: String, pin: String): MobilePairSecretsPayload {
        val usePin = pin.trim()
        require(PIN_REGEX.matches(usePin)) { "配对码必须为 6 位数字" }
        SecretMasker.register(usePin)

        val cleaned = extractOfflinePairToken(token)
        require(cleaned.length <= PAIR_MAX_OFFLINE_TOKEN_LEN) {
            "离线配对信封长度非法"
        }

        val envelope: JsonObject = try {
            val envBytes = decodeBase64UrlNoPad(cleaned.removePrefix(PAIR_OFFLINE_PREFIX))
            json.parseToJsonElement(String(envBytes, Charsets.UTF_8)).jsonObject
        } catch (exc: Exception) {
            throw IllegalArgumentException("离线配对信封格式损坏", exc)
        }

        val version = envelope["v"]?.jsonPrimitive?.intOrNull
        require(version == PAIR_OFFLINE_VERSION) { "不支持的离线配对信封版本" }
        val kdf = envelope["kdf"]?.jsonPrimitive?.contentOrNull.orEmpty()
        require(kdf == PAIR_OFFLINE_KDF) { "不支持的 KDF 算法" }
        val iters = envelope["iter"]?.jsonPrimitive?.intOrNull
        require(iters == PAIR_OFFLINE_ITERATIONS) { "离线配对迭代次数非法" }

        val salt: ByteArray
        val iv: ByteArray
        val ct: ByteArray
        try {
            salt = decodeBase64UrlNoPad(envelope["s"]?.jsonPrimitive?.contentOrNull.orEmpty())
            iv = decodeBase64UrlNoPad(envelope["iv"]?.jsonPrimitive?.contentOrNull.orEmpty())
            ct = decodeBase64UrlNoPad(envelope["ct"]?.jsonPrimitive?.contentOrNull.orEmpty())
        } catch (exc: Exception) {
            throw IllegalArgumentException("离线配对信封 Base64 字段损坏", exc)
        }
        require(salt.size == SALT_BYTES && iv.size == GCM_IV_BYTES && ct.size >= 16) {
            "离线配对信封参数长度非法"
        }

        val pinChars = usePin.toCharArray()
        var derivedKey = ByteArray(0)
        var plaintext = ByteArray(0)
        try {
            val spec = PBEKeySpec(pinChars, salt, iters, 256)
            derivedKey = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            spec.clearPassword()

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(derivedKey, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, iv)
            )
            cipher.updateAAD(PAIR_OFFLINE_AAD.toByteArray(Charsets.UTF_8))
            plaintext = cipher.doFinal(ct)

            val data = json.parseToJsonElement(String(plaintext, Charsets.UTF_8)).jsonObject
            return parseSecretsPayload(data)
        } catch (exc: IllegalArgumentException) {
            throw exc
        } catch (exc: Exception) {
            throw IllegalArgumentException("配对码错误或离线信封已被篡改", exc)
        } finally {
            pinChars.fill('\u0000')
            derivedKey.fill(0)
            plaintext.fill(0)
        }
    }

    fun parseSecretsPayload(data: JsonObject): MobilePairSecretsPayload {
        val rawGric = data["gricSecret"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val rawAppsecret = data["lynkcoAppsecret"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val rawNativeKey = data["nativeAppKey"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val rawNativeSecret = data["nativeAppSecret"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val rawNativeCode = data["nativeAppCode"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val rawLoginCode = data["loginAppCode"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val createdAt = data["createdAt"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

        val validGric = if (rawGric.isNotEmpty()) GricSealCrypto.validateGricSecret(rawGric) else ""
        if (rawAppsecret.isNotEmpty()) {
            require(rawAppsecret.length in 8..256 && rawAppsecret.none { it.isWhitespace() || it.code !in 33..126 }) {
                "lynkcoAppsecret 格式或长度非法"
            }
            SecretMasker.register(rawAppsecret)
        }
        if (rawNativeSecret.isNotEmpty()) SecretMasker.register(rawNativeSecret)
        if (rawNativeCode.isNotEmpty()) SecretMasker.register(rawNativeCode)
        if (rawLoginCode.isNotEmpty()) SecretMasker.register(rawLoginCode)

        val payload = MobilePairSecretsPayload(
            gricSecret = validGric,
            lynkcoAppsecret = rawAppsecret,
            nativeAppKey = rawNativeKey,
            nativeAppSecret = rawNativeSecret,
            nativeAppCode = rawNativeCode,
            loginAppCode = rawLoginCode,
            createdAt = createdAt
        )
        require(!payload.isEmpty()) { "配对载荷中不包含任何有效密钥字段" }
        return payload
    }

    fun decodeQrFromBitmap(bitmap: Bitmap): String? {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return null
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val source = RGBLuminanceSource(width, height, pixels)
        return decodeWithReader(source)
    }

    fun decodeQrFromYuvPlane(
        yData: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int
    ): String? {
        if (width <= 0 || height <= 0 || yData.isEmpty()) return null
        val compact = if (rowStride == width && yData.size >= width * height) {
            yData
        } else {
            val buf = ByteArray(width * height)
            for (row in 0 until height) {
                val srcOffset = row * rowStride
                val copyLen = minOf(width, yData.size - srcOffset)
                if (copyLen <= 0) break
                System.arraycopy(yData, srcOffset, buf, row * width, copyLen)
            }
            buf
        }
        val source = PlanarYUVLuminanceSource(
            compact,
            width,
            height,
            0,
            0,
            width,
            height,
            false
        )
        return decodeWithReader(source)
    }

    internal fun decodeQrFromMatrixForTest(rows: List<String>, quietZone: Int = 4): String? {
        require(rows.isNotEmpty())
        val h = rows.size
        val w = rows[0].length
        val scale = 4
        val totalW = (w + quietZone * 2) * scale
        val totalH = (h + quietZone * 2) * scale
        val pixels = IntArray(totalW * totalH) { 0xFFFFFFFF.toInt() }
        for (r in 0 until h) {
            for (c in 0 until w) {
                if (rows[r][c] == '#') {
                    val py0 = (r + quietZone) * scale
                    val px0 = (c + quietZone) * scale
                    for (dy in 0 until scale) {
                        for (dx in 0 until scale) {
                            pixels[(py0 + dy) * totalW + (px0 + dx)] = 0xFF000000.toInt()
                        }
                    }
                }
            }
        }
        val source = RGBLuminanceSource(totalW, totalH, pixels)
        return decodeWithReader(source)
    }

    private fun decodeWithReader(source: com.google.zxing.LuminanceSource): String? {
        val reader = MultiFormatReader()
        return try {
            reader.decode(BinaryBitmap(HybridBinarizer(source)), qrReaderHints).text
        } catch (_: Throwable) {
            null
        } finally {
            reader.reset()
        }
    }

    private fun parseQuery(rawQuery: String): Map<String, String> {
        if (rawQuery.isBlank()) return emptyMap()
        val result = mutableMapOf<String, String>()
        for (part in rawQuery.split("&")) {
            if (part.isBlank()) continue
            val eq = part.indexOf('=')
            val key = if (eq >= 0) part.substring(0, eq) else part
            val value = if (eq >= 0) part.substring(eq + 1) else ""
            result[URLDecoder.decode(key, Charsets.UTF_8.name())] =
                URLDecoder.decode(value, Charsets.UTF_8.name())
        }
        return result
    }

    private fun decodeBase64UrlNoPad(text: String): ByteArray {
        val cleaned = text.trim()
        require(cleaned.isNotEmpty()) { "Base64URL 数据不能为空" }
        return Base64.getUrlDecoder().decode(cleaned)
    }
}
