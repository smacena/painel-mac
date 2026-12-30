package br.dev.painelmac.ui.devices

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import br.dev.painelmac.PainelMacApp
import br.dev.painelmac.R
import br.dev.painelmac.data.local.AppSettings
import br.dev.painelmac.data.model.MacDevice
import br.dev.painelmac.data.remote.ApiResult
import br.dev.painelmac.domain.Dedupe
import br.dev.painelmac.domain.MacName
import br.dev.painelmac.ui.components.EmptyState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DevicesViewModel(
    private val container: br.dev.painelmac.AppContainer,
) : ViewModel() {
    private val _online = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val online: StateFlow<Map<String, Boolean>> = _online.asStateFlow()

    private var healthJob: kotlinx.coroutines.Job? = null

    /**
     * Online/offline por /health a cada 30 s. Job único guardado: chamar de
     * novo (rotação, recomposição) não duplica o polling; [stopHealthPolling]
     * para com a tela apagada/em segundo plano.
     */
    fun startHealthPolling() {
        if (healthJob?.isActive == true) return
        healthJob = viewModelScope.launch {
            while (true) {
                val settings = container.settingsStore.settings.first()
                // Paralelo limitado (4 por vez); a rede roda em IO no
                // ApiClient, nunca sequencial na main.
                val results = mutableMapOf<String, Boolean>()
                for (chunk in settings.macs.chunked(4)) {
                    coroutineScope {
                        chunk.map { mac ->
                            async { mac.id to container.repository.health(mac) }
                        }.awaitAll().forEach { (id, online) ->
                            results[id] = online
                        }
                    }
                }
                _online.value = results
                delay(30_000)
            }
        }
    }

    fun stopHealthPolling() {
        healthJob?.cancel()
        healthJob = null
    }

    fun rename(mac: MacDevice, name: String) {
        viewModelScope.launch {
            container.settingsStore.renameMac(mac.id, name)
        }
    }

    /**
     * Remover tenta revogar este aparelho no Mac antes de apagar o
     * local (senão os dispositivos se acumulam até o limite). Se o Mac
     * estiver inacessível, nada é apagado: [onRevokeFailed] avisa e a
     * UI oferece apagar só neste aparelho ([removeLocalOnly]). Token já
     * inválido (Unauthorized) conta como revogado. Sem deviceId não há
     * o que revogar por aqui — a UI avisa que é só local.
     */
    fun remove(mac: MacDevice, onRevokeFailed: () -> Unit) {
        container.appScope.launch {
            val deviceId = mac.deviceId
            val revoked = if (deviceId == null) {
                true
            } else {
                when (container.apiClient.revokeDevice(mac, deviceId)) {
                    is ApiResult.Success, ApiResult.Unauthorized -> true
                    else -> false
                }
            }
            if (revoked) {
                // Para o stream desse Mac antes de apagar os dados locais.
                container.repository.onMacRemoved(mac.id)
                container.settingsStore.removeMac(mac.id)
            } else {
                withContext(Dispatchers.Main) { onRevokeFailed() }
            }
        }
    }

    /** Apaga só os dados locais, ciente de que o acesso continua no Mac. */
    fun removeLocalOnly(mac: MacDevice) {
        container.repository.onMacRemoved(mac.id)
        viewModelScope.launch {
            container.settingsStore.removeMac(mac.id)
        }
    }

    fun setDefault(mac: MacDevice) {
        viewModelScope.launch {
            container.settingsStore.setDefaultMac(mac.id)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DevicesScreen(
    settings: AppSettings,
    onOpenMac: (MacDevice) -> Unit,
    onAddMac: () -> Unit,
    onOpenSettings: () -> Unit,
    onActivatePanel: () -> Unit,
) {
    val context = LocalContext.current
    val container = (context.applicationContext as PainelMacApp).container
    val viewModel: DevicesViewModel = viewModel(
        factory = remember {
            object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    DevicesViewModel(container) as T
            }
        },
    )
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.startHealthPolling()
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                viewModel.stopHealthPolling()
            }
        }
    }
    val online by viewModel.online.collectAsState()

    var renameTarget by remember { mutableStateOf<MacDevice?>(null) }
    var removeTarget by remember { mutableStateOf<MacDevice?>(null) }
    var removeLocalOnlyTarget by remember { mutableStateOf<MacDevice?>(null) }

    // Sugestão única do modo painel em tela grande.
    val configuration = LocalConfiguration.current
    var showPanelSuggestion by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(settings.panelSuggestionShown, settings.macs.size) {
        if (!settings.panelSuggestionShown && !settings.panel.enabled &&
            settings.macs.isNotEmpty() && configuration.smallestScreenWidthDp >= 600
        ) {
            showPanelSuggestion = true
        }
    }
    val scope = rememberCoroutineScope()
    if (showPanelSuggestion) {
        AlertDialog(
            onDismissRequest = {
                showPanelSuggestion = false
                scope.launch { container.settingsStore.setPanelSuggestionShown() }
            },
            title = { Text(stringResource(R.string.panel_suggest_title)) },
            text = { Text(stringResource(R.string.panel_suggest_message)) },
            confirmButton = {
                Button(
                    onClick = {
                        showPanelSuggestion = false
                        scope.launch {
                            container.settingsStore.setPanelSuggestionShown()
                            container.settingsStore.updatePanel {
                                it.copy(enabled = true)
                            }
                        }
                        onActivatePanel()
                    },
                ) { Text(stringResource(R.string.panel_suggest_activate)) }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showPanelSuggestion = false
                        scope.launch {
                            container.settingsStore.setPanelSuggestionShown()
                        }
                    },
                ) { Text(stringResource(R.string.panel_suggest_later)) }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.devices_title)) },
                actions = {
                    TextButton(onClick = onOpenSettings) {
                        Text(stringResource(R.string.settings))
                    }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(onClick = onAddMac) {
                Text(stringResource(R.string.add_mac))
            }
        },
    ) { padding ->
        if (settings.macs.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp),
            ) {
                // Banner também sem Mac legível: é justamente aí que o
                // usuário precisa saber que algo ficou ilegível.
                UnreadableBanner(settings = settings)
                Box(
                    modifier = Modifier
                        .fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    EmptyState(
                        title = stringResource(R.string.devices_empty_title),
                        message = stringResource(
                            R.string.devices_empty_message,
                        ),
                        actionLabel = stringResource(R.string.add_mac),
                        onAction = onAddMac,
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item { Spacer(modifier = Modifier.height(4.dp)) }
                item { UnreadableBanner(settings = settings) }
                items(Dedupe.by(settings.macs) { it.id }, key = { it.id }) { mac ->
                    MacCard(
                        mac = mac,
                        isDefault = settings.defaultMac?.id == mac.id,
                        isOnline = online[mac.id],
                        onOpen = { onOpenMac(mac) },
                        onRename = { renameTarget = mac },
                        onSetDefault = { viewModel.setDefault(mac) },
                        onRemove = { removeTarget = mac },
                    )
                }
                item { Spacer(modifier = Modifier.height(72.dp)) }
            }
        }
    }

    renameTarget?.let { mac ->
        var name by remember(mac.id) { mutableStateOf(mac.name) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text(stringResource(R.string.mac_rename_title)) },
            text = {
                OutlinedTextField(
                    value = name,
                    // Corta em 80 e tira controle já no campo (a gravação
                    // repete o corte): nome longo não faz o Mac sumir.
                    onValueChange = { name = MacName.sanitizeInput(it) },
                    label = { Text(stringResource(R.string.mac_name_label)) },
                    singleLine = true,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (name.isNotBlank()) viewModel.rename(mac, name.trim())
                        renameTarget = null
                    },
                ) { Text(stringResource(R.string.save)) }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    removeLocalOnlyTarget?.let { mac ->
        AlertDialog(
            onDismissRequest = { removeLocalOnlyTarget = null },
            title = {
                Text(stringResource(R.string.paired_forget_failed_title))
            },
            text = {
                Text(stringResource(R.string.paired_forget_failed_message))
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.removeLocalOnly(mac)
                        removeLocalOnlyTarget = null
                    },
                ) { Text(stringResource(R.string.paired_forget_local_only)) }
            },
            dismissButton = {
                TextButton(onClick = { removeLocalOnlyTarget = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    removeTarget?.let { mac ->
        AlertDialog(
            onDismissRequest = { removeTarget = null },
            title = {
                Text(stringResource(R.string.mac_remove_title, mac.name))
            },
            text = {
                Text(
                    stringResource(
                        if (mac.deviceId == null) {
                            // Sem deviceId não dá para revogar no Mac:
                            // avisa que é só local e o acesso continua.
                            R.string.paired_forget_local_only_message
                        } else {
                            R.string.mac_remove_message
                        },
                    ),
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        removeTarget = null
                        viewModel.remove(mac) {
                            removeLocalOnlyTarget = mac
                        }
                    },
                ) { Text(stringResource(R.string.remove)) }
            },
            dismissButton = {
                TextButton(onClick = { removeTarget = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

/**
 * Avisos de dados ilegíveis com saída explícita: descartar o JSON de Macs
 * corrompido (bruto vai para backup) ou confirmar o aviso de settings.
 * Nada é apagado sem confirmação.
 */
@Composable
private fun UnreadableBanner(settings: AppSettings) {
    val context = LocalContext.current
    val container = (context.applicationContext as PainelMacApp).container
    val scope = rememberCoroutineScope()
    var confirmDiscard by remember { mutableStateOf(false) }
    val hasWarning = settings.unreadableMacNames.isNotEmpty() ||
        settings.settingsUnreadable || settings.macsUnreadable ||
        settings.macsDroppedCount > 0
    if (!hasWarning) return
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = when {
                    settings.macsUnreadable ->
                        stringResource(R.string.macs_unreadable)
                    settings.unreadableMacNames.isNotEmpty() ->
                        stringResource(
                            R.string.mac_token_unreadable,
                            settings.unreadableMacNames.joinToString(", "),
                        )
                    settings.macsDroppedCount > 0 ->
                        stringResource(
                            R.string.macs_dropped,
                            settings.macsDroppedCount,
                        )
                    else -> stringResource(R.string.settings_unreadable)
                },
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (settings.macsUnreadable ||
                    settings.macsDroppedCount > 0
                ) {
                    TextButton(onClick = { confirmDiscard = true }) {
                        Text(stringResource(R.string.macs_discard_button))
                    }
                }
                if (settings.settingsUnreadable) {
                    TextButton(
                        onClick = {
                            scope.launch {
                                container.settingsStore
                                    .acknowledgeSettingsUnreadable()
                            }
                        },
                    ) {
                        Text(stringResource(R.string.settings_ack_button))
                    }
                }
            }
        }
    }
    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text(stringResource(R.string.macs_discard_title)) },
            text = { Text(stringResource(R.string.macs_discard_message)) },
            confirmButton = {
                Button(
                    onClick = {
                        confirmDiscard = false
                        scope.launch {
                            container.settingsStore.discardCorruptMacs()
                        }
                    },
                ) { Text(stringResource(R.string.macs_discard_button)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MacCard(
    mac: MacDevice,
    isDefault: Boolean,
    isOnline: Boolean?,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onSetDefault: () -> Unit,
    onRemove: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Card(onClick = onOpen, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = mac.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (isDefault) {
                        Spacer(modifier = Modifier.padding(horizontal = 4.dp))
                        Surface(
                            shape = androidx.compose.foundation.shape.RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.primaryContainer,
                        ) {
                            Text(
                                text = stringResource(R.string.mac_default_badge),
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(
                                    horizontal = 8.dp, vertical = 2.dp,
                                ),
                            )
                        }
                    }
                }
                Text(
                    text = stringResource(
                        R.string.mac_address, mac.host, mac.port,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(
                        when (isOnline) {
                            true -> R.string.conn_online
                            false -> R.string.conn_offline
                            null -> R.string.conn_connecting
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Box {
                TextButton(onClick = { menuOpen = true }) {
                    val optionsDescription =
                        stringResource(R.string.mac_options)
                    Text(
                        text = "⋮",
                        modifier = Modifier.semantics {
                            contentDescription = optionsDescription
                        },
                    )
                }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.rename)) },
                        onClick = {
                            menuOpen = false
                            onRename()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.mac_set_default)) },
                        onClick = {
                            menuOpen = false
                            onSetDefault()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.remove)) },
                        onClick = {
                            menuOpen = false
                            onRemove()
                        },
                    )
                }
            }
        }
    }
}
