package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

class ProtocolAuthExpiredException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class ProtocolConfigMissingException(message: String) : RuntimeException(message)

private class ShareResponseException(message: String, val verification: Boolean = false) :
    IllegalStateException(message)

internal class ProtocolHttpStatusException(
    val statusCode: Int,
    message: String
) : IllegalStateException(message)

data class ApiJsonResponse(
    val httpStatus: Int,
    val json: JsonObject,
    val rawText: String = "",
    val headers: Map<String, String> = emptyMap()
) {
    val codeStr: String
        get() = (json["code"] as? JsonPrimitive)?.contentOrNull.orEmpty()

    val successFlag: Boolean
        get() = (json["success"] as? JsonPrimitive)?.booleanOrNull == true

    val message: String
        get() = (json["message"] as? JsonPrimitive)?.contentOrNull
            ?: (json["msg"] as? JsonPrimitive)?.contentOrNull
            ?: (json["errMsg"] as? JsonPrimitive)?.contentOrNull
            ?: ""

    val dataElement: JsonElement?
        get() = json["data"]?.takeUnless { it is JsonNull }

    fun header(name: String): String =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value.orEmpty()

    fun hasGatewayHeaderError(): Boolean {
        val caErr = header("X-Ca-Error-Message").trim()
        if (caErr.isEmpty()) return false
        val lower = caErr.lowercase()
        return GATEWAY_KEYWORDS.any { lower.contains(it) }
    }

    fun isGatewayError(): Boolean {
        if (hasGatewayHeaderError()) return true
        if (httpStatus == 429 || httpStatus >= 500) return true
        val combined = "$codeStr $message".lowercase()
        if (httpStatus == 403 && GATEWAY_KEYWORDS.any { combined.contains(it) }) return true
        if (codeStr in setOf("403", "429", "500", "502", "503", "504")) return true
        return GATEWAY_KEYWORDS.any { combined.contains(it) }
    }

    fun isSubmissionAccepted(): Boolean = httpStatus in 200..299 && !hasGatewayHeaderError() &&
        (!json.containsKey("success") || successFlag) &&
        (codeStr == "200" || codeStr.equals("success", true) || (codeStr.isBlank() && successFlag))

    fun isBaselineHealthy(): Boolean {
        if (httpStatus !in 200..299 || hasGatewayHeaderError()) return false
        if (looksLikeAuthFailure()) return false
        if (dataElement == null) return false
        if (codeStr.isNotEmpty() && !hasSuccessCode()) {
            return false
        }
        if (json.containsKey("success") && !successFlag) {
            return false
        }
        return true
    }

    // Some task responses use numeric zero, others return the same value as a string.
    internal fun hasSuccessCode(): Boolean = codeStr.trim().let {
        it == "200" || it == "0" || it.equals("success", ignoreCase = true)
    }

    fun looksLikeAuthFailure(): Boolean {
        if (hasGatewayHeaderError()) return false
        if (httpStatus == 401) return true
        if (httpStatus == 403) {
            val combined = "$codeStr $message".lowercase()
            return !GATEWAY_KEYWORDS.any { combined.contains(it) }
        }
        val lowerCode = codeStr.lowercase()
        if (lowerCode in AUTH_CODES || lowerCode.contains("unauth") || lowerCode.contains("token")) {
            return true
        }
        val msg = message.lowercase()
        return AUTH_KEYWORDS.any { msg.contains(it) || lowerCode.contains(it) }
    }

    companion object {
        private val AUTH_CODES = setOf(
            "401",
            "403",
            "10001",
            "10002",
            "40001",
            "user-not-login",
            "user-login-invalid-expired",
            "token_invalid",
            "token_expired",
            "unauthorized",
            "auth_invalid",
            "invalid_token",
            "not_login",
            "session_expired",
            "kick_out",
            "relogin"
        )

        private val AUTH_KEYWORDS = listOf(
            "user-not-login",
            "user-login-invalid-expired",
            "未登录",
            "登录失效",
            "登录状态失效",
            "登录已过期",
            "重新登录",
            "token无效",
            "token失效",
            "token过期",
            "invalid token",
            "token expired",
            "not login",
            "unauthorized",
            "其他设备",
            "顶下线"
        )

        private val GATEWAY_KEYWORDS = listOf(
            "invalidsignature",
            "invalidappkey",
            "invalidappcode",
            "invalidtimestamp",
            "expiredtimestamp",
            "invalid signature",
            "invalid appkey",
            "signature does not match",
            "waf",
            "too many requests",
            "throttl",
            "bad gateway",
            "service unavailable",
            "gateway timeout",
            "gateway error",
            "internal server error",
            "system busy",
            "签名失败",
            "签名错误",
            "签名无效",
            "网关错误",
            "网关异常",
            "网关超时",
            "限流"
        )
    }
}

data class RefreshTokenResult(
    val token: String,
    val refreshToken: String,
    val expireAt: Long?,
    val refreshExpireAt: Long?,
    val deviceId: String = ""
)

data class GeetestConfigResult(
    val captchaId: String,
    val apiServer: String
)

data class GeetestValidatePayload(
    val lotNumber: String,
    val captchaOutput: String,
    val passToken: String,
    val genTime: String,
    val scene: String = "mobileLoginSendsms"
)

data class ArticleInfo(
    val articleId: String,
    val title: String
)

data class ShareTaskResult(
    val ok: Boolean,
    val via: String,
    val articleId: String,
    val articleTitle: String,
    val detailMessage: String,
    val verificationRequired: Boolean = false,
    val reportUnconfirmed: Boolean = false
)

data class ProtocolStatusSnapshot(
    val tokenSource: String,
    val alreadySigned: Boolean,
    val coPoints: String,
    val growthLevel: String,
    val growthValue: String,
    val continueDays: Int?,
    val tasksSummary: List<String>,
    val dailyShareCompleted: Boolean? = null,
    val daySignStatus: Int? = if (alreadySigned) 1 else null,
    val checkedDate: String = ""
) {
    val signText: String get() = when (daySignStatus) {
        1 -> "今日已签到"
        0 -> "今日未签到"
        else -> "签到状态待核对"
    }
}

