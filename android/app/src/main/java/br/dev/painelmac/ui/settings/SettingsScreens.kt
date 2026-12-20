package br.dev.painelmac.ui.settings

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import br.dev.painelmac.BuildConfig
import br.dev.painelmac.PainelMacApp
import br.dev.painelmac.R
import br.dev.painelmac.data.local.AppSettings
import br.dev.painelmac.data.local.ThemeMode
import br.dev.painelmac.data.model.MacDevice
import br.dev.painelmac.data.model.PairedDeviceDto
import br.dev.painelmac.data.remote.ApiResult
import br.dev.painelmac.data.remote.MacEndpoint
import br.dev.painelmac.diagnostics.DiagLog
import br.dev.painelmac.domain.AlertConfig
import br.dev.painelmac.domain.ByteUnit
import br.dev.painelmac.domain.DisplayModeChoice
import br.dev.painelmac.domain.PhoneClipboardItem
import br.dev.painelmac.domain.PowerProfileChoice
import br.dev.painelmac.domain.PowerProfileSelector
import br.dev.painelmac.service.MonitorService
import br.dev.painelmac.ui.components.SectionTitle
import br.dev.painelmac.ui.components.SwitchRow
import br.dev.painelmac.ui.theme.PainelMacTheme
import kotlinx.coroutines.launch

@Composable
private fun rememberContainer() =
    (LocalContext.current.applicationContext as PainelMacApp).container

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    onBack: () -> Unit,
    onOpenAlerts: () -> Unit,
    onOpenPanelSettings: () -> Unit,
    onOpenClipboardSetup: () -> Unit,
    onOpenPairedDevices: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenAbout: () -> Unit,
) {
    val container = rememberContainer()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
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
            SectionTitle(stringResource(R.string.settings_appearance))
            Text(
                text = stringResource(R.string.settings_theme),
                style = MaterialTheme.typography.bodyLarge,
            )
            ThemeMode.values().forEach { mode ->
                RadioRow(
                    label = stringResource(
                        when (mode) {
                            ThemeMode.SYSTEM -> R.string.theme_system
                            ThemeMode.LIGHT -> R.string.theme_light
                            ThemeMode.DARK -> R.string.theme_dark
                        },
                    ),
                    selected = settings.theme == mode,
                    onClick = {
                        scope.launch { container.settingsStore.setTheme(mode) }
                    },
                )
            }
            Text(
                text = stringResource(R.string.settings_byte_unit),
                style = MaterialTheme.typography.bodyLarge,
            )
            ByteUnit.values().forEach { unit ->
                RadioRow(
                    label = stringResource(
                        when (unit) {
                            ByteUnit.BASE_1024 -> R.string.byte_unit_1024
                            ByteUnit.BASE_1000 -> R.string.byte_unit_1000
                        },
                    ),
                    selected = settings.byteUnit == unit,
                    onClick = {
                        scope.launch { container.settingsStore.setByteUnit(unit) }
                    },
                )
            }
            SwitchRow(
                title = stringResource(R.string.settings_keep_screen_on),
                subtitle = stringResource(
                    R.string.settings_keep_screen_on_hint,
                ),
                checked = settings.keepScreenOn,
                onCheckedChange = { value ->
                    scope.launch {
                        container.settingsStore.setKeepScreenOn(value)
                    }
                },
            )
            SwitchRow(
                title = stringResource(R.string.settings_monitor_service),
                subtitle = stringResource(
                    R.string.settings_monitor_service_hint,
                ),
                checked = settings.monitorService,
                onCheckedChange = { value ->
                    scope.launch {
                        container.settingsStore.setMonitorService(value)
                        if (value) {
                            MonitorService.start(context)
                        } else {
                            MonitorService.stop(context)
                            container.repository.pause()
                        }
                    }
                },
            )
            NotificationPermissionRow()

            SectionTitle(stringResource(R.string.settings_title))
            SettingsLink(
                title = stringResource(R.string.settings_alerts),
                subtitle = stringResource(R.string.settings_alerts_hint),
                onClick = onOpenAlerts,
            )
            SettingsLink(
                title = stringResource(R.string.settings_panel),
                subtitle = stringResource(R.string.settings_panel_hint),
                onClick = onOpenPanelSettings,
            )
            SettingsLink(
                title = stringResource(R.string.settings_clipboard),
                subtitle = stringResource(R.string.settings_clipboard_hint),
                onClick = onOpenClipboardSetup,
            )
            SettingsLink(
                title = stringResource(R.string.settings_paired_devices),
                subtitle = stringResource(
                    R.string.settings_paired_devices_hint,
                ),
                onClick = onOpenPairedDevices,
            )
            SettingsLink(
                title = stringResource(R.string.settings_diagnostics),
                subtitle = stringResource(R.string.settings_diagnostics_hint),
                onClick = onOpenDiagnostics,
            )
            SettingsLink(
                title = stringResource(R.string.settings_about),
                subtitle = BuildConfig.VERSION_NAME,
                onClick = onOpenAbout,
            )
            Text(
                text = stringResource(R.string.settings_widget_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 16.dp),
            )
        }
    }
}

