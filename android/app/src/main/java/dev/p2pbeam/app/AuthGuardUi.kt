package dev.p2pbeam.app

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.appcompat.app.AlertDialog
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import java.time.Instant

data class ShareSecurityPrefs(
    val requireAuthToShare: Boolean,
    val lockAppOnOpen: Boolean,
    val freshCodeEverySession: Boolean,
    val autoStopMinutes: Int,
) {
    companion object {
        private const val PREFS_NAME = "p2pbeam"
        private const val KEY_REQUIRE_AUTH_SHARE = "sec_require_auth_share"
        private const val KEY_LOCK_APP_ON_OPEN = "sec_lock_app_on_open"
        private const val KEY_FRESH_CODE = "sec_fresh_code_session"
        private const val KEY_AUTO_STOP_MIN = "sec_auto_stop_minutes"
        val VALID_AUTO_STOP_MINUTES = listOf(15, 30, 60, 0)

        fun load(context: Context): ShareSecurityPrefs {
            val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val rawMins = p.getInt(KEY_AUTO_STOP_MIN, 30)
            val mins = if (rawMins in VALID_AUTO_STOP_MINUTES) rawMins else 30
            return ShareSecurityPrefs(
                requireAuthToShare = p.getBoolean(KEY_REQUIRE_AUTH_SHARE, true),
                lockAppOnOpen = p.getBoolean(KEY_LOCK_APP_ON_OPEN, false),
                freshCodeEverySession = p.getBoolean(KEY_FRESH_CODE, true),
                autoStopMinutes = mins,
            )
        }

        fun autoStopLabel(mins: Int): String = when (mins) {
            0 -> "Manual"
            60 -> "1h"
            else -> "${mins}m"
        }

        fun autoStopTtlParam(mins: Int): String = if (mins > 0) "${mins}m" else ""
    }

    fun save(context: Context) {
        val clampedMins = if (autoStopMinutes in VALID_AUTO_STOP_MINUTES) autoStopMinutes else 30
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_REQUIRE_AUTH_SHARE, requireAuthToShare)
            .putBoolean(KEY_LOCK_APP_ON_OPEN, lockAppOnOpen)
            .putBoolean(KEY_FRESH_CODE, freshCodeEverySession)
            .putInt(KEY_AUTO_STOP_MIN, clampedMins)
            .apply()
    }
}

object AuthGuardUi {
    private var lastAuthElapsedMs: Long = 0L
    private var pendingCredentialOnSuccess: (() -> Unit)? = null
    private var pendingCredentialOnCancel: (() -> Unit)? = null

    fun isDeviceSecure(context: Context): Boolean {
        return try {
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            km?.isDeviceSecure == true
        } catch (_: Exception) {
            false
        }
    }

    fun markAuthenticated() {
        lastAuthElapsedMs = SystemClock.elapsedRealtime()
    }

    fun clearGrace() {
        lastAuthElapsedMs = 0L
    }

    fun hasRecentAuth(graceMs: Long): Boolean {
        if (graceMs <= 0L || lastAuthElapsedMs <= 0L) return false
        return (SystemClock.elapsedRealtime() - lastAuthElapsedMs) < graceMs
    }

    fun handleDeviceCredentialResult(ok: Boolean) {
        val onOk = pendingCredentialOnSuccess
        val onCancel = pendingCredentialOnCancel
        pendingCredentialOnSuccess = null
        pendingCredentialOnCancel = null
        if (ok) {
            markAuthenticated()
            onOk?.invoke()
        } else {
            onCancel?.invoke()
        }
    }

    fun parseIsoEpochMs(iso: String?): Long {
        val raw = iso?.trim().orEmpty()
        if (raw.isEmpty()) return 0L
        return try {
            Instant.parse(raw).toEpochMilli()
        } catch (_: Exception) {
            0L
        }
    }

