package com.mysecurepass

import android.content.Intent
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mysecurepass.data.ThemeMode
import com.mysecurepass.data.VaultState
import com.mysecurepass.security.ScreenGuard
import com.mysecurepass.system.AppShortcuts
import com.mysecurepass.ui.AppRoot
import com.mysecurepass.ui.theme.MspTheme

/** FragmentActivity (not ComponentActivity) because BiometricPrompt requires it. */
class MainActivity : FragmentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        // System splash until the first frame; held while the vault state is being determined.
        installSplashScreen().setKeepOnScreenCondition { container.vault.state.value is VaultState.Loading }
        // Secure by default before the first frame is drawn; settings may relax it below.
        ScreenGuard.install(this)
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handleIntent(intent)

        setContent {
            val settings by container.settings.settings.collectAsStateWithLifecycle()
            val dark = when (settings.theme) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            LaunchedEffect(dark) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark },
                    navigationBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark },
                )
            }
            LaunchedEffect(settings.blockScreenshots) { ScreenGuard.setSecure(this@MainActivity, settings.blockScreenshots) }

            MspTheme(darkTheme = dark, dynamicColor = settings.dynamicColor) {
                // Root surface: guarantees every screen inherits the theme's background AND text colour.
                // (Without it, text outside a Scaffold falls back to black, which is invisible in dark mode.)
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground) {
                    AppRoot()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** Launcher shortcuts, otpauth:// links and shared text. Acted on only after the vault is unlocked. */
    private fun handleIntent(intent: Intent?) {
        AppShortcuts.reportUsed(this, intent?.action)
        if (intent?.action == AppShortcuts.ACTION_LOCK) {
            container.lockAll()
            return
        }
        AppShortcuts.parse(intent)?.let { container.pendingAction.value = it }
    }
}
