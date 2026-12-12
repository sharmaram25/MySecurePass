package com.mysecurepass.credentials

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.credentials.CreatePasswordRequest
import androidx.credentials.CreatePasswordResponse
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.GetCredentialResponse
import androidx.credentials.GetPasswordOption
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PasswordCredential
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.CreateCredentialUnknownException
import androidx.credentials.exceptions.GetCredentialUnknownException
import androidx.credentials.exceptions.domerrors.InvalidStateError
import androidx.credentials.exceptions.domerrors.NotSupportedError
import androidx.credentials.exceptions.domerrors.SecurityError
import androidx.credentials.exceptions.publickeycredential.CreatePublicKeyCredentialDomException
import androidx.credentials.provider.PendingIntentHandler
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.mysecurepass.container
import com.mysecurepass.core.passkey.CreationOptions
import com.mysecurepass.core.passkey.PasskeyAuthenticator
import com.mysecurepass.core.passkey.WebAuthnException
import com.mysecurepass.core.vault.MatchKind
import com.mysecurepass.core.vault.Matching
import com.mysecurepass.core.vault.Passkey
import com.mysecurepass.core.vault.VaultEntry
import com.mysecurepass.data.SecurityEvent
import com.mysecurepass.data.ThemeMode
import com.mysecurepass.data.VaultState
import com.mysecurepass.security.AppIdentity
import com.mysecurepass.security.ScreenGuard
import com.mysecurepass.ui.components.ContentWidth
import com.mysecurepass.ui.components.PillButton
import com.mysecurepass.ui.theme.Msp
import com.mysecurepass.ui.theme.MspTheme
import com.mysecurepass.ui.vault.SetupScreen
import com.mysecurepass.ui.vault.UnlockScreen
import com.mysecurepass.ui.verifyUser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Where Credential Manager requests are completed, after the user picks MySecurePass in the
 * system sheet: unlock if needed, confirm, verify the user, then sign or release the secret.
 *
 * Everything is re-validated from the request the system hands over here; nothing decided during
 * the earlier listing phase is trusted.
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class CredentialActivity : FragmentActivity() {

    private sealed interface Ui {
        data object Working : Ui
        class Confirm(
            val icon: ImageVector,
            val title: String,
            val body: String,
            val warning: String?,
            val action: String,
            val run: () -> Unit,
        ) : Ui
    }

    private var ui by mutableStateOf<Ui>(Ui.Working)
    private var startedUnlocked = false
    private var started = false

    /** The master password or biometric was just entered in this flow: that is the user verification. */
    private val unlockedHere: Boolean get() = !startedUnlocked

    private val c get() = container
    private val authenticator by lazy { PasskeyAuthenticator() }

    override fun onCreate(savedInstanceState: Bundle?) {
        ScreenGuard.install(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        startedUnlocked = c.vault.isUnlocked
        val mode = intent.getStringExtra(EXTRA_MODE)

        setContent {
            val settings by c.settings.settings.collectAsStateWithLifecycle()
            val dark = when (settings.theme) { ThemeMode.SYSTEM -> isSystemInDarkTheme(); ThemeMode.LIGHT -> false; ThemeMode.DARK -> true }
            MspTheme(darkTheme = dark, dynamicColor = settings.dynamicColor) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground) {
                    Box(Modifier.safeDrawingPadding()) {
                        val state by c.vault.state.collectAsStateWithLifecycle()
                        when (state) {
                            is VaultState.Unlocked -> {
                                LaunchedEffect(Unit) { if (!started) { started = true; start(mode) } }
                                Content()
                            }
                            VaultState.Empty -> if (mode == MODE_CREATE) SetupScreen() else LaunchedEffect(Unit) { cancel() }
                            else -> UnlockScreen(subtitle = if (mode == MODE_CREATE) "Unlock to save to your vault" else "Unlock to sign in")
                        }
                    }
                }
            }
        }
    }

    private fun start(mode: String?) = when (mode) {
        MODE_UNLOCK -> completeUnlock()
        MODE_GET -> startGet()
        MODE_CREATE -> startCreate()
        else -> cancel()
    }

    // ---- Unlock (authentication action while the vault was locked) ----------------------------

    private fun completeUnlock() {
        val request = PendingIntentHandler.retrieveBeginGetCredentialRequest(intent) ?: return cancel()
        val result = Intent()
        PendingIntentHandler.setBeginGetCredentialResponse(result, CredentialQueries.response(this, c, request))
        setResult(Activity.RESULT_OK, result)
        finish()
    }

    // ---- Sign in --------------------------------------------------------------------------------

    private fun startGet() {
        val request = PendingIntentHandler.retrieveProviderGetCredentialRequest(intent) ?: return failGet("Missing request")
        val caller = Caller.of(c, request.callingAppInfo) ?: return failGet("This app isn't allowed to sign in to websites")
        val entry = CredentialQueries.logins(c).firstOrNull { it.id == intent.getStringExtra(EXTRA_ENTRY) } ?: return failGet("That item is no longer in your vault")
        val credentialId = intent.getStringExtra(EXTRA_CREDENTIAL)

        if (credentialId == null) {
            if (request.credentialOptions.none { it is GetPasswordOption }) return failGet("No password was requested")
            if (CredentialQueries.passwordsFor(listOf(entry), caller).isEmpty()) return failGet("That login isn't saved for this app")
            return releasePassword(entry, caller)
        }

        val option = request.credentialOptions.filterIsInstance<GetPublicKeyCredentialOption>().firstOrNull() ?: return failGet("No passkey was requested")
        val passkey = CredentialQueries.passkeysFor(listOf(entry), caller, option.requestJson, c)
            .firstOrNull { it.second.credentialId == credentialId }?.second ?: return failGet("That passkey can't be used here")
        val sign = { verifyThen("Sign in to ${passkey.rpId}") { signIn(entry, passkey, option, caller) } }

        // A verified browser or an already-linked app goes straight to user verification.
        val trustedCaller = caller.isBrowser || Matching.classify(entry, caller.requester) == MatchKind.APP_VERIFIED
        if (trustedCaller) return sign()
        val app = AppIdentity.label(this, caller.packageName)
        ui = Ui.Confirm(
            Icons.Outlined.Key,
            "Use your passkey for ${passkey.rpId}?",
            "Sign in as ${passkey.userName.ifEmpty { entry.username }}" + if (caller.isBrowser) " in $app." else " in the $app app.",
            warning = "MySecurePass works offline, so it can't confirm that $app belongs to ${passkey.rpId}. " +
                    "Continue only if you trust this app. Your choice will be remembered.",
            action = "Use passkey", run = sign,
        )
    }

    private fun releasePassword(entry: VaultEntry, caller: Caller) {
        val now = System.currentTimeMillis()
        val updated = (if (!caller.isBrowser && Matching.classify(entry, caller.requester) != MatchKind.APP_VERIFIED) {
            c.securityLog.record(SecurityEvent.APP_LINKED)
            entry.linkedToApp(caller.packageName, caller.pinDigest, now)
        } else entry).copy(lastUsedAt = now)
        persistThen(updated) {
            val result = Intent()
            PendingIntentHandler.setGetCredentialResponse(result, GetCredentialResponse(PasswordCredential(entry.username.ifEmpty { entry.title }, entry.password)))
            setResult(Activity.RESULT_OK, result)
            finish()
        }
    }

    private fun signIn(entry: VaultEntry, passkey: Passkey, option: GetPublicKeyCredentialOption, caller: Caller) {
        val origin = caller.origin ?: return failGet("Couldn't identify the requesting app")
        ui = Ui.Working
        lifecycleScope.launch {
            val json = runCatching {
                withContext(Dispatchers.Default) {
                    val options = PasskeyAuthenticator.parseRequestOptions(option.requestJson)
                    authenticator.assert(
                        passkey, options, origin,
                        androidPackageName = caller.packageName.takeUnless { caller.isBrowser },
                        clientDataHash = option.clientDataHash,
                        userVerified = true,
                        backedUp = c.settings.settings.value.lastBackupAt > passkey.createdAt,
                    )
                }
            }.getOrElse { return@launch failGet("Couldn't sign with this passkey") }

            val now = System.currentTimeMillis()
            var updated = entry.copy(
                lastUsedAt = now,
                passkeys = entry.passkeys.map { if (it.credentialId == passkey.credentialId) it.copy(lastUsedAt = now) else it },
            )
            if (!caller.isBrowser && Matching.classify(entry, caller.requester) != MatchKind.APP_VERIFIED) {
                updated = updated.linkedToApp(caller.packageName, caller.pinDigest, now)
                c.securityLog.record(SecurityEvent.APP_LINKED)
            }
            c.securityLog.record(SecurityEvent.PASSKEY_USED)
            persistThen(updated) {
                val result = Intent()
                PendingIntentHandler.setGetCredentialResponse(result, GetCredentialResponse(PublicKeyCredential(json)))
                setResult(Activity.RESULT_OK, result)
                finish()
            }
        }
    }

    // ---- Create ---------------------------------------------------------------------------------

    private fun startCreate() {
        val request = PendingIntentHandler.retrieveProviderCreateCredentialRequest(intent) ?: return failCreate(CreateCredentialUnknownException("Missing request"))
        val caller = Caller.of(c, request.callingAppInfo)
            ?: return failCreate(CreatePublicKeyCredentialDomException(SecurityError(), "Caller isn't a verified browser"))
        val app = AppIdentity.label(this, caller.packageName)
        when (val r = request.callingRequest) {
            is CreatePublicKeyCredentialRequest -> {
                val options = try {
                    PasskeyAuthenticator.parseCreationOptions(r.requestJson)
                } catch (e: WebAuthnException) {
                    return failCreate(CreatePublicKeyCredentialDomException(if (e.kind == WebAuthnException.Kind.NOT_SUPPORTED) NotSupportedError() else SecurityError(), e.message))
                }
                val rpId = (options.rpId ?: caller.webHost)?.lowercase()
                if (rpId == null || (caller.webOrigin != null && !PasskeyAuthenticator.rpIdValidForOrigin(rpId, caller.webOrigin))) {
                    c.securityLog.record(SecurityEvent.PASSKEY_REFUSED)
                    return failCreate(CreatePublicKeyCredentialDomException(SecurityError(), "The site doesn't match the browser's page"))
                }
                val existing = CredentialQueries.logins(c).flatMap { it.passkeys }.filter { it.rpId == rpId }.map { it.credentialId }.toSet()
                if (options.excludeCredentialIds.any { it in existing }) {
                    return failCreate(CreatePublicKeyCredentialDomException(InvalidStateError(), "A passkey for this account is already saved"))
                }
                ui = Ui.Confirm(
                    Icons.Outlined.Key,
                    "Create a passkey for ${options.rpName.ifBlank { rpId }}?",
                    "Account: ${options.userName.ifEmpty { options.userDisplayName }}\nSite: $rpId\n\nThe passkey is stored encrypted in your vault and included in your encrypted backups.",
                    warning = if (caller.isBrowser) null else
                        "Requested by the $app app. MySecurePass can't confirm offline that it belongs to $rpId, so the passkey will only be offered to this app and to browsers on $rpId.",
                    action = "Create passkey",
                    run = { verifyThen("Create a passkey for $rpId") { createPasskey(options, rpId, r, caller) } },
                )
            }
            is CreatePasswordRequest -> {
                val target = caller.webHost ?: app
                ui = Ui.Confirm(
                    Icons.Outlined.Key, "Save password for $target?", "Account: ${r.id}", warning = null,
                    action = "Save to vault", run = { savePassword(r, caller, target) },
                )
            }
            else -> failCreate(CreateCredentialUnknownException("Unsupported credential type"))
        }
    }

    private fun createPasskey(options: CreationOptions, rpId: String, r: CreatePublicKeyCredentialRequest, caller: Caller) {
        val origin = caller.origin ?: return failCreate(CreatePublicKeyCredentialDomException(SecurityError(), "Unknown caller"))
        ui = Ui.Working
        lifecycleScope.launch {
            val now = System.currentTimeMillis()
            val reg = withContext(Dispatchers.Default) {
                authenticator.register(options, rpId, origin, caller.packageName.takeUnless { caller.isBrowser }, r.clientDataHash, userVerified = true, now = now)
            }
            val logins = CredentialQueries.logins(c)
            val pk = reg.passkey
            // Same account re-registering replaces its old passkey (CTAP2 behaviour for discoverable credentials).
            val sameAccount = logins.firstOrNull { e -> e.passkeys.any { it.rpId == rpId && it.userHandle == pk.userHandle } }
            var entry = when {
                sameAccount != null -> sameAccount.copy(passkeys = sameAccount.passkeys.filterNot { it.rpId == rpId && it.userHandle == pk.userHandle } + pk, updatedAt = now)
                else -> logins.firstOrNull { Matching.domainMatches(it, rpId) && it.username.equals(options.userName, ignoreCase = true) }
                    ?.let { it.copy(passkeys = it.passkeys + pk, updatedAt = now) }
                    ?: VaultEntry(
                        id = c.vault.newId(), title = options.rpName.ifBlank { rpId }, username = options.userName,
                        urls = listOf(rpId), createdAt = now, updatedAt = now, passwordChangedAt = now, passkeys = listOf(pk),
                    )
            }
            if (!caller.isBrowser) entry = entry.linkedToApp(caller.packageName, caller.pinDigest, now)
            c.securityLog.record(SecurityEvent.PASSKEY_CREATED)
            persistThen(entry) {
                val result = Intent()
                PendingIntentHandler.setCreateCredentialResponse(result, CreatePublicKeyCredentialResponse(reg.responseJson))
                setResult(Activity.RESULT_OK, result)
                finish()
            }
        }
    }

    private fun savePassword(r: CreatePasswordRequest, caller: Caller, title: String) {
        val now = System.currentTimeMillis()
        val logins = CredentialQueries.logins(c)
        val existing = logins.firstOrNull { e ->
            val k = Matching.classify(e, caller.requester)
            (k.direct || k == MatchKind.APP_UNPINNED) && e.username == r.id
        }
        var entry = existing?.withPassword(r.password, now) ?: VaultEntry(
            id = c.vault.newId(), title = title, username = r.id, password = r.password,
            urls = listOfNotNull(caller.webHost), createdAt = now, updatedAt = now, passwordChangedAt = now,
        )
        if (!caller.isBrowser) entry = entry.linkedToApp(caller.packageName, caller.pinDigest, now)
        persistThen(entry) {
            val result = Intent()
            PendingIntentHandler.setCreateCredentialResponse(result, CreatePasswordResponse())
            setResult(Activity.RESULT_OK, result)
            finish()
        }
    }

    // ---- Helpers --------------------------------------------------------------------------------

    /**
     * WebAuthn user verification. Unlocking in this flow already verified the user; otherwise ask
     * for a strong biometric or the screen lock. Passkeys need a screen lock, as on every platform.
     */
    private fun verifyThen(reason: String, block: () -> Unit) {
        if (unlockedHere) return block()
        verifyUser("Confirm it's you", reason) { ok, error ->
            when {
                ok -> block()
                error != null -> if (intent.getStringExtra(EXTRA_MODE) == MODE_CREATE) {
                    failCreate(CreatePublicKeyCredentialDomException(NotSupportedError(), error))
                } else failGet(error)
                else -> cancel()
            }
        }
    }

    /** Saves first, then responds, so a relying party never holds a passkey the vault doesn't. */
    private fun persistThen(entry: VaultEntry, respond: () -> Unit) {
        ui = Ui.Working
        lifecycleScope.launch {
            val saved = withContext(NonCancellable) { runCatching { c.vault.upsert(entry) }.isSuccess }
            if (saved) respond()
            else if (intent.getStringExtra(EXTRA_MODE) == MODE_CREATE) failCreate(CreateCredentialUnknownException("Couldn't save to the vault"))
            else failGet("Couldn't update the vault")
        }
    }

    private fun failGet(message: String) {
        val result = Intent()
        PendingIntentHandler.setGetCredentialException(result, GetCredentialUnknownException(message))
        setResult(Activity.RESULT_OK, result)
        finish()
    }

    private fun failCreate(e: CreateCredentialException) {
        val result = Intent()
        PendingIntentHandler.setCreateCredentialException(result, e)
        setResult(Activity.RESULT_OK, result)
        finish()
    }

    private fun cancel() {
        setResult(Activity.RESULT_CANCELED)
        finish()
    }

    @Composable
    private fun Content() {
        when (val u = ui) {
            Ui.Working -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            is Ui.Confirm -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center) {
                ContentWidth(Modifier.padding(24.dp)) {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(
                            Modifier.size(76.dp).clip(RoundedCornerShape(26.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh),
                            contentAlignment = Alignment.Center,
                        ) { Icon(u.icon, null, Modifier.size(34.dp), tint = MaterialTheme.colorScheme.primary) }
                        Spacer(Modifier.height(24.dp))
                        Text(u.title, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                        Spacer(Modifier.height(10.dp))
                        Text(u.body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                    }
                    u.warning?.let { w ->
                        Spacer(Modifier.height(20.dp))
                        Row(
                            Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).background(Msp.extra.fair.copy(alpha = 0.12f)).padding(14.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Icon(Icons.Outlined.Info, null, tint = Msp.extra.fair, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(12.dp))
                            Text(w, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Spacer(Modifier.height(28.dp))
                    PillButton(u.action, u.run, Modifier.fillMaxWidth(), icon = u.icon)
                    Spacer(Modifier.height(10.dp))
                    PillButton("Cancel", ::cancel, Modifier.fillMaxWidth(), filled = false)
                }
            }
        }
    }

    companion object {
        private const val EXTRA_MODE = "mode"
        private const val EXTRA_ENTRY = "entry"
        private const val EXTRA_CREDENTIAL = "credential"
        private const val MODE_UNLOCK = "unlock"
        private const val MODE_GET = "get"
        private const val MODE_CREATE = "create"

        fun unlockIntent(context: Context) = Intent(context, CredentialActivity::class.java).putExtra(EXTRA_MODE, MODE_UNLOCK)
        fun createIntent(context: Context) = Intent(context, CredentialActivity::class.java).putExtra(EXTRA_MODE, MODE_CREATE)

        /** Data URI makes each entry's PendingIntent distinct even with identical extras keys. */
        fun selectIntent(context: Context, entryId: String, credentialId: String?) =
            Intent(context, CredentialActivity::class.java)
                .putExtra(EXTRA_MODE, MODE_GET)
                .putExtra(EXTRA_ENTRY, entryId)
                .putExtra(EXTRA_CREDENTIAL, credentialId)
                .setData(android.net.Uri.parse("mysecurepass://credential/$entryId/${credentialId ?: "password"}"))
    }
}
