package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.URLDecoder

data class ParsedMobileLink(
    val baseUrl: String,
    val sessionId: String,
    val secretB64Url: String
)

data class UnsealedMobileLinkPayload(
    val deviceToken: String,
    val vaultToken: String,
    val accountId: String,
    val accountLabel: String,
    val serverBaseUrl: String,
    val apiVersion: Int = MobileLinkCrypto.DEFAULT_API_VERSION,
    val deviceId: String,
    val deviceName: String
)

/**
 * Pure Kotlin cryptographic, URI parsing, and strict URL whitelist helpers
 * for `cclink://v1` cloud-linked mobile authorization.
 * Wire-compatible with `server/services/mobile_link.py`.
 */
object MobileLinkCrypto {
    const val LINK_SCHEME: String = "cclink"
    const val LINK_HOST: String = "v1"
    const val DEVICE_TOKEN_PREFIX: String = "ccm_"
    const val DEFAULT_API_VERSION: Int = 2

    private val SESSION_ID_REGEX = Regex("^[0-9a-f]{16}$")
    private val B64URL_43_REGEX = Regex("^[A-Za-z0-9_-]{43}$")
    private val IPV4_REGEX = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")

    private val METADATA_HOSTS = setOf(
        "169.254.169.254",
        "metadata.google.internal",
        "metadata.goog",
        "::ffff:169.254.169.254",
        "::ffff:a9fe:a9fe",
        "0:0:0:0:0:ffff:a9fe:a9fe",
        "0:0:0:0:0:ffff:169.254.169.254"
    )

    fun looksLikeLinkUri(raw: String): Boolean =
        raw.trim().startsWith("$LINK_SCHEME://$LINK_HOST", ignoreCase = true)

    fun parseLinkUri(raw: String): ParsedMobileLink {
        val cleaned = raw.trim()
        require(cleaned.isNotEmpty()) { "联动二维码内容为空" }
        val uri = try {
            URI(cleaned)
        } catch (exc: Exception) {
            throw IllegalArgumentException("联动二维码链接格式非法", exc)
        }
        require(
            uri.scheme.equals(LINK_SCHEME, ignoreCase = true) &&
                uri.host.equals(LINK_HOST, ignoreCase = true)
        ) {
            "不支持的联动协议（须为 cclink://v1）"
        }

        val queryMap = parseQuery(uri.rawQuery.orEmpty())
        val rawUrl = queryMap["u"].orEmpty().trim()
        val sessionId = queryMap["id"].orEmpty().trim().lowercase()
        val secretB64 = queryMap["k"].orEmpty().trim()

        val validBaseUrl = validateServerBaseUrl(rawUrl)
        require(SESSION_ID_REGEX.matches(sessionId)) { "联动会话 ID 格式非法（须为 16 位十六进制）" }
        require(B64URL_43_REGEX.matches(secretB64)) { "联动会话密钥格式非法（须为 43 位 Base64URL）" }

        val secretBytes = GricSealCrypto.decodeBase64UrlNoPad(secretB64)
        try {
            require(secretBytes.size == 32) { "联动会话密钥长度非法" }
        } finally {
            secretBytes.fill(0)
        }
        SecretMasker.register(secretB64)

        return ParsedMobileLink(
            baseUrl = validBaseUrl,
            sessionId = sessionId,
            secretB64Url = secretB64
        )
    }

    /**
     * Validates a CloudCheck server base URL without triggering DNS resolution.
     * - Blocks cloud metadata hosts (`169.254.169.254`, `metadata.google.internal`) on ALL schemes.
     * - Allows `https://` for any other valid host.
     * - Allows `http://` ONLY for `localhost`, loopback (`127.0.0.0/8`, `::1`),
     *   RFC1918 private IPv4 (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`),
     *   and Tailscale CGNAT IPv4 (`100.64.0.0/10`).
     * - Blocks public cleartext hostnames such as `http://example.com` and `http://mybox.ts.net`.
     */
    fun validateServerBaseUrl(rawUrl: String): String {
        val cleaned = rawUrl.trim().trimEnd('/')
        require(cleaned.isNotEmpty()) { "服务端地址为空" }
        require(cleaned.none { it.isWhitespace() || it.code < 32 || it.code == 127 || it == '\\' }) {
            "服务端地址包含非法字符"
        }
        val parsed = try {
            URI(cleaned)
        } catch (exc: Exception) {
            throw IllegalArgumentException("服务端地址格式非法", exc)
        }
        val scheme = parsed.scheme?.lowercase().orEmpty()
        require(scheme == "https" || scheme == "http") {
            "服务端地址仅支持 https:// 或受信任内网/Tailscale http://"
        }
        require(parsed.rawUserInfo == null && !parsed.rawAuthority.orEmpty().contains('@')) {
            "服务端地址禁止包含 userinfo@"
        }
        require(parsed.rawQuery == null && parsed.rawFragment == null) {
            "服务端地址不能包含查询参数或片段"
        }
        val host = parsed.host?.trim()?.lowercase()?.trim('[', ']')?.trimEnd('.').orEmpty()
        require(host.isNotEmpty()) { "服务端地址缺少主机名" }
        require(isAllowedServerHost(scheme, host)) {
            if (isMetadataHost(host)) {
                "安全拦截：禁止访问云元数据地址"
            } else {
                "安全拦截：禁止通过公网明文 HTTP 连接（仅允许 HTTPS，或 localhost / 局域网私网 IP / Tailscale 100.64.0.0/10）"
            }
        }
        return cleaned
    }

