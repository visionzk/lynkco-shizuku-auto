package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

data class WorkflowRunInfo(
    val id: Long,
    val status: String,
    val conclusion: String,
    val htmlUrl: String,
    val createdAtEpochSec: Long
)

data class WorkflowArtifactInfo(
    val id: Long,
    val name: String,
    val sizeInBytes: Long
)

data class DeviceCodeResponse(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val expiresInSec: Int,
    val intervalSec: Int
)

sealed class DeviceTokenPollResult {
    data object Pending : DeviceTokenPollResult()
    data class SlowDown(val newIntervalSec: Int?) : DeviceTokenPollResult()
    data class Authorized(val accessToken: String) : DeviceTokenPollResult()
    data class Failed(val reason: String) : DeviceTokenPollResult()
}

/**
 * GitHub Actions REST & OAuth Device Flow client for dispatching `extract-gric-secret.yml`,
 * auto-forking when needed, polling workflow status, and safely downloading/unsealing the encrypted artifact ZIP.
 */
class GricExtractClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val apiBaseUrl: String = DEFAULT_GITHUB_API_BASE,
    private val oauthBaseUrl: String = DEFAULT_GITHUB_OAUTH_BASE
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun dispatchWorkflow(
        repo: String,
        ref: String,
        pat: String,
        sealedPubKey: String,
        jobNonce: String,
        sysimgApi: String = DEFAULT_SYSIMG_API,
        apkVersion: String = ""
    ) = withContext(Dispatchers.IO) {
        val validRepo = validateGithubRepo(repo)
        val validRef = validateGithubRef(ref)
        val validPat = validateGithubPat(pat)
        val validApi = validateSysimgApi(sysimgApi)
        val validVer = validateApkVersion(apkVersion)
        val validNonce = GricSealCrypto.validateNonce(jobNonce)

        val bodyObj = buildJsonObject {
            put("ref", validRef)
            put("inputs", buildJsonObject {
                put("sealed_pub_key", sealedPubKey.trim())
                put("job_nonce", validNonce)
                put("sysimg_api", validApi)
                put("apk_version", validVer)
            })
        }
        val url = "${apiBaseUrl.trimEnd('/')}/repos/$validRepo/actions/workflows/$WORKFLOW_FILENAME/dispatches"
        val req = requestBuilder(url, validPat)
            .post(json.encodeToString(bodyObj).toRequestBody(JSON_MEDIA_TYPE))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (resp.code !in listOf(200, 204)) {
                val snippet = SecretMasker.redact(resp.body?.string().orEmpty().take(180))
                throw IllegalStateException("派发 GitHub Actions 失败（HTTP ${resp.code}）: $snippet")
            }
        }
    }

    suspend fun findTriggeredRun(
        repo: String,
        pat: String,
        createdSinceEpochSec: Long
    ): WorkflowRunInfo? = withContext(Dispatchers.IO) {
        val validRepo = validateGithubRepo(repo)
        val validPat = validateGithubPat(pat)
        val url = "${apiBaseUrl.trimEnd('/')}/repos/$validRepo/actions/workflows/$WORKFLOW_FILENAME/runs"
            .toHttpUrl()
            .newBuilder()
            .addQueryParameter("event", "workflow_dispatch")
            .addQueryParameter("per_page", "10")
            .build()

        val req = requestBuilder(url.toString(), validPat).get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (resp.code != 200) return@withContext null
            val text = resp.body?.string().orEmpty()
            val root = json.parseToJsonElement(text).jsonObject
            val runs = root["workflow_runs"]?.jsonArray ?: return@withContext null
            for (elem in runs) {
                val obj = elem.jsonObject
                val createdSec = parseIsoEpochSec(obj["created_at"]?.jsonPrimitive?.contentOrNull.orEmpty())
                if (createdSec >= createdSinceEpochSec - 90L) {
                    val id = obj["id"]?.jsonPrimitive?.longOrNull ?: continue
                    return@withContext parseRunInfo(id, obj)
                }
            }
            null
        }
    }

    suspend fun getRunStatus(
        repo: String,
        pat: String,
        runId: Long
    ): WorkflowRunInfo? = withContext(Dispatchers.IO) {
        val validRepo = validateGithubRepo(repo)
        val validPat = validateGithubPat(pat)
        val url = "${apiBaseUrl.trimEnd('/')}/repos/$validRepo/actions/runs/$runId"
        val req = requestBuilder(url, validPat).get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (resp.code != 200) return@withContext null
            val text = resp.body?.string().orEmpty()
            val obj = json.parseToJsonElement(text).jsonObject
            val id = obj["id"]?.jsonPrimitive?.longOrNull ?: runId
            parseRunInfo(id, obj)
        }
    }

    suspend fun listArtifacts(
        repo: String,
        pat: String,
        runId: Long
    ): List<WorkflowArtifactInfo> = withContext(Dispatchers.IO) {
        val validRepo = validateGithubRepo(repo)
        val validPat = validateGithubPat(pat)
        val url = "${apiBaseUrl.trimEnd('/')}/repos/$validRepo/actions/runs/$runId/artifacts"
        val req = requestBuilder(url, validPat).get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (resp.code != 200) return@withContext emptyList()
            val text = resp.body?.string().orEmpty()
            val root = json.parseToJsonElement(text).jsonObject
            val arr = root["artifacts"]?.jsonArray ?: return@withContext emptyList()
            arr.mapNotNull { item ->
                val obj = item.jsonObject
                val id = obj["id"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val size = obj["size_in_bytes"]?.jsonPrimitive?.longOrNull ?: 0L
                WorkflowArtifactInfo(id = id, name = name, sizeInBytes = size)
            }
        }
    }

    suspend fun downloadAndExtractEnvelopeFromZip(
        repo: String,
        pat: String,
        artifactId: Long,
        expectedSizeBytes: Long? = null
    ): String = withContext(Dispatchers.IO) {
        if (expectedSizeBytes != null && expectedSizeBytes > MAX_ARTIFACT_ZIP_BYTES) {
            throw IllegalStateException("远端密文 Artifact 体积超出安全上限（256 KB），已拒绝读取")
        }
        val validRepo = validateGithubRepo(repo)
        val validPat = validateGithubPat(pat)
        val url = "${apiBaseUrl.trimEnd('/')}/repos/$validRepo/actions/artifacts/$artifactId/zip"
        val req = requestBuilder(url, validPat).get().build()

        val zipBytes = httpClient.newCall(req).execute().use { resp ->
            if (resp.code != 200) {
                throw IllegalStateException("下载加密 Artifact 失败（HTTP ${resp.code}）")
            }
            val body = resp.body ?: throw IllegalStateException("Artifact 响应体为空")
            val contentLength = body.contentLength()
            if (contentLength > MAX_ARTIFACT_ZIP_BYTES) {
                throw IllegalStateException("远端密文 Artifact 响应流超过 256 KB 上限，已拒绝读取")
            }
            readStreamBounded(body.byteStream(), MAX_ARTIFACT_ZIP_BYTES, "Artifact ZIP")
        }

        extractSealedEnvelopeFromZipBytes(zipBytes)
    }

    suspend fun deleteArtifact(
        repo: String,
        pat: String,
        artifactId: Long
    ): Boolean = withContext(Dispatchers.IO) {
        val validRepo = validateGithubRepo(repo)
        val validPat = validateGithubPat(pat)
        val url = "${apiBaseUrl.trimEnd('/')}/repos/$validRepo/actions/artifacts/$artifactId"
        val req = requestBuilder(url, validPat).delete().build()
        runCatching {
            httpClient.newCall(req).execute().use { resp -> resp.code in 200..299 }
        }.getOrDefault(false)
    }

    suspend fun requestDeviceCode(
        clientId: String,
        scope: String = "public_repo workflow"
    ): DeviceCodeResponse = withContext(Dispatchers.IO) {
        val validClientId = validateOauthClientId(clientId)
        val url = "${oauthBaseUrl.trimEnd('/')}/login/device/code"
        val form = FormBody.Builder()
            .add("client_id", validClientId)
            .apply { if (scope.isNotBlank()) add("scope", scope.trim()) }
            .build()
        val req = Request.Builder()
            .url(url)
            .post(form)
            .header("Accept", "application/json")
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            if (resp.code !in 200..299 || obj == null) {
                val safeMsg = SecretMasker.redact(
                    obj?.get("error_description")?.jsonPrimitive?.contentOrNull
                        ?: text.take(160).ifBlank { "HTTP ${resp.code}" }
                )
                throw IllegalStateException("申请 GitHub 设备授权码失败：$safeMsg")
            }
            val deviceCode = obj["device_code"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val userCode = obj["user_code"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val verificationUri = obj["verification_uri"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                .ifEmpty { "https://github.com/login/device" }
            val expiresIn = (obj["expires_in"]?.jsonPrimitive?.intOrNull ?: 900).coerceIn(60, 3600)
            val interval = (obj["interval"]?.jsonPrimitive?.intOrNull ?: 5).coerceIn(2, 60)
            if (deviceCode.isEmpty() || userCode.isEmpty()) {
                val errDesc = SecretMasker.redact(obj["error_description"]?.jsonPrimitive?.contentOrNull.orEmpty())
                throw IllegalStateException("GitHub 未返回有效设备授权码：${errDesc.ifBlank { "请确认 Client ID 已开启 Device Flow" }}")
            }
            SecretMasker.register(deviceCode)
            DeviceCodeResponse(
                deviceCode = deviceCode,
                userCode = userCode,
                verificationUri = verificationUri,
                expiresInSec = expiresIn,
                intervalSec = interval
            )
        }
    }

    suspend fun pollDeviceAccessToken(
        clientId: String,
        deviceCode: String
    ): DeviceTokenPollResult = withContext(Dispatchers.IO) {
        val validClientId = validateOauthClientId(clientId)
        val url = "${oauthBaseUrl.trimEnd('/')}/login/oauth/access_token"
        val form = FormBody.Builder()
            .add("client_id", validClientId)
            .add("device_code", deviceCode.trim())
            .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
            .build()
        val req = Request.Builder()
            .url(url)
            .post(form)
            .header("Accept", "application/json")
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                ?: return@withContext DeviceTokenPollResult.Failed("GitHub 授权响应非 JSON（HTTP ${resp.code}）")

            val accessToken = obj["access_token"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            if (accessToken.isNotEmpty()) {
                SecretMasker.register(accessToken)
                return@withContext DeviceTokenPollResult.Authorized(accessToken)
            }

            return@withContext when (val err = obj["error"]?.jsonPrimitive?.contentOrNull.orEmpty()) {
                "authorization_pending" -> DeviceTokenPollResult.Pending
                "slow_down" -> DeviceTokenPollResult.SlowDown(
                    obj["interval"]?.jsonPrimitive?.intOrNull?.coerceIn(5, 120)
                )
                "expired_token" -> DeviceTokenPollResult.Failed("设备授权码已过期，请重新发起授权")
                "access_denied" -> DeviceTokenPollResult.Failed("您已在 GitHub 页面取消授权")
                else -> {
                    val desc = obj["error_description"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    DeviceTokenPollResult.Failed(
                        SecretMasker.redact(desc.ifBlank { err.ifBlank { "未知授权错误（HTTP ${resp.code}）" } })
                    )
                }
            }
        }
    }

    suspend fun getAuthenticatedUserLogin(accessToken: String): String = withContext(Dispatchers.IO) {
        val url = "${apiBaseUrl.trimEnd('/')}/user"
        val req = requestBuilder(url, accessToken).get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (resp.code != 200) {
                throw IllegalStateException("读取 GitHub 当前账号失败（HTTP ${resp.code}）")
            }
            val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            obj["login"]?.jsonPrimitive?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: throw IllegalStateException("GitHub 未返回用户名 login")
        }
    }

    suspend fun canPushToRepo(repo: String, accessToken: String): Boolean = withContext(Dispatchers.IO) {
        val validRepo = validateGithubRepo(repo)
        val url = "${apiBaseUrl.trimEnd('/')}/repos/$validRepo"
        val req = requestBuilder(url, accessToken).get().build()
        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (resp.code != 200) return@use false
                val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                val perms = obj["permissions"]?.jsonObject ?: return@use false
                perms["push"]?.jsonPrimitive?.booleanOrNull == true ||
                    perms["admin"]?.jsonPrimitive?.booleanOrNull == true
            }
        }.getOrDefault(false)
    }

    suspend fun repoExists(repo: String, accessToken: String): Boolean = withContext(Dispatchers.IO) {
        val validRepo = validateGithubRepo(repo)
        val url = "${apiBaseUrl.trimEnd('/')}/repos/$validRepo"
        val req = requestBuilder(url, accessToken).get().build()
        runCatching {
            httpClient.newCall(req).execute().use { resp -> resp.code == 200 }
        }.getOrDefault(false)
    }

    suspend fun forkRepo(upstreamRepo: String, accessToken: String): String = withContext(Dispatchers.IO) {
        val validRepo = validateGithubRepo(upstreamRepo)
        val url = "${apiBaseUrl.trimEnd('/')}/repos/$validRepo/forks"
        val body = buildJsonObject { put("default_branch_only", true) }
        val req = requestBuilder(url, accessToken)
            .post(json.encodeToString(body).toRequestBody(JSON_MEDIA_TYPE))
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (resp.code !in listOf(200, 201, 202)) {
                val safeMsg = SecretMasker.redact(text.take(180))
                throw IllegalStateException("自动 Fork 仓库失败（HTTP ${resp.code}）：$safeMsg")
            }
            val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            obj?.get("full_name")?.jsonPrimitive?.contentOrNull?.trim()
                ?.takeIf { REPO_REGEX.matches(it) }
                ?: throw IllegalStateException("GitHub Fork 响应未返回有效仓库名")
        }
    }

    suspend fun enableRepoActionsBestEffort(repo: String, accessToken: String): Boolean = withContext(Dispatchers.IO) {
        val validRepo = validateGithubRepo(repo)
        val url = "${apiBaseUrl.trimEnd('/')}/repos/$validRepo/actions/permissions"
        val body = buildJsonObject {
            put("enabled", true)
            put("allowed_actions", "all")
        }
        val req = requestBuilder(url, accessToken)
            .put(json.encodeToString(body).toRequestBody(JSON_MEDIA_TYPE))
            .build()
        runCatching {
            httpClient.newCall(req).execute().use { resp -> resp.code in 200..299 }
        }.getOrDefault(false)
    }

    internal fun extractSealedEnvelopeFromZipBytes(zipBytes: ByteArray): String {
        require(zipBytes.size <= MAX_ARTIFACT_ZIP_BYTES) {
            "ZIP 压缩包大小超出 256 KB 上限"
        }
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name.endsWith(".json", ignoreCase = true)) {
                    val decompressed = readStreamBounded(zis, MAX_ARTIFACT_ZIP_BYTES, "Artifact JSON")
                    val root = json.parseToJsonElement(String(decompressed, Charsets.UTF_8)).jsonObject
                    val sealed = root["sealed_envelope"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (sealed.isNotEmpty()) {
                        return sealed
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        throw IllegalStateException("Artifact ZIP 中未找到有效的 sealed_envelope")
    }

    private fun readStreamBounded(stream: InputStream, maxBytes: Int, label: String): ByteArray {
        val buffer = ByteArray(8192)
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw IllegalStateException("$label 解压或读取体积超出 256 KB 安全上限，已中止")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun parseRunInfo(id: Long, obj: JsonObject): WorkflowRunInfo {
        return WorkflowRunInfo(
            id = id,
            status = obj["status"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            conclusion = obj["conclusion"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            htmlUrl = obj["html_url"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            createdAtEpochSec = parseIsoEpochSec(obj["created_at"]?.jsonPrimitive?.contentOrNull.orEmpty())
        )
    }

    private fun parseIsoEpochSec(raw: String): Long {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) return 0L
        return runCatching { Instant.parse(cleaned).epochSecond }.getOrDefault(0L)
    }

    private fun requestBuilder(url: String, pat: String): Request.Builder {
        return Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $pat")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", GITHUB_API_VERSION)
    }

    companion object {
        const val DEFAULT_GITHUB_API_BASE: String = "https://api.github.com"
        const val DEFAULT_GITHUB_OAUTH_BASE: String = "https://github.com"
        const val DEFAULT_GITHUB_REPO: String = "zimiaonei/lynkco-shizuku-auto"
        const val DEFAULT_GITHUB_REF: String = "master"
        const val DEFAULT_GITHUB_DEVICE_CLIENT_ID: String = ""
        const val DEFAULT_SYSIMG_API: String = "31"
        const val WORKFLOW_FILENAME: String = "extract-gric-secret.yml"
        const val MAX_ARTIFACT_ZIP_BYTES: Int = 256 * 1024

        private const val GITHUB_API_VERSION = "2022-11-28"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val OAUTH_CLIENT_ID_REGEX: Regex = Regex("^[A-Za-z0-9._-]{8,64}$")

        val REPO_REGEX: Regex = Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")
        val REF_REGEX: Regex = Regex("^[A-Za-z0-9_./-]{1,128}$")
        val VALID_SYSIMG_APIS: Set<String> = setOf("31", "30", "34", "33")
        val APK_VERSION_REGEX: Regex = Regex("^v?\\d+\\.\\d+\\.\\d+$", RegexOption.IGNORE_CASE)

        fun defaultHttpClient(timeoutSec: Long = 25): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(timeoutSec, TimeUnit.SECONDS)
                .readTimeout(timeoutSec, TimeUnit.SECONDS)
                .writeTimeout(timeoutSec, TimeUnit.SECONDS)
                .build()
        }

        fun validateGithubRepo(raw: String): String {
            val cleaned = raw.trim()
            require(REPO_REGEX.matches(cleaned) && !cleaned.contains("..")) {
                "githubRepo 格式非法（须为 owner/repo）"
            }
            return cleaned
        }

        fun validateGithubRef(raw: String): String {
            val cleaned = raw.trim()
            require(REF_REGEX.matches(cleaned) && !cleaned.contains("..")) {
                "githubRef 分支名格式非法"
            }
            return cleaned
        }

        fun validateSysimgApi(raw: String): String {
            val cleaned = raw.trim().ifEmpty { DEFAULT_SYSIMG_API }
            require(cleaned in VALID_SYSIMG_APIS) {
                "sysimgApi 仅支持 31 / 30 / 34 / 33"
            }
            return cleaned
        }

        fun validateApkVersion(raw: String): String {
            val cleaned = raw.trim()
            if (cleaned.isEmpty()) return ""
            require(APK_VERSION_REGEX.matches(cleaned)) {
                "apkVersion 格式非法（示例：4.3.3）"
            }
            return cleaned
        }

        fun validateGithubPat(raw: String): String {
            val cleaned = raw.trim()
            require(cleaned.length in 12..256 && cleaned.none { it.isWhitespace() || it.code < 33 || it.code > 126 }) {
                "GitHub PAT 格式或长度非法（须为 12-256 位可见非空白 ASCII 字符）"
            }
            SecretMasker.register(cleaned)
            return cleaned
        }

        fun validateOauthClientId(raw: String): String {
            val cleaned = raw.trim()
            require(OAUTH_CLIENT_ID_REGEX.matches(cleaned)) {
                "GitHub App / OAuth Client ID 格式非法（示例：Iv23li... 或 Ov23li...）"
            }
            return cleaned
        }

        fun workflowPageUrl(repo: String): String {
            val safeRepo = runCatching { validateGithubRepo(repo) }.getOrDefault(DEFAULT_GITHUB_REPO)
            return "https://github.com/$safeRepo/actions/workflows/$WORKFLOW_FILENAME"
        }
    }
}
