package io.github.lkyauto.lynkco.state

import io.github.lkyauto.lynkco.protocol.DeparturePlanConfig
import kotlinx.serialization.Serializable

const val CURRENT_LEGAL_CONSENT_VERSION: Int = 1
const val REMOTE_CONTROL_DISCLAIMER_VERSION: String = "2026-12-25-rc-v1"
const val REMOTE_CONTROL_DISCLAIMER_WAIT_SEC: Int = 10
const val DEFAULT_GITHUB_OAUTH_CLIENT_ID: String = ""

val DEFAULT_HOME_QUICK_ACTIONS: List<String> = listOf(
    "lock_doors",
    "unlock_doors",
    "climate_toggle",
    "find_car_flash"
)

val ALLOWED_COUPON_INTERVAL_HOURS: Set<Int> = setOf(6, 12, 24, 72, 168)
val ALLOWED_VEHICLE_INTERVAL_HOURS: Set<Int> = setOf(2, 6, 12, 24)

@Serializable
enum class ExecutionMode {
    SHIZUKU_UI,
    PROTOCOL_API
}

@Serializable
enum class ScheduleWindowMode(
    val label: String,
    val rangeText: String,
    val startMinute: Int,
    val endMinute: Int
) {
    FIXED("固定精确时刻", "每日准点", -1, -1),
    EARLY_MORNING("早间错峰", "06:30–08:30", 390, 510),
    MORNING("上午错峰", "08:30–10:30", 510, 630),
    NOON("午间错峰", "11:30–13:30", 690, 810)
}

@Serializable
enum class UnlockMode {
    ABORT,
    SWIPE,
    PIN
}

@Serializable
enum class BouncerTrigger {
    SWIPE_UP,
    KEYCODE_ENTER
}

@Serializable
enum class ShareMode {
    SMART_OCR_FIRST,
    OCR_ONLY,
    CALIBRATED_ONLY,
    SIGN_ONLY
}

@Serializable
enum class BarkMethod {
    GET,
    POST
}

@Serializable
enum class ConnectionMode {
    STANDALONE_LOCAL,
    CLOUD_LINKED
}

@Serializable
enum class AppThemeMode {
    SYSTEM,
    LIGHT,
    DARK
}

@Serializable
data class EffectiveFeatures(
    val gric: Boolean,
    val remoteControl: Boolean,
    val service: Boolean
)

@Serializable
data class AppConfig(
    val onboardingCompleted: Boolean = false,
    val executionMode: ExecutionMode = ExecutionMode.SHIZUKU_UI,
    val legalConsentVersion: Int = 0,
    val legalConsentAcceptedAtIso: String = "",
    val upgradeConsentDeclined: Boolean = false,
    val scheduleEnabled: Boolean = true,
    val scheduleHour: Int = 6,
    val scheduleMinute: Int = 30,
    val scheduleWindowMode: ScheduleWindowMode = ScheduleWindowMode.FIXED,
    val nextDynamicTriggerMinuteOfDay: Int? = null,
    val keepAliveEnabled: Boolean = false,
    val retryOnceOnTransientError: Boolean = true,
    val retryDelayMinutes: Int = 30,
    val unlockMode: UnlockMode = UnlockMode.ABORT,
    val unlockPin: String = "",
    val bouncerTrigger: BouncerTrigger = BouncerTrigger.SWIPE_UP,
    val pressEnterAfterPin: Boolean = true,
    val lockAfterRun: Boolean = true,
    val pinCircuitBreakerTripped: Boolean = false,
    val pinCircuitBreakerReason: String = "",
    val shareMode: ShareMode = ShareMode.SMART_OCR_FIRST,
    val wechatTargetChat: String = "文件传输助手",
    val allowStep1CalibratedFallback: Boolean = false,
    val stepTimeoutSec: Int = 15,
    val maxPopupDismiss: Int = 5,
    val maxFallbackRetries: Int = 2,
    val notifyOnSkip: Boolean = false,
    val barkKey: String = "",
    val barkGroup: String = "lynkco",
    val barkTtl: Int = 600,
    val barkMethod: BarkMethod = BarkMethod.GET,
    val barkIcon: String = "",
    val feishuWebhook: String = "",
    val dingtalkWebhook: String = "",
    val wecomWebhook: String = "",
    val pendingA11yCleanup: Boolean = false,
    val a11yWasEnabledBeforeRun: Boolean = false,
    val protocolDoShare: Boolean = true,
    val protocolEnergyDelaySec: Int = 5,
    val protocolTimeoutSec: Int = 30,
    val protocolRetries: Int = 2,
    val protocolNativeAppKey: String = "",
    val protocolNativeAppSecret: String = "",
    val protocolNativeAppCode: String = "",
    val protocolLoginAppCode: String = "",
    val protocolManualRefreshToken: String = "",
    val protocolManualDeviceId: String = "",
    val protocolManualToken: String = "",
    val lastOtaCheckAtMillis: Long = 0L,
    val dismissedOtaVersionCode: Int = 0,
    val gricSecret: String = "",
    val lynkcoAppsecret: String = "",
    val gricExtractGithubRepo: String = "zimiaonei/lynkco-shizuku-auto",
    val gricExtractGithubRef: String = "master",
    val gricExtractGithubPat: String = "",
    val aftersaleCouponAutoEnabled: Boolean = false,
    val aftersaleCouponIntervalHours: Int = 24,
    val vehicleAutoRefreshEnabled: Boolean = false,
    val vehicleNoticePushSince: Long = 0L,
    val localNoticeProfile: String = "",
    val cloudNoticeProfile: String = "",
    val autoCleanCache: Boolean = true,
    val vehicleRefreshIntervalHours: Int = 6,
    val remoteControlDisclaimerVersion: String = "",
    val remoteControlDisclaimerAcceptedAtIso: String = "",
    val remoteControlEnabledByUser: Boolean = false,
    val departurePlan: DeparturePlanConfig = DeparturePlanConfig(),
    val gricGithubOauthClientId: String = "",
    val connectionMode: ConnectionMode = ConnectionMode.STANDALONE_LOCAL,
    val cloudServerBaseUrl: String = "",
    val cloudDeviceToken: String = "",
    val cloudVaultToken: String = "",
    val cloudAccountLabel: String = "",
    val cloudCredentialsFrozen: Boolean = false,
    val themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    val featureGricEnabled: Boolean? = null,
    val featureRemoteControlEnabled: Boolean? = null,
    val featureServiceEnabled: Boolean? = null,
    val selectedCarModelOverride: String = "",
    val customCarCoverUri: String = "",
    val biometricLockEnabled: Boolean = false,
    val emailPreset: String = "",
    val emailHost: String = "",
    val emailPort: Int = 465,
    val emailSecurity: String = "ssl",
    val emailUsername: String = "",
    val emailPassword: String = "",
    val emailRecipients: String = "",
    val homeQuickActions: List<String> = DEFAULT_HOME_QUICK_ACTIONS,
    val carDisplayNames: Map<String, String> = emptyMap()
)

fun resolveEffectiveFeatures(config: AppConfig): EffectiveFeatures {
    val gric = config.featureGricEnabled ?: config.gricSecret.isNotBlank()
    val remoteControl = if (config.featureRemoteControlEnabled != null) {
        config.featureRemoteControlEnabled && gric
    } else {
        gric && config.remoteControlEnabledByUser
    }
    return EffectiveFeatures(
        gric = gric,
        remoteControl = remoteControl,
        service = config.featureServiceEnabled ?: true
    )
}
