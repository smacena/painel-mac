package br.dev.painelmac

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import br.dev.painelmac.data.local.AppSettings
import br.dev.painelmac.diagnostics.DiagLog
import br.dev.painelmac.ui.dashboard.DashboardScreen
import br.dev.painelmac.ui.dashboard.DetailKind
import br.dev.painelmac.ui.dashboard.DetailScreen
import br.dev.painelmac.ui.dashboard.PanelScreen
import br.dev.painelmac.ui.dashboard.ProcessesScreen
import br.dev.painelmac.ui.devices.AddMacScreen
import br.dev.painelmac.ui.devices.DevicesScreen
import br.dev.painelmac.ui.settings.AboutScreen
import br.dev.painelmac.ui.settings.AlertsScreen
import br.dev.painelmac.ui.settings.ClipboardSetupScreen
import br.dev.painelmac.ui.settings.DiagnosticsScreen
import br.dev.painelmac.ui.settings.PairedDevicesScreen
import br.dev.painelmac.ui.settings.PanelSettingsScreen
import br.dev.painelmac.ui.settings.SettingsScreen
import br.dev.painelmac.ui.theme.PainelMacTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as PainelMacApp).container
        applyShowWhenLocked(container)
        val openPanel = intent?.getBooleanExtra(EXTRA_OPEN_PANEL, false) ?: false
        val openMacId = intent?.getStringExtra(EXTRA_MAC_ID)
        setContent {
            val settingsState by container.settingsStore.settings
                .collectAsState(initial = null)
            val settings = settingsState
            PainelMacTheme(
                themeMode = settings?.theme
                    ?: br.dev.painelmac.data.local.ThemeMode.SYSTEM,
            ) {
                if (settings == null) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                } else {
                    AppNavigation(
                        container = container,
                        settings = settings,
                        openPanelOnStart = openPanel,
                        openMacIdOnStart = openMacId,
                    )
                }
            }
        }
        observeLifecycle(container)
        observeAlerts(container)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val macId = intent.getStringExtra(EXTRA_MAC_ID)
        val openPanel = intent.getBooleanExtra(EXTRA_OPEN_PANEL, false)
        if (macId != null || openPanel) {
            // Recria o conteúdo para navegar ao destino do toque.
            recreate()
        }
    }

    private fun applyShowWhenLocked(container: AppContainer) {
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.Dispatchers.Main,
        ).launch {
            val settings = container.settingsStore.settings.first()
            val show = settings.panel.enabled &&
                settings.panel.showWhenLocked
            if (Build.VERSION.SDK_INT >= 27) {
                setShowWhenLocked(show)
                setTurnScreenOn(show)
            } else if (show) {
                @Suppress("DEPRECATION")
                window.addFlags(
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
                )
            }
        }
    }

    /**
     * Socket abre com o app em primeiro plano e fecha em onStop, a menos
     * que o serviço de monitoramento esteja ligado. Tela apagada = sem rede.
     */
    private fun observeLifecycle(container: AppContainer) {
        lifecycle.addObserver(LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    kotlinx.coroutines.CoroutineScope(
                        kotlinx.coroutines.Dispatchers.Main,
                    ).launch {
                        val settings =
                            container.settingsStore.settings.first()
                        if (!settings.monitorService) {
                            container.repository.pause()
                            DiagLog.log("App em segundo plano: stream pausado")
                        }
                    }
                }
                Lifecycle.Event.ON_START -> {
                    val state = container.repository.state.value
                    val mac = state.mac
                    if (mac != null && state.paused) {
                        container.repository.start(mac, state.intervalSeconds)
                    }
                }
                else -> Unit
            }
        })
    }

    private fun observeAlerts(container: AppContainer) {
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.Dispatchers.Main,
        ).launch {
            container.repository.alerts.collect { event ->
                // Com o serviço ligado, é ele quem notifica (sem duplicar).
                val settings = container.settingsStore.settings.first()
                if (settings.monitorService) return@collect
                val mac = container.repository.state.value.mac
                    ?: return@collect
                container.alertNotifier.notifyAlert(mac.id, mac.name, event)
            }
        }
    }

    companion object {
        const val EXTRA_MAC_ID = "extra_mac_id"
        const val EXTRA_OPEN_PANEL = "extra_open_panel"
    }
}

