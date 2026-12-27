package io.github.lkyauto.lynkco.ui

import io.github.lkyauto.lynkco.protocol.applyFeatureVisibilityToConfig
import io.github.lkyauto.lynkco.protocol.parseCloudRunLogs
import io.github.lkyauto.lynkco.protocol.parseLinkedMobileDevices
import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.CURRENT_LEGAL_CONSENT_VERSION
import io.github.lkyauto.lynkco.state.ExecutionMode
import io.github.lkyauto.lynkco.state.SecretMasker
import io.github.lkyauto.lynkco.state.resolveEffectiveFeatures
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Task9UiHelpersTest {

    @After
    fun tearDown() {
        SecretMasker.clear()
    }

    @Test
    fun settingsFormDraft_emailPresetsAndBlankPasswordRetention() {
        val base = AppConfig(
            emailPreset = "qq",
            emailHost = "",
            emailPort = 465,
            emailSecurity = "ssl",
            emailUsername = "owner@qq.com",
            emailPassword = "QQ_AUTH_SECRET_9988",
            emailRecipients = "owner@qq.com"
        )

        // 1. Blank password input retains existing encrypted password for same host + username
        val draftKeepPwd = SettingsFormDraft.fromConfig(base)
            .selectEmailPreset("qq")
            .copy(emailRecipients = "owner@qq.com, backup@outlook.com", emailPassword = "")
        val savedKeep = draftKeepPwd.applyTo(base)
        assertEquals("qq", savedKeep.emailPreset)
        assertEquals("smtp.qq.com", savedKeep.emailHost)
        assertEquals(465, savedKeep.emailPort)
        assertEquals("ssl", savedKeep.emailSecurity)
        assertEquals("QQ_AUTH_SECRET_9988", savedKeep.emailPassword)
        assertEquals("owner@qq.com, backup@outlook.com", savedKeep.emailRecipients)

        // 1b. Changing security mode (ssl -> starttls) on the same host + username must NOT retain blank password
        val draftSwitchSec = SettingsFormDraft.fromConfig(base)
            .selectEmailPreset("qq")
            .copy(emailSecurity = "starttls", emailPassword = "")
        val savedSwitchSec = draftSwitchSec.applyTo(base)
        assertEquals("starttls", savedSwitchSec.emailSecurity)
        assertEquals("", savedSwitchSec.emailPassword)

        // 1c. Changing security mode back (starttls -> ssl) on the same host + username must NOT retain blank password
        val baseStartTls = base.copy(emailSecurity = "starttls", emailPassword = "TLS_AUTH_SECRET_1122")
        val draftBackToSsl = SettingsFormDraft.fromConfig(baseStartTls)
            .copy(emailSecurity = "ssl", emailPassword = "")
        val savedBackToSsl = draftBackToSsl.applyTo(baseStartTls)
        assertEquals("ssl", savedBackToSsl.emailSecurity)
        assertEquals("", savedBackToSsl.emailPassword)

        // 2. Switching to Outlook preset populates 587 + starttls and does NOT leak QQ password to new host
        val draftOutlook = draftKeepPwd.selectEmailPreset("outlook")
            .copy(emailUsername = "driver@outlook.com", emailPassword = "")
        val savedOutlookNoNewPwd = draftOutlook.applyTo(savedKeep)
        assertEquals("outlook", savedOutlookNoNewPwd.emailPreset)
        assertEquals("smtp-mail.outlook.com", savedOutlookNoNewPwd.emailHost)
        assertEquals(587, savedOutlookNoNewPwd.emailPort)
        assertEquals("starttls", savedOutlookNoNewPwd.emailSecurity)
        assertEquals("", savedOutlookNoNewPwd.emailPassword)

        // 3. Custom SMTP preset preserves custom host/port/security and writes new password
        val draftCustom = draftOutlook.selectEmailPreset("custom").copy(
            emailHost = "mail.private-box.lan",
            emailPortStr = "2525",
            emailSecurity = "starttls",
            emailUsername = "bot@private-box.lan",
            emailPassword = "CUSTOM_SMTP_TOKEN_77",
            emailRecipients = "me@private-box.lan"
        )
        val savedCustom = draftCustom.applyTo(savedKeep)
        assertEquals("custom", savedCustom.emailPreset)
        assertEquals("mail.private-box.lan", savedCustom.emailHost)
        assertEquals(2525, savedCustom.emailPort)
        assertEquals("starttls", savedCustom.emailSecurity)
        assertEquals("CUSTOM_SMTP_TOKEN_77", savedCustom.emailPassword)

        // 4. clearEmail() wipes all email fields including password
        val cleared = draftCustom.clearEmail().applyTo(savedCustom)
        assertEquals("", cleared.emailPreset)
        assertEquals("", cleared.emailHost)
        assertEquals("", cleared.emailUsername)
        assertEquals("", cleared.emailPassword)
        assertEquals("", cleared.emailRecipients)
    }

    @Test
    fun classifyScannedQrPayload_recognizesAllThreeProtocolsAndRejectsUnknown() {
        assertEquals(
            ScannedQrKind.CLOUD_LINK,
            classifyScannedQrPayload("  cclink://v1?u=https%3A%2F%2Fbox.example.com&id=abc123&s=secretxyz  ")
        )
        assertEquals(
            ScannedQrKind.ONLINE_PAIR,
            classifyScannedQrPayload("ccpair://v1?u=https%3A%2F%2F192.168.1.8%3A8100&id=s1&k=pub&s=sec")
        )
        assertEquals(
            ScannedQrKind.OFFLINE_PAIR,
            classifyScannedQrPayload("CCPAIR1.eyJ2IjoxLCJzYWx0IjoiYWJjIn0")
        )
        assertEquals(ScannedQrKind.UNKNOWN, classifyScannedQrPayload(""))
        assertEquals(ScannedQrKind.UNKNOWN, classifyScannedQrPayload("https://lynkco.com/qr/123"))
    }

    @Test
    fun shizukuWirelessBrandGuide_mapsMajorOemsAndFallback() {
        val xiaomi = shizukuWirelessBrandGuide("Xiaomi")
        assertEquals("xiaomi", xiaomi.brandKey)
        assertTrue(xiaomi.securityNote.contains("安全设置"))

        val redmi = shizukuWirelessBrandGuide("redmi")
        assertEquals("xiaomi", redmi.brandKey)

        val pixel = shizukuWirelessBrandGuide("Google")
        assertEquals("pixel", pixel.brandKey)

        val oppo = shizukuWirelessBrandGuide("OnePlus")
        assertEquals("oppo", oppo.brandKey)
        assertTrue(oppo.securityNote.contains("权限监控"))

        val vivo = shizukuWirelessBrandGuide("iQOO")
        assertEquals("vivo", vivo.brandKey)

        val huawei = shizukuWirelessBrandGuide("HUAWEI")
        assertEquals("huawei", huawei.brandKey)

        val samsung = shizukuWirelessBrandGuide("samsung")
        assertEquals("samsung", samsung.brandKey)

        val generic = shizukuWirelessBrandGuide("Fairphone")
        assertEquals("generic", generic.brandKey)
        assertEquals(3, generic.steps.size)
    }

    @Test
    fun parseCloudRunLogsAndLinkedMobileDevices_parsesAndRedactsSecrets() {
        SecretMasker.register("SENSITIVE_TOKEN_ABC999")
        val logsJson = Json.parseToJsonElement(
            """
            {
              "logs": [
                {
                  "id": 42,
                  "biz_date": "2026-12-27",
                  "trigger_source": "schedule",
                  "status": "success",
                  "sign_ok": true,
                  "share_ok": true,
                  "point_before": 1200,
                  "point_after": 1215,
                  "continue_days": 18,
                  "summary": "签到与分享完成 SENSITIVE_TOKEN_ABC999",
                  "created_at": "2026-12-27T07:35:10+08:00",
                  "detail": {
                    "steps": [
                      {"step": "sign", "message": "入账 +5"},
                      "share: 完成 SENSITIVE_TOKEN_ABC999"
                    ],
                    "error": ""
                  }
                }
              ]
            }
            """.trimIndent()
        ).jsonObject

        val logs = parseCloudRunLogs(logsJson)
        assertEquals(1, logs.size)
        val item = logs.first()
        assertEquals(42L, item.id)
        assertEquals("2026-12-27", item.bizDate)
        assertTrue(item.signOk)
        assertTrue(item.shareOk)
        assertEquals("1200", item.pointBefore)
        assertEquals("1215", item.pointAfter)
        assertEquals("18", item.continueDays)
        assertFalse(item.summary.contains("SENSITIVE_TOKEN_ABC999"))
        assertEquals(2, item.detailLines.size)
        assertFalse(item.detailLines.joinToString("\n").contains("SENSITIVE_TOKEN_ABC999"))

        val devicesJson = Json.parseToJsonElement(
            """
            {
              "current_device_id": "dev_pixel9",
              "devices": [
                {
                  "id": "dev_pixel9",
                  "device_name": "Google Pixel 9 Pro XL",
                  "last_seen_at": "2026-12-27T08:00:00Z",
                  "last_ip": "100.88.1.5",
                  "created_at": "2026-12-26T10:00:00Z",
                  "active": true
                },
                {
                  "id": "dev_old",
                  "device_name": "Spare Phone",
                  "revoked_at": "2026-12-26T12:00:00Z"
                }
              ]
            }
            """.trimIndent()
        ).jsonObject

        val devices = parseLinkedMobileDevices(devicesJson)
        assertEquals(2, devices.size)
        assertTrue(devices[0].isCurrentDevice)
        assertTrue(devices[0].active)
        assertEquals("Google Pixel 9 Pro XL", devices[0].deviceName)
        assertFalse(devices[1].isCurrentDevice)
        assertFalse(devices[1].active)
    }

    @Test
    fun applyFeatureVisibilityToConfig_enforcesGricDependencyAndSinglePageServiceFallback() {
        val initial = AppConfig(
            featureGricEnabled = false,
            featureRemoteControlEnabled = false,
            featureServiceEnabled = true
        )

        // Turning Remote Control ON automatically turns GRIC ON
        val withRc = applyFeatureVisibilityToConfig(initial, remoteControl = true)
        val effRc = resolveEffectiveFeatures(withRc)
        assertTrue(effRc.gric)
        assertTrue(effRc.remoteControl)
        assertEquals(
            listOf(MainDockTab.CAR, MainDockTab.CONTROL, MainDockTab.TRIP, MainDockTab.SERVICE),
            resolveDockTabs(effRc.gric, effRc.remoteControl, effRc.service)
        )

        // Turning GRIC OFF forces Remote Control OFF and forces Service ON (single-page view)
        val serviceDisabledAttempt = applyFeatureVisibilityToConfig(withRc, service = false)
        val gricOff = applyFeatureVisibilityToConfig(serviceDisabledAttempt, gric = false)
        val effGricOff = resolveEffectiveFeatures(gricOff)
        assertFalse(effGricOff.gric)
        assertFalse(effGricOff.remoteControl)
        assertTrue(effGricOff.service)
        val singleTabs = resolveDockTabs(effGricOff.gric, effGricOff.remoteControl, effGricOff.service)
        assertEquals(listOf(MainDockTab.SERVICE), singleTabs)
        assertFalse(shouldShowDockCapsule(singleTabs))
    }

    @Test
    fun buildStandaloneOnboardingStages_adaptsToSelectedEngineAndFeatureToggles() {
        assertEquals(1, CURRENT_LEGAL_CONSENT_VERSION)
        assertFalse(LegalConsentContent.canSkipOnboardingAtStep(1))

        val protoBasic = buildStandaloneOnboardingStages(
            executionMode = ExecutionMode.PROTOCOL_API,
            wantGric = false,
            wantRemoteControl = false
        )
        assertEquals(
            listOf(
                StandaloneSetupStage.PROTOCOL_LOGIN,
                StandaloneSetupStage.PERMISSIONS_AND_SCHEDULE,
                StandaloneSetupStage.FINAL_VERIFY
            ),
            protoBasic
        )

        val protoWithVehicle = buildStandaloneOnboardingStages(
            executionMode = ExecutionMode.PROTOCOL_API,
            wantGric = true,
            wantRemoteControl = false
        )
        assertEquals(
            listOf(
                StandaloneSetupStage.PROTOCOL_LOGIN,
                StandaloneSetupStage.GRIC_KEY_SETUP,
                StandaloneSetupStage.PERMISSIONS_AND_SCHEDULE,
                StandaloneSetupStage.FINAL_VERIFY
            ),
            protoWithVehicle
        )

        val shizukuOnly = buildStandaloneOnboardingStages(
            executionMode = ExecutionMode.SHIZUKU_UI,
            wantGric = false,
            wantRemoteControl = false
        )
        assertEquals(
            listOf(
                StandaloneSetupStage.SHIZUKU_PROBE,
                StandaloneSetupStage.PERMISSIONS_AND_SCHEDULE,
                StandaloneSetupStage.FINAL_VERIFY
            ),
            shizukuOnly
        )

        val shizukuWithControl = buildStandaloneOnboardingStages(
            executionMode = ExecutionMode.SHIZUKU_UI,
            wantGric = false,
            wantRemoteControl = true
        )
        assertEquals(
            listOf(
                StandaloneSetupStage.SHIZUKU_PROBE,
                StandaloneSetupStage.PROTOCOL_LOGIN,
                StandaloneSetupStage.GRIC_KEY_SETUP,
                StandaloneSetupStage.PERMISSIONS_AND_SCHEDULE,
                StandaloneSetupStage.FINAL_VERIFY
            ),
            shizukuWithControl
        )
    }

    @Test
    fun resolveCloudScheduleToggleState_recognizesPausedByUserAndGuardsLockedStatuses() {
        val active = resolveCloudScheduleToggleState("active", busy = false)
        assertFalse(active.isPaused)
        assertFalse(active.isStatusLocked)
        assertTrue(active.checked)
        assertTrue(active.enabled)

        val pausedByUser = resolveCloudScheduleToggleState("paused_by_user", busy = false)
        assertTrue(pausedByUser.isPaused)
        assertFalse(pausedByUser.isStatusLocked)
        assertFalse(pausedByUser.checked)
        assertTrue(pausedByUser.enabled)

        val legacyPaused = resolveCloudScheduleToggleState("paused", busy = false)
        assertTrue(legacyPaused.isPaused)
        assertFalse(legacyPaused.checked)
        assertTrue(legacyPaused.enabled)

        for (locked in listOf("auth_invalid", "lynkco_logged_out", "disabled_by_admin")) {
            val st = resolveCloudScheduleToggleState(locked, busy = false)
            assertTrue("Expected locked status for $locked", st.isStatusLocked)
            assertFalse(st.checked)
            assertFalse(st.enabled)
            assertTrue(st.subtitle.contains(locked))
        }

        val busyPaused = resolveCloudScheduleToggleState("paused_by_user", busy = true)
        assertFalse(busyPaused.enabled)
    }

    @Test
    fun shouldCompleteExpressCloudBind_requiresFreshBindSequenceIncrement() {
        // Default / cancelled state (-1) never auto-completes even if cloudBindSuccessSeq > 0
        assertFalse(shouldCompleteExpressCloudBind(targetBindSeq = -1, currentBindSuccessSeq = 0))
        assertFalse(shouldCompleteExpressCloudBind(targetBindSeq = -1, currentBindSuccessSeq = 2))

        // Re-opened onboarding while already CLOUD_LINKED (currentSeq = 1 -> targetSeq = 2):
        // failed or pending bind leaves currentSeq == 1, so it MUST NOT misfire!
        assertFalse(shouldCompleteExpressCloudBind(targetBindSeq = 2, currentBindSuccessSeq = 1))

        // Once switchToCloudLinked succeeds and increments currentSeq to 2, auto-complete fires
        assertTrue(shouldCompleteExpressCloudBind(targetBindSeq = 2, currentBindSuccessSeq = 2))
        assertTrue(shouldCompleteExpressCloudBind(targetBindSeq = 1, currentBindSuccessSeq = 1))
    }

    @Test
    fun splashCloudSvgPaths_haveExactTokenCountsAndNoMergedCoordinates() {
        val cmdRegex = Regex("([A-Za-z])([^A-Za-z]*)")
        val numRegex = Regex("[-+]?(?:\\d+\\.\\d+|\\.\\d+|\\d+)")
        val paths = mapOf(
            "halo" to CLOUD_HALO_PATH,
            "primary" to CLOUD_PRIMARY_PATH,
            "check" to CLOUD_CHECK_PATH
        )
        for ((name, d) in paths) {
            assertFalse("$name path must not contain merged '-10.8'", d.contains("-10.8"))
            for (match in cmdRegex.findAll(d)) {
                val cmd = match.groupValues[1]
                val args = numRegex.findAll(match.groupValues[2]).toList().size
                val arity = when (cmd) {
                    "c", "C" -> 6
                    "m", "M", "l", "L" -> 2
                    "h", "H", "v", "V" -> 1
                    else -> throw AssertionError("Unexpected SVG command $cmd in $name")
                }
                assertTrue(
                    "$name command '$cmd' expected multiple of $arity args, got $args",
                    args > 0 && args % arity == 0
                )
            }
        }
        assertTrue(CLOUD_PRIMARY_PATH.contains("8.4 -10 0.8 -3.8"))
    }
}