    fun isAllowedServerHost(rawScheme: String, rawHost: String): Boolean {
        val scheme = rawScheme.trim().lowercase()
        val host = rawHost.trim().lowercase().trim('[', ']').trimEnd('.')
        if (host.isEmpty() || isMetadataHost(host)) return false
        return when (scheme) {
            "https" -> true
            "http" -> isAllowedCleartextHost(host)
            else -> false
        }
    }

    private fun isMetadataHost(normalizedHost: String): Boolean {
        if (normalizedHost in METADATA_HOSTS) return true
        if (normalizedHost.endsWith(":a9fe:a9fe") || normalizedHost.endsWith(":169.254.169.254")) {
            return true
        }
        val octets = parseStrictIpv4(normalizedHost) ?: return false
        return octets[0] == 169 && octets[1] == 254 && octets[2] == 169 && octets[3] == 254
    }

    private fun isAllowedCleartextHost(normalizedHost: String): Boolean {
        if (normalizedHost == "localhost" || normalizedHost == "::1" || normalizedHost == "0:0:0:0:0:0:0:1") {
            return true
        }
        val o = parseStrictIpv4(normalizedHost) ?: return false
        return when {
            // Loopback 127.0.0.0/8
            o[0] == 127 -> true
            // RFC1918 10.0.0.0/8
            o[0] == 10 -> true
            // RFC1918 172.16.0.0/12
            o[0] == 172 && o[1] in 16..31 -> true
            // RFC1918 192.168.0.0/16
            o[0] == 192 && o[1] == 168 -> true
            // Tailscale CGNAT 100.64.0.0/10 (100.64.0.0 - 100.127.255.255)
            o[0] == 100 && o[1] in 64..127 -> true
            else -> false
        }
    }

    private fun parseStrictIpv4(host: String): IntArray? {
        val m = IPV4_REGEX.matchEntire(host) ?: return null
        val out = IntArray(4)
        for (i in 0 until 4) {
            val part = m.groupValues[i + 1]
            if (part.length > 1 && part.startsWith('0')) return null
            val v = part.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v
        }
        return out
    }

    fun computeLinkProof(
        secretB64Url: String,
        sessionId: String,
        clientPubX25519: String
    ): String {
        return MobilePairCrypto.computeOnlineProof(
            pairSecretB64Url = secretB64Url,
            pairId = sessionId,
            clientPubKeyB64Url = clientPubX25519
        )
    }

    fun parseUnsealedPayload(data: JsonObject): UnsealedMobileLinkPayload {
        val deviceToken = data["device_token"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        require(deviceToken.startsWith(DEVICE_TOKEN_PREFIX) && deviceToken.length >= 20) {
            "解封载荷缺少有效的 device_token"
        }
        val vaultToken = data["vault_token"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val accountId = data["account_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val accountLabel = data["account_label"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val rawServerBaseUrl = data["server_base_url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val serverBaseUrl = if (rawServerBaseUrl.isNotEmpty()) {
            validateServerBaseUrl(rawServerBaseUrl)
        } else {
            ""
        }
        val apiVersion = data["api_version"]?.jsonPrimitive?.intOrNull ?: DEFAULT_API_VERSION
        val deviceId = data["device_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val deviceName = data["device_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

        SecretMasker.register(deviceToken)
        if (vaultToken.isNotEmpty()) {
            SecretMasker.register(vaultToken)
        }

        return UnsealedMobileLinkPayload(
            deviceToken = deviceToken,
            vaultToken = vaultToken,
            accountId = accountId,
            accountLabel = accountLabel,
            serverBaseUrl = serverBaseUrl,
            apiVersion = apiVersion,
            deviceId = deviceId,
            deviceName = deviceName
        )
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
}
