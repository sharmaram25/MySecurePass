package com.mysecurepass.security

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.view.autofill.AutofillManager
import com.mysecurepass.core.security.CheckResult
import java.io.File

/** Facts about the device and app that affect how well secrets are protected. All checks are local. */
object DeviceSecurity {

    /** Verified at runtime from the installed package: the app holds no network permission. */
    fun hasNoNetworkAccess(context: Context): Boolean {
        val granted = context.checkSelfPermission(Manifest.permission.INTERNET) == PackageManager.PERMISSION_GRANTED
        val requested = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions
        }.getOrNull().orEmpty()
        return !granted && Manifest.permission.INTERNET !in requested
    }

    /** Without a screen lock, the Keystore can't bind keys to the user and the phone itself is open. */
    fun hasScreenLock(context: Context): Boolean =
        context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

    fun usbDebuggingOn(context: Context): Boolean =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1 }.getOrDefault(false)

    fun autofillEnabled(context: Context): Boolean =
        context.getSystemService(AutofillManager::class.java)?.hasEnabledAutofillServices() == true

    /**
     * Heuristic root detection. Root breaks Android's app sandbox, so other apps could read memory
     * or files. This is advisory only: determined root hiding can defeat any local check.
     */
    fun likelyRooted(): Boolean {
        if (Build.TAGS?.contains("test-keys") == true) return true
        val paths = listOf(
            "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su", "/system/sd/xbin/su",
            "/data/local/su", "/data/local/xbin/su", "/data/local/bin/su", "/system/app/Superuser.apk",
            "/system/bin/.ext/su", "/system/usr/we-need-root/su", "/cache/su", "/dev/su",
        )
        return paths.any { runCatching { File(it).exists() }.getOrDefault(false) }
    }

    /** Google's hardware attestation root certificates (bundled; from developer.android.com). */
    fun attestationRoots(context: Context): List<java.security.cert.X509Certificate> = runCatching {
        context.resources.openRawResource(com.mysecurepass.R.raw.attestation_roots).use {
            java.security.cert.CertificateFactory.getInstance("X.509").generateCertificates(it).filterIsInstance<java.security.cert.X509Certificate>()
        }
    }.getOrDefault(emptyList())

    /** Whether MySecurePass is an enabled Credential Manager provider (Android 14+), or null below 14. */
    fun credentialProviderEnabled(context: Context): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        return runCatching {
            context.getSystemService(android.credentials.CredentialManager::class.java)?.isEnabledCredentialProviderService(
                android.content.ComponentName(context, com.mysecurepass.credentials.MspCredentialProviderService::class.java),
            ) == true
        }.getOrDefault(false)
    }

    /** Opens the system screen where the user picks passkey and password providers. */
    fun openCredentialProviderSettings(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        runCatching { androidx.credentials.CredentialManager.create(context).createSettingsPendingIntent().send() }
            .onFailure { runCatching { context.startActivity(android.content.Intent(Settings.ACTION_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) } }
    }

    /** Days since a security patch level like `2026-11` or `2026-11-05`, or null if unparseable. */
    fun patchAgeDays(patch: String?, now: Long = System.currentTimeMillis()): Long? {
        val p = patch?.trim()?.takeIf { it.length >= 7 } ?: return null
        val full = if (p.length == 7) "$p-01" else p.take(10)
        val date = runCatching { java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply { isLenient = false }.parse(full) }.getOrNull() ?: return null
        return (now - date.time) / 86_400_000L
    }
}

data class SelfTestReport(
    val results: List<CheckResult>,
    val kdfMillis: Long,
    val hardware: HardwareLevel,
    val at: Long,
) {
    val passed: Boolean get() = results.all { it.passed }
}
