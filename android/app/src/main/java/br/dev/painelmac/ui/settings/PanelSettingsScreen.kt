package br.dev.painelmac.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import br.dev.painelmac.R
import br.dev.painelmac.data.local.AppSettings
import br.dev.painelmac.data.model.MacDevice
import br.dev.painelmac.domain.DisplayModeChoice
import br.dev.painelmac.domain.PowerProfileChoice
import br.dev.painelmac.ui.components.SectionTitle
import br.dev.painelmac.ui.components.SwitchRow
import kotlinx.coroutines.launch

// ---------------------------------------------------------------------------
// Modo painel e energia (configurações)
// ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PanelSettingsScreen(
    settings: AppSettings,
    onBack: () -> Unit,
    onOpenPanel: (MacDevice) -> Unit,
) {
    val container = rememberContainer()
    val scope = rememberCoroutineScope()
    val panel = settings.panel

    fun save(
        transform: (br.dev.painelmac.data.local.PanelSettings) ->
            br.dev.painelmac.data.local.PanelSettings,
    ) {
        scope.launch { container.settingsStore.updatePanel(transform) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.panel_settings_title)) },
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
                title = stringResource(R.string.panel_enabled),
                subtitle = stringResource(R.string.panel_enabled_hint),
                checked = panel.enabled,
                onCheckedChange = { value -> save { it.copy(enabled = value) } },
            )
            SectionTitle(stringResource(R.string.panel_display_mode))
            DisplayModeChoice.values().forEach { choice ->
                RadioRow(
                    label = stringResource(
                        when (choice) {
                            DisplayModeChoice.AUTO -> R.string.panel_display_auto
                            DisplayModeChoice.ALWAYS_VISIBLE ->
                                R.string.panel_display_always
                            DisplayModeChoice.ON_DEMAND ->
                                R.string.panel_display_on_demand
                        },
                    ),
                    selected = panel.displayMode == choice,
                    onClick = { save { it.copy(displayMode = choice) } },
                )
            }
            SectionTitle(stringResource(R.string.panel_profile))
            PowerProfileChoice.values().forEach { choice ->
                RadioRow(
                    label = stringResource(
                        when (choice) {
                            PowerProfileChoice.AUTO -> R.string.panel_profile_auto
                            PowerProfileChoice.REALTIME ->
                                R.string.panel_profile_realtime
                            PowerProfileChoice.ECONOMY ->
                                R.string.panel_profile_economy
                            PowerProfileChoice.MAX_ECONOMY ->
                                R.string.panel_profile_max
                            PowerProfileChoice.PROTECTION ->
                                R.string.panel_profile_protection
                        },
                    ),
                    selected = panel.profile == choice,
                    onClick = { save { it.copy(profile = choice) } },
                )
            }
            var screenOn by remember(panel.screenOnSeconds) {
                mutableStateOf(panel.screenOnSeconds.toFloat())
            }
            Text(
                text = stringResource(
                    R.string.panel_screen_on_seconds, screenOn.toInt(),
                ),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(top = 12.dp),
            )
            Slider(
                value = screenOn,
                onValueChange = { screenOn = it },
                onValueChangeFinished = {
                    save { it.copy(screenOnSeconds = screenOn.toInt()) }
                },
                valueRange = 15f..300f,
                steps = 18,
            )
            SwitchRow(
                title = stringResource(R.string.panel_show_when_locked),
                subtitle = stringResource(
                    R.string.panel_show_when_locked_hint,
                ),
                checked = panel.showWhenLocked,
                onCheckedChange = { value -> save { it.copy(showWhenLocked = value) } },
            )
            SwitchRow(
                title = stringResource(R.string.panel_lock_task),
                subtitle = stringResource(R.string.panel_lock_task_hint),
                checked = panel.lockTask,
                onCheckedChange = { value -> save { it.copy(lockTask = value) } },
            )
            SwitchRow(
                title = stringResource(R.string.panel_night),
                subtitle = stringResource(R.string.panel_night_hint),
                checked = panel.nightEnabled,
                onCheckedChange = { value -> save { it.copy(nightEnabled = value) } },
            )
            if (panel.nightEnabled) {
                HourStepper(
                    label = stringResource(
                        R.string.panel_night_start, panel.nightStartHour,
                    ),
                    hour = panel.nightStartHour,
                ) { hour -> save { it.copy(nightStartHour = hour) } }
                HourStepper(
                    label = stringResource(
                        R.string.panel_night_end, panel.nightEndHour,
                    ),
                    hour = panel.nightEndHour,
                ) { hour -> save { it.copy(nightEndHour = hour) } }
            }
            Spacer(modifier = Modifier.height(16.dp))
            val defaultMac = settings.defaultMac
            if (defaultMac == null) {
                Text(
                    text = stringResource(R.string.panel_no_default_mac),
                    color = MaterialTheme.colorScheme.error,
                )
            } else {
                Button(
                    onClick = { onOpenPanel(defaultMac) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.panel_open_now))
                }
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}
