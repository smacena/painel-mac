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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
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
import br.dev.painelmac.PainelMacApp
import br.dev.painelmac.R
import br.dev.painelmac.data.local.AppSettings
import br.dev.painelmac.data.model.KNOWN_API_VERSION
import br.dev.painelmac.data.model.MIN_API_VERSION
import br.dev.painelmac.data.model.MacDevice
import br.dev.painelmac.data.model.ProcessDto
import br.dev.painelmac.data.remote.ApiResult
import br.dev.painelmac.data.repository.DashboardState
import br.dev.painelmac.domain.ConnectionState
import br.dev.painelmac.domain.Dedupe
import br.dev.painelmac.domain.DisplayMode
import br.dev.painelmac.domain.Formatters
import br.dev.painelmac.domain.PollingScheduler
import br.dev.painelmac.domain.PowerProfile
import br.dev.painelmac.domain.PowerProfileSelector
import br.dev.painelmac.domain.PowerSelection
import br.dev.painelmac.domain.StreamConsumer
import br.dev.painelmac.ui.components.ChartSeries
import br.dev.painelmac.ui.components.ConnectionChip
import br.dev.painelmac.ui.components.EmptyState
import br.dev.painelmac.ui.components.GaugeView
import br.dev.painelmac.ui.components.LineChart
import br.dev.painelmac.ui.components.MetricCard
import br.dev.painelmac.ui.components.PercentBar
import br.dev.painelmac.ui.components.gaugeColor
import br.dev.painelmac.ui.components.percentColor
import br.dev.painelmac.ui.theme.ChartCpu
import br.dev.painelmac.ui.theme.ChartDown
import br.dev.painelmac.ui.theme.ChartMemory
import br.dev.painelmac.ui.theme.ChartUp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay

enum class DetailKind { CPU, MEMORY, DISK, NETWORK }

/**
 * Estado global do repositório só vale para a tela se for do Mac dela:
 * estatística/buffer/conexão de outro Mac nunca aparece aqui (troca de
 * Mac, serviço em outro Mac, lease atrasado).
 */
private fun DashboardState.forMac(mac: MacDevice): DashboardState =
    if (this.mac?.id == mac.id) {
        this
    } else {
        DashboardState(mac = mac, connection = ConnectionState.CONNECTING)
    }

@Composable
private fun rememberContainer() =
    (LocalContext.current.applicationContext as PainelMacApp).container

/**
 * Segura o lease do stream enquanto a tela está na composição. Liberar na
 * saída usa a graça do repositório (rotação/troca de tela não reinicia);
 * desabilitar (proteção/sob demanda) libera na hora.
 */
