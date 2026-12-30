package br.dev.painelmac.ui.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import br.dev.painelmac.PainelMacApp
import br.dev.painelmac.R
import br.dev.painelmac.data.local.AppSettings
import br.dev.painelmac.data.model.KNOWN_API_VERSION
import br.dev.painelmac.data.model.MIN_API_VERSION
import br.dev.painelmac.data.model.MacDevice
import br.dev.painelmac.data.repository.DashboardState
import br.dev.painelmac.domain.ConnectionState
import br.dev.painelmac.domain.Formatters
import br.dev.painelmac.domain.StreamConsumer
import br.dev.painelmac.ui.components.ChartSeries
import br.dev.painelmac.ui.components.ConnectionChip
import br.dev.painelmac.ui.components.EmptyState
import br.dev.painelmac.ui.components.GaugeView
import br.dev.painelmac.ui.components.LineChart
import br.dev.painelmac.ui.components.MetricCard
import br.dev.painelmac.ui.components.gaugeColor
import br.dev.painelmac.ui.components.percentColor
import br.dev.painelmac.ui.theme.ChartCpu
import br.dev.painelmac.ui.theme.ChartDown
import br.dev.painelmac.ui.theme.ChartMemory
import br.dev.painelmac.ui.theme.ChartUp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

/**
 * Estado global do repositório só vale para a tela se for do Mac dela:
 * estatística/buffer/conexão de outro Mac nunca aparece aqui (troca de
 * Mac, serviço em outro Mac, lease atrasado).
 */
internal fun DashboardState.forMac(mac: MacDevice): DashboardState =
    if (this.mac?.id == mac.id) {
        this
    } else {
        DashboardState(mac = mac, connection = ConnectionState.CONNECTING)
    }

@Composable
internal fun rememberContainer() =
    (LocalContext.current.applicationContext as PainelMacApp).container

/**
 * Segura o lease do stream enquanto a tela está na composição. Liberar na
 * saída usa a graça do repositório (rotação/troca de tela não reinicia);
 * desabilitar (proteção/sob demanda) libera na hora.
 */
@Composable
internal fun StreamLeaseEffect(
    consumer: StreamConsumer,
    mac: MacDevice,
    intervalSeconds: Int,
    enabled: Boolean = true,
    wakeTick: Int = 0,
) {
    val container = rememberContainer()
    LaunchedEffect(
        mac.socketKey, intervalSeconds, enabled, wakeTick,
    ) {
        if (enabled && intervalSeconds > 0) {
            container.repository.acquire(consumer, mac, intervalSeconds)
        } else {
            container.repository.release(consumer, immediate = true)
        }
    }
    DisposableEffect(consumer) {
        onDispose { container.repository.release(consumer) }
    }
}

@Composable
internal fun KeepScreenOnEffect(enabled: Boolean) {
    val view = LocalView.current
    DisposableEffect(enabled) {
        if (enabled) {
            view.keepScreenOn = true
        }
        onDispose {
            view.keepScreenOn = false
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    mac: MacDevice,
    settings: AppSettings,
    onBack: () -> Unit,
    onOpenDetail: (DetailKind) -> Unit,
    onOpenProcesses: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val container = rememberContainer()
    val rawState by container.repository.state.collectAsState()
    val state = rawState.forMac(mac)
    StreamLeaseEffect(StreamConsumer.DASHBOARD, mac, intervalSeconds = 1)
    KeepScreenOnEffect(settings.keepScreenOn)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(mac.name) },
                navigationIcon = {
                    TextButton(onClick = onBack) {
                        Text(stringResource(R.string.back))
                    }
                },
                actions = {
                    ConnectionChip(
                        state.connection,
                        certificateChanged = state.certificateChanged,
                    )
                    TextButton(onClick = { container.repository.refreshNow(StreamConsumer.DASHBOARD) }) {
                        Text(stringResource(R.string.refresh))
                    }
                    TextButton(onClick = onOpenSettings) {
                        Text(stringResource(R.string.settings))
                    }
                },
            )
        },
    ) { padding ->
        DashboardContent(
            state = state,
            settings = settings,
            onOpenDetail = onOpenDetail,
            onOpenProcesses = onOpenProcesses,
            modifier = Modifier.padding(padding),
        )
    }
}

