package dev.wakemesh.runtime.security

import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt

/** Whether this device can confirm a person. Without it the station stays in public mode. */
sealed interface AuthAvailability {
    /** [authenticators] is the value for `BiometricPrompt.Builder.setAllowedAuthenticators`. */
    data class Ready(val authenticators: Int) : AuthAvailability

    /** No system PIN, pattern or password. The UI offers to set one up. */
    data object NotConfigured : AuthAvailability
}

/** Result of one system dialog. Only [Confirmed] may be passed to [SessionManager.finishAuth]. */
sealed interface AuthOutcome {
    data class Confirmed(val method: AuthMethod) : AuthOutcome

    /** The person or the system closed the dialog. */
    data object Cancelled : AuthOutcome

    data object NotConfigured : AuthOutcome

    data class Failed(val reason: AuthFailure) : AuthOutcome
}

enum class AuthFailure { LOCKED_OUT, UNAVAILABLE }

/** Pure rules around the platform dialog (minSdk 33, where every combination used here is allowed). */
internal object AuthPolicy {
    /**
     * A Class 2 face is never requested: it proves nothing for ADMIN, and the result does not tell its class.
     * Without a usable Class 3 sensor only the system code remains.
     */
    fun availability(deviceSecure: Boolean, strongBiometricReady: Boolean): AuthAvailability = when {
        !deviceSecure -> AuthAvailability.NotConfigured
        strongBiometricReady ->
            AuthAvailability.Ready(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
        else -> AuthAvailability.Ready(Authenticators.DEVICE_CREDENTIAL)
    }

    fun confirmed(authenticators: Int, resultType: Int): AuthOutcome {
        val strongOnly = authenticators and Authenticators.BIOMETRIC_WEAK == Authenticators.BIOMETRIC_STRONG
        return when (resultType) {
            BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL ->
                AuthOutcome.Confirmed(AuthMethod.DEVICE_CREDENTIAL)
            BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC ->
                AuthOutcome.Confirmed(if (strongOnly) AuthMethod.BIOMETRIC_STRONG else AuthMethod.BIOMETRIC_WEAK)
            else -> AuthOutcome.Failed(AuthFailure.UNAVAILABLE)
        }
    }

    fun failed(errorCode: Int): AuthOutcome = when (errorCode) {
        BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED,
        BiometricPrompt.BIOMETRIC_ERROR_CANCELED,
        BiometricPrompt.BIOMETRIC_ERROR_TIMEOUT,
        -> AuthOutcome.Cancelled
        BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL -> AuthOutcome.NotConfigured
        BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT,
        BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT_PERMANENT,
        -> AuthOutcome.Failed(AuthFailure.LOCKED_OUT)
        else -> AuthOutcome.Failed(AuthFailure.UNAVAILABLE)
    }
}