@Composable
private fun AppNavigation(
    container: AppContainer,
    settings: AppSettings,
    openPanelOnStart: Boolean,
    openMacIdOnStart: String?,
) {
    val navController = rememberNavController()
    var initialNavigationDone by remember { mutableStateOf(false) }

    LaunchedEffect(settings.defaultMac?.id, settings.panel.enabled) {
        if (initialNavigationDone) return@LaunchedEffect
        initialNavigationDone = true
        val targetMac = settings.macById(openMacIdOnStart)
            ?: settings.defaultMac
        when {
            (openPanelOnStart || settings.panel.enabled) &&
                targetMac != null -> {
                navController.navigate("panel/${targetMac.id}") {
                    popUpTo("devices") { inclusive = false }
                }
            }
            targetMac != null -> {
                // O Mac padrão abre direto ao iniciar.
                navController.navigate("dashboard/${targetMac.id}")
            }
            else -> Unit
        }
    }

    NavHost(navController = navController, startDestination = "devices") {
        composable("devices") {
            DevicesScreen(
                settings = settings,
                onOpenMac = { mac ->
                    navController.navigate("dashboard/${mac.id}")
                },
                onAddMac = { navController.navigate("add") },
                onOpenSettings = { navController.navigate("settings") },
                onActivatePanel = {
                    settings.defaultMac?.let { mac ->
                        navController.navigate("panel/${mac.id}")
                    }
                },
            )
        }
        composable("add") {
            AddMacScreen(
                onBack = { navController.popBackStack() },
                onPaired = { mac ->
                    navController.navigate("dashboard/${mac.id}") {
                        popUpTo("devices") { inclusive = false }
                    }
                },
            )
        }
        composable(
            route = "dashboard/{macId}",
            arguments = listOf(navArgument("macId") { type = NavType.StringType }),
        ) { entry ->
            val mac = settings.macById(entry.arguments?.getString("macId"))
            if (mac == null) {
                MissingMac(navController)
            } else {
                DashboardScreen(
                    mac = mac,
                    settings = settings,
                    onBack = { navController.popBackStack() },
                    onOpenDetail = { kind ->
                        navController.navigate("detail/${mac.id}/${kind.name}")
                    },
                    onOpenProcesses = {
                        navController.navigate("processes/${mac.id}")
                    },
                    onOpenSettings = { navController.navigate("settings") },
                )
            }
        }
        composable(
            route = "detail/{macId}/{kind}",
            arguments = listOf(
                navArgument("macId") { type = NavType.StringType },
                navArgument("kind") { type = NavType.StringType },
            ),
        ) { entry ->
            val mac = settings.macById(entry.arguments?.getString("macId"))
            val kind = DetailKind.values().firstOrNull {
                it.name == entry.arguments?.getString("kind")
            } ?: DetailKind.CPU
            if (mac == null) {
                MissingMac(navController)
            } else {
                DetailScreen(
                    mac = mac,
                    kind = kind,
                    settings = settings,
                    onBack = { navController.popBackStack() },
                )
            }
        }
        composable(
            route = "processes/{macId}",
            arguments = listOf(navArgument("macId") { type = NavType.StringType }),
        ) { entry ->
            val mac = settings.macById(entry.arguments?.getString("macId"))
            if (mac == null) {
                MissingMac(navController)
            } else {
                ProcessesScreen(
                    mac = mac,
                    settings = settings,
                    onBack = { navController.popBackStack() },
                )
            }
        }
        composable(
            route = "panel/{macId}",
            arguments = listOf(navArgument("macId") { type = NavType.StringType }),
        ) { entry ->
            val mac = settings.macById(entry.arguments?.getString("macId"))
            if (mac == null) {
                MissingMac(navController)
            } else {
                PanelScreen(
                    mac = mac,
                    settings = settings,
                    onExit = {
                        container.repository.pause()
                        navController.navigate("devices") {
                            popUpTo("devices") { inclusive = true }
                        }
                    },
                )
            }
        }
        composable("settings") {
            SettingsScreen(
                settings = settings,
                onBack = { navController.popBackStack() },
                onOpenAlerts = { navController.navigate("alerts") },
                onOpenPanelSettings = {
                    navController.navigate("panelSettings")
                },
                onOpenClipboardSetup = {
                    navController.navigate("clipboardSetup")
                },
                onOpenPairedDevices = {
                    navController.navigate("pairedDevices")
                },
                onOpenDiagnostics = {
                    navController.navigate("diagnostics")
                },
                onOpenAbout = { navController.navigate("about") },
            )
        }
        composable("alerts") {
            AlertsScreen(
                settings = settings,
                onBack = { navController.popBackStack() },
            )
        }
        composable("panelSettings") {
            PanelSettingsScreen(
                settings = settings,
                onBack = { navController.popBackStack() },
                onOpenPanel = { mac ->
                    navController.navigate("panel/${mac.id}")
                },
            )
        }
        composable("clipboardSetup") {
            ClipboardSetupScreen(
                settings = settings,
                onBack = { navController.popBackStack() },
            )
        }
        composable("pairedDevices") {
            PairedDevicesScreen(
                settings = settings,
                initialMacId = settings.defaultMac?.id,
                onBack = { navController.popBackStack() },
                onForgotMac = {
                    navController.navigate("devices") {
                        popUpTo("devices") { inclusive = true }
                    }
                },
            )
        }
        composable("diagnostics") {
            DiagnosticsScreen(
                settings = settings,
                onBack = { navController.popBackStack() },
            )
        }
        composable("about") {
            AboutScreen(onBack = { navController.popBackStack() })
        }
    }

    DisposableEffect(Unit) {
        onDispose { }
    }
}

@Composable
private fun MissingMac(navController: NavHostController) {
    LaunchedEffect(Unit) {
        navController.navigate("devices") {
            popUpTo("devices") { inclusive = true }
        }
    }
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator()
    }
}
