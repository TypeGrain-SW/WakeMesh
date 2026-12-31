package dev.wakemesh.runtime.security

import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AuthPolicyTest {
    private val strongOrCode = Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL

    @Test
    fun `an unprotected device cannot authenticate`() {
        assertEquals(AuthAvailability.NotConfigured, AuthPolicy.availability(false, strongBiometricReady = false))
        assertEquals(AuthAvailability.NotConfigured, AuthPolicy.availability(false, strongBiometricReady = true))
    }

    @Test
    fun `a tablet without class 3 biometrics uses the system code`() {
        assertEquals(
            AuthAvailability.Ready(Authenticators.DEVICE_CREDENTIAL),
            AuthPolicy.availability(deviceSecure = true, strongBiometricReady = false),
        )
        assertEquals(
            AuthAvailability.Ready(strongOrCode),
            AuthPolicy.availability(deviceSecure = true, strongBiometricReady = true),
        )
    }

    @Test
    fun `the method follows the result and the requested class`() {
        val code = BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL
        val biometric = BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC
        val weakOrCode = Authenticators.BIOMETRIC_WEAK or Authenticators.DEVICE_CREDENTIAL

        assertEquals(AuthOutcome.Confirmed(AuthMethod.DEVICE_CREDENTIAL), AuthPolicy.confirmed(strongOrCode, code))
        assertEquals(AuthOutcome.Confirmed(AuthMethod.BIOMETRIC_STRONG), AuthPolicy.confirmed(strongOrCode, biometric))
        assertEquals(AuthOutcome.Confirmed(AuthMethod.BIOMETRIC_WEAK), AuthPolicy.confirmed(weakOrCode, biometric))
        assertEquals(AuthOutcome.Failed(AuthFailure.UNAVAILABLE), AuthPolicy.confirmed(strongOrCode, resultType = -1))
    }

    @Test
    fun `no error is a confirmation`() {
        val expected = mapOf(
            BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED to AuthOutcome.Cancelled,
            BiometricPrompt.BIOMETRIC_ERROR_CANCELED to AuthOutcome.Cancelled,
            BiometricPrompt.BIOMETRIC_ERROR_TIMEOUT to AuthOutcome.Cancelled,
            BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT to AuthOutcome.Failed(AuthFailure.LOCKED_OUT),
            BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT_PERMANENT to AuthOutcome.Failed(AuthFailure.LOCKED_OUT),
            BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL to AuthOutcome.NotConfigured,
            BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE to AuthOutcome.Failed(AuthFailure.UNAVAILABLE),
            12_345 to AuthOutcome.Failed(AuthFailure.UNAVAILABLE),
        )

        assertEquals(expected, expected.mapValues { AuthPolicy.failed(it.key) })
    }
}
