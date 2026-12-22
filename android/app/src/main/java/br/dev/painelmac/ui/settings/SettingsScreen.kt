package br.dev.painelmac.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import br.dev.painelmac.BuildConfig
import br.dev.painelmac.PainelMacApp
import br.dev.painelmac.R
import br.dev.painelmac.data.local.AppSettings
import br.dev.painelmac.data.local.ThemeMode
import br.dev.painelmac.domain.ByteUnit
import br.dev.painelmac.service.MonitorService
import br.dev.painelmac.ui.components.SectionTitle
import br.dev.painelmac.ui.components.SwitchRow
import kotlinx.coroutines.launch

@Composable
internal fun rememberContainer() =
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
                        val persisted = container.settingsStore
                            .setMonitorService(value)
                        if (!persisted) return@launch
                        if (value) {
                            if (!MonitorService.start(context)) {
                                // FGS recusado: não deixa config ligada
                                // fingindo que está monitorando.
                                container.settingsStore
                                    .setMonitorService(false)
                                Toast.makeText(
                                    context,
                                    R.string.monitor_start_failed,
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                        } else {
                            // O serviço solta o lease dele no onDestroy;
                            // o lease da tela aberta não é derrubado.
                            MonitorService.stop(context)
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
internal fun NotificationPermissionRow() {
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
internal fun RadioRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(
                selected = selected,
                role = androidx.compose.ui.semantics.Role.RadioButton,
                onClick = onClick,
            )
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(text = label, style = MaterialTheme.typography.bodyLarge)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsLink(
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
