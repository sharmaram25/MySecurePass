package com.mysecurepass.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.ui.graphics.graphicsLayer
import com.mysecurepass.data.VaultState
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.mysecurepass.container
import com.mysecurepass.system.PendingAction
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxHeight
import com.mysecurepass.core.vault.EntryType
import com.mysecurepass.ui.checker.CheckerScreen
import com.mysecurepass.ui.components.LocalActionMessenger
import com.mysecurepass.ui.components.LocalHapticsEnabled
import com.mysecurepass.ui.components.LocalMessenger
import com.mysecurepass.ui.components.rememberHaptic
import com.mysecurepass.ui.generator.GeneratorScreen
import com.mysecurepass.ui.security.AccessLogScreen
import com.mysecurepass.ui.security.HowItWorksScreen
import com.mysecurepass.ui.security.SecurityCenterScreen
import com.mysecurepass.ui.security.SelfTestScreen
import com.mysecurepass.ui.settings.SettingsScreen
import com.mysecurepass.ui.theme.Msp
import com.mysecurepass.ui.vault.EntryDetailScreen
import com.mysecurepass.ui.vault.EntryEditScreen
import com.mysecurepass.ui.vault.HealthScreen
import com.mysecurepass.ui.vault.TrashScreen
import com.mysecurepass.ui.vault.VaultTab
import kotlinx.coroutines.launch

object Routes {
    const val VAULT = "vault"
    const val GENERATE = "generate"
    const val SECURITY = "security"
    const val SETTINGS = "settings"
    const val ENTRY = "entry/{id}"
    const val EDIT = "edit/{id}?type={type}"
    const val HEALTH = "health"
    const val TRASH = "trash"
    const val CHECK = "check"
    const val SELF_TEST = "selftest"
    const val LOG = "log"
    const val HOW = "how"
    const val NEW = "new"
    fun entry(id: String) = "entry/$id"
    fun edit(id: String) = "edit/$id"
    fun new(type: EntryType) = "edit/$NEW?type=${type.name}"
}

private data class Tab(val route: String, val label: String, val icon: ImageVector)

private val tabs = listOf(
    Tab(Routes.GENERATE, "Generate", Icons.Outlined.Key),
    Tab(Routes.VAULT, "Vault", Icons.Outlined.Lock),
    Tab(Routes.SECURITY, "Security", Icons.Outlined.Shield),
    Tab(Routes.SETTINGS, "Settings", Icons.Outlined.Settings),
)

@Composable
fun AppRoot() {
    val c = LocalContext.current.container
    val settings by c.settings.settings.collectAsStateWithLifecycle()

    val vaultState by c.vault.state.collectAsStateWithLifecycle()

    if (!settings.onboarded) {
        OnboardingScreen(onDone = { c.settings.update { it.copy(onboarded = true) } })
        return
    }

    // App lock: while a vault exists and is locked, NOTHING else is composed, so no content can show
    // behind the biometric prompt or during a transition. The swap is instant (no cross-fade).
    when (vaultState) {
        VaultState.Loading -> return
        VaultState.Locked -> {
            CompositionLocalProvider(LocalHapticsEnabled provides settings.haptics) { AppLockScreen() }
            return
        }
        else -> Unit
    }
    MainUi(settings.haptics)
}

/** Full-screen lock shown at launch and whenever the vault auto-locks. */
@Composable
private fun AppLockScreen() {
    androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).systemBarsPadding()) {
        com.mysecurepass.ui.vault.UnlockScreen(branded = true)
    }
}


