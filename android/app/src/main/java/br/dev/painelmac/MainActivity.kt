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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import br.dev.painelmac.data.local.AppSettings
import br.dev.painelmac.diagnostics.DiagLog
import br.dev.painelmac.domain.PanelLockPolicy
import br.dev.painelmac.domain.StreamConsumer
import br.dev.painelmac.service.MonitorService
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    /** Últimas configurações conhecidas, para decisões síncronas. */
    @Volatile
    private var latestSettings: AppSettings? = null

    /**
     * Pedido de navegação de intent novo (notificação/widget): tratado
     * explicitamente na composição, sem recreate (que perdia o destino
     * quando o estado salvo já tinha navegado).
     */
    private val navigationRequest =
        androidx.compose.runtime.mutableStateOf<NavigationRequest?>(null)

    /**
     * Rota do painel visível agora (reportado pela navegação). O
     * showWhenLocked só vale com o painel na tela: pareamento,
     * configurações, dispositivos e processos exigem desbloqueio.
     */
    private val panelRouteVisible = MutableStateFlow(false)
    private var navigationNonce = 0L
    private var lastMonitorStartAttemptMs = 0L

    data class NavigationRequest(
        val macId: String?,
        val openPanel: Boolean,
        val nonce: Long,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as PainelMacApp).container
        val openPanel = intent?.getBooleanExtra(EXTRA_OPEN_PANEL, false) ?: false
        // Aberto direto no painel (widget/notificação) sobre a tela de
        // bloqueio: já nasce podendo aparecer; a navegação confirma a
        // rota em seguida e desliga ao sair do painel.
        panelRouteVisible.value = openPanel
        applyShowWhenLocked(container)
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
                        navigationRequest = navigationRequest.value,
                        onPanelRouteVisible = { visible ->
                            panelRouteVisible.value = visible
                        },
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
        val navigate = intent.getBooleanExtra(EXTRA_NAVIGATE, false)
        val macId = intent.getStringExtra(EXTRA_MAC_ID)
        val openPanel = intent.getBooleanExtra(EXTRA_OPEN_PANEL, false)
        if (navigate || macId != null || openPanel) {
            navigationRequest.value = NavigationRequest(
                macId = macId?.takeIf { it.isNotBlank() },
                openPanel = openPanel,
                nonce = ++navigationNonce,
            )
        }
    }

    private fun applyShowWhenLocked(container: AppContainer) {
        // Reage à configuração E à rota atual: só a rota do painel pode
        // aparecer sobre a tela de bloqueio; sair dela desativa na hora.
        lifecycleScope.launch {
            combine(
                container.settingsStore.settings,
                panelRouteVisible,
            ) { settings, panelVisible ->
                PanelLockPolicy.showWhenLocked(
                    panelEnabled = settings.panel.enabled,
                    showWhenLockedSetting = settings.panel.showWhenLocked,
                    panelRouteVisible = panelVisible,
                )
            }
                .distinctUntilChanged()
                .collect { show ->
                    if (Build.VERSION.SDK_INT >= 27) {
                        setShowWhenLocked(show)
                        setTurnScreenOn(show)
                    } else if (show) {
                        @Suppress("DEPRECATION")
                        window.addFlags(
                            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        window.clearFlags(
                            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
                        )
                    }
                }
        }
    }

    /**
     * Tela apagada/app em segundo plano: suspende os leases de tela de
     * forma síncrona (sem settings.first() e sem corrida com ON_START).
     * O lease do serviço de monitoramento, se houver, continua. Ao voltar,
     * só retomam os leases que alguma tela ainda segura.
     */
    private fun observeLifecycle(container: AppContainer) {
        lifecycleScope.launch {
            container.settingsStore.settings.collect { settings ->
                latestSettings = settings
                maybeStartMonitorService(settings)
            }
        }
        lifecycle.addObserver(LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    // Contador de activities: rotação/multi-window não
                    // suspende o stream se outra activity segue visível.
                    container.repository.activityStopped()
                }
                Lifecycle.Event.ON_START -> {
                    container.repository.activityStarted()
                    latestSettings?.let { maybeStartMonitorService(it) }
                }
                else -> Unit
            }
        })
    }

    /**
     * Config ligada mas serviço morto (timeout do FGS, kill do sistema):
     * religa ao abrir o app, do primeiro plano (onde o FGS é permitido),
     * com throttle para não insistir se o sistema recusar.
     */
    private fun maybeStartMonitorService(settings: AppSettings) {
        if (!settings.monitorService || settings.defaultMac == null) return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (MonitorService.isAlive()) return
        val now = System.currentTimeMillis()
        if (now - lastMonitorStartAttemptMs < MONITOR_START_THROTTLE_MS) {
            return
        }
        lastMonitorStartAttemptMs = now
        if (MonitorService.start(this)) {
            DiagLog.log("Monitoramento religado ao abrir o app")
        }
    }

    private fun observeAlerts(container: AppContainer) {
        // lifecycleScope + repeatOnLifecycle: um coletor só, sem duplicar a
        // cada rotação/recriação e sem coletar com a tela apagada.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                container.repository.alerts.collect { event ->
                    // Só suprime se o serviço está realmente vivo
                    // (heartbeat); config ligada com serviço morto não
                    // pode engolir o alerta. Dedupe no AlertNotifier
                    // cobre a corrida tela x serviço.
                    if (latestSettings?.monitorService == true &&
                        MonitorService.isAlive()
                    ) {
                        return@collect
                    }
                    val macId = event.macId.ifBlank {
                        container.repository.state.value.mac?.id.orEmpty()
                    }
                    val macName = event.macName.ifBlank {
                        container.repository.state.value.mac?.name.orEmpty()
                    }
                    if (macId.isBlank()) return@collect
                    container.alertNotifier.notifyAlert(macId, macName, event)
                }
            }
        }
    }

    companion object {
        const val EXTRA_MAC_ID = "extra_mac_id"
        const val EXTRA_OPEN_PANEL = "extra_open_panel"
        const val EXTRA_NAVIGATE = "extra_navigate"
        private const val MONITOR_START_THROTTLE_MS = 30_000L
    }
}

