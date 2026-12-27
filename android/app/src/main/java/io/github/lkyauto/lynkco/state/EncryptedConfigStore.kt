package io.github.lkyauto.lynkco.state

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class EncryptedConfigStore(
    private val file: File,
    private val cipher: SecretCipher
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
        coerceInputValues = true
    }

    @Volatile
    private var cachedConfig: AppConfig? = null

    @Volatile
    private var cachedExists: Boolean = false

    @Volatile
    private var cachedLastMod: Long = 0L

    @Volatile
    private var cachedLength: Long = 0L

    @Synchronized
    fun load(): AppConfig {
        val exists = file.exists()
        val lastMod = if (exists) file.lastModified() else 0L
        val length = if (exists) file.length() else 0L
        val hit = cachedConfig
        if (hit != null && exists == cachedExists && lastMod == cachedLastMod && length == cachedLength) {
            return hit
        }
        if (!exists || length == 0L) {
            val empty = AppConfig()
            cachedConfig = empty
            cachedExists = exists
            cachedLastMod = lastMod
            cachedLength = length
            return empty
        }
        val stored = runCatching {
            json.decodeFromString<AppConfig>(file.readText(Charsets.UTF_8))
        }.getOrElse {
            return AppConfig()
        }
        val decrypted = stored.copy(
            unlockPin = decryptField(stored.unlockPin),
            barkKey = decryptField(stored.barkKey),
            feishuWebhook = decryptField(stored.feishuWebhook),
            dingtalkWebhook = decryptField(stored.dingtalkWebhook),
            wecomWebhook = decryptField(stored.wecomWebhook),
            protocolNativeAppSecret = decryptField(stored.protocolNativeAppSecret),
            protocolNativeAppCode = decryptField(stored.protocolNativeAppCode),
            protocolLoginAppCode = decryptField(stored.protocolLoginAppCode),
            protocolManualRefreshToken = decryptField(stored.protocolManualRefreshToken),
            protocolManualToken = decryptField(stored.protocolManualToken),
            gricSecret = decryptField(stored.gricSecret),
            lynkcoAppsecret = decryptField(stored.lynkcoAppsecret),
            gricExtractGithubPat = decryptField(stored.gricExtractGithubPat),
            cloudDeviceToken = decryptField(stored.cloudDeviceToken),
            cloudVaultToken = decryptField(stored.cloudVaultToken),
            emailPassword = decryptField(stored.emailPassword)
        )
        registerSecrets(decrypted)
        cachedConfig = decrypted
        cachedExists = true
        cachedLastMod = lastMod
        cachedLength = length
        return decrypted
    }

    @Synchronized
    fun save(config: AppConfig) {
        registerSecrets(config)
        val encrypted = config.copy(
            unlockPin = encryptField(config.unlockPin),
            barkKey = encryptField(config.barkKey),
            feishuWebhook = encryptField(config.feishuWebhook),
            dingtalkWebhook = encryptField(config.dingtalkWebhook),
            wecomWebhook = encryptField(config.wecomWebhook),
            protocolNativeAppSecret = encryptField(config.protocolNativeAppSecret),
            protocolNativeAppCode = encryptField(config.protocolNativeAppCode),
            protocolLoginAppCode = encryptField(config.protocolLoginAppCode),
            protocolManualRefreshToken = encryptField(config.protocolManualRefreshToken),
            protocolManualToken = encryptField(config.protocolManualToken),
            gricSecret = encryptField(config.gricSecret),
            lynkcoAppsecret = encryptField(config.lynkcoAppsecret),
            gricExtractGithubPat = encryptField(config.gricExtractGithubPat),
            cloudDeviceToken = encryptField(config.cloudDeviceToken),
            cloudVaultToken = encryptField(config.cloudVaultToken),
            emailPassword = encryptField(config.emailPassword)
        )
        val encoded = json.encodeToString(encrypted)
        atomicWriteText(file, encoded)
        cachedConfig = config
        cachedExists = true
        cachedLastMod = file.lastModified()
        cachedLength = file.length()
    }

    @Synchronized
    fun update(transform: (AppConfig) -> AppConfig): AppConfig {
        val next = transform(load())
        save(next)
        return next
    }

    private fun registerSecrets(config: AppConfig) {
        SecretMasker.replaceScope(
            SecretMasker.DEFAULT_SCOPE,
            listOf(
                config.unlockPin,
                config.barkKey,
                config.feishuWebhook,
                config.dingtalkWebhook,
                config.wecomWebhook,
                config.protocolNativeAppSecret,
                config.protocolNativeAppCode,
                config.protocolLoginAppCode,
                config.protocolManualRefreshToken,
                config.protocolManualToken,
                config.gricSecret,
                config.lynkcoAppsecret,
                config.gricExtractGithubPat,
                config.cloudDeviceToken,
                config.cloudVaultToken,
                config.emailPassword
            )
        )
    }

    private fun encryptField(plain: String): String {
        if (plain.isEmpty()) return ""
        return ENC_PREFIX + cipher.encrypt(plain)
    }

    private fun decryptField(stored: String): String {
        if (stored.isEmpty()) return ""
        if (!stored.startsWith(ENC_PREFIX)) return stored
        return runCatching {
            cipher.decrypt(stored.removePrefix(ENC_PREFIX))
        }.getOrDefault("")
    }

    companion object {
        private const val ENC_PREFIX = "enc:v1:"

        internal fun atomicWriteText(target: File, content: String) {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (target.exists()) {
                target.delete()
            }
            if (!tmp.renameTo(target)) {
                target.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}