@Composable
private fun StreamLeaseEffect(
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
private fun KeepScreenOnEffect(enabled: Boolean) {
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
                    ConnectionChip(state.connection)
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
private fun DashboardContent(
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
                message = if (state.connection == ConnectionState.DISCONNECTED) {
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
private fun ApiVersionNotice(state: DashboardState) {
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
private fun UpdatedAgoText(state: DashboardState) {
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

// ---------------------------------------------------------------------------
// Detalhes
// ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetailScreen(
    mac: MacDevice,
    kind: DetailKind,
    settings: AppSettings,
    onBack: () -> Unit,
) {
    val container = rememberContainer()
    val rawState by container.repository.state.collectAsState()
    val state = rawState.forMac(mac)
    StreamLeaseEffect(StreamConsumer.DASHBOARD, mac, intervalSeconds = 1)
    var windowMinutes by rememberSaveable { mutableIntStateOf(5) }
    var historySeries by remember {
        mutableStateOf<List<Pair<List<Double>, List<Double>>>>(emptyList())
    }
    var historyError by rememberSaveable { mutableStateOf(false) }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(mac.id, kind, windowMinutes, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
        historyError = false
        if (windowMinutes > 5) {
            when (val result = container.repository.fetchHistory(
                mac, windowMinutes * 60,
            )) {
                is ApiResult.Success -> {
                    val points = result.data.points
                    historySeries = listOf(
                        when (kind) {
                            DetailKind.CPU -> points.map { it.cpu } to
                                points.map { it.mem }
                            DetailKind.MEMORY -> points.map { it.mem } to
                                points.map { it.swap }
                            DetailKind.DISK -> points.map { it.disk } to
                                emptyList()
                            DetailKind.NETWORK -> points.map { it.netDown } to
                                points.map { it.netUp }
                        },
                    )
                }
                else -> historyError = true
            }
        }
        }
    }

    val titleRes = when (kind) {
        DetailKind.CPU -> R.string.detail_cpu_title
        DetailKind.MEMORY -> R.string.detail_memory_title
        DetailKind.DISK -> R.string.detail_disk_title
        DetailKind.NETWORK -> R.string.detail_network_title
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(titleRes)) },
                navigationIcon = {
                    TextButton(onClick = onBack) {
                        Text(stringResource(R.string.back))
                    }
                },
                actions = { ConnectionChip(state.connection) },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            WindowSelector(windowMinutes) { windowMinutes = it }
            if (historyError) {
                Text(
                    text = stringResource(R.string.history_error),
                    color = MaterialTheme.colorScheme.error,
                )
            }
            val series = detailSeries(
                kind, state, windowMinutes, historySeries,
            )
            LineChart(
                series = series,
                yMax = if (kind == DetailKind.NETWORK) null else 100.0,
                height = 200.dp,
            )
            val stats = state.stats
            if (stats == null) {
                EmptyState(
                    title = stringResource(R.string.dashboard_no_data),
                    message = stringResource(R.string.dashboard_offline_hint),
                )
                return@Column
            }
            when (kind) {
                DetailKind.CPU -> CpuDetail(stats)
                DetailKind.MEMORY -> MemoryDetail(stats, settings)
                DetailKind.DISK -> DiskDetail(stats, settings)
                DetailKind.NETWORK -> NetworkDetail(stats, settings)
            }
        }
    }
}

@Composable
private fun detailSeries(
    kind: DetailKind,
    state: DashboardState,
    windowMinutes: Int,
    historySeries: List<Pair<List<Double>, List<Double>>>,
): List<ChartSeries> {
    val cpuLabel = stringResource(R.string.chart_legend_cpu)
    val memoryLabel = stringResource(R.string.chart_legend_memory)
    val diskLabel = stringResource(R.string.metric_disk)
    val swapLabel = stringResource(R.string.metric_swap)
    val downLabel = stringResource(R.string.chart_legend_down)
    val upLabel = stringResource(R.string.chart_legend_up)

    if (windowMinutes > 5) {
        val pair = historySeries.firstOrNull()
            ?: return emptyList()
        return when (kind) {
            DetailKind.CPU -> listOf(
                ChartSeries(pair.first, ChartCpu, cpuLabel),
                ChartSeries(pair.second, ChartMemory, memoryLabel),
            )
            DetailKind.MEMORY -> listOf(
                ChartSeries(pair.first, ChartMemory, memoryLabel),
                ChartSeries(pair.second, ChartUp, swapLabel),
            )
            DetailKind.DISK -> listOf(
                ChartSeries(pair.first, ChartCpu, diskLabel),
            )
            DetailKind.NETWORK -> listOf(
                ChartSeries(pair.first, ChartDown, downLabel),
                ChartSeries(pair.second, ChartUp, upLabel),
            )
        }
    }
    val since = System.currentTimeMillis() - windowMinutes * 60_000L
    val points = state.buffer.filter { it.timestampMs >= since }
    return when (kind) {
        DetailKind.CPU -> listOf(
            ChartSeries(points.map { it.cpu }, ChartCpu, cpuLabel),
            ChartSeries(points.map { it.memory }, ChartMemory, memoryLabel),
        )
        DetailKind.MEMORY -> listOf(
            ChartSeries(points.map { it.memory }, ChartMemory, memoryLabel),
            ChartSeries(points.map { it.swap }, ChartUp, swapLabel),
        )
        DetailKind.DISK -> listOf(
            ChartSeries(points.map { it.disk }, ChartCpu, diskLabel),
        )
        DetailKind.NETWORK -> listOf(
            ChartSeries(points.map { it.netDown }, ChartDown, downLabel),
            ChartSeries(points.map { it.netUp }, ChartUp, upLabel),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WindowSelector(selectedMinutes: Int, onSelect: (Int) -> Unit) {
    val options = listOf(
        1 to R.string.window_1min,
        5 to R.string.window_5min,
        15 to R.string.window_15min,
        60 to R.string.window_60min,
    )
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        options.forEachIndexed { index, (minutes, labelRes) ->
            SegmentedButton(
                selected = selectedMinutes == minutes,
                onClick = { onSelect(minutes) },
                shape = SegmentedButtonDefaults.itemShape(
                    index = index, count = options.size,
                ),
            ) {
                Text(stringResource(labelRes))
            }
        }
    }
}

@Composable
private fun CpuDetail(stats: br.dev.painelmac.data.model.StatsDto) {
    Text(
        text = stringResource(R.string.cpu_per_core),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
    stats.cpu.perCore.forEachIndexed { index, percent ->
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.cpu_core_label, index + 1),
                modifier = Modifier.padding(end = 4.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
            PercentBar(
                percent = percent,
                color = percentColor(percent),
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(
                    R.string.percent_value,
                    Formatters.percent(percent, decimals = 1),
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
    val load = stats.cpu.loadAvg
    if (load.size >= 3) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MetricCard(
                title = stringResource(R.string.load_1),
                value = Formatters.decimal(load[0], 2),
                subtitle = "",
                modifier = Modifier.weight(1f),
            )
            MetricCard(
                title = stringResource(R.string.load_5),
                value = Formatters.decimal(load[1], 2),
                subtitle = "",
                modifier = Modifier.weight(1f),
            )
            MetricCard(
                title = stringResource(R.string.load_15),
                value = Formatters.decimal(load[2], 2),
                subtitle = "",
                modifier = Modifier.weight(1f),
            )
        }
    }
    stats.cpu.freqMhz?.let { freq ->
        Text(
            text = stringResource(
                R.string.cpu_frequency, Formatters.decimal(freq, 0),
            ),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun MemoryDetail(
    stats: br.dev.painelmac.data.model.StatsDto,
    settings: AppSettings,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        MetricCard(
            title = stringResource(R.string.memory_used),
            value = Formatters.bytes(stats.memory.used, settings.byteUnit),
            subtitle = stringResource(
                R.string.percent_value,
                Formatters.percent(stats.memory.percent, decimals = 1),
            ),
            modifier = Modifier.weight(1f),
        )
        MetricCard(
            title = stringResource(R.string.memory_available),
            value = Formatters.bytes(stats.memory.available, settings.byteUnit),
            subtitle = "",
            modifier = Modifier.weight(1f),
        )
        MetricCard(
            title = stringResource(R.string.memory_total),
            value = Formatters.bytes(stats.memory.total, settings.byteUnit),
            subtitle = "",
            modifier = Modifier.weight(1f),
        )
    }
    Text(
        text = stringResource(R.string.metric_swap),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
    PercentBar(
        percent = stats.memory.swapPercent,
        color = percentColor(stats.memory.swapPercent),
    )
    Text(
        text = if (stats.memory.swapTotal > 0) {
            stringResource(
                R.string.used_of_total,
                Formatters.bytes(stats.memory.swapUsed, settings.byteUnit),
                Formatters.bytes(stats.memory.swapTotal, settings.byteUnit),
            )
        } else {
            stringResource(R.string.swap_none)
        },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun DiskDetail(
    stats: br.dev.painelmac.data.model.StatsDto,
    settings: AppSettings,
) {
    stats.disks.forEach { disk ->
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = disk.label.ifBlank { disk.mount },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    if (disk.primary) {
                        Text(
                            text = stringResource(R.string.disk_primary_badge),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                Text(
                    text = disk.mount,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                PercentBar(
                    percent = disk.percent,
                    color = percentColor(disk.percent),
                )
                Text(
                    text = stringResource(
                        R.string.used_of_total,
                        Formatters.bytes(disk.used, settings.byteUnit),
                        Formatters.bytes(disk.total, settings.byteUnit),
                    ) + " · " + stringResource(
                        R.string.free_space,
                        Formatters.bytes(disk.free, settings.byteUnit),
                    ) + " · " + stringResource(
                        R.string.percent_value,
                        Formatters.percent(disk.percent, decimals = 1),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun NetworkDetail(
    stats: br.dev.painelmac.data.model.StatsDto,
    settings: AppSettings,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        MetricCard(
            title = stringResource(R.string.chart_legend_down),
            value = Formatters.rate(stats.displayDownloadBps, settings.byteUnit),
            subtitle = stringResource(
                R.string.network_total_recv,
            ) + ": " + Formatters.bytes(stats.network.bytesRecv, settings.byteUnit),
            modifier = Modifier.weight(1f),
        )
        MetricCard(
            title = stringResource(R.string.chart_legend_up),
            value = Formatters.rate(stats.displayUploadBps, settings.byteUnit),
            subtitle = stringResource(
                R.string.network_total_sent,
            ) + ": " + Formatters.bytes(stats.network.bytesSent, settings.byteUnit),
            modifier = Modifier.weight(1f),
        )
    }
}

// ---------------------------------------------------------------------------
// Processos
// ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProcessesScreen(
    mac: MacDevice,
    settings: AppSettings,
    onBack: () -> Unit,
) {
    val container = rememberContainer()
    // Processos segura o lease do dashboard: stream/alertas continuam e a
    // suspensão em segundo plano vale também aqui.
    StreamLeaseEffect(StreamConsumer.DASHBOARD, mac, intervalSeconds = 1)
    var sort by rememberSaveable { mutableStateOf("cpu") }
    var query by rememberSaveable { mutableStateOf("") }
    var processes by remember { mutableStateOf<List<ProcessDto>>(emptyList()) }
    var error by rememberSaveable { mutableStateOf(false) }
    var refreshTick by remember { mutableIntStateOf(0) }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(mac.id, sort, refreshTick, lifecycleOwner) {
        // Sem rede com a tela apagada/em segundo plano.
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                when (val result = container.repository.fetchProcesses(mac, sort)) {
                    is ApiResult.Success -> {
                        // pid duplicado do agente derrubaria a LazyColumn.
                        processes = Dedupe.by(result.data.processes) { it.pid }
                        error = false
                    }
                    else -> error = true
                }
                delay(3_000)
            }
        }
    }

    val filtered = processes.filter {
        query.isBlank() || it.name.contains(query, ignoreCase = true)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.processes_title)) },
                navigationIcon = {
                    TextButton(onClick = onBack) {
                        Text(stringResource(R.string.back))
                    }
                },
                actions = {
                    TextButton(onClick = { refreshTick++ }) {
                        Text(stringResource(R.string.refresh))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = sort == "cpu",
                    onClick = { sort = "cpu" },
                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                ) {
                    Text(stringResource(R.string.processes_sort_cpu))
                }
                SegmentedButton(
                    selected = sort == "memory",
                    onClick = { sort = "memory" },
                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                ) {
                    Text(stringResource(R.string.processes_sort_memory))
                }
            }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text(stringResource(R.string.processes_search_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (error) {
                Text(
                    text = stringResource(R.string.processes_error),
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (filtered.isEmpty() && !error) {
                EmptyState(
                    title = stringResource(R.string.processes_empty),
                    message = stringResource(R.string.processes_read_only),
                )
            }
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                items(filtered, key = { it.pid }) { process ->
                    ProcessRow(process, settings)
                }
            }
            Text(
                text = stringResource(R.string.processes_read_only),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 12.dp),
            )
        }
    }
}

@Composable
private fun ProcessRow(process: ProcessDto, settings: AppSettings) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = process.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
                Text(
                    text = stringResource(R.string.process_pid, process.pid) +
                        if (!process.user.isNullOrBlank()) {
                            " · " + stringResource(
                                R.string.process_user, process.user,
                            )
                        } else {
                            ""
                        },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = stringResource(
                        R.string.percent_value,
                        Formatters.percent(process.cpuPercent, decimals = 1),
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                    color = percentColor(process.cpuPercent),
                )
                Text(
                    text = Formatters.bytes(
                        process.memoryBytes, settings.byteUnit,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Modo painel dedicado
// ---------------------------------------------------------------------------

data class TabletBattery(val percent: Int, val plugged: Boolean)

@Composable
private fun rememberTabletBattery(): TabletBattery {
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
                ConnectionChip(state.connection)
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
private fun PanelFact(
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