@Composable
internal fun DashboardContent(
    state: DashboardState,
    settings: AppSettings,
    onOpenDetail: (DetailKind) -> Unit,
    onOpenProcesses: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val stats = state.stats
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ApiVersionNotice(state)
        if (state.connection == ConnectionState.UNAUTHORIZED) {
            EmptyState(
                title = stringResource(R.string.unauthorized_title),
                message = stringResource(R.string.unauthorized_message),
            )
            return@Column
        }
        if (stats == null) {
            EmptyState(
                title = stringResource(R.string.dashboard_no_data),
                message = if (state.certificateChanged) {
                    stringResource(R.string.ime_mac_certificate_changed)
                } else if (state.connection == ConnectionState.DISCONNECTED) {
                    stringResource(R.string.dashboard_offline_hint) + " " +
                        stringResource(R.string.same_network_hint)
                } else {
                    stringResource(R.string.conn_connecting)
                },
            )
            return@Column
        }

        val disk = stats.primaryDisk
        // Grade de medidores: 2 por linha, adaptável a retrato e paisagem.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            GaugeView(
                percent = stats.displayCpuPercent,
                label = stringResource(R.string.metric_cpu),
                subtitle = if (stats.aggregate != null) {
                    stringResource(
                        R.string.cpu_peak,
                        Formatters.percent(stats.aggregate.cpuMax),
                    )
                } else {
                    ""
                },
                color = percentColor(stats.displayCpuPercent),
                peakPercent = stats.aggregate?.cpuMax,
                onClick = { onOpenDetail(DetailKind.CPU) },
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
                onClick = { onOpenDetail(DetailKind.MEMORY) },
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            if (disk != null) {
                GaugeView(
                    percent = disk.percent,
                    label = stringResource(R.string.metric_disk),
                    subtitle = stringResource(
                        R.string.free_space,
                        Formatters.bytes(disk.free, settings.byteUnit),
                    ),
                    color = percentColor(disk.percent),
                    onClick = { onOpenDetail(DetailKind.DISK) },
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
                        Formatters.batteryLevel(battery.percent, battery.plugged),
                    ),
                )
            }
        }

        MetricCard(
            title = stringResource(R.string.metric_network),
            value = stringResource(
                R.string.network_down,
                Formatters.rate(stats.displayDownloadBps, settings.byteUnit),
            ),
            subtitle = stringResource(
                R.string.network_up,
                Formatters.rate(stats.displayUploadBps, settings.byteUnit),
            ),
            modifier = Modifier.fillMaxWidth(),
            onClick = { onOpenDetail(DetailKind.NETWORK) },
        ) {
            LineChart(
                series = listOf(
                    ChartSeries(
                        values = state.buffer.map { it.netDown },
                        color = ChartDown,
                        label = stringResource(R.string.chart_legend_down),
                    ),
                    ChartSeries(
                        values = state.buffer.map { it.netUp },
                        color = ChartUp,
                        label = stringResource(R.string.chart_legend_up),
                    ),
                ),
                yMax = null,
                height = 64.dp,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MetricCard(
                title = stringResource(R.string.metric_swap),
                value = stringResource(
                    R.string.percent_value,
                    Formatters.percent(stats.memory.swapPercent),
                ),
                subtitle = if (stats.memory.swapTotal > 0) {
                    stringResource(
                        R.string.used_of_total,
                        Formatters.bytes(stats.memory.swapUsed, settings.byteUnit),
                        Formatters.bytes(stats.memory.swapTotal, settings.byteUnit),
                    )
                } else {
                    stringResource(R.string.swap_none)
                },
                modifier = Modifier.weight(1f),
                onClick = { onOpenDetail(DetailKind.MEMORY) },
            )
            MetricCard(
                title = stringResource(R.string.metric_uptime),
                value = Formatters.duration(stats.uptimeSeconds),
                subtitle = "",
                modifier = Modifier.weight(1f),
            )
            MetricCard(
                title = stringResource(R.string.metric_load),
                value = stats.cpu.loadAvg.firstOrNull()
                    ?.let { Formatters.decimal(it, 1) } ?: "-",
                subtitle = stats.cpu.loadAvg.drop(1)
                    .joinToString(" · ") { Formatters.decimal(it, 1) },
                modifier = Modifier.weight(1f),
                onClick = { onOpenDetail(DetailKind.CPU) },
            )
        }

        Text(
            text = stringResource(R.string.chart_cpu_memory_5min),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        val fiveMinutesAgo = System.currentTimeMillis() - 300_000
        val recent = state.buffer.filter { it.timestampMs >= fiveMinutesAgo }
        LineChart(
            series = listOf(
                ChartSeries(
                    values = recent.map { it.cpu },
                    color = ChartCpu,
                    label = stringResource(R.string.chart_legend_cpu),
                ),
                ChartSeries(
                    values = recent.map { it.memory },
                    color = ChartMemory,
                    label = stringResource(R.string.chart_legend_memory),
                ),
            ),
            yMax = 100.0,
            height = 160.dp,
        )

        Button(onClick = onOpenProcesses, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.dashboard_processes))
        }
        UpdatedAgoText(state)
    }
}

@Composable
internal fun ApiVersionNotice(state: DashboardState) {
    val info = state.info ?: return
    val message = when {
        info.apiVersion > KNOWN_API_VERSION -> R.string.update_app
        info.apiVersion < MIN_API_VERSION -> R.string.update_agent
        else -> return
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(message),
            modifier = Modifier.padding(12.dp),
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
internal fun UpdatedAgoText(state: DashboardState) {
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(5_000)
            }
        }
    }
    val last = state.lastUpdatedMs
    Text(
        text = if (last == null) {
            stringResource(R.string.never_updated)
        } else {
            stringResource(
                R.string.updated_ago,
                Formatters.duration(((nowMs - last) / 1000).coerceAtLeast(0)),
            )
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
