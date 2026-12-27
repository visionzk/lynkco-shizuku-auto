package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.EncryptedConfigStore
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class PairInputKind {
    NONE,
    ONLINE_URI,
    OFFLINE_TOKEN,
    INVALID
}

data class MobilePairUiState(
    val busy: Boolean = false,
    val inputKind: PairInputKind = PairInputKind.NONE,
    val rawToken: String = "",
    val hostHint: String = "",
    val syncedKeys: List<String> = emptyList(),
    val statusMessage: String = "",
    val errorMessage: String = ""
)

class MobilePairController(
    private val configStore: EncryptedConfigStore,
    private val pairClient: MobilePairClient,
    private val onConfigUpdated: () -> Unit = {}
) {
    private val _uiState = MutableStateFlow(MobilePairUiState())
    val uiState: StateFlow<MobilePairUiState> = _uiState.asStateFlow()

    fun inspectRawInput(raw: String) {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) {
            _uiState.update {
                it.copy(
                    inputKind = PairInputKind.NONE,
                    rawToken = "",
                    hostHint = "",
                    errorMessage = ""
                )
            }
            return
        }
        when {
            MobilePairCrypto.looksLikeOnlinePairingUri(cleaned) -> {
                val parsed = runCatching { MobilePairCrypto.parseOnlinePairingUri(cleaned) }
                if (parsed.isSuccess) {
                    val desc = parsed.getOrThrow()
                    _uiState.update {
                        it.copy(
                            inputKind = PairInputKind.ONLINE_URI,
                            rawToken = cleaned,
                            hostHint = desc.baseUrl,
                            statusMessage = "已识别 HTTPS 在线单次配对二维码（${desc.baseUrl}），点击下方按钮即可自动安全认领",
                            errorMessage = ""
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            inputKind = PairInputKind.INVALID,
                            rawToken = cleaned,
                            hostHint = "",
                            statusMessage = "",
                            errorMessage = SecretMasker.redact(parsed.exceptionOrNull()?.message ?: "配对链接无效")
                        )
                    }
                }
            }
            MobilePairCrypto.looksLikeOfflinePairingToken(cleaned) -> {
                val token = MobilePairCrypto.extractOfflinePairToken(cleaned)
                _uiState.update {
                    it.copy(
                        inputKind = PairInputKind.OFFLINE_TOKEN,
                        rawToken = token,
                        hostHint = "",
                        statusMessage = "已识别离线加密配对二维码（CCPAIR1.），请输入电脑端显示的 6 位数字配对码",
                        errorMessage = ""
                    )
                }
            }
            else -> {
                _uiState.update {
                    it.copy(
                        inputKind = PairInputKind.INVALID,
                        rawToken = cleaned,
                        hostHint = "",
                        statusMessage = "",
                        errorMessage = "未识别到轻云签配对二维码（支持 ccpair://v1 或 CCPAIR1. 开头）"
                    )
                }
            }
        }
    }

    suspend fun executeOnlinePairing(rawUri: String): List<String> {
        val descriptor = MobilePairCrypto.parseOnlinePairingUri(
            rawUri,
            allowInsecureForTest = pairClient.allowInsecureForTest
        )
        _uiState.update {
            it.copy(
                busy = true,
                statusMessage = "正在通过一次性 X25519 密钥向 ${descriptor.baseUrl} 安全认领...",
                errorMessage = ""
            )
        }
        return try {
            val payload = pairClient.claimOnlinePairing(descriptor)
            val saved = applyPayloadToConfig(payload)
            _uiState.update {
                it.copy(
                    busy = false,
                    inputKind = PairInputKind.NONE,
                    rawToken = "",
                    hostHint = "",
                    syncedKeys = saved,
                    statusMessage = "扫码配对成功！已加密写入：${saved.joinToString("、")}",
                    errorMessage = ""
                )
            }
            saved
        } catch (exc: Exception) {
            val msg = SecretMasker.redact(exc.message ?: "在线配对认领失败")
            _uiState.update {
                it.copy(busy = false, statusMessage = "", errorMessage = msg)
            }
            throw exc
        }
    }

    fun executeOfflinePairing(rawToken: String, pin: String): List<String> {
        _uiState.update {
            it.copy(busy = true, statusMessage = "正在使用 PBKDF2 + AES-256-GCM 解密...", errorMessage = "")
        }
        return try {
            val payload = MobilePairCrypto.unsealOfflinePairingToken(rawToken, pin)
            val saved = applyPayloadToConfig(payload)
            _uiState.update {
                it.copy(
                    busy = false,
                    inputKind = PairInputKind.NONE,
                    rawToken = "",
                    hostHint = "",
                    syncedKeys = saved,
                    statusMessage = "离线配对解密成功！已加密写入：${saved.joinToString("、")}",
                    errorMessage = ""
                )
            }
            saved
        } catch (exc: Exception) {
            val msg = SecretMasker.redact(exc.message ?: "离线配对解密失败")
            _uiState.update {
                it.copy(busy = false, statusMessage = "", errorMessage = msg)
            }
            throw exc
        }
    }

    internal fun applyPayloadToConfig(payload: MobilePairSecretsPayload): List<String> {
        val saved = payload.includedLabels()
        require(saved.isNotEmpty()) { "配对载荷不含任何可保存的密钥" }
        configStore.update { cur ->
            cur.copy(
                gricSecret = payload.gricSecret.ifBlank { cur.gricSecret },
                lynkcoAppsecret = payload.lynkcoAppsecret.ifBlank { cur.lynkcoAppsecret },
                protocolNativeAppKey = payload.nativeAppKey.ifBlank { cur.protocolNativeAppKey },
                protocolNativeAppSecret = payload.nativeAppSecret.ifBlank { cur.protocolNativeAppSecret },
                protocolNativeAppCode = payload.nativeAppCode.ifBlank { cur.protocolNativeAppCode },
                protocolLoginAppCode = payload.loginAppCode.ifBlank { cur.protocolLoginAppCode }
            )
        }
        onConfigUpdated()
        return saved
    }

    fun clearMessages() {
        _uiState.update { it.copy(statusMessage = "", errorMessage = "") }
    }
}
