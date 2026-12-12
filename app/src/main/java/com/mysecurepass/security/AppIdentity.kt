package com.mysecurepass.security

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.SigningInfo
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import com.mysecurepass.R
import com.mysecurepass.core.vault.Matching
import com.mysecurepass.core.vault.Requester
import com.mysecurepass.data.SettingsRepository
import org.json.JSONObject
import java.security.MessageDigest

/** Who an Android app really is: its package name plus the certificates it is signed with. */
object AppIdentity {

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /**
     * Lowercase hex SHA-256 of every certificate the package is signed with, including its
     * rotation history, so a pin survives a legitimate key rotation. Empty if the package can't be
     * inspected (not installed, or not visible to this app).
     */
    fun signerDigests(context: Context, pkg: String): Set<String> = runCatching {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            digestsOf(pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo)
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures.orEmpty().map { sha256Hex(it.toByteArray()) }.toSet()
        }
    }.getOrDefault(emptySet())

    @RequiresApi(Build.VERSION_CODES.P)
    fun digestsOf(info: SigningInfo?): Set<String> {
        info ?: return emptySet()
        val certs = if (info.hasMultipleSigners()) info.apkContentsSigners else info.signingCertificateHistory
        return certs.orEmpty().map { sha256Hex(it.toByteArray()) }.toSet()
    }

    /** The certificate the APK is signed with now: what gets pinned, and what WebAuthn origins hash. */
    fun currentSigner(context: Context, pkg: String): ByteArray? = runCatching {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures?.firstOrNull()?.toByteArray()
        }
    }.getOrNull()

    fun label(context: Context, pkg: String): String = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    /** True if the package can open web pages, i.e. it's a browser (it shows other sites' content). */
    fun isBrowser(context: Context, pkg: String): Boolean = runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).addCategory(Intent.CATEGORY_BROWSABLE)
        @Suppress("DEPRECATION")
        context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL).any { it.activityInfo.packageName == pkg }
    }.getOrDefault(false)
}

/**
 * Browsers whose reported web domain can be believed. Any app can claim that its text fields belong
 * to `bank.com`; only a verified browser actually knows which site it is showing.
 *
 * Verified means: listed in Google's privileged-apps list for passkeys (bundled; release signing
 * keys only) with a matching signing certificate, or explicitly trusted by the user, who pins the
 * browser's certificate at that moment.
 */
class TrustedBrowsers(private val context: Context, private val settings: SettingsRepository) {

    /** The bundled allowlist, in the JSON format `CallingAppInfo.getOrigin()` expects. */
    val allowlistJson: String by lazy {
        context.resources.openRawResource(R.raw.privileged_browsers).bufferedReader().use { it.readText() }
    }

    /** package -> allowed lowercase hex SHA-256 certificate digests. */
    private val bundled: Map<String, Set<String>> by lazy {
        runCatching {
            val apps = JSONObject(allowlistJson).getJSONArray("apps")
            (0 until apps.length()).associate { i ->
                val info = apps.getJSONObject(i).getJSONObject("info")
                val sigs = info.getJSONArray("signatures")
                info.getString("package_name") to (0 until sigs.length()).map { j ->
                    sigs.getJSONObject(j).getString("cert_fingerprint_sha256").replace(":", "").lowercase()
                }.toSet()
            }
        }.getOrDefault(emptyMap())
    }

    fun isTrusted(pkg: String, digests: Set<String>): Boolean {
        if (digests.isEmpty()) return false
        if (bundled[pkg]?.any { it in digests } == true) return true
        return settings.trustedBrowsers().any { (p, d) -> p == pkg && d in digests }
    }

    fun isBundled(pkg: String): Boolean = pkg in bundled

    /** Builds the requester for an autofill request: the domain counts only from a verified browser. */
    fun requester(pkg: String, claimedWebDomain: String?): Requester {
        val digests = AppIdentity.signerDigests(context, pkg)
        val domain = claimedWebDomain?.takeIf { isTrusted(pkg, digests) }?.let(Matching::normalizeHost)
        return Requester(pkg, digests, domain)
    }
}