    fun formatRemainingTime(expiresAtMs: Long): String {
        if (expiresAtMs <= 0L) return ""
        val remMs = expiresAtMs - System.currentTimeMillis()
        if (remMs <= 0L) return ""
        val totalSec = (remMs + 999L) / 1000L
        if (totalSec < 60L) return "${totalSec}s left"
        val mins = (totalSec + 59L) / 60L
        return if (mins >= 60L && mins % 60L == 0L) {
            "${mins / 60L}h left"
        } else {
            "${mins}m left"
        }
    }

    @Suppress("DEPRECATION")
    private fun tryLaunchCredentialFallback(
        activity: FragmentActivity,
        title: String,
        subtitle: String,
        fallbackLauncher: ActivityResultLauncher<Intent>?,
        onBeforeExternalLaunch: (() -> Unit)?,
        onSuccess: () -> Unit,
        onCancel: () -> Unit,
    ): Boolean {
        if (fallbackLauncher == null) return false
        val km = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        val intent = km.createConfirmDeviceCredentialIntent(title, subtitle) ?: return false
        pendingCredentialOnSuccess = {
            markAuthenticated()
            onSuccess()
        }
        pendingCredentialOnCancel = onCancel
        return try {
            onBeforeExternalLaunch?.invoke()
            fallbackLauncher.launch(intent)
            true
        } catch (_: Exception) {
            pendingCredentialOnSuccess = null
            pendingCredentialOnCancel = null
            false
        }
    }

    fun authenticate(
        activity: FragmentActivity,
        title: String,
        subtitle: String,
        allowGraceMs: Long = 10_000L,
        fallbackLauncher: ActivityResultLauncher<Intent>? = null,
        onBeforeExternalLaunch: (() -> Unit)? = null,
        onSuccess: () -> Unit,
        onCancel: () -> Unit = {},
    ) {
        if (allowGraceMs > 0L && hasRecentAuth(allowGraceMs)) {
            onSuccess()
            return
        }

        if (!isDeviceSecure(activity)) {
            AlertDialog.Builder(activity)
                .setTitle("No Screen Lock Configured")
                .setMessage("Your device has no PIN, pattern, or biometric lock enabled. Anyone with your unlocked phone could share files. Continue anyway?")
                .setPositiveButton("Continue") { _, _ -> onSuccess() }
                .setNegativeButton("Cancel") { _, _ -> onCancel() }
                .setOnCancelListener { onCancel() }
                .show()
            return
        }

        val infoBuilder = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            infoBuilder.setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.BIOMETRIC_WEAK or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
        } else {
            @Suppress("DEPRECATION")
            infoBuilder.setDeviceCredentialAllowed(true)
        }
        val promptInfo = infoBuilder.build()

        val prompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    markAuthenticated()
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    val hardwareFallback = errorCode == BiometricPrompt.ERROR_HW_UNAVAILABLE ||
                        errorCode == BiometricPrompt.ERROR_HW_NOT_PRESENT ||
                        errorCode == BiometricPrompt.ERROR_NO_BIOMETRICS ||
                        errorCode == BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL
                    if (hardwareFallback && tryLaunchCredentialFallback(
                            activity = activity,
                            title = title,
                            subtitle = subtitle,
                            fallbackLauncher = fallbackLauncher,
                            onBeforeExternalLaunch = onBeforeExternalLaunch,
                            onSuccess = onSuccess,
                            onCancel = onCancel,
                        )
                    ) {
                        return
                    }
                    val isCancel = errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                        errorCode == BiometricPrompt.ERROR_CANCELED ||
                        errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON
                    if (!isCancel && errString.isNotBlank()) {
                        Toast.makeText(activity, errString, Toast.LENGTH_SHORT).show()
                    }
                    onCancel()
                }
            },
        )

        try {
            prompt.authenticate(promptInfo)
        } catch (_: Exception) {
            if (!tryLaunchCredentialFallback(
                    activity = activity,
                    title = title,
                    subtitle = subtitle,
                    fallbackLauncher = fallbackLauncher,
                    onBeforeExternalLaunch = onBeforeExternalLaunch,
                    onSuccess = onSuccess,
                    onCancel = onCancel,
                )
            ) {
                onCancel()
            }
        }
    }
}
