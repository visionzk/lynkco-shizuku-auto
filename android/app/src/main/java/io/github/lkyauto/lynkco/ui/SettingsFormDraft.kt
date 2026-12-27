package io.github.lkyauto.lynkco.ui

import io.github.lkyauto.lynkco.notify.EmailPresets
import io.github.lkyauto.lynkco.state.AppConfig

data class SettingsFormDraft(
    val hourStr: String,
    val minStr: String,
    val pinStr: String,
    val chatStr: String,
    val delaySecStr: String,
    val barkKey: String,
    val barkGroup: String,
    val feishuUrl: String,
    val dingUrl: String,
    val wecomUrl: String,
    val emailPreset: String = "",
    val emailHost: String = "",
    val emailPortStr: String = "465",
    val emailSecurity: String = "ssl",
    val emailUsername: String = "",
    val emailPassword: String = "",
    val emailRecipients: String = "",
    val clearEmailRequested: Boolean = false
) {
    fun selectEmailPreset(preset: String): SettingsFormDraft {
        val clean = preset.trim().lowercase()
        return when (clean) {
            "" -> copy(
                emailPreset = "",
                emailHost = "",
                emailPortStr = "465",
                emailSecurity = "ssl",
                emailPassword = "",
                clearEmailRequested = true
            )
            "qq" -> copy(
                emailPreset = "qq",
                emailHost = EmailPresets.QQ.host,
                emailPortStr = EmailPresets.QQ.port.toString(),
                emailSecurity = EmailPresets.QQ.security,
                clearEmailRequested = false
            )
            "outlook" -> copy(
                emailPreset = "outlook",
                emailHost = EmailPresets.OUTLOOK.host,
                emailPortStr = EmailPresets.OUTLOOK.port.toString(),
                emailSecurity = EmailPresets.OUTLOOK.security,
                clearEmailRequested = false
            )
            else -> copy(
                emailPreset = "custom",
                emailPortStr = emailPortStr.ifBlank { "465" },
                emailSecurity = emailSecurity.ifBlank { "ssl" },
                clearEmailRequested = false
            )
        }
    }

    fun clearEmail(): SettingsFormDraft = copy(
        emailPreset = "",
        emailHost = "",
        emailPortStr = "465",
        emailSecurity = "ssl",
        emailUsername = "",
        emailPassword = "",
        emailRecipients = "",
        clearEmailRequested = true
    )

    fun syncFrom(previous: AppConfig, current: AppConfig): SettingsFormDraft = copy(
        hourStr = if (current.scheduleHour != previous.scheduleHour) {
            current.scheduleHour.toString().padStart(2, '0')
        } else {
            hourStr
        },
        minStr = if (current.scheduleMinute != previous.scheduleMinute) {
            current.scheduleMinute.toString().padStart(2, '0')
        } else {
            minStr
        },
        pinStr = if (current.unlockPin != previous.unlockPin) current.unlockPin else pinStr,
        chatStr = if (current.wechatTargetChat != previous.wechatTargetChat) current.wechatTargetChat else chatStr,
        delaySecStr = if (current.protocolEnergyDelaySec != previous.protocolEnergyDelaySec) {
            current.protocolEnergyDelaySec.toString()
        } else {
            delaySecStr
        },
        barkKey = if (current.barkKey != previous.barkKey) current.barkKey else barkKey,
        barkGroup = if (current.barkGroup != previous.barkGroup) current.barkGroup else barkGroup,
        feishuUrl = if (current.feishuWebhook != previous.feishuWebhook) current.feishuWebhook else feishuUrl,
        dingUrl = if (current.dingtalkWebhook != previous.dingtalkWebhook) current.dingtalkWebhook else dingUrl,
        wecomUrl = if (current.wecomWebhook != previous.wecomWebhook) current.wecomWebhook else wecomUrl,
        emailPreset = if (current.emailPreset != previous.emailPreset) current.emailPreset else emailPreset,
        emailHost = if (current.emailHost != previous.emailHost) current.emailHost else emailHost,
        emailPortStr = if (current.emailPort != previous.emailPort) current.emailPort.toString() else emailPortStr,
        emailSecurity = if (current.emailSecurity != previous.emailSecurity) current.emailSecurity else emailSecurity,
        emailUsername = if (current.emailUsername != previous.emailUsername) current.emailUsername else emailUsername,
        emailRecipients = if (current.emailRecipients != previous.emailRecipients) current.emailRecipients else emailRecipients
    )

    fun applyTo(base: AppConfig): AppConfig {
        val cleanPreset = emailPreset.trim().lowercase()
        val presetSpec = EmailPresets.resolve(cleanPreset)
        val resolvedHost = when {
            clearEmailRequested -> ""
            emailHost.trim().isNotEmpty() -> emailHost.trim()
            cleanPreset in setOf("qq", "outlook") -> presetSpec.host
            else -> ""
        }
        val resolvedPort = when {
            clearEmailRequested -> 465
            cleanPreset == "qq" && emailPortStr.isBlank() -> EmailPresets.QQ.port
            cleanPreset == "outlook" && emailPortStr.isBlank() -> EmailPresets.OUTLOOK.port
            else -> emailPortStr.toIntOrNull()?.coerceIn(1, 65535) ?: presetSpec.port
        }
        val resolvedSecurity = when {
            clearEmailRequested -> "ssl"
            emailSecurity.trim().lowercase() in setOf("ssl", "starttls", "none") -> emailSecurity.trim().lowercase()
            else -> presetSpec.security
        }
        val resolvedUser = if (clearEmailRequested) "" else emailUsername.trim()
        val resolvedRecipients = if (clearEmailRequested) "" else emailRecipients.trim()
        val baseEffectiveHost = base.emailHost.trim().ifEmpty {
            if (base.emailPreset.trim().lowercase() in setOf("qq", "outlook")) {
                EmailPresets.resolve(base.emailPreset).host
            } else {
                ""
            }
        }
        val baseEffectiveSecurity = if (
            base.emailPreset.trim().lowercase() == "outlook" &&
            base.emailHost.isBlank() &&
            base.emailSecurity.trim().lowercase() == "ssl"
        ) {
            EmailPresets.OUTLOOK.security
        } else {
            base.emailSecurity.trim().lowercase().ifBlank { "ssl" }
        }
        val sameAccountAndHost = resolvedHost.isNotEmpty() &&
            resolvedHost.equals(baseEffectiveHost, ignoreCase = true) &&
            resolvedUser == base.emailUsername.trim() &&
            resolvedSecurity.equals(baseEffectiveSecurity, ignoreCase = true) &&
            resolvedSecurity != "none"
        val resolvedPassword = when {
            clearEmailRequested || (cleanPreset.isEmpty() && resolvedHost.isEmpty() && resolvedRecipients.isEmpty()) -> ""
            emailPassword.trim().isNotEmpty() -> emailPassword.trim()
            sameAccountAndHost -> base.emailPassword
            else -> ""
        }

        return base.copy(
            scheduleHour = hourStr.toIntOrNull()?.coerceIn(0, 23) ?: base.scheduleHour,
            scheduleMinute = minStr.toIntOrNull()?.coerceIn(0, 59) ?: base.scheduleMinute,
            unlockPin = pinStr.filter(Char::isDigit).take(12),
            wechatTargetChat = chatStr.trim().ifEmpty { "文件传输助手" },
            protocolEnergyDelaySec = delaySecStr.toIntOrNull()?.coerceIn(0, 300) ?: base.protocolEnergyDelaySec,
            barkKey = barkKey.trim(),
            barkGroup = barkGroup.trim().ifEmpty { "lynkco" },
            feishuWebhook = feishuUrl.trim(),
            dingtalkWebhook = dingUrl.trim(),
            wecomWebhook = wecomUrl.trim(),
            emailPreset = if (clearEmailRequested) "" else cleanPreset,
            emailHost = resolvedHost,
            emailPort = resolvedPort,
            emailSecurity = resolvedSecurity,
            emailUsername = resolvedUser,
            emailPassword = resolvedPassword,
            emailRecipients = resolvedRecipients
        )
    }

    fun applyProtocolOnboardingTo(base: AppConfig): AppConfig = base.copy(
        scheduleHour = hourStr.toIntOrNull()?.coerceIn(0, 23) ?: base.scheduleHour,
        scheduleMinute = minStr.toIntOrNull()?.coerceIn(0, 59) ?: base.scheduleMinute,
        barkKey = barkKey.trim()
    )

    fun applyShizukuOnboardingTo(base: AppConfig): AppConfig = base.copy(
        scheduleHour = hourStr.toIntOrNull()?.coerceIn(0, 23) ?: base.scheduleHour,
        scheduleMinute = minStr.toIntOrNull()?.coerceIn(0, 59) ?: base.scheduleMinute,
        unlockPin = pinStr.filter(Char::isDigit).take(12),
        pinCircuitBreakerTripped = false,
        wechatTargetChat = chatStr.trim().ifEmpty { "文件传输助手" },
        barkKey = barkKey.trim()
    )

    companion object {
        fun fromConfig(cfg: AppConfig): SettingsFormDraft {
            val resolvedPort = if (cfg.emailPreset == "outlook" && cfg.emailHost.isBlank() && cfg.emailPort == 465) {
                EmailPresets.OUTLOOK.port
            } else {
                cfg.emailPort
            }
            val resolvedSec = if (cfg.emailPreset == "outlook" && cfg.emailHost.isBlank() && cfg.emailSecurity == "ssl") {
                EmailPresets.OUTLOOK.security
            } else {
                cfg.emailSecurity
            }
            return SettingsFormDraft(
                hourStr = cfg.scheduleHour.toString().padStart(2, '0'),
                minStr = cfg.scheduleMinute.toString().padStart(2, '0'),
                pinStr = cfg.unlockPin,
                chatStr = cfg.wechatTargetChat,
                delaySecStr = cfg.protocolEnergyDelaySec.toString(),
                barkKey = cfg.barkKey,
                barkGroup = cfg.barkGroup,
                feishuUrl = cfg.feishuWebhook,
                dingUrl = cfg.dingtalkWebhook,
                wecomUrl = cfg.wecomWebhook,
                emailPreset = cfg.emailPreset,
                emailHost = cfg.emailHost,
                emailPortStr = resolvedPort.toString(),
                emailSecurity = resolvedSec.ifBlank { "ssl" },
                emailUsername = cfg.emailUsername,
                emailPassword = "",
                emailRecipients = cfg.emailRecipients,
                clearEmailRequested = false
            )
        }
    }
}
