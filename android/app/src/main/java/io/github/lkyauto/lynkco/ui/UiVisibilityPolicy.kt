package io.github.lkyauto.lynkco.ui

import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.EffectiveFeatures
import io.github.lkyauto.lynkco.state.ExecutionMode
import io.github.lkyauto.lynkco.state.resolveEffectiveFeatures

/**
 * Mode-aware UI pruning matrix derived strictly from the active runtime mode
 * (`CLOUD_LINKED` / `STANDALONE_LOCAL + SHIZUKU_UI` / `STANDALONE_LOCAL + PROTOCOL_API`)
 * and effective feature toggles.
 */
data class ModeUiCapabilities(
    val showServiceStatusProbe: Boolean,
    val showServiceCoupons: Boolean,
    val showServiceProtocolProfileRows: Boolean,
    val showServiceWeChatCalibration: Boolean,
    val showServiceShizukuStatusRow: Boolean,
    val showSettingsBiometricLock: Boolean,
    val showSettingsCarVisuals: Boolean,
    val showSettingsShizukuSection: Boolean,
    val showSettingsProtocolSection: Boolean,
    val showSettingsCouponInspection: Boolean,
    val showSettingsProtocolSessionAndMigration: Boolean,
    val showSettingsGricKeySection: Boolean,
    val showSettingsCloudDeparturePlan: Boolean,
    val showSettingsCloudVehicleRefresh: Boolean
)

fun resolveModeUiCapabilities(
    config: AppConfig,
    features: EffectiveFeatures = resolveEffectiveFeatures(config)
): ModeUiCapabilities {
    val isCloudLinked = config.connectionMode == ConnectionMode.CLOUD_LINKED
    if (isCloudLinked) {
        return ModeUiCapabilities(
            showServiceStatusProbe = true,
            showServiceCoupons = true,
            showServiceProtocolProfileRows = true,
            showServiceWeChatCalibration = false,
            showServiceShizukuStatusRow = false,
            showSettingsBiometricLock = features.remoteControl,
            showSettingsCarVisuals = features.gric,
            showSettingsShizukuSection = false,
            showSettingsProtocolSection = false,
            showSettingsCouponInspection = false,
            showSettingsProtocolSessionAndMigration = false,
            showSettingsGricKeySection = false,
            showSettingsCloudDeparturePlan = features.remoteControl,
            showSettingsCloudVehicleRefresh = features.gric
        )
    }

    val isShizuku = config.executionMode == ExecutionMode.SHIZUKU_UI
    if (isShizuku) {
        return ModeUiCapabilities(
            showServiceStatusProbe = false,
            showServiceCoupons = false,
            showServiceProtocolProfileRows = false,
            showServiceWeChatCalibration = true,
            showServiceShizukuStatusRow = true,
            showSettingsBiometricLock = features.remoteControl,
            showSettingsCarVisuals = features.gric,
            showSettingsShizukuSection = true,
            showSettingsProtocolSection = false,
            showSettingsCouponInspection = false,
            showSettingsProtocolSessionAndMigration = false,
            showSettingsGricKeySection = features.gric,
            showSettingsCloudDeparturePlan = false,
            showSettingsCloudVehicleRefresh = false
        )
    }

    // STANDALONE_LOCAL + PROTOCOL_API
    return ModeUiCapabilities(
        showServiceStatusProbe = true,
        showServiceCoupons = true,
        showServiceProtocolProfileRows = true,
        showServiceWeChatCalibration = false,
        showServiceShizukuStatusRow = false,
        showSettingsBiometricLock = features.remoteControl,
        showSettingsCarVisuals = features.gric,
        showSettingsShizukuSection = false,
        showSettingsProtocolSection = true,
        showSettingsCouponInspection = true,
        showSettingsProtocolSessionAndMigration = true,
        showSettingsGricKeySection = features.gric,
        showSettingsCloudDeparturePlan = false,
        showSettingsCloudVehicleRefresh = false
    )
}
