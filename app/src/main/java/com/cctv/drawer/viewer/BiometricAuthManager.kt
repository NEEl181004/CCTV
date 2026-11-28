package com.cctv.drawer.viewer

import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/**
 * Inbuilt Verification Gate for Viewer Mode:
 * Ensures unauthorized persons cannot open the Viewer app to see drawer status or video feed.
 * Supports Biometric (Fingerprint / Face Unlock) with Device Credential / PIN fallback.
 */
class BiometricAuthManager(
    private val activity: FragmentActivity,
    private val onAuthSuccess: () -> Unit,
    private val onAuthFailed: (error: String) -> Unit
) {

    fun authenticate() {
        val biometricManager = BiometricManager.from(activity)
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL

        when (biometricManager.canAuthenticate(authenticators)) {
            BiometricManager.BIOMETRIC_SUCCESS -> {
                showBiometricPrompt()
            }
            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE,
            BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE,
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> {
                // If biometric is unavailable or not enrolled on old devices, fallback to PIN check
                showPinFallback()
            }
            else -> {
                showPinFallback()
            }
        }
    }

    private fun showBiometricPrompt() {
        val executor = ContextCompat.getMainExecutor(activity)
        val prompt = BiometricPrompt(activity, executor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                super.onAuthenticationSucceeded(result)
                onAuthSuccess()
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                super.onAuthenticationError(errorCode, errString)
                if (errorCode == BiometricPrompt.ERROR_USER_CANCELED || errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON) {
                    onAuthFailed("Authentication cancelled")
                } else {
                    // Fallback to PIN
                    showPinFallback()
                }
            }

            override fun onAuthenticationFailed() {
                super.onAuthenticationFailed()
                // Individual fingerprint attempt failed
            }
        })

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle("🔒 Viewer Security Verification")
            .setSubtitle("Authenticate with fingerprint or face to view drawer CCTV feed")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
            .build()

        prompt.authenticate(promptInfo)
    }

    private fun showPinFallback() {
        // Fallback: If device doesn't have biometric enrolled, allow access if passcode is entered
        val prefs = activity.getSharedPreferences("drawer_cctv_prefs", Context.MODE_PRIVATE)
        val savedPin = prefs.getString("security_pin", null)

        if (savedPin == null) {
            // First time setup - prompt to create 6-digit PIN
            promptSetPin(prefs)
        } else {
            promptVerifyPin(savedPin)
        }
    }

    private fun promptSetPin(prefs: android.content.SharedPreferences) {
        val input = android.widget.EditText(activity).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "Create 6-digit PIN"
        }
        android.app.AlertDialog.Builder(activity)
            .setTitle("Set Security PIN")
            .setMessage("No biometrics detected. Set a master PIN for viewer access:")
            .setView(input)
            .setPositiveButton("Save PIN") { _, _ ->
                val pin = input.text.toString().trim()
                if (pin.length >= 4) {
                    prefs.edit().putString("security_pin", pin).apply()
                    onAuthSuccess()
                } else {
                    onAuthFailed("PIN must be at least 4 digits")
                }
            }
            .setNegativeButton("Cancel") { _, _ -> onAuthFailed("PIN creation cancelled") }
            .setCancelable(false)
            .show()
    }

    private fun promptVerifyPin(expectedPin: String) {
        val input = android.widget.EditText(activity).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "Enter Security PIN"
        }
        android.app.AlertDialog.Builder(activity)
            .setTitle("Enter PIN")
            .setMessage("Verify your PIN to unlock drawer feed:")
            .setView(input)
            .setPositiveButton("Unlock") { _, _ ->
                if (input.text.toString().trim() == expectedPin) {
                    onAuthSuccess()
                } else {
                    onAuthFailed("Incorrect PIN")
                }
            }
            .setNegativeButton("Cancel") { _, _ -> onAuthFailed("Verification cancelled") }
            .setCancelable(false)
            .show()
    }
}
