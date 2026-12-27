package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * HTTP client for claiming an online single-use X25519 pairing session (`ccpair://v1`).
 * Never sends cookies, never leaks secrets, and always zeroes ephemeral private keys in `finally`.
 */
class MobilePairClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val random: SecureRandom = SecureRandom(),
    internal val allowInsecureForTest: Boolean = false
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun claimOnlinePairing(descriptor: OnlinePairingDescriptor): MobilePairSecretsPayload =
        withContext(Dispatchers.IO) {
            if (!allowInsecureForTest) {
                MobilePairCrypto.validateHttpsBaseUrl(descriptor.baseUrl)
            }
            val (privRaw, pubRaw) = X25519Pure.generateKeyPair(random)
            try {
                val clientPubB64 = GricSealCrypto.encodeBase64UrlNoPad(pubRaw)
                val proof = MobilePairCrypto.computeOnlineProof(
                    pairSecretB64Url = descriptor.pairSecretB64Url,
                    pairId = descriptor.pairId,
                    clientPubKeyB64Url = clientPubB64
                )
                val bodyObj = buildJsonObject {
                    put("pair_id", descriptor.pairId)
                    put("client_pub_key", clientPubB64)
                    put("proof", proof)
                }
                val claimUrl = "${descriptor.baseUrl.trimEnd('/')}$CLAIM_ENDPOINT_PATH"
                val req = Request.Builder()
                    .url(claimUrl)
                    .post(json.encodeToString(bodyObj).toRequestBody(JSON_MEDIA_TYPE))
                    .header("Accept", "application/json")
                    .build()

                val sealedEnvelope = httpClient.newCall(req).execute().use { resp ->
                    if (!allowInsecureForTest && !resp.request.url.isHttps) {
                        throw IllegalStateException("拒绝非 HTTPS 重定向降级")
                    }
                    val text = resp.body?.string().orEmpty()
                    val parsed = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                    if (!resp.isSuccessful) {
                        val serverMsg = parsed?.get("message")?.jsonPrimitive?.contentOrNull.orEmpty()
                        val safeMsg = SecretMasker.redact(serverMsg.ifBlank { "HTTP ${resp.code}" })
                        throw IllegalStateException("在线配对认领失败：$safeMsg")
                    }
                    val root = parsed ?: throw IllegalStateException("服务端返回内容不是合法 JSON")
                    if (root["ok"]?.jsonPrimitive?.booleanOrNull == false) {
                        val safeMsg = SecretMasker.redact(root["message"]?.jsonPrimitive?.contentOrNull.orEmpty())
                        throw IllegalStateException("在线配对认领失败：${safeMsg.ifBlank { "未知错误" }}")
                    }
                    root["sealed_envelope"]?.jsonPrimitive?.contentOrNull?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?: throw IllegalStateException("服务端未返回 sealed_envelope")
                }

                val data = GricSealCrypto.unsealJsonPayload(
                    privRaw = privRaw,
                    sealedEnvelope = sealedEnvelope,
                    expectedNonce = descriptor.pairId
                )
                MobilePairCrypto.parseSecretsPayload(data)
            } finally {
                privRaw.fill(0)
            }
        }

    companion object {
        const val CLAIM_ENDPOINT_PATH: String = "/api/public/mobile-pair/claim"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(timeoutSec: Long = 20): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(timeoutSec, TimeUnit.SECONDS)
                .readTimeout(timeoutSec, TimeUnit.SECONDS)
                .writeTimeout(timeoutSec, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(false)
                .build()
        }
    }
}
