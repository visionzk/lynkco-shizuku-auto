package io.github.lkyauto.lynkco.state

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class V2MigrationCompatTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val fakeCipher = object : SecretCipher {
        override fun encrypt(plain: String): String {
            val xored = plain.toByteArray(Charsets.UTF_8).map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
            return Base64.getEncoder().encodeToString(xored)
        }

        override fun decrypt(cipherText: String): String {
            val raw = Base64.getDecoder().decode(cipherText)
            val restored = raw.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
            return String(restored, Charsets.UTF_8)
        }
    }

    @Before
    fun setUp() {
        SecretMasker.clear()
    }

    @After
    fun tearDown() {
        SecretMasker.clear()
    }

    @Test
    fun v1115JsonWithGricAndRemoteControlDefaultsToStandaloneAndPreservesFeatures() {
        val encGricSecret = "enc:v1:" + fakeCipher.encrypt("abc")
        val v1115Json = """
            {
              "onboardingCompleted": true,
              "executionMode": "PROTOCOL_API",
              "legalConsentVersion": 1,
              "legalConsentAcceptedAtIso": "2026-12-25T08:00:00+08:00",
              "gricSecret": "$encGricSecret",
              "remoteControlDisclaimerVersion": "2026-12-25-rc-v1",
              "remoteControlDisclaimerAcceptedAtIso": "2026-12-25T09:00:00+08:00",
              "remoteControlEnabledByUser": true
            }
        """.trimIndent()

        val cfgFile = File(tempFolder.root, "v1115_full_config.json")
        cfgFile.writeText(v1115Json, Charsets.UTF_8)

        val loaded = EncryptedConfigStore(cfgFile, fakeCipher).load()

        assertEquals(ConnectionMode.STANDALONE_LOCAL, loaded.connectionMode)
        assertEquals(1, loaded.legalConsentVersion)
        assertEquals(1, CURRENT_LEGAL_CONSENT_VERSION)
        assertEquals("", DEFAULT_GITHUB_OAUTH_CLIENT_ID)
        assertEquals(AppThemeMode.SYSTEM, loaded.themeMode)
        assertEquals("", loaded.cloudServerBaseUrl)
        assertEquals("", loaded.cloudDeviceToken)
        assertEquals("", loaded.cloudVaultToken)
        assertEquals("", loaded.cloudAccountLabel)
        assertFalse(loaded.cloudCredentialsFrozen)
        assertNull(loaded.featureGricEnabled)
        assertNull(loaded.featureRemoteControlEnabled)
        assertNull(loaded.featureServiceEnabled)
        assertEquals("", loaded.selectedCarModelOverride)
        assertEquals("", loaded.customCarCoverUri)
        assertFalse(loaded.biometricLockEnabled)
        assertEquals("", loaded.emailPreset)
        assertEquals("", loaded.emailHost)
        assertEquals(465, loaded.emailPort)
        assertEquals("ssl", loaded.emailSecurity)
        assertEquals("", loaded.emailUsername)
        assertEquals("", loaded.emailPassword)
        assertEquals("", loaded.emailRecipients)
        assertEquals(DEFAULT_HOME_QUICK_ACTIONS, loaded.homeQuickActions)

        val features = resolveEffectiveFeatures(loaded)
        assertTrue(features.gric)
        assertTrue(features.remoteControl)
        assertTrue(features.service)
    }

    @Test
    fun v1115JsonWithoutGricSecretDisablesGricAndRemoteControlWhileKeepingService() {
        val v1115SignOnlyJson = """
            {
              "onboardingCompleted": true,
              "executionMode": "PROTOCOL_API",
              "legalConsentVersion": 1,
              "gricSecret": "",
              "remoteControlEnabledByUser": false
            }
        """.trimIndent()

        val cfgFile = File(tempFolder.root, "v1115_sign_only.json")
        cfgFile.writeText(v1115SignOnlyJson, Charsets.UTF_8)

        val loaded = EncryptedConfigStore(cfgFile, fakeCipher).load()

        assertEquals(ConnectionMode.STANDALONE_LOCAL, loaded.connectionMode)
        assertEquals(1, loaded.legalConsentVersion)

        val features = resolveEffectiveFeatures(loaded)
        assertFalse(features.gric)
        assertFalse(features.remoteControl)
        assertTrue(features.service)
    }

    @Test
    fun explicitV2FeatureOverridesTakePrecedenceOverLegacySignals() {
        val overriddenOff = AppConfig(
            gricSecret = "existing_gric_secret",
            remoteControlEnabledByUser = true,
            featureGricEnabled = false,
            featureRemoteControlEnabled = false,
            featureServiceEnabled = false
        )
        assertEquals(
            EffectiveFeatures(gric = false, remoteControl = false, service = false),
            resolveEffectiveFeatures(overriddenOff)
        )

        val cloudLinkedOn = AppConfig(
            connectionMode = ConnectionMode.CLOUD_LINKED,
            gricSecret = "",
            remoteControlEnabledByUser = false,
            featureGricEnabled = true,
            featureRemoteControlEnabled = true,
            featureServiceEnabled = true
        )
        assertEquals(
            EffectiveFeatures(gric = true, remoteControl = true, service = true),
            resolveEffectiveFeatures(cloudLinkedOn)
        )
    }

    @Test
    fun explicitJsonNullsInV2FieldsFallBackToDefaults() {
        val cfgFile = File(tempFolder.root, "v2_nulls_config.json")
        cfgFile.writeText(
            """
            {
              "onboardingCompleted": true,
              "legalConsentVersion": 1,
              "connectionMode": null,
              "cloudServerBaseUrl": null,
              "cloudDeviceToken": null,
              "cloudVaultToken": null,
              "cloudAccountLabel": null,
              "cloudCredentialsFrozen": null,
              "themeMode": null,
              "featureGricEnabled": null,
              "featureRemoteControlEnabled": null,
              "featureServiceEnabled": null,
              "selectedCarModelOverride": null,
              "customCarCoverUri": null,
              "biometricLockEnabled": null,
              "emailPreset": null,
              "emailHost": null,
              "emailPort": null,
              "emailSecurity": null,
              "emailUsername": null,
              "emailPassword": null,
              "emailRecipients": null,
              "homeQuickActions": null
            }
            """.trimIndent(),
            Charsets.UTF_8
        )

        val loaded = EncryptedConfigStore(cfgFile, fakeCipher).load()
        assertEquals(ConnectionMode.STANDALONE_LOCAL, loaded.connectionMode)
        assertEquals(AppThemeMode.SYSTEM, loaded.themeMode)
        assertFalse(loaded.cloudCredentialsFrozen)
        assertFalse(loaded.biometricLockEnabled)
        assertEquals(465, loaded.emailPort)
        assertEquals("ssl", loaded.emailSecurity)
        assertEquals(DEFAULT_HOME_QUICK_ACTIONS, loaded.homeQuickActions)
    }

    @Test
    fun v2SecretsAreEncryptedOnDiskAndRedactedBySecretMasker() {
        val cfgFile = File(tempFolder.root, "v2_secrets_config.json")
        val store = EncryptedConfigStore(cfgFile, fakeCipher)
        val original = AppConfig(
            connectionMode = ConnectionMode.CLOUD_LINKED,
            cloudServerBaseUrl = "https://cloud.example.ts.net",
            cloudDeviceToken = "ccm_device_secret_token_9911",
            cloudVaultToken = "ccv_vault_secret_token_8822",
            cloudAccountLabel = "alice@example.com",
            cloudCredentialsFrozen = true,
            themeMode = AppThemeMode.DARK,
            featureGricEnabled = true,
            featureRemoteControlEnabled = true,
            featureServiceEnabled = true,
            selectedCarModelOverride = "07",
            customCarCoverUri = "content://media/external/images/media/42",
            biometricLockEnabled = true,
            emailPreset = "qq",
            emailHost = "smtp.qq.com",
            emailPort = 465,
            emailSecurity = "ssl",
            emailUsername = "10001@qq.com",
            emailPassword = "smtp_auth_password_7733",
            emailRecipients = "10001@qq.com",
            homeQuickActions = listOf("find_car_flash", "unlock_trunk", "seat_heat", "lock_doors")
        )

        store.save(original)
        val rawOnDisk = cfgFile.readText(Charsets.UTF_8)
        assertFalse("cloudDeviceToken leaked on disk", rawOnDisk.contains("ccm_device_secret_token_9911"))
        assertFalse("cloudVaultToken leaked on disk", rawOnDisk.contains("ccv_vault_secret_token_8822"))
        assertFalse("emailPassword leaked on disk", rawOnDisk.contains("smtp_auth_password_7733"))

        val reloaded = store.load()
        assertEquals(original, reloaded)

        val redactedRegistered = SecretMasker.redact(
            "dev=ccm_device_secret_token_9911 vault=ccv_vault_secret_token_8822 smtp=smtp_auth_password_7733"
        )
        assertEquals("dev=*** vault=*** smtp=***", redactedRegistered)

        SecretMasker.clear()
        val redactedKv = SecretMasker.redact(
            "cloudDeviceToken=unreg_ccm_111 cloudVaultToken=unreg_ccv_222 emailPassword=unreg_smtp_333 X-CloudCheck-Vault: unreg_hdr_444"
        )
        assertFalse("cloudDeviceToken KV leaked: $redactedKv", redactedKv.contains("unreg_ccm_111"))
        assertFalse("cloudVaultToken KV leaked: $redactedKv", redactedKv.contains("unreg_ccv_222"))
        assertFalse("emailPassword KV leaked: $redactedKv", redactedKv.contains("unreg_smtp_333"))
        assertFalse("X-CloudCheck-Vault header leaked: $redactedKv", redactedKv.contains("unreg_hdr_444"))
    }

    @Test
    fun resolveEffectiveFeaturesPreventsRemoteControlWhenGricIsOffAndCacheInvalidatesOnDiskChange() {
        val inconsistentLegacy = AppConfig(
            gricSecret = "",
            remoteControlEnabledByUser = true,
            featureGricEnabled = null,
            featureRemoteControlEnabled = null
        )
        val effLegacy = resolveEffectiveFeatures(inconsistentLegacy)
        assertFalse(effLegacy.gric)
        assertFalse(effLegacy.remoteControl)

        val explicitMismatch = AppConfig(
            featureGricEnabled = false,
            featureRemoteControlEnabled = true,
            featureServiceEnabled = true
        )
        val effMismatch = resolveEffectiveFeatures(explicitMismatch)
        assertFalse(effMismatch.gric)
        assertFalse(effMismatch.remoteControl)
        assertTrue(effMismatch.service)

        val cfgFile = File(tempFolder.root, "cache_invalidate.json")
        val store = EncryptedConfigStore(cfgFile, fakeCipher)
        store.save(AppConfig(scheduleHour = 6, selectedCarModelOverride = "07"))
        assertEquals("07", store.load().selectedCarModelOverride)

        // External disk overwrite with different content/length must invalidate in-memory cache
        cfgFile.writeText(
            """{"scheduleHour":9,"selectedCarModelOverride":"900","onboardingCompleted":true}""",
            Charsets.UTF_8
        )
        cfgFile.setLastModified(System.currentTimeMillis() + 5_000L)
        val reloaded = store.load()
        assertEquals(9, reloaded.scheduleHour)
        assertEquals("900", reloaded.selectedCarModelOverride)
    }
}
