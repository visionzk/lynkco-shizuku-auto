package io.github.lkyauto.lynkco.ui

import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.ExecutionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiVisibilityPolicyTest {

    @Test
    fun shizukuWithoutGricHidesCouponsProtocolAndCarVisualSettings() {
        val cfg = AppConfig(
            connectionMode = ConnectionMode.STANDALONE_LOCAL,
            executionMode = ExecutionMode.SHIZUKU_UI,
            featureGricEnabled = false,
            featureRemoteControlEnabled = false,
            featureServiceEnabled = true
        )
        val caps = resolveModeUiCapabilities(cfg)
        assertFalse(caps.showServiceStatusProbe)
        assertFalse(caps.showServiceCoupons)
        assertFalse(caps.showServiceProtocolProfileRows)
        assertTrue(caps.showServiceWeChatCalibration)
        assertTrue(caps.showServiceShizukuStatusRow)

        assertTrue(caps.showSettingsShizukuSection)
        assertFalse(caps.showSettingsProtocolSection)
        assertFalse(caps.showSettingsCouponInspection)
        assertFalse(caps.showSettingsProtocolSessionAndMigration)
        assertFalse(caps.showSettingsGricKeySection)
        assertFalse(caps.showSettingsBiometricLock)
        assertFalse(caps.showSettingsCarVisuals)
        assertFalse(caps.showSettingsCloudDeparturePlan)
        assertFalse(caps.showSettingsCloudVehicleRefresh)
    }

    @Test
    fun shizukuWithGricAndRemoteStillHidesCouponsAndProtocolLogin() {
        val cfg = AppConfig(
            connectionMode = ConnectionMode.STANDALONE_LOCAL,
            executionMode = ExecutionMode.SHIZUKU_UI,
            featureGricEnabled = true,
            featureRemoteControlEnabled = true,
            featureServiceEnabled = true
        )
        val caps = resolveModeUiCapabilities(cfg)
        assertFalse(caps.showServiceStatusProbe)
        assertFalse(caps.showServiceCoupons)
        assertFalse(caps.showServiceProtocolProfileRows)
        assertTrue(caps.showServiceWeChatCalibration)
        assertTrue(caps.showServiceShizukuStatusRow)

        assertTrue(caps.showSettingsShizukuSection)
        assertFalse(caps.showSettingsProtocolSection)
        assertFalse(caps.showSettingsCouponInspection)
        assertFalse(caps.showSettingsProtocolSessionAndMigration)
        assertTrue(caps.showSettingsGricKeySection)
        assertTrue(caps.showSettingsBiometricLock)
        assertTrue(caps.showSettingsCarVisuals)
    }

    @Test
    fun protocolWithoutGricShowsCouponsAndProtocolAndHidesShizukuAndCarVisuals() {
        val cfg = AppConfig(
            connectionMode = ConnectionMode.STANDALONE_LOCAL,
            executionMode = ExecutionMode.PROTOCOL_API,
            featureGricEnabled = false,
            featureRemoteControlEnabled = false,
            featureServiceEnabled = true
        )
        val caps = resolveModeUiCapabilities(cfg)
        assertTrue(caps.showServiceStatusProbe)
        assertTrue(caps.showServiceCoupons)
        assertTrue(caps.showServiceProtocolProfileRows)
        assertFalse(caps.showServiceWeChatCalibration)
        assertFalse(caps.showServiceShizukuStatusRow)

        assertFalse(caps.showSettingsShizukuSection)
        assertTrue(caps.showSettingsProtocolSection)
        assertTrue(caps.showSettingsCouponInspection)
        assertTrue(caps.showSettingsProtocolSessionAndMigration)
        assertFalse(caps.showSettingsGricKeySection)
        assertFalse(caps.showSettingsBiometricLock)
        assertFalse(caps.showSettingsCarVisuals)
    }

    @Test
    fun protocolWithGricAndRemoteShowsAllProtocolAndGricFeaturesOnly() {
        val cfg = AppConfig(
            connectionMode = ConnectionMode.STANDALONE_LOCAL,
            executionMode = ExecutionMode.PROTOCOL_API,
            featureGricEnabled = true,
            featureRemoteControlEnabled = true,
            featureServiceEnabled = true
        )
        val caps = resolveModeUiCapabilities(cfg)
        assertTrue(caps.showServiceCoupons)
        assertFalse(caps.showSettingsShizukuSection)
        assertTrue(caps.showSettingsProtocolSection)
        assertTrue(caps.showSettingsCouponInspection)
        assertTrue(caps.showSettingsProtocolSessionAndMigration)
        assertTrue(caps.showSettingsGricKeySection)
        assertTrue(caps.showSettingsBiometricLock)
        assertTrue(caps.showSettingsCarVisuals)
    }

    @Test
    fun cloudLinkedHidesAllStandaloneSectionsAndGatesCloudVehicleCards() {
        val signOnlyCloud = AppConfig(
            connectionMode = ConnectionMode.CLOUD_LINKED,
            executionMode = ExecutionMode.SHIZUKU_UI,
            featureGricEnabled = false,
            featureRemoteControlEnabled = false,
            featureServiceEnabled = true
        )
        val c1 = resolveModeUiCapabilities(signOnlyCloud)
        assertTrue(c1.showServiceStatusProbe)
        assertTrue(c1.showServiceCoupons)
        assertFalse(c1.showServiceWeChatCalibration)
        assertFalse(c1.showServiceShizukuStatusRow)
        assertFalse(c1.showSettingsShizukuSection)
        assertFalse(c1.showSettingsProtocolSection)
        assertFalse(c1.showSettingsCouponInspection)
        assertFalse(c1.showSettingsProtocolSessionAndMigration)
        assertFalse(c1.showSettingsGricKeySection)
        assertFalse(c1.showSettingsBiometricLock)
        assertFalse(c1.showSettingsCarVisuals)
        assertFalse(c1.showSettingsCloudDeparturePlan)
        assertFalse(c1.showSettingsCloudVehicleRefresh)

        val fullCloud = signOnlyCloud.copy(
            featureGricEnabled = true,
            featureRemoteControlEnabled = true
        )
        val c2 = resolveModeUiCapabilities(fullCloud)
        assertTrue(c2.showSettingsBiometricLock)
        assertTrue(c2.showSettingsCarVisuals)
        assertTrue(c2.showSettingsCloudDeparturePlan)
        assertTrue(c2.showSettingsCloudVehicleRefresh)
        assertEquals(false, c2.showSettingsShizukuSection)
        assertEquals(false, c2.showSettingsProtocolSection)
    }
}
