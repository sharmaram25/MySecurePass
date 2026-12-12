package com.mysecurepass.autofill

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.slice.Slice
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.graphics.drawable.Icon
import android.os.Build
import android.os.CancellationSignal
import android.service.autofill.AutofillService
import android.service.autofill.Dataset
import android.service.autofill.FillCallback
import android.service.autofill.FillRequest
import android.service.autofill.FillResponse
import android.service.autofill.InlinePresentation
import android.service.autofill.SaveCallback
import android.service.autofill.SaveInfo
import android.service.autofill.SaveRequest
import android.view.autofill.AutofillId
import android.view.autofill.AutofillValue
import android.view.inputmethod.InlineSuggestionsRequest
import android.widget.RemoteViews
import androidx.annotation.RequiresApi
import androidx.autofill.inline.UiVersions
import androidx.autofill.inline.v1.InlineSuggestionUi
import com.mysecurepass.MainActivity
import com.mysecurepass.R
import com.mysecurepass.container
import com.mysecurepass.core.vault.EntryType
import com.mysecurepass.core.vault.MatchKind
import com.mysecurepass.core.vault.Matching
import com.mysecurepass.core.vault.VaultEntry
import com.mysecurepass.data.SecurityEvent
import com.mysecurepass.security.AppIdentity
import java.util.concurrent.atomic.AtomicInteger

/**
 * Android Autofill provider.
 *
 * Who is asking is decided by the OS, not by the screen: the requesting package and its signing
 * certificate. A web domain is believed only when a verified browser reports it, so an app can't
 * get your bank password by labelling its own fields "bank.com". Saved apps are pinned to their
 * signing certificate, so an impostor reusing a package name is refused.
 *
 * Credentials are returned directly only for verified matches while the vault is unlocked;
 * everything else goes through [AutofillActivity] (unlock, pick, and confirm the app).
 */
class MspAutofillService : AutofillService() {

    override fun onFillRequest(request: FillRequest, cancellationSignal: CancellationSignal, callback: FillCallback) {
        val structure = request.fillContexts.lastOrNull()?.structure ?: return callback.onSuccess(null)
        val fields = AutofillParser.parse(structure)
        if (fields.isEmpty || fields.packageName == packageName) return callback.onSuccess(null)

        val c = container
        val requester = c.browsers.requester(fields.packageName, fields.webDomain)
        val inline = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) request.inlineSuggestionsRequest else null
        val response = FillResponse.Builder()
        var shown = 0

