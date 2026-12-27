package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong

object GricCrypto {
    const val GRIC_BASE_URL = "https://gric-hf-api.geely.com"
    const val GRIC_API_BASE_URL = "https://gric-api.geely.com"
    const val GRIC_DEFAULT_APP_ID = "GEELYCNCH001M0001"
    const val GRIC_DEFAULT_APP_VERSION = "4.2.6"

    const val DEFAULT_VEH_AES_KEY = "2cd8bafdd1c4789a"
    const val DEFAULT_VEH_AES_IV = "765a61ce8a29a2e1"

    private val ALLOWED_TSP_HOST_SUFFIXES = listOf(".geely.com", ".lynkco.com", ".lynkco.com.cn")
    private val IPV4_LITERAL_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val jwtJson = Json { ignoreUnknownKeys = true }

    /**
     * Anti-SSRF allowlist for `tspHost` returned by GRIC vehicle list.
     * Only HTTPS hosts under `.geely.com`, `.lynkco.com`, `.lynkco.com.cn` with no userinfo,
     * no custom/non-443 port, no path/query/fragment, and no IP literals are permitted.
     */
    fun resolveSafeTspHost(rawHost: String?): String {
        val cleaned = rawHost?.trim().orEmpty()
        if (cleaned.isEmpty()) return GRIC_BASE_URL
        if (cleaned.any { it.isWhitespace() || it.code < 32 || it.code == 127 || it == '\\' }) {
            return GRIC_BASE_URL
        }
        val candidate = if ("://" in cleaned) cleaned else "https://$cleaned"
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return GRIC_BASE_URL

        val scheme = uri.scheme?.lowercase() ?: return GRIC_BASE_URL
        if (scheme != "https") return GRIC_BASE_URL
        if (!uri.rawUserInfo.isNullOrEmpty()) return GRIC_BASE_URL
        val authority = uri.rawAuthority ?: return GRIC_BASE_URL
        if ('@' in authority) return GRIC_BASE_URL

        // Reject explicit port syntax except optional :443, and reject malformed ports
        if (uri.port != -1 && uri.port != 443) return GRIC_BASE_URL
        if (':' in authority && !authority.startsWith("[") && uri.port == -1) {
            return GRIC_BASE_URL
        }

        val rawPath = uri.rawPath.orEmpty()
        if (rawPath.isNotEmpty() && rawPath != "/") return GRIC_BASE_URL
        if (uri.rawQuery != null || uri.rawFragment != null || candidate.contains('?') || candidate.contains('#')) {
            return GRIC_BASE_URL
        }

        val host = uri.host?.trimEnd('.')?.lowercase().orEmpty()
        if (host.isEmpty() || '[' in host || ']' in host) return GRIC_BASE_URL
        if (isIpLiteral(host)) return GRIC_BASE_URL

        val matchesSuffix = ALLOWED_TSP_HOST_SUFFIXES.any { suffix ->
            host.endsWith(suffix) && host.length > suffix.length
        }
        if (!matchesSuffix) return GRIC_BASE_URL

        // Ensure no empty DNS labels (e.g. "..geely.com")
        val labels = host.split('.')
        if (labels.any { it.isEmpty() }) return GRIC_BASE_URL

        return "https://$host"
    }

    private fun isIpLiteral(host: String): Boolean {
        if (IPV4_LITERAL_REGEX.matches(host)) return true
        if (':' in host) return true
        // Numeric IPv4 (decimal/octal/hex single-label integer)
        if (host.all { it.isDigit() } || host.startsWith("0x")) return true
        val parts = host.split('.')
        if (parts.size == 4 && parts.all { p -> p.isNotEmpty() && p.all { it.isDigit() } }) {
            return true
        }
        return false
    }

