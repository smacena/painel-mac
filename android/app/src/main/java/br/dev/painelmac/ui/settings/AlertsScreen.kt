package br.dev.painelmac.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import br.dev.painelmac.R
import br.dev.painelmac.data.local.AppSettings
import br.dev.painelmac.domain.AlertConfig
import br.dev.painelmac.ui.components.SectionTitle
import br.dev.painelmac.ui.components.SwitchRow
import kotlinx.coroutines.launch

// ---------------------------------------------------------------------------
// Alertas
// ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlertsScreen(settings: AppSettings, onBack: () -> Unit) {
    val container = rememberContainer()
    val scope = rememberCoroutineScope()
    val alerts = settings.alerts

    fun save(transform: (AlertConfig) -> AlertConfig) {
        scope.launch { container.settingsStore.updateAlerts(transform) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.alerts_title)) },
                navigationIcon = {
                    TextButton(onClick = onBack) {
                        Text(stringResource(R.string.back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            SwitchRow(
                title = stringResource(R.string.alerts_enabled),
                subtitle = null,
                checked = alerts.enabled,
                onCheckedChange = { value -> save { it.copy(enabled = value) } },
            )
            ThresholdSlider(
                label = stringResource(R.string.alert_cpu),
                value = alerts.cpuThreshold.toInt(),
                range = 50..100,
                enabled = alerts.enabled,
            ) { value -> save { it.copy(cpuThreshold = value.toDouble()) } }
            ThresholdSlider(
                label = stringResource(R.string.alert_memory),
                value = alerts.memoryThreshold.toInt(),
                range = 50..100,
                enabled = alerts.enabled,
            ) { value -> save { it.copy(memoryThreshold = value.toDouble()) } }
            ThresholdSlider(
                label = stringResource(R.string.alert_swap),
                value = alerts.swapThreshold.toInt(),
                range = 10..100,
                enabled = alerts.enabled,
            ) { value -> save { it.copy(swapThreshold = value.toDouble()) } }
            ThresholdSlider(
                label = stringResource(R.string.alert_disk),
                value = alerts.diskThreshold.toInt(),
                range = 50..99,
                enabled = alerts.enabled,
            ) { value -> save { it.copy(diskThreshold = value.toDouble()) } }
            ThresholdSlider(
                label = stringResource(R.string.alert_battery),
                value = alerts.batteryThreshold.toInt(),
                range = 5..50,
                enabled = alerts.enabled,
            ) { value -> save { it.copy(batteryThreshold = value.toDouble()) } }
            SwitchRow(
                title = stringResource(R.string.alert_offline),
                subtitle = stringResource(R.string.alert_offline_hint),
                checked = alerts.offlineEnabled,
                onCheckedChange = { value -> save { it.copy(offlineEnabled = value) } },
                enabled = alerts.enabled,
            )
            SectionTitle(stringResource(R.string.alert_quiet_hours))
            SwitchRow(
                title = stringResource(R.string.alert_quiet_hours),
                subtitle = stringResource(R.string.alert_quiet_hint),
                checked = settings.quietHours.enabled,
                onCheckedChange = { value ->
                    scope.launch {
                        container.settingsStore.updateQuietHours {
                            it.copy(enabled = value)
                        }
                    }
                },
            )
            if (settings.quietHours.enabled) {
                HourStepper(
                    label = stringResource(
                        R.string.alert_quiet_start, settings.quietHours.startHour,
                    ),
                    hour = settings.quietHours.startHour,
                ) { hour ->
                    scope.launch {
                        container.settingsStore.updateQuietHours {
                            it.copy(startHour = hour)
                        }
                    }
                }
                HourStepper(
                    label = stringResource(
                        R.string.alert_quiet_end, settings.quietHours.endHour,
                    ),
                    hour = settings.quietHours.endHour,
                ) { hour ->
                    scope.launch {
                        container.settingsStore.updateQuietHours {
                            it.copy(endHour = hour)
                        }
                    }
                }
            }
            NotificationPermissionRow()
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
internal fun ThresholdSlider(
    label: String,
    value: Int,
    range: IntRange,
    enabled: Boolean,
    onChange: (Int) -> Unit,
) {
    // Valor fora da faixa (config corrompida) nunca chega ao Slider.
    val safeValue = value.coerceIn(range.first, range.last)
    var sliderValue by remember(safeValue) {
        mutableStateOf(safeValue.toFloat())
    }
    Column(modifier = Modifier.padding(vertical = 6.dp)) {
        Row(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(
                    R.string.alert_threshold_percent, sliderValue.toInt(),
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Slider(
            value = sliderValue,
            onValueChange = { sliderValue = it },
            onValueChangeFinished = { onChange(sliderValue.toInt()) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = (range.last - range.first - 1).coerceAtLeast(0),
            enabled = enabled,
        )
    }
}

@Composable
internal fun HourStepper(label: String, hour: Int, onChange: (Int) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f),
        )
        OutlinedButton(onClick = { onChange((hour + 23) % 24) }) {
            val decreaseDescription = stringResource(R.string.hour_decrease)
            Text(
                text = "-",
                modifier = Modifier.semantics {
                    contentDescription = decreaseDescription
                },
            )
        }
        Spacer(modifier = Modifier.padding(horizontal = 4.dp))
        OutlinedButton(onClick = { onChange((hour + 1) % 24) }) {
            val increaseDescription = stringResource(R.string.hour_increase)
            Text(
                text = "+",
                modifier = Modifier.semantics {
                    contentDescription = increaseDescription
                },
            )
        }
    }
}
