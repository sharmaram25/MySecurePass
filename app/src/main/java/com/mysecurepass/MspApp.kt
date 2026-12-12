package com.mysecurepass

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.mysecurepass.core.generator.Generator
import com.mysecurepass.core.vault.VaultCrypto
import com.mysecurepass.data.SettingsRepository
import com.mysecurepass.data.StrengthAnalyzer
import com.mysecurepass.data.VaultRepository
import com.mysecurepass.data.VaultState
import com.mysecurepass.security.Argon2Kdf
import com.mysecurepass.security.KeystoreManager
import com.mysecurepass.security.SecureClipboard
import com.mysecurepass.security.TrustedBrowsers
import com.mysecurepass.system.AppShortcuts
import com.mysecurepass.system.PendingAction
import com.mysecurepass.tile.LockTileService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch

/** Manual dependency container: no reflection-based DI, faster cold start on low-end devices. */
class AppContainer(context: Context) {
    val settings = SettingsRepository(context)
    val securityLog = com.mysecurepass.data.SecurityLog(context)
    val keystore = KeystoreManager()
    val kdf = Argon2Kdf()
    val vault = VaultRepository(context, VaultCrypto(kdf), keystore, settings, securityLog)
    val browsers = TrustedBrowsers(context, settings)

    /** Result of the most recent on-device self-test (memory only). */
    val lastSelfTest = MutableStateFlow<com.mysecurepass.security.SelfTestReport?>(null)

    /** Keystore hardware level, probed once in the background. */
    val hardwareLevel = MutableStateFlow<com.mysecurepass.security.HardwareLevel?>(null)

    /** Hardware key attestation of this device (verified boot, bootloader lock), probed on demand. */
    val attestation = MutableStateFlow<com.mysecurepass.security.DeviceAttestation?>(null)

    val generator = Generator()
    val clipboard = SecureClipboard(context)
    val analyzer = StrengthAnalyzer()
    val history = SessionHistory()

    /** True while this app's windows are visible in a screen recording (Android 15+). Secrets are masked. */
    val screenRecording = MutableStateFlow(false)

    /** A launcher shortcut, deep link or share waiting to be handled once the vault is unlocked. */
    val pendingAction = MutableStateFlow<PendingAction?>(null)

    /** Search text for the vault list, set by the "Search" shortcut or a shared link (consumed once). */
    val vaultQuery = MutableStateFlow<String?>(null)

    /** In-memory hand-off of a generated password to the "new entry" screen (never put in nav args, which can be persisted). */
    @Volatile var draftPassword: String? = null

    /** In-memory hand-off of a 2FA setup key (from an otpauth:// link) to the "new entry" screen. */
    @Volatile var draftTotp: String? = null

    /** Outlives screens so a save started on one screen completes even if the user navigates away. */
    val appScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)

    /** zxcvbn scores keyed by "entryId:passwordChangedAt" (no secrets as keys). Cleared on lock. */
    val healthScores = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** Set after vault creation; the vault tab offers biometric enrolment. */
    val offerBiometric = MutableStateFlow(false)

    /** Locks the vault and drops everything derived from it: key, clipboard, history, drafts. */
    fun lockAll() {
        val wasUnlocked = vault.isUnlocked
        vault.lock()
        // Don't leave a copied secret behind once the vault is locked (unless the user chose "Never").
        if (wasUnlocked && settings.settings.value.clipboardClearSeconds > 0) clipboard.clearIfOurs()
        history.clear()
        healthScores.clear()
        draftPassword = null
        draftTotp = null
    }
}

/** Generated values for the current session. Memory only: never written to disk, gone when the process dies. */
class SessionHistory {
    data class Item(val value: String, val bits: Double, val at: Long)

    private val _items = MutableStateFlow<List<Item>>(emptyList())
    val items: kotlinx.coroutines.flow.StateFlow<List<Item>> = _items

    fun add(value: String, bits: Double) {
        _items.value = (listOf(Item(value, bits, System.currentTimeMillis())) + _items.value).take(MAX)
    }

    fun clear() { _items.value = emptyList() }

    private companion object { const val MAX = 25 }
}

class MspApp : Application() {
    lateinit var container: AppContainer
        private set

    private val handler = Handler(Looper.getMainLooper())
    private val lockTask = Runnable { container.lockAll() }

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.appScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            container.hardwareLevel.value = container.keystore.hardwareLevel()
        }
        AppShortcuts.publish(this)

        // Keep the Quick Settings lock tile in step with the vault, wherever the change came from.
        container.appScope.launch {
            container.vault.state.distinctUntilChangedBy { it::class }.collect { state ->
                if (state !is VaultState.Loading) LockTileService.refresh(this@MspApp)
            }
        }

        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                handler.removeCallbacks(lockTask)
            }

            override fun onStop(owner: LifecycleOwner) {
                val timeout = container.settings.settings.value.autoLockSeconds
                if (timeout == 0) container.lockAll() else if (timeout > 0) handler.postDelayed(lockTask, timeout * 1000L)
            }
        })

        androidx.core.content.ContextCompat.registerReceiver(this, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (container.settings.settings.value.lockOnScreenOff) container.lockAll()
            }
        }, IntentFilter(Intent.ACTION_SCREEN_OFF), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // The system is about to reclaim memory while we're in the background: lock proactively.
        @Suppress("DEPRECATION")
        if (level >= TRIM_MEMORY_MODERATE) container.lockAll()
    }
}

val Context.container: AppContainer get() = (applicationContext as MspApp).container
