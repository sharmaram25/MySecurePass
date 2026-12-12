package com.mysecurepass.credentials

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.credentials.provider.BeginGetCredentialRequest
import androidx.credentials.provider.BeginGetCredentialResponse
import androidx.credentials.provider.BeginGetPasswordOption
import androidx.credentials.provider.BeginGetPublicKeyCredentialOption
import androidx.credentials.provider.CallingAppInfo
import androidx.credentials.provider.PasswordCredentialEntry
import androidx.credentials.provider.PublicKeyCredentialEntry
import com.mysecurepass.AppContainer
import com.mysecurepass.core.passkey.PasskeyAuthenticator
import com.mysecurepass.core.passkey.RequestOptions
import com.mysecurepass.core.vault.EntryType
import com.mysecurepass.core.vault.MatchKind
import com.mysecurepass.core.vault.Matching
import com.mysecurepass.core.vault.Passkey
import com.mysecurepass.core.vault.Requester
import com.mysecurepass.core.vault.VaultEntry
import com.mysecurepass.data.SecurityEvent
import com.mysecurepass.security.AppIdentity
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * The app or browser on whose behalf Credential Manager is asking, as attested by the OS.
 *
 * Browsers are trusted to state a web origin only if they're on the privileged allowlist (Google's
 * list, bundled, plus browsers the user trusted) with a matching signing certificate. Every other
 * caller is a native app whose WebAuthn origin is the hash of its own signing certificate, so it
 * can't impersonate a website to a relying party that checks origins.
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class Caller(
    val packageName: String,
    /** `https://…` origin vouched for by a privileged browser; null for apps. */
    val webOrigin: String?,
    val signerDigests: Set<String>,
    val currentSigner: ByteArray?,
) {
    val isBrowser: Boolean get() = webOrigin != null
    val webHost: String? get() = webOrigin?.let(PasskeyAuthenticator::hostOf)

    /** WebAuthn origin for clientDataJSON. */
    val origin: String? get() = webOrigin ?: currentSigner?.let(PasskeyAuthenticator::androidOrigin)
    val pinDigest: String? get() = currentSigner?.let(AppIdentity::sha256Hex)
    val requester: Requester get() = Requester(packageName, signerDigests, webHost)

    companion object {
        /** Null when a caller claims an origin without being a privileged browser: refuse it outright. */
        fun of(c: AppContainer, info: CallingAppInfo): Caller? {
            val origin = if (info.isOriginPopulated()) {
                runCatching { info.getOrigin(CredentialQueries.allowlist(c)) }.getOrNull()?.trimEnd('/') ?: return null
            } else null
            val digests = AppIdentity.digestsOf(info.signingInfo)
            val current = info.signingInfo.apkContentsSigners?.firstOrNull()?.toByteArray()
            return Caller(info.packageName, origin, digests, current)
        }
    }
}

@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
object CredentialQueries {
    private val requestCodes = AtomicInteger(5000)

    /** Google's privileged-browser list plus browsers the user explicitly trusted (pinned by certificate). */
    fun allowlist(c: AppContainer): String {
        val user = c.settings.trustedBrowsers()
        if (user.isEmpty()) return c.browsers.allowlistJson
        val json = JSONObject(c.browsers.allowlistJson)
        val apps = json.getJSONArray("apps")
        user.forEach { (pkg, digest) ->
            val fp = digest.uppercase().chunked(2).joinToString(":")
            apps.put(
                JSONObject().put("type", "android").put(
                    "info",
                    JSONObject().put("package_name", pkg).put("signatures", JSONArray().put(JSONObject().put("build", "release").put("cert_fingerprint_sha256", fp))),
                ),
            )
        }
        return json.toString()
    }

    fun logins(c: AppContainer): List<VaultEntry> = c.vault.entries().filter { !it.isDeleted && it.type == EntryType.LOGIN }

