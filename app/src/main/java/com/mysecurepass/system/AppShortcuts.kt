package com.mysecurepass.system

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.mysecurepass.MainActivity
import com.mysecurepass.R
import com.mysecurepass.core.totp.Totp
import com.mysecurepass.core.vault.Matching

/** Something the user asked for from outside the app, handled once the vault is unlocked. */
sealed interface PendingAction {
    data object Generate : PendingAction
    data class Search(val query: String = "") : PendingAction
    data object AddLogin : PendingAction

    /** An `otpauth://` setup link (QR code scanned by the camera, link tapped, or shared text). */
    data class AddTotp(val uri: String) : PendingAction
}

/**
 * Launcher shortcuts (long-press the app icon) and inbound intents: `otpauth://` links and text
 * shared from other apps. Published dynamically so they work for the `.debug` package too, which
 * static shortcuts with a hard-coded target package would not.
 */
object AppShortcuts {
    const val ACTION_GENERATE = "com.mysecurepass.action.GENERATE"
    const val ACTION_SEARCH = "com.mysecurepass.action.SEARCH"
    const val ACTION_ADD = "com.mysecurepass.action.ADD_LOGIN"
    const val ACTION_LOCK = "com.mysecurepass.action.LOCK"

    fun publish(context: Context) {
        fun shortcut(id: String, short: Int, long: Int, icon: Int, action: String) =
            ShortcutInfoCompat.Builder(context, id)
                .setShortLabel(context.getString(short))
                .setLongLabel(context.getString(long))
                .setIcon(IconCompat.createWithResource(context, icon))
                .setIntent(Intent(action, null, context, MainActivity::class.java))
                .build()

        val shortcuts = listOf(
            shortcut("search", R.string.shortcut_search, R.string.shortcut_search_long, R.drawable.shortcut_search, ACTION_SEARCH),
            shortcut("generate", R.string.shortcut_generate, R.string.shortcut_generate_long, R.drawable.shortcut_generate, ACTION_GENERATE),
            shortcut("add", R.string.shortcut_add, R.string.shortcut_add_long, R.drawable.shortcut_add, ACTION_ADD),
            shortcut("lock", R.string.shortcut_lock, R.string.shortcut_lock_long, R.drawable.shortcut_lock, ACTION_LOCK),
        )
        runCatching { ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts) }
    }

    /** Reports that the user used a shortcut, so the launcher can rank it (and offer it in suggestions). */
    fun reportUsed(context: Context, action: String?) {
        val id = when (action) {
            ACTION_SEARCH -> "search"; ACTION_GENERATE -> "generate"; ACTION_ADD -> "add"; ACTION_LOCK -> "lock"
            else -> return
        }
        runCatching { ShortcutManagerCompat.reportShortcutUsed(context, id) }
    }

    /** Maps an incoming intent to an action. Returns null for a plain launch. [ACTION_LOCK] is handled by the caller. */
    fun parse(intent: Intent?): PendingAction? {
        intent ?: return null
        return when (intent.action) {
            ACTION_GENERATE -> PendingAction.Generate
            ACTION_SEARCH -> PendingAction.Search()
            ACTION_ADD -> PendingAction.AddLogin
            Intent.ACTION_VIEW -> intent.data?.toString()?.let(::otpauth)
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)?.let(::fromSharedText)
            else -> null
        }
    }

    private fun otpauth(uri: String): PendingAction? =
        uri.trim().takeIf { it.startsWith("otpauth://", ignoreCase = true) && Totp.parse(it) != null }?.let { PendingAction.AddTotp(it) }

    /** Shared text: a 2FA link, or a web link whose site we look up in the vault. */
    internal fun fromSharedText(text: String): PendingAction? {
        val t = text.trim().take(4096)
        otpauth(t)?.let { return it }
        // A browser shares "Page title https://…"; other apps may share a bare domain.
        val url = Regex("""https?://\S+""", RegexOption.IGNORE_CASE).find(t)?.value ?: t.takeIf { !it.contains(' ') }
        val host = url?.let(Matching::normalizeHost) ?: return null
        return PendingAction.Search(host)
    }
}
