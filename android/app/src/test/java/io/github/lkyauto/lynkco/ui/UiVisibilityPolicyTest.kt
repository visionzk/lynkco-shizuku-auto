package io.github.lkyauto.lynkco.ui

import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.ExecutionMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiVisibilityPolicyTest {

    private val day = "2026-12-28"
    private val cloud = AppConfig(connectionMode = ConnectionMode.CLOUD_LINKED, cloudDeviceToken = "test-1")
    private fun UiState.received(payload: String, statusOnly: Boolean = false): UiState =
        withCloudDailyResult(Json.parseToJsonElement(payload).jsonObject, cloud, day, statusOnly)

    @Test
    fun signedOnCloudWithNoShareReceiptIsNeverAllDone() {
        val status = UiState(config = cloud).received(
            """{"biz_date":"2026-12-28","sign_ok":true,"share_ok":false,"point_before":"5","point_after":"5",
                "growth_value":"1603","share_detail":{"enabled":true,"state":"verification_required"}}"""
        )
        assertTrue(status.todayDone.signCompleted)
        assertTrue(status.todayDone.shareVerificationPending)
        assertFalse(status.todayDone.done)
        assertEquals("5", status.cloudCoPoints)
        assertEquals("1603", status.cloudGrowthValue)
        assertEquals("今日已签到 · 分享待验证", status.statusBanner)
        val missing = status.received("""{"already_signed":true}""", statusOnly = true)
        assertTrue(missing.todayDone.shareVerificationPending)
        val clear = missing.received(
            """{"day_info":{"sign_status":"1"},"share_task_completed":false}""", statusOnly = true
        )
        assertFalse(clear.todayDone.done)
        assertEquals("今日分享未完成", clear.todayDone.cloudShareText())
        val done = clear.received("""{"already_signed":true,"share_task_completed":true}""", statusOnly = true)
        assertTrue(done.todayDone.done)
        assertEquals("今日分享已完成", done.todayDone.cloudShareText())
    }

    @Test
    fun legacyCloudReportIsDistinctFromDisabledOrConfirmedShare() {
        val current = UiState(config = cloud)
        val ack = current.received("""{"sign_ok":true,"share_ok":true}""")
        assertEquals("reported", ack.todayDone.shareStatus)
        assertFalse(ack.todayDone.done)
        val off = current.received("""{"sign_ok":true,"share_detail":{"enabled":false}}""")
        assertTrue(off.todayDone.done)
        assertEquals("已关闭分享", off.todayDone.cloudShareText())
        val pending = current.received("""{"point":5,"share_task_completed":true}""", statusOnly = true)
        assertEquals(null, pending.protocolStatusSnapshot?.daySignStatus)
        assertFalse(pending.todayDone.done)
    }

    @Test
    fun staleCloudCheckDoesNotReplaceOtherAccountsOrAStandaloneCheck() {
        val current = UiState(config = cloud)
        val complete = """{"already_signed":true,"share_task_completed":true}"""
        assertEquals(current, current.received("""{"biz_date":"2026-12-27","sign_ok":true}"""))
        val changed = current.copy(config = cloud.copy(cloudDeviceToken = "test-2"))
        assertEquals(changed, changed.received(complete))
        val local = current.copy(config = AppConfig(connectionMode = ConnectionMode.STANDALONE_LOCAL))
        assertEquals(local, local.received(complete))
    }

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
