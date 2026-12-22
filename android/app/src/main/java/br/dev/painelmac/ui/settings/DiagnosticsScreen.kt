package br.dev.painelmac.ui.settings

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import br.dev.painelmac.BuildConfig
import br.dev.painelmac.R
import br.dev.painelmac.data.local.AppSettings
import br.dev.painelmac.data.remote.ApiResult
import br.dev.painelmac.data.remote.MacEndpoint
import br.dev.painelmac.diagnostics.DiagLog
import br.dev.painelmac.domain.PowerProfileSelector
import br.dev.painelmac.ui.components.SectionTitle
import kotlinx.coroutines.launch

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
    // Nada de rememberSaveable: measuring salvo restaurava "preso" após
    // rotação/processo sem job nenhum rodando.
    var latencyMs by remember { mutableStateOf<Long?>(null) }
    var measuring by remember { mutableStateOf(false) }
    var measuringMacId by remember { mutableStateOf<String?>(null) }
    val mac = settings.defaultMac

    fun measure() {
        val targetMac = mac ?: return
        if (measuring && measuringMacId == targetMac.id) return
        measuring = true
        measuringMacId = targetMac.id
        scope.launch {
            try {
                val started = System.currentTimeMillis()
                val result = container.apiClient.health(
                    MacEndpoint.from(targetMac),
                )
                // Resultado de outro Mac (trocou no meio) é descartado.
                if (measuringMacId == targetMac.id) {
                    latencyMs = if (result is ApiResult.Success) {
                        System.currentTimeMillis() - started
                    } else {
                        null
                    }
                }
                container.repository.refreshInfo(targetMac)
            } finally {
                if (measuringMacId == targetMac.id) {
                    measuring = false
                    measuringMacId = null
                }
            }
        }
    }
    LaunchedEffect(mac?.id) {
        latencyMs = null
        measure()
    }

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
                // Info só se é deste Mac: estado do stream pode ser de outro.
                val info = state.info?.takeIf { state.mac?.id == mac.id }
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
                stringResource(
                    R.string.diag_connection_state,
                    if (mac != null && state.mac?.id == mac.id) {
                        connectionLabel
                    } else {
                        stringResource(R.string.unknown)
                    },
                ),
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

internal fun featureLabel(context: Context, value: String): String =
    context.getString(
        when (value) {
            "on" -> R.string.enabled
            "unavailable" -> R.string.unavailable
            else -> R.string.disabled
        },
    )
