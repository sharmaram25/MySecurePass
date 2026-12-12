package com.mysecurepass.credentials

import android.os.Build
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import androidx.annotation.RequiresApi
import androidx.credentials.exceptions.ClearCredentialException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.CreateCredentialUnknownException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.provider.AuthenticationAction
import androidx.credentials.provider.BeginCreateCredentialRequest
import androidx.credentials.provider.BeginCreateCredentialResponse
import androidx.credentials.provider.BeginCreatePasswordCredentialRequest
import androidx.credentials.provider.BeginCreatePublicKeyCredentialRequest
import androidx.credentials.provider.BeginGetCredentialRequest
import androidx.credentials.provider.BeginGetCredentialResponse
import androidx.credentials.provider.CreateEntry
import androidx.credentials.provider.CredentialProviderService
import androidx.credentials.provider.ProviderClearCredentialStateRequest
import com.mysecurepass.R
import com.mysecurepass.container
import com.mysecurepass.data.VaultState

/**
 * Android 14+ Credential Manager provider: MySecurePass passkeys and passwords appear in the
 * system's unified sign-in sheet, in apps and in browsers, alongside (or instead of) Google's.
 *
 * The "begin" calls must answer quickly and without UI, so they only list what's available. Any
 * secret is released later, in [CredentialActivity], after the user picks an entry and verifies.
 * While the vault is locked, only an "Unlock" action is returned: nothing about its contents leaks.
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class MspCredentialProviderService : CredentialProviderService() {

    override fun onBeginGetCredentialRequest(
        request: BeginGetCredentialRequest,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<BeginGetCredentialResponse, GetCredentialException>,
    ) {
        val c = container
        val response = when (c.vault.state.value) {
            is VaultState.Unlocked -> CredentialQueries.response(this, c, request)
            VaultState.Locked -> BeginGetCredentialResponse.Builder()
                .addAuthenticationAction(
                    AuthenticationAction(getString(R.string.cm_unlock_action), CredentialQueries.pendingIntent(this, CredentialActivity.unlockIntent(this))),
                )
                .build()
            else -> BeginGetCredentialResponse() // no vault on this phone
        }
        callback.onResult(response)
    }

    override fun onBeginCreateCredentialRequest(
        request: BeginCreateCredentialRequest,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<BeginCreateCredentialResponse, CreateCredentialException>,
    ) {
        val description = when (request) {
            is BeginCreatePublicKeyCredentialRequest -> getString(R.string.cm_create_passkey_description)
            is BeginCreatePasswordCredentialRequest -> getString(R.string.cm_create_password_description)
            else -> return callback.onError(CreateCredentialUnknownException("Unsupported credential type"))
        }
        val c = container
        val entry = CreateEntry.Builder(getString(R.string.app_name), CredentialQueries.pendingIntent(this, CredentialActivity.createIntent(this)))
            .setDescription(description)
            .apply {
                // Counts only while unlocked: a locked vault reveals nothing, not even its size.
                if (c.vault.isUnlocked) {
                    val logins = CredentialQueries.logins(c)
                    setPasswordCredentialCount(logins.count { it.password.isNotEmpty() })
                    setPublicKeyCredentialCount(logins.sumOf { it.passkeys.size })
                }
            }
            .build()
        callback.onResult(BeginCreateCredentialResponse.Builder().addCreateEntry(entry).build())
    }

    override fun onClearCredentialStateRequest(
        request: ProviderClearCredentialStateRequest,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<Void?, ClearCredentialException>,
    ) {
        // No session state is kept per app, so there is nothing to clear.
        callback.onResult(null)
    }
}