    /**
     * Encrypts VIN plaintext into `X-VEHICLE-IDENTIFIER`: `Base64(AES-128-CBC-PKCS7(vin))`.
     */
    fun encryptVehicleIdentifier(
        vin: String,
        aesKey: String = DEFAULT_VEH_AES_KEY,
        aesIv: String = DEFAULT_VEH_AES_IV
    ): String {
        val cleanedVin = vin.trim()
        require(cleanedVin.isNotEmpty()) { "VIN 不能为空" }
        val keyBytes = aesKey.toByteArray(Charsets.UTF_8)
        val ivBytes = aesIv.toByteArray(Charsets.UTF_8)
        require(keyBytes.size == 16 && ivBytes.size == 16) {
            "VIN 加密 key/iv 必须各为 16 字节（当前 ${keyBytes.size}/${ivBytes.size}）"
        }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        val encrypted = cipher.doFinal(cleanedVin.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(encrypted)
    }

    /**
     * Ensures GRIC `X-DEVICE-ID` length >= 18 to avoid `00A02` gateway validation errors.
     */
    fun buildGricDeviceId(rawDeviceId: String): String {
        val cleaned = rawDeviceId.trim()
        if (cleaned.length >= 18) return cleaned
        if (cleaned.isNotEmpty()) {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("lynkco-gric-device:$cleaned".toByteArray(Charsets.UTF_8))
            return toHex(digest).take(32)
        }
        return "0".repeat(32)
    }

    /**
     * Computes GRIC `X-SIGNATURE v2.1` (HMAC-SHA256 + Base64) matching `src/lynkco/vehicle.py`.
     */
    fun buildGricSignature(
        secret: String,
        method: String,
        path: String,
        query: String = "",
        body: String = "",
        headers: Map<String, String>
    ): String {
        require(secret.isNotEmpty()) { "GRIC_SECRET 不能为空" }
        SecretMasker.register(secret)

        val lowered = linkedMapOf<String, String>()
        for ((k, v) in headers) {
            lowered[k.lowercase()] = v
        }

        val lines = mutableListOf<String>()
        for (name in listOf("accept-language", "authorization")) {
            val valStr = lowered[name].orEmpty()
            if (valStr.isNotEmpty()) {
                lines.add("$name:$valStr")
            }
        }
        val xKeys = lowered.keys
            .filter { it.startsWith("x-") && it != "x-signature" && !lowered[it].isNullOrEmpty() }
            .sorted()
        for (k in xKeys) {
            lines.add("$k:${lowered[k]}")
        }
        if (body.isNotEmpty()) {
            val md5 = MessageDigest.getInstance("MD5").digest(body.toByteArray(Charsets.UTF_8))
            lines.add(Base64.getEncoder().encodeToString(md5))
        }
        if (query.isNotEmpty()) {
            val canonicalQuery = if ('&' in query) {
                query.split('&').filter { it.isNotEmpty() }.sorted().joinToString("&")
            } else {
                query
            }
            lines.add(canonicalQuery)
        }
        lines.add(method.uppercase())
        lines.add(path)

        val sts = lines.joinToString("\n")
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val digest = mac.doFinal(sts.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(digest)
    }

    /**
     * Parses `exp` (Unix seconds) from a JWT payload. Returns `0L` if malformed/missing.
     */
    fun parseJwtExpireAtSec(jwt: String): Long {
        var raw = jwt.trim()
        if (raw.lowercase().startsWith("bearer ")) {
            raw = raw.substring(7).trim()
        }
        val parts = raw.split('.')
        if (parts.size < 2) return 0L
        return runCatching {
            val decodedBytes = Base64.getUrlDecoder().decode(parts[1])
            val obj = jwtJson.parseToJsonElement(String(decodedBytes, Charsets.UTF_8)).jsonObject
            val exp = obj["exp"]?.jsonPrimitive?.longOrNull
                ?: obj["exp"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                ?: 0L
            if (exp > 0L) exp else 0L
        }.getOrDefault(0L)
    }

    /**
     * Normalizes GRIC coordinates to decimal degrees, converting milliarcseconds (`÷ 3_600_000.0`)
     * when `abs(lat) > 90 || abs(lng) > 180` and `max(|lat|, |lng|) >= 10000`, rounding to 6 decimals.
     * `(0.0, 0.0)` and out-of-range coordinates return `null to null`.
     */
    fun normalizeGricLatLng(lat: Double?, lng: Double?): Pair<Double?, Double?> {
        if (lat == null || lng == null || lat.isNaN() || lng.isNaN() || lat.isInfinite() || lng.isInfinite()) {
            return null to null
        }
        if (lat in -90.0..90.0 && lng in -180.0..180.0) {
            if (lat == 0.0 && lng == 0.0) return null to null
            return lat to lng
        }
        if (max(abs(lat), abs(lng)) >= 10000.0) {
            val latDeg = lat / 3_600_000.0
            val lngDeg = lng / 3_600_000.0
            if (latDeg in -90.0..90.0 && lngDeg in -180.0..180.0) {
                if (latDeg == 0.0 && lngDeg == 0.0) return null to null
                return roundTo6(latDeg) to roundTo6(lngDeg)
            }
        }
        return null to null
    }

    fun buildGricCommonHeaders(
        authorization: String = "",
        deviceId: String = "",
        vehicleIdentifier: String = "",
        vehicleSeries: String = "",
        vehicleBrand: String = "LYNKCO",
        tspPlatform: String = "2",
        tenantId: String = "LYNKCO",
        salesPlatform: String = "LYNKCO",
        acceptLanguage: String = "zh_CN",
        appId: String = GRIC_DEFAULT_APP_ID,
        appVersion: String = GRIC_DEFAULT_APP_VERSION,
        tsMs: Long = System.currentTimeMillis(),
        nonce: String = ProtocolCrypto.randomUuidV4()
    ): LinkedHashMap<String, String> {
        val raw = linkedMapOf(
            "accept-language" to acceptLanguage,
            "authorization" to authorization,
            "x-api-signature-nonce" to nonce,
            "x-api-signature-version" to "2.1",
            "x-app-id" to appId,
            "x-app-version" to appVersion,
            "x-device-brand" to "Apple",
            "x-device-id" to buildGricDeviceId(deviceId),
            "x-device-model" to "iPhone15,3",
            "x-device-os-version" to "18.0",
            "x-platform" to "iOS",
            "x-sales-platform" to salesPlatform.trim().ifEmpty { "LYNKCO" },
            "x-tenant-id" to tenantId.trim().ifEmpty { "LYNKCO" },
            "x-timestamp" to tsMs.toString(),
            "x-tsp-platform" to tspPlatform.trim().ifEmpty { "2" },
            "x-vehicle-brand" to vehicleBrand.trim().ifEmpty { "LYNKCO" },
            "x-vehicle-identifier" to vehicleIdentifier,
            "x-vehicle-series" to vehicleSeries
        )
        val filtered = linkedMapOf<String, String>()
        for ((k, v) in raw) {
            if (v.isNotEmpty()) {
                filtered[k] = v
            }
        }
        return filtered
    }

    fun maskVin(vin: String?): String {
        val s = vin?.trim().orEmpty()
        if (s.isEmpty()) return ""
        if (s.length <= 8) return "*".repeat(s.length)
        return "${s.take(4)}${"*".repeat(maxOf(4, s.length - 8))}${s.takeLast(4)}"
    }

    fun maskPlate(plate: String?): String {
        val s = plate?.trim().orEmpty()
        if (s.isEmpty()) return ""
        if (s.length <= 3) return s.first() + "*".repeat(s.length - 1)
        return "${s.take(2)}${"*".repeat(maxOf(3, s.length - 3))}${s.last()}"
    }

    fun isGricApiOk(obj: JsonObject?): Boolean {
        if (obj == null) return false
        val codeEl = obj["code"] as? JsonPrimitive
        val codeStr = codeEl?.contentOrNull?.trim().orEmpty()
        if (codeStr.equals("success", ignoreCase = true) ||
            codeStr.equals("ok", ignoreCase = true) ||
            codeStr == "0" ||
            codeStr == "200" ||
            codeStr == "000000"
        ) {
            return true
        }
        val successVal = (obj["success"] as? JsonPrimitive)?.contentOrNull?.lowercase()
        if (successVal == "true" && (codeStr.isEmpty() || codeStr == "0" || codeStr.equals("success", ignoreCase = true))) {
            return true
        }
        return false
    }

    private fun roundTo6(v: Double): Double = (v * 1_000_000.0).roundToLong() / 1_000_000.0

    private fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(HEX_CHARS[(b.toInt() ushr 4) and 0x0f])
            sb.append(HEX_CHARS[b.toInt() and 0x0f])
        }
        return sb.toString()
    }
}