@Composable
private fun NotificationPermissionRow() {
    val context = LocalContext.current
    if (Build.VERSION.SDK_INT < 33) return
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED,
        )
    }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { result -> granted = result }
    if (!granted) {
        Column(modifier = Modifier.padding(vertical = 8.dp)) {
            Text(
                text = stringResource(R.string.notification_permission_needed),
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedButton(
                onClick = {
                    launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
                },
            ) {
                Text(stringResource(R.string.notification_permission_button))
            }
        }
    }
}

@Composable
private fun RadioRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Text(text = label, style = MaterialTheme.typography.bodyLarge)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsLink(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Card(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Alertas
// ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlertsScreen(settings: AppSettings, onBack: () -> Unit) {
    val container = rememberContainer()
    val scope = rememberCoroutineScope()
    val alerts = settings.alerts

    fun save(updated: AlertConfig) {
        scope.launch { container.settingsStore.setAlerts(updated) }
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
                onCheckedChange = { save(alerts.copy(enabled = it)) },
            )
            ThresholdSlider(
                label = stringResource(R.string.alert_cpu),
                value = alerts.cpuThreshold.toInt(),
                range = 50..100,
                enabled = alerts.enabled,
            ) { save(alerts.copy(cpuThreshold = it.toDouble())) }
            ThresholdSlider(
                label = stringResource(R.string.alert_memory),
                value = alerts.memoryThreshold.toInt(),
                range = 50..100,
                enabled = alerts.enabled,
            ) { save(alerts.copy(memoryThreshold = it.toDouble())) }
            ThresholdSlider(
                label = stringResource(R.string.alert_swap),
                value = alerts.swapThreshold.toInt(),
                range = 10..100,
                enabled = alerts.enabled,
            ) { save(alerts.copy(swapThreshold = it.toDouble())) }
            ThresholdSlider(
                label = stringResource(R.string.alert_disk),
                value = alerts.diskThreshold.toInt(),
                range = 50..99,
                enabled = alerts.enabled,
            ) { save(alerts.copy(diskThreshold = it.toDouble())) }
            ThresholdSlider(
                label = stringResource(R.string.alert_battery),
                value = alerts.batteryThreshold.toInt(),
                range = 5..50,
                enabled = alerts.enabled,
            ) { save(alerts.copy(batteryThreshold = it.toDouble())) }
            SwitchRow(
                title = stringResource(R.string.alert_offline),
                subtitle = stringResource(R.string.alert_offline_hint),
                checked = alerts.offlineEnabled,
                onCheckedChange = { save(alerts.copy(offlineEnabled = it)) },
                enabled = alerts.enabled,
            )
            SectionTitle(stringResource(R.string.alert_quiet_hours))
            SwitchRow(
                title = stringResource(R.string.alert_quiet_hours),
                subtitle = stringResource(R.string.alert_quiet_hint),
                checked = settings.quietHours.enabled,
                onCheckedChange = { value ->
                    scope.launch {
                        container.settingsStore.setQuietHours(
                            settings.quietHours.copy(enabled = value),
                        )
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
                        container.settingsStore.setQuietHours(
                            settings.quietHours.copy(startHour = hour),
                        )
                    }
                }
                HourStepper(
                    label = stringResource(
                        R.string.alert_quiet_end, settings.quietHours.endHour,
                    ),
                    hour = settings.quietHours.endHour,
                ) { hour ->
                    scope.launch {
                        container.settingsStore.setQuietHours(
                            settings.quietHours.copy(endHour = hour),
                        )
                    }
                }
            }
            NotificationPermissionRow()
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun ThresholdSlider(
    label: String,
    value: Int,
    range: IntRange,
    enabled: Boolean,
    onChange: (Int) -> Unit,
) {
    var sliderValue by remember(value) { mutableStateOf(value.toFloat()) }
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
private fun HourStepper(label: String, hour: Int, onChange: (Int) -> Unit) {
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
            Text("-")
        }
        Spacer(modifier = Modifier.padding(horizontal = 4.dp))
        OutlinedButton(onClick = { onChange((hour + 1) % 24) }) {
            Text("+")
        }
    }
}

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

    fun save(updated: br.dev.painelmac.data.local.PanelSettings) {
        scope.launch { container.settingsStore.setPanel(updated) }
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
                onCheckedChange = { save(panel.copy(enabled = it)) },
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
                    onClick = { save(panel.copy(displayMode = choice)) },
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
                    onClick = { save(panel.copy(profile = choice)) },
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
                    save(panel.copy(screenOnSeconds = screenOn.toInt()))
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
                onCheckedChange = { save(panel.copy(showWhenLocked = it)) },
            )
            SwitchRow(
                title = stringResource(R.string.panel_lock_task),
                subtitle = stringResource(R.string.panel_lock_task_hint),
                checked = panel.lockTask,
                onCheckedChange = { save(panel.copy(lockTask = it)) },
            )
            SwitchRow(
                title = stringResource(R.string.panel_night),
                subtitle = stringResource(R.string.panel_night_hint),
                checked = panel.nightEnabled,
                onCheckedChange = { save(panel.copy(nightEnabled = it)) },
            )
            if (panel.nightEnabled) {
                HourStepper(
                    label = stringResource(
                        R.string.panel_night_start, panel.nightStartHour,
                    ),
                    hour = panel.nightStartHour,
                ) { save(panel.copy(nightStartHour = it)) }
                HourStepper(
                    label = stringResource(
                        R.string.panel_night_end, panel.nightEndHour,
                    ),
                    hour = panel.nightEndHour,
                ) { save(panel.copy(nightEndHour = it)) }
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

// ---------------------------------------------------------------------------
// Dispositivos pareados
// ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PairedDevicesScreen(
    settings: AppSettings,
    initialMacId: String?,
    onBack: () -> Unit,
    onForgotMac: () -> Unit,
) {
    val container = rememberContainer()
    val scope = rememberCoroutineScope()
    var selectedMacId by rememberSaveable {
        mutableStateOf(initialMacId ?: settings.defaultMac?.id)
    }
    val mac = settings.macById(selectedMacId) ?: settings.defaultMac
    var devices by remember { mutableStateOf<List<PairedDeviceDto>>(emptyList()) }
    var error by rememberSaveable { mutableStateOf(false) }
    var loading by rememberSaveable { mutableStateOf(false) }
    var revokeTarget by remember { mutableStateOf<PairedDeviceDto?>(null) }
    var forgetConfirm by rememberSaveable { mutableStateOf(false) }
    var refreshTick by remember { mutableStateOf(0) }

    LaunchedEffect(mac?.id, refreshTick) {
        if (mac == null) return@LaunchedEffect
        loading = true
        when (val result = container.apiClient.devices(mac)) {
            is ApiResult.Success -> {
                devices = result.data
                error = false
            }
            else -> error = true
        }
        loading = false
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.paired_title)) },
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
            if (settings.macs.size > 1) {
                Text(
                    text = stringResource(R.string.paired_select_mac),
                    style = MaterialTheme.typography.titleMedium,
                )
                settings.macs.forEach { candidate ->
                    RadioRow(
                        label = candidate.name,
                        selected = mac?.id == candidate.id,
                        onClick = { selectedMacId = candidate.id },
                    )
                }
            }
            if (mac == null) {
                Text(stringResource(R.string.panel_no_default_mac))
                return@Column
            }
            if (loading) {
                Text(stringResource(R.string.loading))
            }
            if (error) {
                Text(
                    text = stringResource(R.string.paired_error),
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (!loading && !error && devices.isEmpty()) {
                Text(stringResource(R.string.paired_empty))
            }
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                items(devices, key = { it.deviceId }) { device ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = device.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                if (device.isCurrent) {
                                    Text(
                                        text = stringResource(
                                            R.string.paired_current_badge,
                                        ),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                if (device.createdAt.isNotBlank()) {
                                    Text(
                                        text = stringResource(
                                            R.string.paired_created,
                                            device.createdAt,
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme
                                            .colorScheme.onSurfaceVariant,
                                    )
                                }
                                device.lastSeen?.let { lastSeen ->
                                    Text(
                                        text = stringResource(
                                            R.string.paired_last_seen, lastSeen,
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme
                                            .colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            OutlinedButton(
                                onClick = { revokeTarget = device },
                            ) {
                                Text(stringResource(R.string.paired_revoke))
                            }
                        }
                    }
                }
            }
            OutlinedButton(
                onClick = { forgetConfirm = true },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 16.dp),
            ) {
                Text(stringResource(R.string.paired_forget_mac))
            }
        }
    }

    revokeTarget?.let { device ->
        AlertDialog(
            onDismissRequest = { revokeTarget = null },
            title = {
                Text(stringResource(R.string.paired_revoke_title, device.name))
            },
            text = { Text(stringResource(R.string.paired_revoke_message)) },
            confirmButton = {
                Button(
                    onClick = {
                        revokeTarget = null
                        if (mac != null) {
                            scope.launch {
                                container.apiClient.revokeDevice(
                                    mac, device.deviceId,
                                )
                                if (device.isCurrent) {
                                    container.settingsStore.removeMac(mac.id)
                                    onForgotMac()
                                } else {
                                    refreshTick++
                                }
                            }
                        }
                    },
                ) { Text(stringResource(R.string.paired_revoke)) }
            },
            dismissButton = {
                TextButton(onClick = { revokeTarget = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (forgetConfirm && mac != null) {
        AlertDialog(
            onDismissRequest = { forgetConfirm = false },
            title = {
                Text(stringResource(R.string.paired_forget_title, mac.name))
            },
            text = { Text(stringResource(R.string.paired_forget_message)) },
            confirmButton = {
                Button(
                    onClick = {
                        forgetConfirm = false
                        scope.launch {
                            // Revoga o próprio dispositivo; se o Mac estiver
                            // fora do ar, apaga os dados locais mesmo assim.
                            mac.deviceId?.let { deviceId ->
                                container.apiClient.revokeDevice(mac, deviceId)
                            }
                            container.settingsStore.removeMac(mac.id)
                            onForgotMac()
                        }
                    },
                ) { Text(stringResource(R.string.paired_forget_mac)) }
            },
            dismissButton = {
                TextButton(onClick = { forgetConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

// ---------------------------------------------------------------------------
// Diagnóstico
// ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(settings: AppSettings, onBack: () -> Unit) {
    val container = rememberContainer()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by container.repository.state.collectAsState()
    val logLines by DiagLog.state.collectAsState()
    var latencyMs by rememberSaveable { mutableStateOf<Long?>(null) }
    var measuring by rememberSaveable { mutableStateOf(false) }
    val mac = settings.defaultMac

    fun measure() {
        if (mac == null || measuring) return
        measuring = true
        scope.launch {
            val started = System.currentTimeMillis()
            val result = container.apiClient.health(MacEndpoint.from(mac))
            latencyMs = if (result is ApiResult.Success) {
                System.currentTimeMillis() - started
            } else {
                null
            }
            container.repository.refreshInfo(mac)
            measuring = false
        }
    }
    LaunchedEffect(mac?.id) { measure() }

    val batteryIntent = remember {
        context.registerReceiver(
            null,
            android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        )
    }
    val tabletPercent = run {
        val level = batteryIntent?.getIntExtra(
            android.os.BatteryManager.EXTRA_LEVEL, -1,
        ) ?: -1
        val scale = batteryIntent?.getIntExtra(
            android.os.BatteryManager.EXTRA_SCALE, -1,
        ) ?: -1
        if (level >= 0 && scale > 0) level * 100 / scale else 100
    }
    val tabletPlugged = (batteryIntent?.getIntExtra(
        android.os.BatteryManager.EXTRA_PLUGGED, 0,
    ) ?: 0) != 0
    val selection = PowerProfileSelector.resolve(
        profileChoice = settings.panel.profile,
        displayChoice = settings.panel.displayMode,
        configuredScreenOnSeconds = settings.panel.screenOnSeconds,
        batteryPercent = tabletPercent,
        plugged = tabletPlugged,
        previous = null,
    )
    val profileLabel = stringResource(
        when (selection.profile) {
            br.dev.painelmac.domain.PowerProfile.REALTIME ->
                R.string.panel_profile_realtime
            br.dev.painelmac.domain.PowerProfile.ECONOMY ->
                R.string.panel_profile_economy
            br.dev.painelmac.domain.PowerProfile.MAX_ECONOMY ->
                R.string.panel_profile_max
            br.dev.painelmac.domain.PowerProfile.PROTECTION ->
                R.string.panel_profile_protection
        },
    )
    val connectionLabel = stringResource(
        when (state.connection) {
            br.dev.painelmac.domain.ConnectionState.CONNECTED ->
                R.string.conn_connected
            br.dev.painelmac.domain.ConnectionState.CONNECTING ->
                R.string.conn_connecting
            br.dev.painelmac.domain.ConnectionState.STALE ->
                R.string.conn_stale
            br.dev.painelmac.domain.ConnectionState.DISCONNECTED ->
                R.string.conn_disconnected
            br.dev.painelmac.domain.ConnectionState.UNAUTHORIZED ->
                R.string.conn_unauthorized
        },
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.diagnostics_title)) },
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
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.diag_app_version, BuildConfig.VERSION_NAME))
            Text(
                stringResource(
                    R.string.diag_android_version,
                    Build.VERSION.SDK_INT,
                    Build.VERSION.RELEASE ?: "",
                ),
            )
            Text(
                stringResource(
                    R.string.diag_device,
                    Build.MANUFACTURER ?: "",
                    Build.MODEL ?: "",
                ),
            )
            if (mac == null) {
                Text(
                    text = stringResource(R.string.diag_no_mac),
                    color = MaterialTheme.colorScheme.error,
                )
            } else {
                val info = state.info
                if (info != null) {
                    Text(
                        stringResource(
                            R.string.diag_machine,
                            info.machineName,
                            info.os,
                            info.chip ?: info.arch,
                        ),
                    )
                    Text(
                        stringResource(
                            R.string.diag_agent_version, info.agentVersion,
                        ),
                    )
                    Text(
                        stringResource(R.string.diag_api_version, info.apiVersion),
                    )
                    Text(
                        stringResource(
                            R.string.diag_clipboard_feature,
                            featureLabel(context, info.features.clipboard),
                        ),
                    )
                    Text(
                        stringResource(
                            R.string.diag_clipboard_images_feature,
                            featureLabel(context, info.features.clipboardImages),
                        ),
                    )
                }
                Text(
                    text = latencyMs?.let {
                        stringResource(R.string.diag_latency, it)
                    } ?: stringResource(R.string.diag_latency_unknown),
                )
                OutlinedButton(onClick = { measure() }, enabled = !measuring) {
                    Text(stringResource(R.string.diag_measure))
                }
            }
            Text(
                stringResource(R.string.diag_connection_state, connectionLabel),
            )
            Text(stringResource(R.string.diag_power_profile, profileLabel))

            SectionTitle(stringResource(R.string.diag_log_title))
            if (logLines.isEmpty()) {
                Text(stringResource(R.string.diag_log_empty))
            } else {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = logLines.joinToString("\n"),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = {
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(
                                Intent.EXTRA_SUBJECT,
                                context.getString(R.string.diag_share_subject),
                            )
                            putExtra(Intent.EXTRA_TEXT, DiagLog.exportText())
                        }
                        context.startActivity(
                            Intent.createChooser(
                                share,
                                context.getString(R.string.diag_export_log),
                            ),
                        )
                    },
                ) {
                    Text(stringResource(R.string.diag_export_log))
                }
                OutlinedButton(onClick = { DiagLog.clear() }) {
                    Text(stringResource(R.string.diag_clear_log))
                }
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

private fun featureLabel(context: Context, value: String): String =
    context.getString(
        when (value) {
            "on" -> R.string.enabled
            "unavailable" -> R.string.unavailable
            else -> R.string.disabled
        },
    )

// ---------------------------------------------------------------------------
// Sobre
// ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(onBack: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.about_title)) },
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
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(
                    R.string.about_version, BuildConfig.VERSION_NAME,
                ),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stringResource(R.string.about_text),
                style = MaterialTheme.typography.bodyLarge,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Ativação do teclado de colagem
// ---------------------------------------------------------------------------

class ClipboardSetupActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as PainelMacApp).container
        setContent {
            val settings by container.settingsStore.settings
                .collectAsState(initial = AppSettings())
            PainelMacTheme(themeMode = settings.theme) {
                ClipboardSetupScreen(
                    settings = settings,
                    onBack = { finish() },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ClipboardSetupScreen(settings: AppSettings, onBack: () -> Unit) {
    val container = rememberContainer()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var keyboardEnabled by remember { mutableStateOf(false) }
    var keyboardCurrent by remember { mutableStateOf(false) }
    var showManualHint by rememberSaveable { mutableStateOf(false) }
    var clipboardFeature by rememberSaveable { mutableStateOf<String?>(null) }
    var testText by rememberSaveable { mutableStateOf("") }
    var pinned by remember { mutableStateOf<List<PhoneClipboardItem>>(emptyList()) }
    var clearPhoneConfirm by rememberSaveable { mutableStateOf(false) }

    fun refreshStates() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE)
            as? InputMethodManager
        keyboardEnabled = imm?.enabledInputMethodList?.any {
            it.packageName == context.packageName
        } ?: false
        val defaultIme = Settings.Secure.getString(
            context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD,
        ).orEmpty()
        keyboardCurrent = defaultIme.startsWith(context.packageName)
        scope.launch {
            pinned = container.phoneHistoryStore.pinnedItems()
            val mac = settings.defaultMac
            clipboardFeature = if (mac == null) {
                null
            } else {
                when (val info = container.apiClient.info(mac)) {
                    is ApiResult.Success -> info.data.features.clipboard
                    else -> null
                }
            }
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshStates()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        refreshStates()
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.clipboard_setup_title)) },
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
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StepCard(
                title = stringResource(R.string.clipboard_step1_title),
                hint = stringResource(R.string.clipboard_step1_hint),
                done = keyboardEnabled,
            ) {
                Button(
                    onClick = {
                        try {
                            context.startActivity(
                                Intent(Settings.ACTION_INPUT_METHOD_SETTINGS),
                            )
                        } catch (error: Exception) {
                            // Fire OS pode não ter essa tela: caminho manual.
                            showManualHint = true
                        }
                    },
                ) {
                    Text(stringResource(R.string.clipboard_step1_button))
                }
                if (showManualHint) {
                    Text(
                        text = stringResource(R.string.clipboard_step1_manual),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            StepCard(
                title = stringResource(R.string.clipboard_step2_title),
                hint = stringResource(R.string.clipboard_step2_hint),
                done = keyboardCurrent,
            ) {
                Button(
                    onClick = {
                        val imm = context.getSystemService(
                            Context.INPUT_METHOD_SERVICE,
                        ) as? InputMethodManager
                        imm?.showInputMethodPicker()
                    },
                ) {
                    Text(stringResource(R.string.clipboard_step2_button))
                }
            }
            StepCard(
                title = stringResource(R.string.clipboard_step3_title),
                hint = stringResource(R.string.clipboard_step3_hint),
                done = clipboardFeature == "on",
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.clipboard_command),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = {
                            val clipboard = context.getSystemService(
                                Context.CLIPBOARD_SERVICE,
                            ) as? ClipboardManager
                            val command = context.getString(
                                R.string.clipboard_command,
                            )
                            clipboard?.setPrimaryClip(
                                ClipData.newPlainText(
                                    context.getString(R.string.app_name),
                                    command,
                                ),
                            )
                            Toast.makeText(
                                context,
                                context.getString(R.string.copied),
                                Toast.LENGTH_SHORT,
                            ).show()
                        },
                    ) {
                        Text(stringResource(R.string.copy))
                    }
                }
                Text(
                    text = stringResource(
                        R.string.clipboard_state_label,
                        clipboardFeature?.let { featureLabel(context, it) }
                            ?: stringResource(R.string.unknown),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            SectionTitle(stringResource(R.string.clipboard_test_title))
            OutlinedTextField(
                value = testText,
                onValueChange = { testText = it },
                label = { Text(stringResource(R.string.clipboard_test_hint)) },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
            )
            Text(
                text = stringResource(R.string.clipboard_transparency),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            SectionTitle(stringResource(R.string.settings_clipboard))
            SwitchRow(
                title = stringResource(R.string.clipboard_panel_enabled),
                subtitle = null,
                checked = settings.clipboard.panelEnabled,
                onCheckedChange = { value ->
                    scope.launch {
                        container.settingsStore.setClipboard(
                            settings.clipboard.copy(panelEnabled = value),
                        )
                    }
                },
            )
            SwitchRow(
                title = stringResource(R.string.clipboard_capture_phone),
                subtitle = stringResource(
                    R.string.clipboard_capture_phone_hint,
                ),
                checked = settings.clipboard.capturePhone,
                onCheckedChange = { value ->
                    scope.launch {
                        container.settingsStore.setClipboard(
                            settings.clipboard.copy(capturePhone = value),
                        )
                    }
                },
            )
            var heightDp by remember(settings.clipboard.panelHeightDp) {
                mutableStateOf(settings.clipboard.panelHeightDp.toFloat())
            }
            Text(
                text = stringResource(
                    R.string.clipboard_panel_height, heightDp.toInt(),
                ),
                style = MaterialTheme.typography.bodyLarge,
            )
            Slider(
                value = heightDp,
                onValueChange = { heightDp = it },
                onValueChangeFinished = {
                    scope.launch {
                        container.settingsStore.setClipboard(
                            settings.clipboard.copy(
                                panelHeightDp = heightDp.toInt(),
                            ),
                        )
                    }
                },
                valueRange = 280f..420f,
                steps = 13,
            )
            OutlinedButton(onClick = { clearPhoneConfirm = true }) {
                Text(stringResource(R.string.clipboard_clear_phone))
            }

            SectionTitle(
                stringResource(R.string.clipboard_manage_pinned, pinned.size),
            )
            if (pinned.isEmpty()) {
                Text(stringResource(R.string.clipboard_no_pinned))
            } else {
                pinned.forEach { item ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = item.text,
                                maxLines = 3,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = {
                                    scope.launch {
                                        container.phoneHistoryStore
                                            .removePinned(item.id)
                                        pinned = container.phoneHistoryStore
                                            .pinnedItems()
                                    }
                                },
                            ) {
                                Text(stringResource(R.string.delete))
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    if (clearPhoneConfirm) {
        AlertDialog(
            onDismissRequest = { clearPhoneConfirm = false },
            title = {
                Text(stringResource(R.string.clipboard_clear_phone_title))
            },
            text = {
                Text(stringResource(R.string.clipboard_clear_phone_message))
            },
            confirmButton = {
                Button(
                    onClick = {
                        clearPhoneConfirm = false
                        scope.launch {
                            container.phoneHistoryStore.clearPhone()
                        }
                    },
                ) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = {
                TextButton(onClick = { clearPhoneConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun StepCard(
    title: String,
    hint: String,
    done: Boolean,
    content: @Composable () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = stringResource(
                        if (done) R.string.clipboard_done
                        else R.string.clipboard_pending,
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (done) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            Text(
                text = hint,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            content()
        }
    }
}
