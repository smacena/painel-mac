package br.dev.painelmac.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import br.dev.painelmac.R
import br.dev.painelmac.data.local.AppSettings
import br.dev.painelmac.data.model.PairedDeviceDto
import br.dev.painelmac.data.remote.ApiResult
import br.dev.painelmac.domain.Dedupe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedMacId by rememberSaveable {
        mutableStateOf(initialMacId ?: settings.defaultMac?.id)
    }
    val mac = settings.macById(selectedMacId) ?: settings.defaultMac
    // Lista associada ao Mac dono: trocar de Mac limpa na hora e resultado
    // atrasado de outro Mac nunca é exibido/revogado aqui.
    var devicesMacId by remember { mutableStateOf<String?>(null) }
    var devicesRaw by remember {
        mutableStateOf<List<PairedDeviceDto>>(emptyList())
    }
    val devices = if (devicesMacId == mac?.id) devicesRaw else emptyList()
    var error by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var revokeTarget by remember { mutableStateOf<PairedDeviceDto?>(null) }
    var revokeTargetMacId by remember { mutableStateOf<String?>(null) }
    var forgetConfirm by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var forgetLocalOnlyConfirm by remember { mutableStateOf(false) }
    var refreshTick by remember { mutableStateOf(0) }

    LaunchedEffect(mac?.id) {
        // Troca de Mac: nada do anterior fica na tela.
        devicesRaw = emptyList()
        devicesMacId = mac?.id
        error = false
        revokeTarget = null
        revokeTargetMacId = null
        forgetConfirm = false
        forgetLocalOnlyConfirm = false
        actionError = null
    }
    LaunchedEffect(mac?.id, refreshTick) {
        val targetMac = mac ?: return@LaunchedEffect
        loading = true
        when (val result = container.apiClient.devices(targetMac)) {
            is ApiResult.Success -> {
                if (devicesMacId == targetMac.id) {
                    // deviceId duplicado/vazio derrubaria a LazyColumn.
                    devicesRaw = Dedupe.by(result.data) { it.deviceId }
                    error = false
                }
            }
            else -> if (devicesMacId == targetMac.id) error = true
        }
        if (devicesMacId == targetMac.id) loading = false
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
            actionError?.let { message ->
                Text(
                    text = message,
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
                                onClick = {
                                    revokeTarget = device
                                    revokeTargetMacId = mac.id
                                },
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
                        val targetMacId = revokeTargetMacId
                        revokeTarget = null
                        revokeTargetMacId = null
                        // Revoga no Mac dono capturado, em escopo de
                        // aplicação: sair da tela não cancela no meio.
                        if (targetMacId != null) {
                            container.appScope.launch {
                                val targetMac = container.settingsStore
                                    .settings.first().macById(targetMacId)
                                if (targetMac == null) return@launch
                                when (container.apiClient.revokeDevice(
                                    targetMac, device.deviceId,
                                )) {
                                    is ApiResult.Success -> {
                                        if (device.isCurrent) {
                                            container.repository
                                                .onMacRemoved(targetMac.id)
                                            container.settingsStore
                                                .removeMac(targetMac.id)
                                            withContext(Dispatchers.Main) {
                                                onForgotMac()
                                            }
                                        } else {
                                            withContext(Dispatchers.Main) {
                                                actionError = null
                                                if (devicesMacId ==
                                                    targetMac.id
                                                ) {
                                                    refreshTick++
                                                }
                                            }
                                        }
                                    }
                                    else -> withContext(Dispatchers.Main) {
                                        actionError = context.getString(
                                            R.string.paired_revoke_error,
                                            device.name,
                                        )
                                    }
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
        val targetMac = mac
        AlertDialog(
            onDismissRequest = { forgetConfirm = false },
            title = {
                Text(stringResource(R.string.paired_forget_title, targetMac.name))
            },
            text = {
                Text(
                    stringResource(
                        if (targetMac.deviceId == null) {
                            // Sem deviceId não há como revogar no Mac:
                            // avisa claro que é só local e o acesso continua.
                            R.string.paired_forget_local_only_message
                        } else {
                            R.string.paired_forget_message
                        },
                    ),
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        forgetConfirm = false
                        container.appScope.launch {
                            val deviceId = targetMac.deviceId
                            val revoked = if (deviceId == null) {
                                // Confirmado ciente: só local.
                                true
                            } else {
                                when (container.apiClient.revokeDevice(
                                    targetMac, deviceId,
                                )) {
                                    // Unauthorized: token já não vale, seguro
                                    // apagar o local.
                                    is ApiResult.Success,
                                    ApiResult.Unauthorized -> true
                                    else -> false
                                }
                            }
                            if (revoked) {
                                container.repository.onMacRemoved(targetMac.id)
                                container.settingsStore.removeMac(targetMac.id)
                                withContext(Dispatchers.Main) {
                                    actionError = null
                                    onForgotMac()
                                }
                            } else {
                                // Não apaga em silêncio: este aparelho segue
                                // autorizado no Mac até revogar de verdade.
                                withContext(Dispatchers.Main) {
                                    forgetLocalOnlyConfirm = true
                                }
                            }
                        }
                    },
                ) {
                    Text(
                        stringResource(
                            if (targetMac.deviceId == null) {
                                R.string.paired_forget_local_only
                            } else {
                                R.string.paired_forget_mac
                            },
                        ),
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { forgetConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (forgetLocalOnlyConfirm && mac != null) {
        val targetMac = mac
        AlertDialog(
            onDismissRequest = { forgetLocalOnlyConfirm = false },
            title = {
                Text(stringResource(R.string.paired_forget_failed_title))
            },
            text = {
                Text(stringResource(R.string.paired_forget_failed_message))
            },
            confirmButton = {
                Button(
                    onClick = {
                        forgetLocalOnlyConfirm = false
                        container.appScope.launch {
                            container.repository.onMacRemoved(targetMac.id)
                            container.settingsStore.removeMac(targetMac.id)
                            withContext(Dispatchers.Main) { onForgotMac() }
                        }
                    },
                ) { Text(stringResource(R.string.paired_forget_local_only)) }
            },
            dismissButton = {
                TextButton(onClick = { forgetLocalOnlyConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}