        if (c.vault.isUnlocked) {
            val logins = c.vault.entries().filter { !it.isDeleted && it.type == EntryType.LOGIN }
            val kinds = logins.associateWith { Matching.classify(it, requester) }
            if (kinds.values.any { it == MatchKind.APP_MISMATCH }) c.securityLog.recordThrottled(SecurityEvent.AUTOFILL_BLOCKED)
            kinds.filterValues { it.direct }.keys
                .sortedByDescending { it.lastUsedAt }
                .take(MAX_DIRECT)
                .forEach { entry ->
                    val sub = entry.username.ifEmpty { getString(R.string.autofill_password_only) }
                    val ip = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) inlinePresentation(this, inline, shown, entry.title, sub, pinned = false) else null
                    datasetFor(this, entry, fields, ip)?.let { response.addDataset(it); shown++ }
                }
        }

        // Always offer an entry point to unlock / search the vault (and to link an app on first use).
        val label = getString(if (c.vault.isUnlocked) R.string.autofill_search else R.string.autofill_unlock)
        val target = requester.verifiedWebDomain ?: AppIdentity.label(this, fields.packageName)
        @Suppress("DEPRECATION") // RemoteViews presentations are required below API 33
        val auth = Dataset.Builder(presentation(this, label, target))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            inlinePresentation(this, inline, shown, label, target, pinned = true)?.let { auth.setInlinePresentation(it) }
        }
        fields.allIds.forEach { @Suppress("DEPRECATION") auth.setValue(it, null) }
        auth.setAuthentication(pendingIntentSender(AutofillActivity.fillIntent(this, fields)))
        response.addDataset(auth.build())

        if (fields.passwordIds.isNotEmpty()) {
            val type = if (fields.usernameIds.isNotEmpty()) SaveInfo.SAVE_DATA_TYPE_USERNAME or SaveInfo.SAVE_DATA_TYPE_PASSWORD else SaveInfo.SAVE_DATA_TYPE_PASSWORD
            val save = SaveInfo.Builder(type, fields.passwordIds.toTypedArray())
            if (fields.usernameIds.isNotEmpty()) save.setOptionalIds(fields.usernameIds.toTypedArray())
            // Single-page and WebView logins often never finish the activity: offer to save once the
            // login fields disappear instead.
            save.setFlags(SaveInfo.FLAG_SAVE_ON_ALL_VIEWS_INVISIBLE)
            response.setSaveInfo(save.build())
        }

        callback.onSuccess(response.build())
    }

    override fun onSaveRequest(request: SaveRequest, callback: SaveCallback) {
        val structure = request.fillContexts.lastOrNull()?.structure ?: return callback.onSuccess()
        val fields = AutofillParser.parse(structure)
        val password = fields.passwordValue
        if (password.isNullOrEmpty() || fields.packageName == packageName) return callback.onSuccess()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            callback.onSuccess(pendingIntentSender(AutofillActivity.saveIntent(this, fields)))
        } else {
            callback.onSuccess()
        }
    }

    /** Mutable because the system adds the assist structure; only the system ever holds it. */
    private fun pendingIntentSender(intent: Intent): IntentSender {
        val flags = PendingIntent.FLAG_CANCEL_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
        return PendingIntent.getActivity(this, requestCodes.incrementAndGet(), intent, flags).intentSender
    }

    companion object {
        private const val MAX_DIRECT = 5
        private val requestCodes = AtomicInteger(1000)

        fun presentation(context: Context, title: String, subtitle: String?): RemoteViews =
            RemoteViews(context.packageName, R.layout.autofill_item).apply {
                setTextViewText(R.id.title, title)
                setTextViewText(R.id.subtitle, subtitle.orEmpty())
            }

        /**
         * A suggestion chip in the keyboard's strip (Android 11+), when the keyboard asks for them.
         * The authentication chip is pinned so it stays visible while the others scroll.
         */
        @RequiresApi(Build.VERSION_CODES.R)
        @SuppressLint("RestrictedApi")
        fun inlinePresentation(context: Context, request: InlineSuggestionsRequest?, index: Int, title: String, subtitle: String?, pinned: Boolean): InlinePresentation? {
            request ?: return null
            if (index >= request.maxSuggestionCount) return null
            val specs = request.inlinePresentationSpecs
            if (specs.isEmpty()) return null
            val spec = specs[minOf(index, specs.lastIndex)]
            if (!UiVersions.getVersions(spec.style).contains(UiVersions.INLINE_UI_VERSION_1)) return null
            val content = InlineSuggestionUi.newContentBuilder(attribution(context))
                .setTitle(title)
                .apply { if (!subtitle.isNullOrEmpty()) setSubtitle(subtitle) }
                .setStartIcon(Icon.createWithResource(context, R.drawable.ic_autofill_chip))
                .setContentDescription(listOfNotNull(title, subtitle).joinToString(", "))
                .build()
            val slice: Slice = content.slice
            return InlinePresentation(slice, spec, pinned)
        }

        /** Shown when the user long-presses a keyboard suggestion: opens the app. */
        private fun attribution(context: Context): PendingIntent =
            PendingIntent.getActivity(
                context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        /** Builds a dataset that fills username and password fields with [entry]. */
        @Suppress("DEPRECATION")
        fun datasetFor(context: Context, entry: VaultEntry, fields: ParsedFields, inline: InlinePresentation? = null): Dataset? {
            val builder = Dataset.Builder(presentation(context, entry.title, entry.username.ifEmpty { context.getString(R.string.autofill_password_only) }))
            if (inline != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) builder.setInlinePresentation(inline)
            var any = false
            fields.usernameIds.forEach { id: AutofillId ->
                if (entry.username.isNotEmpty()) { builder.setValue(id, AutofillValue.forText(entry.username)); any = true }
            }
            fields.passwordIds.forEach { id ->
                if (entry.password.isNotEmpty()) { builder.setValue(id, AutofillValue.forText(entry.password)); any = true }
            }
            return if (any) builder.build() else null
        }
    }
}
