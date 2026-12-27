package io.github.lkyauto.lynkco.ui

import android.content.Context
import androidx.annotation.MainThread
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/**
 * BiometricPrompt wrapper supporting strong biometrics and device credential fallback
 * (`BIOMETRIC_STRONG or DEVICE_CREDENTIAL`).
 */
object BiometricGateHelper {

    const val ALLOWED_AUTHENTICATORS: Int =
        BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL

    fun canAuthenticate(context: Context): Boolean {
        return runCatching {
            BiometricManager.from(context).canAuthenticate(ALLOWED_AUTHENTICATORS) ==
                BiometricManager.BIOMETRIC_SUCCESS
        }.getOrDefault(false)
    }

    @MainThread
    fun authenticate(
        activity: FragmentActivity,
        title: String,
        subtitle: String = "",
        onSuccess: () -> Unit,
        onFailure: (String) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) {
            onFailure("页面已关闭，请重试")
            return
        }
        if (!canAuthenticate(activity)) {
            onFailure("当前设备未启用生物识别或锁屏凭据")
            return
        }
        val executor = ContextCompat.getMainExecutor(activity)
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                super.onAuthenticationSucceeded(result)
                onSuccess()
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                super.onAuthenticationError(errorCode, errString)
                val msg = errString.toString().trim().ifEmpty { "生物认证失败 ($errorCode)" }
                onFailure(msg)
            }
        }
        val promptInfoBuilder = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setAllowedAuthenticators(ALLOWED_AUTHENTICATORS)
        if (subtitle.isNotBlank()) {
            promptInfoBuilder.setSubtitle(subtitle)
        }
        runCatching {
            BiometricPrompt(activity, executor, callback).authenticate(promptInfoBuilder.build())
        }.onFailure { exc ->
            val msg = exc.message?.trim().orEmpty().ifEmpty { "无法拉起生物认证" }
            onFailure(msg)
        }
    }
}
