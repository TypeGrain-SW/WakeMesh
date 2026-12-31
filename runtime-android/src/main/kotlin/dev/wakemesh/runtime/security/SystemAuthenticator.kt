package dev.wakemesh.runtime.security

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal

/** Localized text of the system dialog. */
data class AuthPromptText(val title: CharSequence, val subtitle: CharSequence? = null)

/**
 * The system confirmation dialog. It runs in the UI process, Core trusts only a [SessionManager] request.
 *
 * `requestDismissKeyguard` is intentionally absent: it succeeds without a check on a trusted or unprotected device.
 * The application manifest must declare `android.permission.USE_BIOMETRIC`.
 */
class SystemAuthenticator(context: Context) {
    private val biometrics = context.getSystemService(BiometricManager::class.java)
    private val keyguard = context.getSystemService(KeyguardManager::class.java)

    fun availability(): AuthAvailability = AuthPolicy.availability(
        deviceSecure = keyguard.isDeviceSecure,
        strongBiometricReady =
            biometrics.canAuthenticate(Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS,
    )

    /**
     * Shows the dialog over [activity] and reports exactly one outcome on the main thread.
     * Cancel the returned signal when the request becomes useless, for example on Lock.
     */
    fun authenticate(activity: Activity, text: AuthPromptText, onOutcome: (AuthOutcome) -> Unit): CancellationSignal {
        val cancellation = CancellationSignal()
        val ready = availability() as? AuthAvailability.Ready
        if (ready == null) {
            activity.mainExecutor.execute { onOutcome(AuthOutcome.NotConfigured) }
            return cancellation
        }
        // No negative button: it is illegal together with DEVICE_CREDENTIAL.
        BiometricPrompt.Builder(activity)
            .setTitle(text.title)
            .apply { text.subtitle?.let(::setSubtitle) }
            .setAllowedAuthenticators(ready.authenticators)
            .build()
            .authenticate(cancellation, activity.mainExecutor, SingleOutcome(ready.authenticators, onOutcome))
        return cancellation
    }

    /** A rejected finger or face (`onAuthenticationFailed`) is not final: the dialog stays open. */
    private class SingleOutcome(
        private val authenticators: Int,
        private val onOutcome: (AuthOutcome) -> Unit,
    ) : BiometricPrompt.AuthenticationCallback() {
        private var reported = false

        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) =
            report(AuthPolicy.confirmed(authenticators, result.authenticationType))

        override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) =
            report(AuthPolicy.failed(errorCode))

        private fun report(outcome: AuthOutcome) {
            if (reported) return
            reported = true
            onOutcome(outcome)
        }
    }
}