@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun MainUi(haptics: Boolean) {
    val c = LocalContext.current.container
    // Gentle fade-in after unlock (content appears; it never fades *out* into the lock screen).
    val alpha = remember { androidx.compose.animation.core.Animatable(0f) }
    androidx.compose.runtime.LaunchedEffect(Unit) { alpha.animateTo(1f, tween(220)) }

    val nav = rememberNavController()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val backStack by nav.currentBackStackEntryAsState()
    val route = backStack?.destination?.route
    val showBar = tabs.any { it.route == route }
    // The tab that owns the current screen (for the side rail's highlight on detail screens).
    var currentTab by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(Routes.GENERATE) }
    if (showBar && route != null && route != currentTab) currentTab = route
    // Tablets, foldables (unfolded), Chromebooks and landscape phones get a side rail instead of a bottom bar.
    val wide = LocalConfiguration.current.screenWidthDp >= 600
    val recording = com.mysecurepass.ui.components.rememberScreenRecording()

    val messenger: (String) -> Unit = remember {
        { msg -> scope.launch { snackbar.currentSnackbarData?.dismiss(); snackbar.showSnackbar(msg) } }
    }
    val actionMessenger: (String, String, () -> Unit) -> Unit = remember {
        { msg, action, onAction ->
            scope.launch {
                snackbar.currentSnackbarData?.dismiss()
                if (snackbar.showSnackbar(msg, actionLabel = action, duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) onAction()
            }
        }
    }

    fun goTab(route: String) = nav.navigate(route) {
        popUpTo(nav.graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }

    // Launcher shortcuts, otpauth:// links and shared text. This composable only exists once the
    // vault is unlocked (or doesn't exist yet), so nothing here can bypass the lock screen.
    var totpTarget by remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
    val pending by c.pendingAction.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(pending) {
        val action = pending ?: return@LaunchedEffect
        c.pendingAction.value = null
        when (action) {
            PendingAction.Generate -> goTab(Routes.GENERATE)
            is PendingAction.Search -> { c.vaultQuery.value = action.query; goTab(Routes.VAULT) }
            PendingAction.AddLogin -> { goTab(Routes.VAULT); nav.navigate(Routes.new(EntryType.LOGIN)) }
            is PendingAction.AddTotp -> { goTab(Routes.VAULT); totpTarget = action.uri }
        }
    }

    CompositionLocalProvider(
        LocalMessenger provides messenger,
        LocalActionMessenger provides actionMessenger,
        LocalHapticsEnabled provides haptics,
    ) {
        Scaffold(
            modifier = Modifier.graphicsLayer { this.alpha = alpha.value },
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = if (wide) WindowInsets.systemBars else androidx.compose.material3.ScaffoldDefaults.contentWindowInsets,
            snackbarHost = {
                SnackbarHost(snackbar) { data ->
                    Surface(
                        color = MaterialTheme.colorScheme.inverseSurface,
                        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                        shape = CircleShape,
                        shadowElevation = 6.dp,
                        modifier = Modifier.padding(16.dp),
                    ) {
                        Row(Modifier.padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(data.visuals.message, Modifier.padding(vertical = 14.dp).weight(1f, fill = false), style = MaterialTheme.typography.bodyMedium)
                            data.visuals.actionLabel?.let { label ->
                                TextButton(onClick = { data.performAction() }) { Text(label, color = MaterialTheme.colorScheme.inversePrimary) }
                            } ?: Spacer(Modifier.padding(end = 12.dp))
                        }
                    }
                }
            },
            bottomBar = {
                if (!wide) {
                    AnimatedVisibility(showBar, enter = slideInVertically { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut()) {
                        BottomBar(nav, route)
                    }
                }
            },
        ) { padding ->
            Row(Modifier.fillMaxSize().padding(padding)) {
                if (wide) SideRail(nav, route, currentTab)
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    AnimatedVisibility(recording) { RecordingBanner() }
                    NavGraph(nav, ::goTab, Modifier.weight(1f))
                }
            }
        }
        totpTarget?.let { uri -> TotpTargetSheet(uri, onDismiss = { totpTarget = null }, onNew = {
            totpTarget = null
            c.draftTotp = uri
            nav.navigate(Routes.new(EntryType.LOGIN))
        }, onAttached = { id -> totpTarget = null; nav.navigate(Routes.entry(id)) }) }
    }
}

@Composable
private fun NavGraph(nav: NavHostController, goTab: (String) -> Unit, modifier: Modifier) {
    NavHost(
        navController = nav,
        startDestination = Routes.GENERATE,
        modifier = modifier.fillMaxSize(),
        enterTransition = { fadeIn(tween(180)) },
        exitTransition = { fadeOut(tween(120)) },
        popEnterTransition = { fadeIn(tween(180)) },
        popExitTransition = { fadeOut(tween(120)) },
    ) {
        composable(Routes.VAULT) {
            VaultTab(
                onOpen = { nav.navigate(Routes.entry(it)) },
                onAdd = { nav.navigate(Routes.new(it)) },
                onHealth = { nav.navigate(Routes.HEALTH) },
                onTrash = { nav.navigate(Routes.TRASH) },
            )
        }
        composable(Routes.GENERATE) {
            GeneratorScreen(onSaveToVault = { goTab(Routes.VAULT); nav.navigate(Routes.new(EntryType.LOGIN)) })
        }
        composable(Routes.SECURITY) {
            SecurityCenterScreen(
                onOpenVault = { goTab(Routes.VAULT) },
                onHealth = { nav.navigate(Routes.HEALTH) },
                onChecker = { nav.navigate(Routes.CHECK) },
                onSelfTest = { nav.navigate(Routes.SELF_TEST) },
                onLog = { nav.navigate(Routes.LOG) },
                onHowItWorks = { nav.navigate(Routes.HOW) },
            )
        }
        composable(Routes.SETTINGS) { SettingsScreen(onAccessLog = { nav.navigate(Routes.LOG) }) }

        val slideIn = slideInHorizontally(tween(260)) { it / 6 } + fadeIn(tween(200))
        val slideOut = slideOutHorizontally(tween(220)) { it / 6 } + fadeOut(tween(160))
        composable(Routes.ENTRY, enterTransition = { slideIn }, popExitTransition = { slideOut }) { entry ->
            val id = entry.arguments?.getString("id").orEmpty()
            EntryDetailScreen(id, onBack = { nav.popBackStack() }, onEdit = { nav.navigate(Routes.edit(id)) })
        }
        composable(
            Routes.EDIT,
            arguments = listOf(navArgument("type") { type = NavType.StringType; defaultValue = EntryType.LOGIN.name }),
            enterTransition = { slideInVertically(tween(260)) { it / 8 } + fadeIn(tween(200)) },
            popExitTransition = { slideOutVertically(tween(220)) { it / 8 } + fadeOut(tween(160)) },
        ) { entry ->
            val id = entry.arguments?.getString("id").orEmpty()
            val type = runCatching { EntryType.valueOf(entry.arguments?.getString("type").orEmpty()) }.getOrDefault(EntryType.LOGIN)
            EntryEditScreen(id.takeUnless { it == Routes.NEW }, type, onDone = { nav.popBackStack() })
        }
        composable(Routes.HEALTH, enterTransition = { slideIn }, popExitTransition = { slideOut }) {
            HealthScreen(onBack = { nav.popBackStack() }, onOpen = { nav.navigate(Routes.entry(it)) })
        }
        composable(Routes.TRASH, enterTransition = { slideIn }, popExitTransition = { slideOut }) { TrashScreen(onBack = { nav.popBackStack() }) }
        composable(Routes.CHECK, enterTransition = { slideIn }, popExitTransition = { slideOut }) { CheckerScreen(onBack = { nav.popBackStack() }) }
        composable(Routes.SELF_TEST, enterTransition = { slideIn }, popExitTransition = { slideOut }) { SelfTestScreen(onBack = { nav.popBackStack() }) }
        composable(Routes.LOG, enterTransition = { slideIn }, popExitTransition = { slideOut }) { AccessLogScreen(onBack = { nav.popBackStack() }) }
        composable(Routes.HOW, enterTransition = { slideIn }, popExitTransition = { slideOut }) { HowItWorksScreen(onBack = { nav.popBackStack() }) }
    }
}

/** Shown while Android 15+ reports that this window is being screen-recorded. */
@Composable
private fun RecordingBanner() {
    Row(
        Modifier.fillMaxWidth().background(Msp.extra.veryWeak.copy(alpha = 0.14f)).padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(androidx.compose.material.icons.Icons.Outlined.VisibilityOff, null, tint = Msp.extra.veryWeak, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Text("Screen recording detected. Secrets are hidden until it stops.", style = MaterialTheme.typography.bodySmall)
    }
}

private fun navigateTab(nav: NavHostController, route: String) = nav.navigate(route) {
    popUpTo(nav.graph.findStartDestination().id) { saveState = true }
    launchSingleTop = true
    restoreState = true
}

/** One destination in the bottom bar or side rail: pill icon, label, optional alert dot. */
@Composable
private fun TabItem(tab: Tab, selected: Boolean, alert: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val tint by animateColorAsState(if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant, label = "tab")
    val pill by animateColorAsState(if (selected) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.background, label = "pill")
    Column(
        modifier.clip(MaterialTheme.shapes.medium)
            .clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Tab, onClick = onClick)
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box {
            Box(Modifier.clip(CircleShape).background(pill).padding(horizontal = 18.dp, vertical = 4.dp)) {
                Icon(tab.icon, null, tint = tint, modifier = Modifier.size(22.dp))
            }
            if (alert) {
                Box(Modifier.align(Alignment.TopEnd).padding(top = 2.dp, end = 12.dp).size(8.dp).clip(CircleShape).background(Msp.extra.veryWeak))
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(tab.label, style = MaterialTheme.typography.labelMedium, color = tint)
    }
}

@Composable
private fun rememberSecurityAlert(): Boolean {
    val c = LocalContext.current.container
    val log by c.securityLog.entries.collectAsStateWithLifecycle()
    return remember(log) { c.securityLog.failuresSinceLastUnlock() > 0 }
}

@Composable
private fun BottomBar(nav: NavHostController, route: String?) {
    val haptic = rememberHaptic()
    val securityAlert = rememberSecurityAlert()
    Column(Modifier.background(MaterialTheme.colorScheme.background)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(Msp.extra.hairline))
        Row(
            Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars).height(68.dp).padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEach { tab ->
                val selected = route == tab.route
                TabItem(tab, selected, tab.route == Routes.SECURITY && securityAlert, onClick = {
                    if (!selected) { haptic(HapticFeedbackType.TextHandleMove); navigateTab(nav, tab.route) }
                }, Modifier.weight(1f))
            }
        }
    }
}

/** Navigation rail for wide windows. Selection follows the tab that owns the current screen. */
@Composable
private fun SideRail(nav: NavHostController, route: String?, owner: String) {
    val haptic = rememberHaptic()
    val securityAlert = rememberSecurityAlert()
    Row(Modifier.fillMaxHeight()) {
        Column(
            Modifier.width(96.dp).fillMaxHeight().padding(vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            tabs.forEach { tab ->
                val selected = owner == tab.route
                TabItem(tab, selected, tab.route == Routes.SECURITY && securityAlert, onClick = {
                    if (route != tab.route) { haptic(HapticFeedbackType.TextHandleMove); navigateTab(nav, tab.route) }
                })
            }
        }
        Box(Modifier.width(1.dp).fillMaxHeight().background(Msp.extra.hairline))
    }
}

/**
 * Where a scanned 2FA QR code should go: an existing login (matched by issuer) or a new one.
 * Replacing an existing 2FA secret needs a second, explicit confirmation.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun TotpTargetSheet(uri: String, onDismiss: () -> Unit, onNew: () -> Unit, onAttached: (String) -> Unit) {
    val c = LocalContext.current.container
    val message = com.mysecurepass.ui.components.LocalMessenger.current
    val params = remember(uri) { com.mysecurepass.core.totp.Totp.parse(uri) }
    val state by c.vault.state.collectAsStateWithLifecycle()
    val logins = (state as? VaultState.Unlocked)?.entries.orEmpty().filter { !it.isDeleted && it.type == EntryType.LOGIN }
    val issuer = params?.issuer?.lowercase()?.takeIf { it.isNotBlank() }
    val candidates = remember(logins, issuer) {
        if (issuer == null) emptyList() else logins.filter { it.searchText().contains(issuer) }.take(8)
    }
    var replace by remember { androidx.compose.runtime.mutableStateOf<com.mysecurepass.core.vault.VaultEntry?>(null) }
    if (params == null || state !is VaultState.Unlocked) { androidx.compose.runtime.LaunchedEffect(Unit) { onDismiss() }; return }
    if (candidates.isEmpty()) { androidx.compose.runtime.LaunchedEffect(Unit) { onNew() }; return }

    fun attach(e: com.mysecurepass.core.vault.VaultEntry) {
        c.appScope.launch { c.vault.upsert(e.copy(totp = uri, updatedAt = System.currentTimeMillis())) }
        message("2FA code added to ${e.title}")
        onAttached(e.id)
    }

    androidx.compose.material3.ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 32.dp)) {
            Text("Add 2FA code", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 8.dp))
            Text(
                listOfNotNull(params.issuer, params.account).joinToString(" · ").ifEmpty { "New one-time code" },
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp, bottom = 12.dp),
            )
            candidates.forEach { e ->
                Row(
                    Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).clickable { if (e.totp.isBlank()) attach(e) else replace = e }.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    com.mysecurepass.ui.vault.EntryAvatar(e)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(e.title, style = MaterialTheme.typography.bodyLarge)
                        Text(
                            if (e.totp.isBlank()) com.mysecurepass.ui.vault.subtitleOf(e) else "Already has a 2FA code",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            com.mysecurepass.ui.components.PillButton("New login", onNew, Modifier.fillMaxWidth(), filled = false)
        }
    }
    replace?.let { e ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { replace = null },
            title = { Text("Replace 2FA code?") },
            text = { Text("${e.title} already has a 2FA secret. Replacing it means the old codes stop appearing here. Only do this if the site gave you a new QR code.") },
            confirmButton = { TextButton(onClick = { replace = null; attach(e) }) { Text("Replace", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { replace = null }) { Text("Cancel") } },
        )
    }
}