@Composable
private fun AppNavigation(
    container: AppContainer,
    settings: AppSettings,
    openPanelOnStart: Boolean,
    openMacIdOnStart: String?,
    navigationRequest: MainActivity.NavigationRequest? = null,
    onPanelRouteVisible: (Boolean) -> Unit = {},
) {
    val navController = rememberNavController()

    // Reporta se a rota visível é a do painel (showWhenLocked, N15).
    LaunchedEffect(navController) {
        navController.currentBackStackEntryFlow.collect { entry ->
            onPanelRouteVisible(
                PanelLockPolicy.isPanelRoute(entry.destination.route),
            )
        }
    }
    var initialNavigationDone by rememberSaveable { mutableStateOf(false) }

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

    // Intent novo (notificação/widget) com o app já aberto/recriado:
    // navega ao destino do toque, uma vez por nonce.
    var handledNavigationNonce by rememberSaveable {
        androidx.compose.runtime.mutableLongStateOf(0L)
    }
    LaunchedEffect(navigationRequest?.nonce, settings.macs) {
        val request = navigationRequest ?: return@LaunchedEffect
        if (request.nonce == handledNavigationNonce) {
            return@LaunchedEffect
        }
        val targetMac = settings.macById(request.macId)
            ?: settings.defaultMac
            ?: return@LaunchedEffect
        handledNavigationNonce = request.nonce
        val route = if (request.openPanel || settings.panel.enabled) {
            "panel/${targetMac.id}"
        } else {
            "dashboard/${targetMac.id}"
        }
        navController.navigate(route) {
            popUpTo("devices") { inclusive = false }
            launchSingleTop = true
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
                        container.repository.release(
                            StreamConsumer.PANEL, immediate = true,
                        )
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
