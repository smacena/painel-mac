package br.dev.painelmac.ui.dashboard

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.os.BatteryManager
import android.view.WindowManager
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import br.dev.painelmac.R
import br.dev.painelmac.data.local.AppSettings
import br.dev.painelmac.data.model.MacDevice
import br.dev.painelmac.data.model.ProcessDto
import br.dev.painelmac.data.remote.ApiResult
import br.dev.painelmac.domain.ConnectionState
import br.dev.painelmac.domain.Dedupe
import br.dev.painelmac.domain.DisplayMode
import br.dev.painelmac.domain.Formatters
import br.dev.painelmac.domain.PollingScheduler
import br.dev.painelmac.domain.PowerProfile
import br.dev.painelmac.domain.PowerProfileSelector
import br.dev.painelmac.domain.PowerSelection
import br.dev.painelmac.domain.StreamConsumer
import br.dev.painelmac.ui.components.ConnectionChip
import br.dev.painelmac.ui.components.EmptyState
import br.dev.painelmac.ui.components.GaugeView
import br.dev.painelmac.ui.components.gaugeColor
import br.dev.painelmac.ui.components.percentColor
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay

// ---------------------------------------------------------------------------
// Modo painel dedicado
// ---------------------------------------------------------------------------

data class TabletBattery(val percent: Int, val plugged: Boolean)

@Composable
internal fun rememberTabletBattery(): TabletBattery {
    val context = LocalContext.current
    var battery by remember { mutableStateOf(TabletBattery(100, true)) }
    DisposableEffect(context) {
        fun read(intent: Intent?): TabletBattery {
            if (intent == null) return battery
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val pluggedValue = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            val percent = if (level >= 0 && scale > 0) {
                (level * 100 / scale).coerceIn(0, 100)
            } else {
                battery.percent
            }
            return TabletBattery(percent, pluggedValue != 0)
        }
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val sticky = context.registerReceiver(null, filter)
        battery = read(sticky)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                battery = read(intent)
            }
        }
        context.registerReceiver(receiver, filter)
        onDispose {
            try {
                context.unregisterReceiver(receiver)
            } catch (error: IllegalArgumentException) {
                // Já removido.
            }
        }
    }
    return battery
}