class LynkCoApiClient(
    private val httpClient: OkHttpClient,
    private val secrets: ResolvedProtocolSecrets,
    deviceId: String = "",
    token: String = "",
    private val baseUrl: String = GatewaySigner.BASE_URL,
    private val nativeBaseUrl: String = GatewaySigner.NATIVE_BASE_URL,
    private val retries: Int = 2,
    private val retryDelayMs: Long = 3_000L,
    private val isUsingVpn: Boolean = false,
    private val isSetProxy: Boolean = false,
    private val sleepFn: suspend (Long) -> Unit = { delay(it) },
    private val onWarn: (String) -> Unit = {}
) {
    private val json = Json { ignoreUnknownKeys = true }

    // A redirect or implicit connection retry could replay a write or forward a share code.
    private val taskClient by lazy {
        httpClient.newBuilder().retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false).build()
    }
    @Volatile
    var deviceId: String = deviceId.trim()
        private set

    @Volatile
    var token: String = GatewaySigner.normalizeBearerToken(token)
        private set

    init {
        SecretMasker.register(this.token, SecretMasker.PROTOCOL_STATE_SCOPE)
        SecretMasker.register(secrets.nativeAppSecret)
        SecretMasker.register(secrets.nativeAppCode)
        SecretMasker.register(secrets.loginAppCode)
    }

    fun setToken(newToken: String) {
        token = GatewaySigner.normalizeBearerToken(newToken)
        SecretMasker.register(token, SecretMasker.PROTOCOL_STATE_SCOPE)
    }

    fun setDeviceId(newDeviceId: String) {
        deviceId = newDeviceId.trim()
    }

    private fun requireAppKey(): String =
        secrets.nativeAppKey.takeIf { it.isNotBlank() }
            ?: throw ProtocolConfigMissingException("未配置签名密钥 nativeAppKey，请先一键提取或手动导入")

    private fun requireAppSecret(): String =
        secrets.nativeAppSecret.takeIf { it.isNotBlank() }
            ?: throw ProtocolConfigMissingException("未配置签名密钥 nativeAppSecret，请先一键提取或手动导入")

    private suspend fun sendJson(
        targetBaseUrl: String,
        method: String,
        path: String,
        query: Map<String, String?>? = null,
        bodyBytes: ByteArray? = null,
        buildHeaders: () -> Map<String, String>,
        expectStatus2xx: Boolean = false,
        allowNonJsonStatuses: Set<Int> = emptySet(),
        label: String = "$method $path"
    ): ApiJsonResponse = withContext(Dispatchers.IO) {
        val url = GatewaySigner.buildRequestUrl(targetBaseUrl, path, query)
        var lastIo: IOException? = null
        val sharePath = path in SHARE_PATHS
        val client = if (sharePath || path == EP_SIGN_UPGRADE) taskClient else httpClient
        // A lost reply may follow a committed write. Settle these tasks through reads only.
        val maxAttempts = when (path) {
            EP_SIGN_UPGRADE, EP_SHARE_REPORTING_SIMPLE, EP_SHARE_REPORT -> 0
            else -> retries.coerceAtLeast(0)
        }

        for (attempt in 0..maxAttempts) {
            val headers = buildHeaders()
            val reqBuilder = Request.Builder().url(url)
            for ((k, v) in headers) {
                reqBuilder.header(k, v)
            }
            val upper = method.uppercase()
            if (upper == "GET" || upper == "HEAD") {
                reqBuilder.method(upper, null)
            } else {
                val contentType = headers.entries
                    .firstOrNull { it.key.equals("content-type", ignoreCase = true) }
                    ?.value
                    ?: "application/json; charset=UTF-8"
                val bytes = bodyBytes ?: ByteArray(0)
                reqBuilder.method(upper, bytes.toRequestBody(contentType.toMediaType()))
            }

            try {
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    val statusCode = resp.code
                    val text = resp.body?.string().orEmpty()
                    val respHeaders = linkedMapOf<String, String>()
                    for (name in resp.headers.names()) {
                        respHeaders[name.lowercase()] = resp.headers[name].orEmpty()
                    }
                    if (expectStatus2xx && statusCode !in 200..299) {
                        throw ProtocolHttpStatusException(statusCode, "[$label] HTTP 状态码异常: $statusCode")
                    }
                    val parsed = runCatching {
                        json.parseToJsonElement(text).jsonObject
                    }.getOrElse {
                        if (statusCode in allowNonJsonStatuses) {
                            return@withContext ApiJsonResponse(
                                httpStatus = statusCode,
                                json = buildJsonObject {
                                    put("code", statusCode.toString())
                                    put("message", SecretMasker.redact(text.take(200)))
                                },
                                rawText = text,
                                headers = respHeaders
                            )
                        }
                        if (sharePath) {
                            val type = when {
                                text.isBlank() -> "空响应"
                                text.trimStart().startsWith("<") -> "HTML 或标记页面"
                                else -> "无效 JSON"
                            }
                            throw ShareResponseException(
                                "${path.substringAfterLast('/')}（HTTP $statusCode）返回$type",
                                verification = text.contains("need.validate.check", ignoreCase = true)
                            )
                        }
                        val snippet = SecretMasker.redact(text.take(200))
                        val msg = "[$label] 接口未返回有效 JSON（HTTP $statusCode），响应前200字符: $snippet"
                        if (statusCode !in 200..299) {
                            throw ProtocolHttpStatusException(statusCode, msg)
                        }
                        throw IllegalStateException(msg)
                    }
                    return@withContext ApiJsonResponse(statusCode, parsed, text, respHeaders)
                }
            } catch (io: IOException) {
                lastIo = io
                if (attempt < maxAttempts) {
                    onWarn("请求超时/断连，重试第 ${attempt + 1}/$maxAttempts 次: ${SecretMasker.redact(io.message ?: io.toString())}")
                    if (retryDelayMs > 0L) {
                        sleepFn(retryDelayMs)
                    }
                    continue
                }
                throw io
            }
        }
        throw lastIo ?: IOException("[$label] 网络请求失败")
    }

    private fun parseRefreshPayload(
        resp: ApiJsonResponse,
        fallbackRefreshToken: String,
        isLogin: Boolean = false
    ): RefreshTokenResult {
        val dataObj = resp.json["data"] as? JsonObject
        val code = resp.codeStr
        if (!code.equals("success", ignoreCase = true)) {
            val safeMsg = SecretMasker.redact(resp.message.ifBlank { "code=$code" })
            if (isLogin) {
                throw IllegalStateException("短信登录失败：$safeMsg")
            }
            throw ProtocolAuthExpiredException(
                "refreshToken 续期被拒绝（$safeMsg），可能在其他设备或本机领克官方 App 登录被顶下线，或 RefreshToken 已过期"
            )
        }
        val dto = dataObj?.get("centerTokenDto") as? JsonObject
            ?: if (isLogin) {
                throw IllegalStateException("短信登录响应异常，未找到 centerTokenDto")
            } else {
                throw ProtocolAuthExpiredException("refreshToken 续期响应异常，未找到 centerTokenDto")
            }
        val newToken = dto["token"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (newToken.isEmpty()) {
            if (isLogin) {
                throw IllegalStateException("短信登录响应异常，未找到 centerTokenDto.token")
            }
            throw ProtocolAuthExpiredException("refreshToken 续期响应异常，未找到 centerTokenDto.token")
        }
        val newRt = dto["refreshToken"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            .ifEmpty { fallbackRefreshToken }
        SecretMasker.register(newToken, SecretMasker.PROTOCOL_STATE_SCOPE)
        SecretMasker.register(newRt, SecretMasker.PROTOCOL_STATE_SCOPE)
        return RefreshTokenResult(
            token = GatewaySigner.normalizeBearerToken(newToken),
            refreshToken = GatewaySigner.normalizeBearerToken(newRt),
            expireAt = dto["expireAt"]?.jsonPrimitive?.longOrNull,
            refreshExpireAt = dto["refreshExpireAt"]?.jsonPrimitive?.longOrNull
        )
    }

    // ------------------------- Auth & Refresh -------------------------

    private fun validateRefreshHttpStatus(label: String, resp: ApiJsonResponse) {
        if (resp.httpStatus >= 500) {
            throw ProtocolHttpStatusException(
                resp.httpStatus,
                "[$label] 网关服务暂时不可用（HTTP ${resp.httpStatus}）"
            )
        }
        if (resp.httpStatus == 401 || resp.httpStatus == 403) {
            val safeMsg = SecretMasker.redact(resp.message.ifBlank { "HTTP ${resp.httpStatus}" })
            throw ProtocolAuthExpiredException("[$label] 鉴权被拒绝（$safeMsg）")
        }
    }

    suspend fun refreshTokenByAppCode(refreshTokenValue: String, devId: String = deviceId): RefreshTokenResult {
        val appCode = secrets.nativeAppCode.takeIf { it.isNotBlank() }
            ?: throw ProtocolConfigMissingException("未配置 nativeAppCode")
        val query = linkedMapOf(
            "refreshToken" to refreshTokenValue,
            "deviceId" to devId,
            "deviceType" to "IOS",
            "appVersion" to GatewaySigner.APP_VERSION
        )
        val resp = try {
            sendJson(
                targetBaseUrl = nativeBaseUrl,
                method = "GET",
                path = EP_REFRESH,
                query = query,
                expectStatus2xx = false,
                label = "AppCode Refresh",
                buildHeaders = {
                    linkedMapOf(
                        "Authorization" to "APPCODE $appCode",
                        "accept" to "application/json",
                        "content-type" to "application/json; charset=UTF-8",
                        "token" to "",
                        "x-ca-version" to "1"
                    ) + GatewaySigner.buildNativeAppHeaders(deviceId = devId)
                }
            )
        } catch (http: ProtocolHttpStatusException) {
            if (http.statusCode == 401 || http.statusCode == 403) {
                throw ProtocolAuthExpiredException("[AppCode Refresh] 鉴权被拒绝（HTTP ${http.statusCode}）", http)
            }
            throw http
        }
        validateRefreshHttpStatus("AppCode Refresh", resp)
        return parseRefreshPayload(resp, refreshTokenValue, isLogin = false)
    }

    suspend fun refreshTokenBySignature(refreshTokenValue: String, devId: String = deviceId): RefreshTokenResult {
        val appKey = requireAppKey()
        val appSecret = requireAppSecret()
        val query = linkedMapOf("deviceId" to devId, "refreshToken" to refreshTokenValue)
        val resp = try {
            sendJson(
                targetBaseUrl = nativeBaseUrl,
                method = "GET",
                path = EP_REFRESH,
                query = query,
                expectStatus2xx = false,
                label = "HMAC Refresh",
                buildHeaders = {
                    GatewaySigner.buildIosSignature(
                        method = "GET",
                        path = EP_REFRESH,
                        appKey = appKey,
                        appSecret = appSecret,
                        token = "",
                        query = query
                    ) + mapOf(
                        "ca_version" to "1",
                        "x-requiretoken" to "false",
                        "oauth" to "false"
                    ) + GatewaySigner.buildNativeAppHeaders(deviceId = devId)
                }
            )
        } catch (http: ProtocolHttpStatusException) {
            if (http.statusCode == 401 || http.statusCode == 403) {
                throw ProtocolAuthExpiredException("[HMAC Refresh] 鉴权被拒绝（HTTP ${http.statusCode}）", http)
            }
            throw http
        }
        validateRefreshHttpStatus("HMAC Refresh", resp)
        return parseRefreshPayload(resp, refreshTokenValue, isLogin = false)
    }

    suspend fun refreshToken(refreshTokenValue: String, devId: String = deviceId): RefreshTokenResult {
        var appCodeErr: Throwable? = null
        if (secrets.nativeAppCode.isNotBlank()) {
            try {
                return refreshTokenByAppCode(refreshTokenValue, devId)
            } catch (e: Throwable) {
                appCodeErr = e
                onWarn("AppCode 续期失败，自动回退 HMAC 签名方案: ${SecretMasker.redact(e.message ?: e.toString())}")
            }
        }
        try {
            return refreshTokenBySignature(refreshTokenValue, devId)
        } catch (io: IOException) {
            throw io
        } catch (auth: ProtocolAuthExpiredException) {
            throw auth
        } catch (cfg: ProtocolConfigMissingException) {
            throw cfg
        } catch (e: Throwable) {
            val m2 = SecretMasker.redact(e.message ?: e.toString())
            val detail = if (appCodeErr != null) {
                val m1 = SecretMasker.redact(appCodeErr.message ?: appCodeErr.toString())
                "AppCode: $m1 | HMAC: $m2"
            } else {
                "HMAC: $m2"
            }
            throw IllegalStateException("登录凭据续期遇到网关临时异常（$detail）", e)
        }
    }

    suspend fun getSecurityConfig(devId: String = deviceId.ifBlank { ProtocolCrypto.randomDeviceId16() }): GeetestConfigResult {
        val appKey = requireAppKey()
        val appSecret = requireAppSecret()
        val loginAppCode = secrets.loginAppCode.trim()
        val query = mapOf("type" to "GEE_TEST_V4")
        val resp = sendJson(
            targetBaseUrl = nativeBaseUrl,
            method = "GET",
            path = EP_SECURITY_CONFIG,
            query = query,
            expectStatus2xx = true,
            label = "Geetest Config",
            buildHeaders = {
                val sig = if (loginAppCode.isNotEmpty()) {
                    GatewaySigner.buildNativeSignature(
                        method = "GET",
                        path = EP_SECURITY_CONFIG,
                        appKey = appKey,
                        appSecret = appSecret,
                        query = query,
                        accept = "application/json; charset=utf-8",
                        contentType = "application/x-www-form-urlencoded; charset=utf-8",
                        signatureHeadersOrder = "x-ca-appcode,x-ca-nonce,x-ca-key,x-ca-timestamp",
                        extraCaHeaders = mapOf("x-ca-appcode" to loginAppCode)
                    )
                } else {
                    GatewaySigner.buildIosSignature(
                        method = "GET",
                        path = EP_SECURITY_CONFIG,
                        appKey = appKey,
                        appSecret = appSecret,
                        token = "",
                        query = query
                    )
                }
                sig + mapOf(
                    "ca_version" to "1",
                    "tenantid" to "569001643002",
                    "x-refresh-token" to "true"
                ) + GatewaySigner.buildNativeAppHeaders(deviceId = devId)
            }
        )
        val data = resp.json["data"] as? JsonObject
        val captchaId = data?.get("captchaId")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (captchaId.isEmpty()) {
            throw IllegalStateException("获取极验滑块配置失败：未返回 captchaId（${SecretMasker.redact(resp.message)}）")
        }
        val apiServer = data?.get("apiServer")?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "https://captcha4.geely.com"
        return GeetestConfigResult(captchaId = captchaId, apiServer = apiServer)
    }

    suspend fun validateGeetest(devId: String, payload: GeetestValidatePayload): String {
        val appKey = requireAppKey()
        val appSecret = requireAppSecret()
        val loginAppCode = secrets.loginAppCode.trim()
        val bodyBytes = buildJsonObject {
            put("passToken", payload.passToken)
            put("lotNumber", payload.lotNumber)
            put("genTime", payload.genTime)
            put("captchaOutput", payload.captchaOutput)
            put("scene", payload.scene)
        }.toString().toByteArray(Charsets.UTF_8)

        val resp = sendJson(
            targetBaseUrl = nativeBaseUrl,
            method = "POST",
            path = EP_GEETEST_VALIDATE,
            bodyBytes = bodyBytes,
            expectStatus2xx = true,
            label = "Geetest Validate",
            buildHeaders = {
                val sig = if (loginAppCode.isNotEmpty()) {
                    GatewaySigner.buildNativeSignature(
                        method = "POST",
                        path = EP_GEETEST_VALIDATE,
                        appKey = appKey,
                        appSecret = appSecret,
                        accept = "application/json; charset=utf-8",
                        contentType = "application/json; charset=utf-8",
                        signatureHeadersOrder = "x-ca-appcode,x-ca-nonce,x-ca-key,x-ca-timestamp",
                        body = bodyBytes,
                        extraCaHeaders = mapOf("x-ca-appcode" to loginAppCode)
                    )
                } else {
                    GatewaySigner.buildIosSignature(
                        method = "POST",
                        path = EP_GEETEST_VALIDATE,
                        appKey = appKey,
                        appSecret = appSecret,
                        token = "",
                        body = bodyBytes
                    )
                }
                sig + mapOf(
                    "ca_version" to "1",
                    "tenantid" to "569001643002",
                    "x-refresh-token" to "true"
                ) + GatewaySigner.buildNativeAppHeaders(deviceId = devId)
            }
        )
        val data = resp.json["data"] as? JsonObject
        val certifyId = data?.get("certifyId")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (certifyId.isEmpty()) {
            throw IllegalStateException("极验滑块校验未通过：${SecretMasker.redact(resp.message.ifBlank { resp.codeStr })}")
        }
        return certifyId
    }

    suspend fun sendLoginSms(devId: String, mobile: String, certifyId: String) {
        val appKey = requireAppKey()
        val appSecret = requireAppSecret()
        val bodyBytes = buildJsonObject {
            put("mobile", mobile)
            put("challenge", certifyId)
        }.toString().toByteArray(Charsets.UTF_8)

        val resp = sendJson(
            targetBaseUrl = nativeBaseUrl,
            method = "POST",
            path = EP_SEND_SMS,
            bodyBytes = bodyBytes,
            expectStatus2xx = true,
            label = "Send SMS",
            buildHeaders = {
                GatewaySigner.buildIosSignature(
                    method = "POST",
                    path = EP_SEND_SMS,
                    appKey = appKey,
                    appSecret = appSecret,
                    body = bodyBytes
                ) + mapOf("ca_version" to "1") + GatewaySigner.buildNativeAppHeaders(deviceId = devId)
            }
        )
        if (resp.codeStr.isNotEmpty() && !resp.codeStr.equals("success", ignoreCase = true) && resp.codeStr != "200") {
            throw IllegalStateException("发送登录短信失败：${SecretMasker.redact(resp.message.ifBlank { resp.codeStr })}")
        }
    }

    suspend fun loginByMobileCode(devId: String, mobile: String, verificationCode: String): RefreshTokenResult {
        val appKey = requireAppKey()
        val appSecret = requireAppSecret()
        val query = linkedMapOf(
            "deviceType" to "IOS",
            "appVersion" to GatewaySigner.APP_VERSION,
            "hardwareDeviceId" to devId,
            "mobile" to mobile,
            "deviceModel" to GatewaySigner.IOS_DEVICE_MODEL,
            "verificationCode" to verificationCode
        )
        val bodyBytes = "{}".toByteArray(Charsets.UTF_8)
        val resp = sendJson(
            targetBaseUrl = nativeBaseUrl,
            method = "POST",
            path = EP_MOBILE_CODE_LOGIN,
            query = query,
            bodyBytes = bodyBytes,
            expectStatus2xx = true,
            label = "Mobile Login",
            buildHeaders = {
                GatewaySigner.buildIosSignature(
                    method = "POST",
                    path = EP_MOBILE_CODE_LOGIN,
                    appKey = appKey,
                    appSecret = appSecret,
                    query = query,
                    body = bodyBytes
                ) + mapOf(
                    "certifyid" to "",
                    "ca_version" to "1"
                ) + GatewaySigner.buildNativeAppHeaders(deviceId = devId)
            }
        )
        return parseRefreshPayload(resp, "", isLogin = true).copy(deviceId = devId)
    }

    // ------------------------- Sign & Status Endpoints -------------------------

    private suspend fun signedGatewayRequest(
        method: String,
        path: String,
        query: Map<String, String?>? = null,
        bodyBytes: ByteArray? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        includeTokenInNativeHeaders: Boolean = false,
        targetBaseUrl: String = baseUrl,
        allowNonJsonStatuses: Set<Int> = emptySet()
    ): ApiJsonResponse {
        val appKey = requireAppKey()
        val appSecret = requireAppSecret()
        val currentToken = token
        if (currentToken.isBlank()) {
            throw ProtocolAuthExpiredException("token 不能为空，请先登录")
        }
        return sendJson(
            targetBaseUrl = targetBaseUrl,
            method = method,
            path = path,
            query = query,
            bodyBytes = bodyBytes,
            allowNonJsonStatuses = allowNonJsonStatuses,
            buildHeaders = {
                GatewaySigner.buildIosSignature(
                    method = method,
                    path = path,
                    appKey = appKey,
                    appSecret = appSecret,
                    token = currentToken,
                    query = query,
                    body = bodyBytes
                ) + mapOf(
                    "ca_version" to "1",
                    "x-requiretoken" to "false"
                ) + GatewaySigner.buildNativeAppHeaders(
                    deviceId = deviceId,
                    token = if (includeTokenInNativeHeaders) currentToken else ""
                ) + extraHeaders
            }
        )
    }

    suspend fun getMyEnergy(): ApiJsonResponse = signedGatewayRequest("GET", EP_MY_ENERGY)

    suspend fun getSignDayInfo(): ApiJsonResponse = signedGatewayRequest("GET", EP_SIGN_DAY_INFO)

    suspend fun getSignDayInfoProbe(): ApiJsonResponse = signedGatewayRequest("GET", EP_SIGN_DAY_INFO)

    suspend fun getOAuth2AccessCode(lynkcoAppsecret: String = ""): ApiJsonResponse {
        val cleaned = lynkcoAppsecret.trim()
        val extra = if (cleaned.isNotEmpty()) {
            SecretMasker.register(cleaned)
            mapOf("appsecret" to cleaned)
        } else {
            emptyMap()
        }
        return signedGatewayRequest(
            method = "GET",
            path = EP_OAUTH2_ACCESS_CODE,
            query = linkedMapOf("scope" to "openid", "state" to "vehiclenet"),
            extraHeaders = extra,
            includeTokenInNativeHeaders = true,
            targetBaseUrl = nativeBaseUrl
        )
    }

    suspend fun requestSignedGet(
        path: String,
        query: Map<String, String?>? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        includeTokenInNativeHeaders: Boolean = true,
        targetBaseUrl: String = baseUrl
    ): ApiJsonResponse = signedGatewayRequest(
        method = "GET",
        path = path,
        query = query,
        extraHeaders = extraHeaders,
        includeTokenInNativeHeaders = includeTokenInNativeHeaders,
        targetBaseUrl = targetBaseUrl
    )

    suspend fun requestSignedPost(
        path: String,
        query: Map<String, String?>? = null,
        bodyBytes: ByteArray = "{}".toByteArray(Charsets.UTF_8),
        extraHeaders: Map<String, String> = emptyMap(),
        includeTokenInNativeHeaders: Boolean = true,
        targetBaseUrl: String = baseUrl
    ): ApiJsonResponse = signedGatewayRequest(
        method = "POST",
        path = path,
        query = query,
        bodyBytes = bodyBytes,
        extraHeaders = extraHeaders,
        includeTokenInNativeHeaders = includeTokenInNativeHeaders,
        targetBaseUrl = targetBaseUrl
    )

    suspend fun requestSignedFlexible(
        path: String,
        preferredMethod: String = "GET",
        query: Map<String, String?>? = null,
        bodyBytes: ByteArray? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        includeTokenInNativeHeaders: Boolean = true,
        targetBaseUrl: String = baseUrl
    ): ApiJsonResponse {
        val upper = preferredMethod.uppercase()
        val firstResp = signedGatewayRequest(
            method = upper,
            path = path,
            query = if (upper == "GET") query else null,
            bodyBytes = if (upper == "POST") (bodyBytes ?: "{}".toByteArray(Charsets.UTF_8)) else null,
            extraHeaders = extraHeaders,
            includeTokenInNativeHeaders = includeTokenInNativeHeaders,
            targetBaseUrl = targetBaseUrl,
            allowNonJsonStatuses = setOf(405)
        )
        if (!isMethodNotSupported(firstResp)) {
            return firstResp
        }
        val altMethod = if (upper == "GET") "POST" else "GET"
        val fallbackBody = bodyBytes ?: if (!query.isNullOrEmpty()) {
            buildJsonObject {
                for ((k, v) in query) {
                    if (v != null) put(k, v)
                }
            }.toString().toByteArray(Charsets.UTF_8)
        } else {
            "{}".toByteArray(Charsets.UTF_8)
        }
        return signedGatewayRequest(
            method = altMethod,
            path = path,
            query = if (altMethod == "GET") query else null,
            bodyBytes = if (altMethod == "POST") fallbackBody else null,
            extraHeaders = extraHeaders,
            includeTokenInNativeHeaders = includeTokenInNativeHeaders,
            targetBaseUrl = targetBaseUrl
        )
    }

    suspend fun doSign(): ApiJsonResponse = signedGatewayRequest(
        method = "POST",
        path = EP_SIGN_UPGRADE,
        bodyBytes = "{}".toByteArray(Charsets.UTF_8)
    )

    suspend fun getContinueDays(): ApiJsonResponse = signedGatewayRequest("GET", EP_CONTINUE_DAYS)

    suspend fun getGrowth(): ApiJsonResponse = signedGatewayRequest("GET", EP_MY_GROWTH)

    suspend fun getTaskList(): ApiJsonResponse = signedGatewayRequest("GET", EP_TASK_LIST)

    // ------------------------- Share Endpoints -------------------------

    private suspend fun h5Request(
        method: String,
        path: String,
        query: Map<String, String?>? = null,
        bodyBytes: ByteArray? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ): ApiJsonResponse {
        return signedGatewayRequest(
            method = method,
            path = path,
            query = query,
            bodyBytes = bodyBytes,
            includeTokenInNativeHeaders = true,
            extraHeaders = mapOf(
                "Origin" to "https://h5.lynkco.cn",
                "Referer" to "https://h5.lynkco.cn/"
            ) + extraHeaders
        )
    }

    private suspend fun nativeShareRequest(
        method: String,
        path: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): ApiJsonResponse {
        val appKey = requireAppKey()
        val appSecret = requireAppSecret()
        val currentToken = token
        return sendJson(
            targetBaseUrl = baseUrl,
            method = method,
            path = path,
            buildHeaders = {
                GatewaySigner.buildIosSignature(
                    method = method,
                    path = path,
                    appKey = appKey,
                    appSecret = appSecret,
                    token = currentToken
                ) + mapOf(
                    "ca_version" to "1",
                    "appversion" to GatewaySigner.APP_VERSION
                ) + GatewaySigner.buildNativeAppHeaders(deviceId = deviceId, token = currentToken) + extraHeaders
            }
        )
    }

    suspend fun getLatestArticle(): ArticleInfo? {
        for (pageNo in 1..EXPLORE_SQUARE_PAGE_COUNT) {
            try {
                val bodyBytes = buildJsonObject {
                    put("dynamicSort", "new")
                    put("uniqueId", "")
                    put("refreshType", "MORE")
                    put("pageNo", pageNo)
                }.toString().toByteArray(Charsets.UTF_8)
                val resp = h5Request("POST", EP_EXPLORE_SQUARE_INDEX, bodyBytes = bodyBytes)
                if (resp.requiresShareVerification()) throw ShareResponseException("分享待验证", verification = true)
                if (resp.httpStatus in setOf(401, 403, 429)) {
                    throw ShareResponseException("读取文章列表失败（HTTP ${resp.httpStatus}）")
                }
                val found = findArticle(resp.json)
                if (found != null) return found
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: ShareResponseException) {
                throw e
            } catch (e: Exception) {
                onWarn("拉取第 $pageNo 页广场文章异常：${e.javaClass.simpleName}")
            }
        }
        return null
    }

    suspend fun getShareCode(
        articleId: String = DEFAULT_SHARE_ARTICLE_ID,
        accountId: String = ""
    ): ApiJsonResponse {
        val targetArticle = articleId.ifBlank { DEFAULT_SHARE_ARTICLE_ID }
        val riskInfo = buildJsonObject {
            put("openTimeStamp", GatewaySigner.formatLocalDateTime())
            put("shareContentType", 1)
            put("shareContentURL", articleShareUrl(targetArticle))
        }.toString()

        val extra = linkedMapOf(
            "risk_type" to "1",
            "risk_request_info" to riskInfo,
            "sweet_security_info" to GatewaySigner.buildIosSecurityInfo(
                deviceId = deviceId,
                isUsingVpn = isUsingVpn,
                isSetProxy = isSetProxy
            ),
            "os" to "13"
        )
        if (accountId.isNotBlank()) {
            extra["gl_user_id"] = accountId
        }
        return nativeShareRequest("GET", EP_GET_SHARE_CODE, extraHeaders = extra)
    }

    suspend fun shareReporting(
        shareCode: String,
        businessNo: String = DEFAULT_SHARE_ARTICLE_ID,
        firstClassification: String = "文章",
        secondClassification: String = ""
    ): ApiJsonResponse {
        val bodyBytes = buildJsonObject {
            put("businessNo", businessNo.ifBlank { DEFAULT_SHARE_ARTICLE_ID })
            putJsonObject("eventData") {
                put("firstClassification", firstClassification)
                put("secondClassification", secondClassification)
            }
        }.toString().toByteArray(Charsets.UTF_8)
        return h5Request(
            method = "POST",
            path = EP_SHARE_REPORTING_SIMPLE,
            query = mapOf("shareCode" to shareCode),
            bodyBytes = bodyBytes,
            extraHeaders = mapOf(
                "Origin" to H5_SHARE_ORIGIN,
                "Referer" to "$H5_SHARE_ORIGIN/"
            )
        )
    }

    suspend fun shareLookup(shareCode: String): ApiJsonResponse =
        h5Request("POST", EP_SHARE_LOOKUP, bodyBytes = buildJsonObject { put("shareCode", shareCode) }.toString().toByteArray())

    suspend fun shareCheck(contentId: String, shareCode: String): ApiJsonResponse =
        h5Request("POST", EP_SHARE_CHECK, bodyBytes = buildJsonObject { put("contentId", contentId); put("shareCode", shareCode) }.toString().toByteArray())

    suspend fun shareReport(contentId: String, shareCode: String): ApiJsonResponse =
        h5Request("POST", EP_SHARE_REPORT, bodyBytes = buildJsonObject { put("contentId", contentId); put("shareCode", shareCode) }.toString().toByteArray())

    /** A verification challenge is a request for user interaction, never a share code. */
    private fun ApiJsonResponse.requiresShareVerification(): Boolean {
        val fields = listOf("code", "message", "msg", "errMsg", "errorCode", "errorMessage", "shareCode")
        fun challenge(value: String?): Boolean {
            val text = value?.trim()?.lowercase().orEmpty()
            return text.contains("need.validate.check") || text.contains("请先完成安全验证") ||
                text.contains("需要安全验证") || text.contains("请完成安全验证")
        }
        val data = dataElement
        return fields.any { key ->
            challenge((json[key] as? JsonPrimitive)?.contentOrNull) ||
                challenge(((data as? JsonObject)?.get(key) as? JsonPrimitive)?.contentOrNull)
        } || challenge((data as? JsonPrimitive)?.contentOrNull)
    }

    private fun ApiJsonResponse.isShareAccepted(): Boolean =
        httpStatus in 200..299 && !hasGatewayHeaderError() &&
            (!json.containsKey("success") || successFlag) &&
            (hasSuccessCode() || (codeStr.isBlank() && successFlag) || isAlreadySharedMessage(message))

    private fun ApiJsonResponse.shareCodeOrNull(): String? {
        if (httpStatus !in 200..299 || hasGatewayHeaderError() || (json.containsKey("success") && !successFlag)) return null
        if (codeStr.isNotBlank() && !hasSuccessCode()) return null
        val data = dataElement
        val value = if (data is JsonObject) data["shareCode"] else data
        return (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() && !it.equals("null", true) }
    }

    suspend fun doShare(
        articleId: String = "",
        accountId: String = "",
        contentId: String = "",
        beforeReport: () -> Unit = {}
    ): ShareTaskResult {
        var targetId = articleId.trim()
        var title = ""

        fun pending(via: String) = ShareTaskResult(
            ok = false, via = via, articleId = targetId, articleTitle = title,
            detailMessage = "领克要求验证分享，请在领克 App 按提示验证并完成今日分享，再回到“服务”核对",
            verificationRequired = true
        )
        fun failed(detail: String) = ShareTaskResult(
            ok = false, via = "simple", articleId = targetId, articleTitle = title,
            detailMessage = SecretMasker.redact(detail).take(180)
        )
        if (targetId.isEmpty()) {
            val latest = try {
                getLatestArticle()
            } catch (e: ShareResponseException) {
                if (e.verification) return pending("simple")
                return failed(e.message ?: "读取文章列表失败").copy(reportUnconfirmed = true)
            }
            targetId = latest?.articleId ?: DEFAULT_SHARE_ARTICLE_ID
            title = latest?.title.orEmpty()
        }
        val codeResp = try {
            getShareCode(targetId, accountId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            if (err is ShareResponseException && err.verification) return pending("simple")
            return failed((err as? ShareResponseException)?.message ?: "获取分享码失败，请稍后核对")
                .copy(reportUnconfirmed = err is ShareResponseException)
        }
        if (codeResp.requiresShareVerification()) return pending("simple")
        val shareCode = codeResp.shareCodeOrNull() ?: return failed(
            "领克未返回有效分享码" + codeResp.message.ifBlank { codeResp.codeStr }
                .takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
        )
        beforeReport()
        val reportResp = try {
            shareReporting(shareCode, targetId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            if (err is ShareResponseException && err.verification) return pending("simple")
            val reason = (err as? ShareResponseException)?.message ?: "分享回执未收到"
            return failed("$reason，请在领克 App 核对").copy(reportUnconfirmed = true)
        }
        if (reportResp.requiresShareVerification()) return pending("simple")
        if (reportResp.httpStatus !in 200..299) {
            return failed("分享回执暂不可用，请核对今日分享进度").copy(reportUnconfirmed = true)
        }
        if (reportResp.isShareAccepted()) {
            return ShareTaskResult(
                ok = true, via = "simple", articleId = targetId, articleTitle = title,
                detailMessage = if (title.isNotBlank()) "协议上报成功（《$title》）" else "协议上报成功"
            )
        }
        if (reportResp.hasGatewayHeaderError() ||
            (reportResp.codeStr.isBlank() && !reportResp.json.containsKey("success"))) {
            return failed("分享回执未明确结果，请核对今日分享进度").copy(reportUnconfirmed = true)
        }
        if (contentId.isBlank()) {
            return failed(reportResp.message.ifBlank { "分享上报返回 code=${reportResp.codeStr}" })
        }

        // Optional legacy flow. Never retry a verification gate or submit an empty code.
        val fullCode = getShareCode(targetId, accountId)
        if (fullCode.requiresShareVerification()) return pending("full")
        val codeForFull = fullCode.shareCodeOrNull() ?: return failed("领克未返回有效分享码")
        val lookup = shareLookup(codeForFull)
        if (lookup.requiresShareVerification()) return pending("full")
        if (!lookup.isSubmissionAccepted()) return failed("分享码未通过核对").copy(via = "full")
        val check = shareCheck(contentId, codeForFull)
        if (check.requiresShareVerification()) return pending("full")
        if (!check.isSubmissionAccepted()) return failed("分享内容未通过核对").copy(via = "full")
        val fullResp = try {
            shareReport(contentId, codeForFull)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return failed("分享回执未收到，请核对今日分享进度").copy(via = "full", reportUnconfirmed = true)
        }
        if (fullResp.requiresShareVerification()) return pending("full")
        val ok = fullResp.isShareAccepted()
        return ShareTaskResult(
            ok = ok,
            via = "full",
            reportUnconfirmed = fullResp.httpStatus >= 500,
            articleId = targetId,
            articleTitle = title,
            detailMessage = if (ok) "协议三步上报成功" else SecretMasker.redact(fullResp.message.ifBlank { "code=${fullResp.codeStr}" })
        )
    }

    companion object {
        const val EP_REFRESH = "/auth/login/refresh"
        const val EP_SECURITY_CONFIG = "/auth/v1/security/config"
        const val EP_GEETEST_VALIDATE = "/auth/v1/security/geeTestV4/validate"
        const val EP_SEND_SMS = "/auth/login/sliding/sendSms"
        const val EP_MOBILE_CODE_LOGIN = "/auth/login/mobileCodeLogin"

        const val EP_SIGN_DAY_INFO = "/up/api/v1/user/sign/day/info"
        const val EP_SIGN_UPGRADE = "/up/api/v1/user/sign/upgrade"
        const val EP_CONTINUE_DAYS = "/up/api/v1/userReward/getContinueDaysAndSignCard"
        const val EP_MY_GROWTH = "/app/energy/my/growth"
        const val EP_TASK_LIST = "/up/api/v1/userReward/getTaskList"
        const val EP_MY_ENERGY = "/app/energy/myEnergy"

        const val EP_GET_SHARE_CODE = "/app/v1/task/getShareCode"
        const val EP_SHARE_LOOKUP = "/app/v1/task/shareCodeToUserId"
        const val EP_SHARE_CHECK = "/app/v1/task/shareContentContectCheck"
        const val EP_SHARE_REPORT = "/app/v1/task/shareContentContectReporting"
        const val EP_SHARE_REPORTING_SIMPLE = "/app/v1/task/shareReporting"
        const val EP_EXPLORE_SQUARE_INDEX = "/app/explore/home-page/square/index2"
        private val SHARE_PATHS by lazy {
            setOf(EP_GET_SHARE_CODE, EP_SHARE_REPORTING_SIMPLE, EP_SHARE_REPORT,
                EP_SHARE_LOOKUP, EP_SHARE_CHECK, EP_EXPLORE_SQUARE_INDEX)
        }

        const val EP_OAUTH2_ACCESS_CODE = "/auth/oauth2/access-code"
        const val EP_USER_INFO = "/auth/user/info"
        const val EP_MEMBER_INFO = "/app/member/service/memberInFo"
        const val EP_ENERGY_EXPIRE = "/app/energy/expire"
        const val EP_ALL_COUNT = "/app/setUp/all/count"
        const val EP_CHECK_CAR_OWNER = "/app/setUp/check/car/owner"
        const val EP_AFTERSALE_VEHICLE_FILE = "/app/car/afterSale/vehicleFile"
        const val EP_VEHICLE_FILE = "/app/car/vehicleFile"
        const val EP_SIM_CERT_RECORD = "/app/car/sim/cert/record"
        const val EP_SIM_CERT_RECORD_DETAIL = "/app/car/sim/cert/record/detail"
        const val EP_MALL_MESSAGE_PAGING = "/app/mall/v2/message/paging"
        const val EP_MALL_MESSAGE_UNREAD_COUNT = "/app/mall/message/unread/count"
        const val EP_MEMBER_BIRTHDAY_REMINDER = "/app/member/service/birthday/reminder"
        const val EP_ORDER_DEALER_LIST = "/app/order/dealer/list/v1"
        const val EP_HCHARGER_MY_RECORDS = "/app/hcharger/getMyChargeRecordByPage"

        const val H5_SHARE_ORIGIN = "https://h5.lynkco.com"
        const val DEFAULT_SHARE_ARTICLE_ID = "2075054309774663680"
        const val EXPLORE_SQUARE_PAGE_COUNT = 5
        const val TOKEN_CACHE_SAFETY_MARGIN_MS = 60_000L

        fun isApiOk(resp: ApiJsonResponse): Boolean {
            if (resp.httpStatus !in 200..299) return false
            val code = resp.codeStr.trim().lowercase()
            if (code in setOf("success", "ok", "0", "200", "000000")) return true
            if (resp.successFlag && code in setOf("", "0", "success")) return true
            return false
        }

        fun isMethodNotSupported(resp: ApiJsonResponse): Boolean {
            if (resp.httpStatus == 405) return true
            if (isApiOk(resp)) return false
            val combined = "${resp.codeStr} ${resp.message}".lowercase()
            return combined.contains("method not supported") ||
                combined.contains("method not allowed") ||
                (combined.contains("method") && combined.contains("not supported"))
        }

        fun defaultHttpClient(timeoutSec: Int = 30): OkHttpClient {
            val safeSec = timeoutSec.coerceIn(5, 120).toLong()
            return OkHttpClient.Builder()
                // Disable OkHttp internal replay so every retry regenerates fresh X-Ca-Nonce & signature
                .retryOnConnectionFailure(false)
                .connectTimeout(safeSec, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(safeSec, java.util.concurrent.TimeUnit.SECONDS)
                .writeTimeout(safeSec, java.util.concurrent.TimeUnit.SECONDS)
                .build()
        }

        private val ALREADY_SHARED_KEYWORDS = listOf("已分享", "已完成分享", "分享已完成", "分享奖励已领取", "已领取分享奖励")

        fun isAlreadySharedMessage(msg: String): Boolean =
            ALREADY_SHARED_KEYWORDS.any { msg.contains(it) }

        fun articleShareUrl(articleId: String): String =
            "https://h5.lynkco.com/app-h5/dist/web/pages/exploration/article/index.html" +
                "?id=$articleId&isShare=lynkco%3A%2F%2Fwx%2F%3FrouteUrl%3D%2Fpages%2Fexploration%2Farticle%2Findex.js%3Fid%3D$articleId"

        fun findArticle(element: JsonElement?): ArticleInfo? {
            if (element == null || element is JsonNull) return null
            if (element is JsonArray) {
                for (item in element) {
                    val found = findArticle(item)
                    if (found != null) return found
                }
                return null
            }
            if (element is JsonObject) {
                val articleId = (element["articleId"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val contentType = (element["contentType"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?: (element["contentTypeCode"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?: ""
                if (articleId.isNotEmpty() && (contentType.isEmpty() || contentType == "文章" || contentType.equals("article", ignoreCase = true))) {
                    val title = (element["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    return ArticleInfo(articleId = articleId, title = title)
                }
                for (child in element.values) {
                    val found = findArticle(child)
                    if (found != null) return found
                }
            }
            return null
        }

        fun buildGeetestMobileHtml(
            apiServer: String = "https://captcha4.geely.com",
            captchaId: String,
            scene: String = "mobileLoginSendsms"
        ): String {
            val safeServer = apiServer.ifBlank { "https://captcha4.geely.com" }.trimEnd('/')
            val host = safeServer.replace(Regex("^https?://", RegexOption.IGNORE_CASE), "")
            fun escHtml(s: String): String = s
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
            fun jsonStr(s: String): String = JsonPrimitive(s).toString()

            return """
                <!DOCTYPE html>
                <html lang="zh-CN">
                <head>
                <meta charset="utf-8" />
                <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
                <title>领克登录 · 滑块验证</title>
                <script src="${escHtml(safeServer)}/www/gt4.js"></script>
                <style>
                  body { margin: 0; font-family: sans-serif; background: #0f172a; color: #f8fafc;
                         display: flex; flex-direction: column; align-items: center; justify-content: center;
                         min-height: 100vh; padding: 20px; box-sizing: border-box; }
                  h2 { font-size: 18px; margin: 0 0 8px; }
                  p { font-size: 13px; color: #94a3b8; margin: 0 0 20px; text-align: center; }
                  #status { margin-top: 16px; font-size: 14px; color: #4ade80; text-align: center; }
                  #err { margin-top: 16px; font-size: 14px; color: #f87171; display: none; text-align: center; }
                  button { margin-top: 14px; padding: 10px 18px; border: 0; border-radius: 10px; background: #3b82f6; color: #fff; font-size: 15px; }
                </style>
                </head>
                <body>
                  <h2>领克 App 短信登录验证</h2>
                  <p>请完成下方极验滑块，验证通过后将自动发送短信验证码。</p>
                  <div id="captcha-box"></div>
                  <div id="status"></div>
                  <div id="err">加载极验组件失败，请检查网络后重试。</div>
                <script>
                  window.__GEETEST_RESULT__ = null;
                  var cfg = {
                    captchaId: ${jsonStr(captchaId)},
                    apiServers: [${jsonStr(host)}],
                    protocol: "https://"
                  };
                  if (typeof initGeetest === "function") {
                    initGeetest(cfg, function (captchaObj) {
                      captchaObj.onSuccess(function () {
                        var r = captchaObj.getValidate();
                        window.__GEETEST_RESULT__ = {
                          lotNumber: r.lot_number,
                          captchaOutput: r.captcha_output,
                          passToken: r.pass_token,
                          genTime: r.gen_time,
                          scene: ${jsonStr(scene)}
                        };
                        document.getElementById("status").textContent = "滑块验证已通过，正在发送短信...";
                        window.location.href = "lynkco-geetest://done?data=" + encodeURIComponent(JSON.stringify(window.__GEETEST_RESULT__));
                      });
                      captchaObj.onError(function () {
                        document.getElementById("err").style.display = "block";
                      });
                      captchaObj.onClose(function () {
                        document.getElementById("captcha-box").innerHTML = '<button onclick="window.__c.showBox()">重新打开滑块</button>';
                      });
                      window.__c = captchaObj;
                      captchaObj.appendTo("#captcha-box");
                      captchaObj.showBox();
                    });
                  } else {
                    document.getElementById("err").style.display = "block";
                  }
                </script>
                </body>
                </html>
            """.trimIndent()
        }
    }
}