    /** Logins whose password may be offered to [caller]. Impostors (signature mismatch) are excluded. */
    fun passwordsFor(entries: List<VaultEntry>, caller: Caller): List<VaultEntry> =
        entries.filter { e ->
            e.password.isNotEmpty() && Matching.classify(e, caller.requester).let { it.direct || it == MatchKind.APP_UNPINNED }
        }

    /** The RP ID a request is for: as stated, or the browser origin's host. Null if it can't be determined or is invalid. */
    fun rpIdFor(options: RequestOptions?, caller: Caller, c: AppContainer): String? {
        val rpId = options?.rpId ?: caller.webHost ?: return null
        val origin = caller.webOrigin
        if (origin != null && !PasskeyAuthenticator.rpIdValidForOrigin(rpId, origin)) {
            c.securityLog.recordThrottled(SecurityEvent.PASSKEY_REFUSED)
            return null
        }
        return rpId.lowercase()
    }

    /**
     * Passkeys that may be offered for [requestJson]. For an app, a passkey saved with *another*
     * signing certificate for the same package is never offered; others are offered, and the
     * activity asks for confirmation unless the app is already linked and verified.
     */
    fun passkeysFor(entries: List<VaultEntry>, caller: Caller, requestJson: String, c: AppContainer): List<Pair<VaultEntry, Passkey>> {
        val options = runCatching { PasskeyAuthenticator.parseRequestOptions(requestJson) }.getOrNull() ?: return emptyList()
        val rpId = rpIdFor(options, caller, c) ?: return emptyList()
        return entries
            .filter { caller.isBrowser || Matching.classify(it, caller.requester) != MatchKind.APP_MISMATCH }
            .flatMap { e -> e.passkeys.filter { it.rpId.equals(rpId, ignoreCase = true) && (options.allowCredentialIds.isEmpty() || it.credentialId in options.allowCredentialIds) }.map { e to it } }
    }

    fun pendingIntent(context: Context, intent: Intent): PendingIntent =
        // Mutable: Credential Manager adds the full request to it. Explicit intent, held only by the system.
        PendingIntent.getActivity(context, requestCodes.incrementAndGet(), intent, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** The selectable entries for the system's sign-in sheet (vault must be unlocked). */
    fun response(context: Context, c: AppContainer, request: BeginGetCredentialRequest): BeginGetCredentialResponse {
        val builder = BeginGetCredentialResponse.Builder()
        val caller = request.callingAppInfo?.let { Caller.of(c, it) } ?: return builder.build()
        val entries = logins(c)
        request.beginGetCredentialOptions.forEach { option ->
            when (option) {
                is BeginGetPasswordOption -> passwordsFor(entries, caller).forEach { e ->
                    val pi = pendingIntent(context, CredentialActivity.selectIntent(context, e.id, credentialId = null))
                    builder.addCredentialEntry(
                        PasswordCredentialEntry.Builder(context, e.username.ifEmpty { e.title }, pi, option)
                            .setDisplayName(e.title)
                            .apply { if (e.lastUsedAt > 0) setLastUsedTime(Instant.ofEpochMilli(e.lastUsedAt)) }
                            .build(),
                    )
                }
                is BeginGetPublicKeyCredentialOption -> passkeysFor(entries, caller, option.requestJson, c).forEach { (e, pk) ->
                    val pi = pendingIntent(context, CredentialActivity.selectIntent(context, e.id, pk.credentialId))
                    builder.addCredentialEntry(
                        PublicKeyCredentialEntry.Builder(context, pk.userName.ifEmpty { e.username.ifEmpty { e.title } }, pi, option)
                            .setDisplayName(pk.userDisplayName.ifEmpty { e.title })
                            .apply { (pk.lastUsedAt.takeIf { it > 0 } ?: pk.createdAt).let { setLastUsedTime(Instant.ofEpochMilli(it)) } }
                            .build(),
                    )
                }
            }
        }
        return builder.build()
    }
}