@Composable
fun PanelScreen(
    mac: MacDevice,
    settings: AppSettings,
    onExit: () -> Unit,
) {
    val container = rememberContainer()
    val rawState by container.repository.state.collectAsState()
    val state = rawState.forMac(mac)
    val context = LocalContext.current
    val activity = context as? Activity
    val view = LocalView.current
    val tabletBattery = rememberTabletBattery()

    var lastTouchMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var previousSelection by remember { mutableStateOf<PowerSelection?>(null) }
    var protectionShownSinceMs by remember { mutableStateOf<Long?>(null) }
    var topProcesses by remember { mutableStateOf<List<ProcessDto>>(emptyList()) }
    var wakeTick by remember { mutableIntStateOf(0) }
    val panelEnteredMs = remember { System.currentTimeMillis() }

    // Sob demanda: acender a tela (ou voltar ao app) reseta o prazo e
    // busca na hora, segurando a tela por screenOnSeconds.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, context) {
        fun wake() {
            // Tela acendeu com o painel fora de vista: não acorda nada
            // (nem mexe no stream do serviço).
            if (!lifecycleOwner.lifecycle.currentState
                    .isAtLeast(Lifecycle.State.STARTED)
            ) {
                return
            }
            lastTouchMs = System.currentTimeMillis()
            nowMs = lastTouchMs
            wakeTick++
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_ON ||
                    intent?.action == Intent.ACTION_USER_PRESENT
                ) {
                    wake()
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        try {
            context.registerReceiver(receiver, filter)
        } catch (error: Exception) {
            // Sem receiver neste aparelho; ON_START abaixo ainda acorda.
        }
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) wake()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            try {
                context.unregisterReceiver(receiver)
            } catch (error: IllegalArgumentException) {
                // Já removido.
            }
        }
    }

    val selection = PowerProfileSelector.resolve(
        profileChoice = settings.panel.profile,
        displayChoice = settings.panel.displayMode,
        configuredScreenOnSeconds = settings.panel.screenOnSeconds,
        batteryPercent = tabletBattery.percent,
        plugged = tabletBattery.plugged,
        previous = previousSelection,
    )
    LaunchedEffect(selection) { previousSelection = selection }

    val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
    val night = PollingScheduler.isNight(
        hour, settings.panel.nightEnabled,
        settings.panel.nightStartHour, settings.panel.nightEndHour,
    )
    val active = PollingScheduler.isActive(lastTouchMs, nowMs)
    val intervalSeconds = PollingScheduler.intervalSeconds(
        selection.profile, active, night,
    )
    val protection = selection.profile == PowerProfile.PROTECTION
    val onDemandDeadlineMs = lastTouchMs + selection.screenOnSeconds * 1_000L
    val onDemandExpired = selection.displayMode == DisplayMode.ON_DEMAND &&
        nowMs >= onDemandDeadlineMs
    // Mac inacessível há mais de 5 min (contando da última amostra, da
    // entrada no painel ou do último toque/acordar, o que for mais recente).
    val unreachableSinceMs = maxOf(
        state.lastUpdatedMs ?: panelEnteredMs,
        lastTouchMs,
    )
    val macUnreachableLong = nowMs - unreachableSinceMs > 300_000 &&
        state.connection != ConnectionState.CONNECTED
    // Na bateria, inacessível há muito tempo libera a tela e para a rede
    // até o próximo toque/acordar; na tomada só escurece (brilho mínimo).
    val unreachableBatterySaver = macUnreachableLong && !tabletBattery.plugged

    // Relógio no ritmo do perfil: 1 s só perto de um prazo (ativo, sob
    // demanda, proteção); ocioso acorda no máximo a cada 30 s.
    val tickMs = when {
        protection -> 1_000L
        selection.displayMode == DisplayMode.ON_DEMAND && !onDemandExpired ->
            (onDemandDeadlineMs - nowMs).coerceIn(250L, 5_000L)
        active -> (lastTouchMs + PollingScheduler.ACTIVE_WINDOW_MS - nowMs)
            .coerceIn(250L, 5_000L)
        else -> (maxOf(intervalSeconds, 5) * 1_000L).coerceAtMost(30_000L)
    }
    LaunchedEffect(tickMs, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(tickMs)
                nowMs = System.currentTimeMillis()
            }
        }
    }

    // Paisagem fixa + tela cheia imersiva; restaura ao sair.
    DisposableEffect(activity) {
        val window = activity?.window
        val previousOrientation = activity?.requestedOrientation
            ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        val previousBrightness = window?.attributes?.screenBrightness
            ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        activity?.requestedOrientation =
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        if (window != null) {
            val controller = WindowInsetsControllerCompat(window, view)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
        if (settings.panel.lockTask) {
            try {
                activity?.startLockTask()
            } catch (error: Exception) {
                // Lock task recusado pelo sistema; segue sem fixar.
            }
        }
        onDispose {
            if (settings.panel.lockTask) {
                try {
                    activity?.stopLockTask()
                } catch (error: Exception) {
                    // Nada a liberar.
                }
            }
            activity?.requestedOrientation = previousOrientation
            val restoreWindow = activity?.window
            if (restoreWindow != null) {
                WindowInsetsControllerCompat(restoreWindow, view)
                    .show(WindowInsetsCompat.Type.systemBars())
                val params = restoreWindow.attributes
                params.screenBrightness = previousBrightness
                restoreWindow.attributes = params
            }
            view.keepScreenOn = false
        }
    }

    // Brilho só da janela, sem permissão especial.
    LaunchedEffect(
        selection.profile, active, night, macUnreachableLong,
        tabletBattery.plugged,
    ) {
        val window = activity?.window ?: return@LaunchedEffect
        val brightness = when {
            macUnreachableLong && tabletBattery.plugged -> 0.01f
            else -> PollingScheduler.brightness(selection.profile, active, night)
        }
        val params = window.attributes
        params.screenBrightness = brightness.coerceIn(0.01f, 1.0f)
        window.attributes = params
    }

    // Tela acesa conforme o modo; sem wake lock.
    val keepOn = when {
        unreachableBatterySaver -> false
        protection -> protectionShownSinceMs?.let { nowMs - it < 10_000 } ?: true
        selection.displayMode == DisplayMode.ALWAYS_VISIBLE -> true
        else -> !onDemandExpired
    }
    DisposableEffect(keepOn) {
        view.keepScreenOn = keepOn
        onDispose { view.keepScreenOn = false }
    }

    // Rede pelo lease do painel: nada com a tela liberada/apagada, nada em
    // Proteção, nada com o Mac inacessível há muito tempo na bateria.
    LaunchedEffect(protection) {
        if (protection && protectionShownSinceMs == null) {
            protectionShownSinceMs = System.currentTimeMillis()
        }
    }
    StreamLeaseEffect(
        consumer = StreamConsumer.PANEL,
        mac = mac,
        intervalSeconds = intervalSeconds,
        enabled = !protection && !onDemandExpired &&
            !unreachableBatterySaver && intervalSeconds > 0,
        wakeTick = wakeTick,
    )
    // Acordar busca na hora se a última amostra já venceu o intervalo.
    LaunchedEffect(wakeTick) {
        if (wakeTick > 0 && !protection && !onDemandExpired &&
            intervalSeconds > 0 &&
            lifecycleOwner.lifecycle.currentState
                .isAtLeast(Lifecycle.State.STARTED) &&
            rawState.mac?.id == mac.id
        ) {
            val last = state.lastUpdatedMs
            if (last == null ||
                System.currentTimeMillis() - last > intervalSeconds * 1_000L
            ) {
                container.repository.refreshNow(
                    onlyConsumer = StreamConsumer.PANEL,
                )
            }
        }
    }
    LaunchedEffect(protection) {
        if (!protection) protectionShownSinceMs = null
    }

    // Top 5 processos no ritmo do perfil (no máximo a cada 15 s), só com a
    // tela acesa e o painel em primeiro plano; acordar busca na hora.
    LaunchedEffect(
        mac.id, intervalSeconds, protection, onDemandExpired,
        unreachableBatterySaver, wakeTick, lifecycleOwner,
    ) {
        if (protection || onDemandExpired || unreachableBatterySaver ||
            intervalSeconds <= 0
        ) {
            return@LaunchedEffect
        }
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val result = container.repository.fetchProcesses(
                    mac, "cpu", limit = 5,
                )
                if (result is ApiResult.Success) {
                    topProcesses = Dedupe.by(result.data.processes) { it.pid }
                }
                delay(maxOf(intervalSeconds, 15) * 1_000L)
            }
        }
    }

    val stats = state.stats
    val clock = remember(nowMs / 60_000) {
        SimpleDateFormat("HH:mm", Locale("pt", "BR")).format(Date(nowMs))
    }
    val profileLabel = stringResource(
        when (selection.profile) {
            PowerProfile.REALTIME -> R.string.panel_profile_realtime
            PowerProfile.ECONOMY -> R.string.panel_profile_economy
            PowerProfile.MAX_ECONOMY -> R.string.panel_profile_max
            PowerProfile.PROTECTION -> R.string.panel_profile_protection
        },
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { lastTouchMs = System.currentTimeMillis() },
                    onPress = { lastTouchMs = System.currentTimeMillis() },
                )
            }
            .padding(20.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = mac.name,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                ConnectionChip(
                    state.connection,
                    certificateChanged = state.certificateChanged,
                )
                Text(
                    text = clock,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                )
                OutlinedButton(onClick = onExit) {
                    Text(stringResource(R.string.panel_exit))
                }
            }

            if (protection) {
                EmptyState(
                    title = stringResource(R.string.panel_battery_low_protection),
                    message = stringResource(
                        R.string.panel_tablet_battery, tabletBattery.percent,
                    ),
                )
                return@Column
            }
            if (macUnreachableLong) {
                Text(
                    text = stringResource(R.string.panel_mac_unreachable),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (stats == null) {
                EmptyState(
                    title = stringResource(R.string.dashboard_no_data),
                    message = stringResource(R.string.dashboard_offline_hint),
                )
                return@Column
            }

            val animate = selection.profile.animations && !night
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                GaugeView(
                    percent = stats.displayCpuPercent,
                    label = stringResource(R.string.metric_cpu),
                    subtitle = stats.aggregate?.let {
                        stringResource(
                            R.string.cpu_peak,
                            Formatters.percent(it.cpuMax),
                        )
                    } ?: "",
                    color = percentColor(stats.displayCpuPercent),
                    size = 170.dp,
                    peakPercent = stats.aggregate?.cpuMax,
                    animate = animate,
                )
                GaugeView(
                    percent = stats.memory.percent,
                    label = stringResource(R.string.metric_memory),
                    subtitle = stringResource(
                        R.string.used_of_total,
                        Formatters.bytes(stats.memory.used, settings.byteUnit),
                        Formatters.bytes(stats.memory.total, settings.byteUnit),
                    ),
                    color = percentColor(stats.memory.percent),
                    size = 170.dp,
                    animate = animate,
                )
                val disk = stats.primaryDisk
                if (disk != null) {
                    GaugeView(
                        percent = disk.percent,
                        label = stringResource(R.string.metric_disk),
                        subtitle = stringResource(
                            R.string.free_space,
                            Formatters.bytes(disk.free, settings.byteUnit),
                        ),
                        color = percentColor(disk.percent),
                        size = 170.dp,
                        animate = animate,
                    )
                }
                val battery = stats.battery
                if (battery != null) {
                    GaugeView(
                        percent = battery.percent.toDouble(),
                        label = stringResource(R.string.metric_battery),
                        subtitle = Formatters.batteryText(
                            battery.percent, battery.plugged, battery.secsLeft,
                        ),
                        color = gaugeColor(
                            Formatters.batteryLevel(
                                battery.percent, battery.plugged,
                            ),
                        ),
                        size = 170.dp,
                        animate = animate,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PanelFact(
                    title = stringResource(R.string.metric_network),
                    value = stringResource(
                        R.string.network_down,
                        Formatters.rate(
                            stats.displayDownloadBps, settings.byteUnit,
                        ),
                    ) + "\n" + stringResource(
                        R.string.network_up,
                        Formatters.rate(
                            stats.displayUploadBps, settings.byteUnit,
                        ),
                    ),
                    modifier = Modifier.weight(1f),
                )
                PanelFact(
                    title = stringResource(R.string.metric_swap),
                    value = stringResource(
                        R.string.percent_value,
                        Formatters.percent(stats.memory.swapPercent),
                    ),
                    modifier = Modifier.weight(1f),
                )
                PanelFact(
                    title = stringResource(R.string.metric_uptime),
                    value = Formatters.duration(stats.uptimeSeconds),
                    modifier = Modifier.weight(1f),
                )
                PanelFact(
                    title = stringResource(R.string.metric_load),
                    value = stats.cpu.loadAvg
                        .joinToString(" · ") { Formatters.decimal(it, 1) },
                    modifier = Modifier.weight(1f),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.panel_top_processes),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    topProcesses.take(5).forEach { process ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp),
                        ) {
                            Text(
                                text = process.name,
                                fontSize = 20.sp,
                                maxLines = 1,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = stringResource(
                                    R.string.percent_value,
                                    Formatters.percent(
                                        process.cpuPercent, decimals = 1,
                                    ),
                                ),
                                fontSize = 20.sp,
                            )
                        }
                    }
                }
                Column(horizontalAlignment = Alignment.End) {
                    UpdatedAgoText(state)
                    Text(
                        text = stringResource(
                            R.string.panel_profile_active, profileLabel,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(
                            R.string.panel_tablet_battery,
                            tabletBattery.percent,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
internal fun PanelFact(
    title: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = value,
                fontSize = 24.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}
