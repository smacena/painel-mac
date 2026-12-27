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
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import br.dev.painelmac.R
import br.dev.painelmac.data.local.AppSettings
import br.dev.painelmac.data.model.MacDevice
import br.dev.painelmac.data.remote.ApiResult
import br.dev.painelmac.data.repository.DashboardState
import br.dev.painelmac.domain.Formatters
import br.dev.painelmac.domain.StreamConsumer
import br.dev.painelmac.ui.components.ChartSeries
import br.dev.painelmac.ui.components.ConnectionChip
import br.dev.painelmac.ui.components.EmptyState
import br.dev.painelmac.ui.components.LineChart
import br.dev.painelmac.ui.components.MetricCard
import br.dev.painelmac.ui.components.PercentBar
import br.dev.painelmac.ui.components.percentColor
import br.dev.painelmac.ui.theme.ChartCpu
import br.dev.painelmac.ui.theme.ChartDown
import br.dev.painelmac.ui.theme.ChartMemory
import br.dev.painelmac.ui.theme.ChartUp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

enum class DetailKind { CPU, MEMORY, DISK, NETWORK }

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
                actions = {
                    ConnectionChip(
                        state.connection,
                        certificateChanged = state.certificateChanged,
                    )
                },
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
internal fun detailSeries(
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
internal fun WindowSelector(selectedMinutes: Int, onSelect: (Int) -> Unit) {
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
internal fun CpuDetail(stats: br.dev.painelmac.data.model.StatsDto) {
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
internal fun MemoryDetail(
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
internal fun DiskDetail(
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
internal fun NetworkDetail(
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
