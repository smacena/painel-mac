package br.dev.painelmac.ui.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import br.dev.painelmac.data.model.ProcessDto
import br.dev.painelmac.data.remote.ApiResult
import br.dev.painelmac.domain.Dedupe
import br.dev.painelmac.domain.Formatters
import br.dev.painelmac.domain.StreamConsumer
import br.dev.painelmac.ui.components.EmptyState
import br.dev.painelmac.ui.components.percentColor
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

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
internal fun ProcessRow(process: ProcessDto, settings: AppSettings) {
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
