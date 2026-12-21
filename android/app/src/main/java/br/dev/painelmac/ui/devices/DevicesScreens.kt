package br.dev.painelmac.ui.devices

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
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
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import br.dev.painelmac.PainelMacApp
import br.dev.painelmac.R
import br.dev.painelmac.data.local.AddMacResult
import br.dev.painelmac.data.local.AppSettings
import br.dev.painelmac.data.model.MacDevice
import br.dev.painelmac.data.remote.ApiResult
import br.dev.painelmac.data.remote.DiscoveredMac
import br.dev.painelmac.data.remote.MacEndpoint
import br.dev.painelmac.diagnostics.DiagLog
import br.dev.painelmac.domain.PairingCode
import br.dev.painelmac.domain.TlsFingerprint
import br.dev.painelmac.domain.PairingParser
import br.dev.painelmac.domain.Dedupe
import br.dev.painelmac.domain.PairingRequest
import br.dev.painelmac.ui.components.EmptyState
import br.dev.painelmac.ui.components.SwitchRow
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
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

    fun remove(mac: MacDevice) {
        // Para o stream desse Mac antes de apagar os dados locais.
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
                    onValueChange = { name = it },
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

    removeTarget?.let { mac ->
        AlertDialog(
            onDismissRequest = { removeTarget = null },
            title = {
                Text(stringResource(R.string.mac_remove_title, mac.name))
            },
            text = { Text(stringResource(R.string.mac_remove_message)) },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.remove(mac)
                        removeTarget = null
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

// ---------------------------------------------------------------------------
// Adicionar Mac: QR, descoberta mDNS e manual
// ---------------------------------------------------------------------------

/**
 * SavedState SEM a credencial: código/token nunca vão para o bundle
 * (sobreviveria a rotação/processo em texto claro). Restore aceita o
 * formato antigo de 6 itens descartando a credencial dele.
 */
private val ManualFormSaver = listSaver<ManualForm, Any>(
    save = { form ->
        listOf(
            form.name, form.host, form.port,
            form.tls, form.tlsFingerprint,
        )
    },
    restore = { values ->
        if (values.size >= 6) {
            ManualForm(
                name = values[0] as String,
                host = values[1] as String,
                port = values[2] as String,
                credential = "",
                tls = values[4] as Boolean,
                tlsFingerprint = values[5] as String,
            )
        } else {
            ManualForm(
                name = values[0] as String,
                host = values[1] as String,
                port = values[2] as String,
                credential = "",
                tls = values[3] as Boolean,
                tlsFingerprint = values[4] as String,
            )
        }
    },
)

data class ManualForm(
    val name: String = "",
    val host: String = "",
    val port: String = "8765",
    val credential: String = "",
    val tls: Boolean = false,
    val tlsFingerprint: String = "",
)

class AddMacViewModel(
    private val container: br.dev.painelmac.AppContainer,
) : ViewModel() {
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()
    private val _messageIsError = MutableStateFlow(false)
    val messageIsError: StateFlow<Boolean> = _messageIsError.asStateFlow()

    fun clearMessage() {
        _message.value = null
    }

    private fun show(text: String, isError: Boolean) {
        _message.value = text
        _messageIsError.value = isError
    }

    /**
     * Callback de sucesso SEMPRE na main thread: o pareamento roda no
     * appScope (Default) e o onSuccess navega (navController exige main).
     */
    private suspend fun notifySuccess(
        onSuccess: (MacDevice) -> Unit,
        mac: MacDevice,
    ) {
        withContext(Dispatchers.Main) { onSuccess(mac) }
    }

    /** Pareia a partir do QR validado. */
    fun pairFromQr(
        request: PairingRequest,
        strings: PairingStrings,
        onSuccess: (MacDevice) -> Unit,
    ) {
        if (!_busy.compareAndSet(false, true)) return
        container.appScope.launch {
            try {
                val endpoint = MacEndpoint(
                    request.host, request.port, request.tls,
                    request.tlsFingerprint,
                )
                pairWithCode(
                    endpoint = endpoint,
                    code = request.code,
                    preferredName = request.name,
                    strings = strings,
                    onSuccess = onSuccess,
                )
            } finally {
                _busy.value = false
            }
        }
    }

    fun testConnection(form: ManualForm, strings: PairingStrings) {
        if (_busy.value) return
        val endpoint = endpointFrom(form, strings) ?: return
        if (!_busy.compareAndSet(false, true)) return
        container.appScope.launch {
            try {
                when (val health = container.apiClient.health(endpoint)) {
                    is ApiResult.Success -> {
                        val kind = PairingCode.classify(form.credential)
                        if (kind == PairingCode.CredentialKind.TOKEN) {
                            when (val info = container.apiClient.info(
                                endpoint, form.credential.trim(),
                            )) {
                                is ApiResult.Success -> show(
                                    strings.testOk(
                                        info.data.machineName,
                                        info.data.agentVersion,
                                    ),
                                    isError = false,
                                )
                                ApiResult.Unauthorized ->
                                    show(strings.unauthorized, isError = true)
                                else -> show(strings.unreachable, isError = true)
                            }
                        } else {
                            show(
                                strings.testOkCode(health.data.name),
                                isError = false,
                            )
                        }
                    }
                    ApiResult.RateLimited ->
                        show(strings.rateLimited, isError = true)
                    else -> show(strings.unreachable, isError = true)
                }
            } finally {
                _busy.value = false
            }
        }
    }

    fun pairManual(
        form: ManualForm,
        strings: PairingStrings,
        onSuccess: (MacDevice) -> Unit,
    ) {
        if (_busy.value) return
        val endpoint = endpointFrom(form, strings) ?: return
        when (PairingCode.classify(form.credential)) {
            PairingCode.CredentialKind.INVALID ->
                show(strings.errorCredential, isError = true)
            PairingCode.CredentialKind.CODE -> {
                if (!_busy.compareAndSet(false, true)) return
                container.appScope.launch {
                try {
                    pairWithCode(
                        endpoint = endpoint,
                        code = PairingCode.normalize(form.credential),
                        preferredName = form.name.trim().takeIf { it.isNotEmpty() },
                        strings = strings,
                        onSuccess = onSuccess,
                    )
                } finally {
                    _busy.value = false
                }
                }
            }
            PairingCode.CredentialKind.TOKEN -> {
                if (!_busy.compareAndSet(false, true)) return
                container.appScope.launch {
                try {
                    if (!container.settingsStore.canAddMac(
                            endpoint.host, endpoint.port,
                        )
                    ) {
                        show(strings.limitReached, isError = true)
                        return@launch
                    }
                    val token = form.credential.trim()
                    when (val info = container.apiClient.info(endpoint, token)) {
                        is ApiResult.Success -> {
                            val mac = MacDevice(
                                id = UUID.randomUUID().toString(),
                                name = sanitizeMacName(
                                    form.name.trim()
                                        .ifEmpty { info.data.machineName },
                                    endpoint.host,
                                ),
                                host = endpoint.host,
                                port = endpoint.port,
                                token = token,
                                tls = endpoint.tls,
                                tlsFingerprint = endpoint.tlsFingerprint,
                            )
                            val saved = save(mac, strings)
                            if (saved != null) notifySuccess(onSuccess, saved)
                        }
                        ApiResult.Unauthorized ->
                            show(strings.unauthorized, isError = true)
                        ApiResult.RateLimited ->
                            show(strings.rateLimited, isError = true)
                        else -> show(strings.unreachable, isError = true)
                    }
                } finally {
                    _busy.value = false
                }
                }
            }
        }
    }

    private suspend fun pairWithCode(
        endpoint: MacEndpoint,
        code: String,
        preferredName: String?,
        strings: PairingStrings,
        onSuccess: (MacDevice) -> Unit,
    ) {
        // Limite/duplicado ANTES de consumir o código de uso único.
        if (!container.settingsStore.canAddMac(endpoint.host, endpoint.port)) {
            show(strings.limitReached, isError = true)
            return
        }
        val deviceName = listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .ifBlank { "Android" }
        when (val result = container.apiClient.pair(endpoint, code, deviceName)) {
            is ApiResult.Success -> {
                val pair = result.data
                // Valida a resposta antes de gravar: token fora do formato
                // não vira pareamento quebrado salvo.
                if (!PairingCode.isToken(pair.token)) {
                    show(strings.unreachable, isError = true)
                    return
                }
                // Persiste o token IMEDIATAMENTE após o /pair: o código já
                // foi consumido e perder o token aqui obrigaria a reparear.
                val mac = MacDevice(
                    id = UUID.randomUUID().toString(),
                    name = sanitizeMacName(
                        preferredName?.takeIf { it.isNotBlank() }
                            ?: pair.machineName,
                        endpoint.host,
                    ),
                    host = endpoint.host,
                    port = endpoint.port,
                    token = pair.token,
                    deviceId = pair.deviceId.takeIf { it.isNotBlank() },
                    tls = endpoint.tls,
                    tlsFingerprint = endpoint.tlsFingerprint,
                )
                val saved = save(mac, strings, announceSuccess = false)
                    ?: return
                DiagLog.log("Pareamento salvo com ${saved.name}")
                // Confirma com /info autenticado; falha aqui não apaga o
                // pareamento salvo nem finge sucesso silencioso.
                when (val info = container.apiClient.info(endpoint, pair.token)) {
                    is ApiResult.Success -> {
                        val infoName = sanitizeMacName(
                            info.data.machineName, endpoint.host,
                        )
                        val named = if (preferredName.isNullOrBlank() &&
                            infoName != saved.name
                        ) {
                            save(
                                saved.copy(name = infoName),
                                strings,
                                announceSuccess = false,
                            ) ?: saved
                        } else {
                            saved
                        }
                        show(strings.success, isError = false)
                        notifySuccess(onSuccess, named)
                    }
                    ApiResult.Unauthorized -> {
                        // Token recusado logo após parear: fica salvo para o
                        // usuário ver/remover, com erro claro e sem navegar.
                        show(strings.unauthorized, isError = true)
                    }
                    else -> {
                        show(strings.infoFailedSaved, isError = true)
                        notifySuccess(onSuccess, saved)
                    }
                }
            }
            ApiResult.Unauthorized -> show(strings.invalidCode, isError = true)
            ApiResult.RateLimited -> show(strings.rateLimited, isError = true)
            is ApiResult.NetworkError -> show(strings.unreachable, isError = true)
            else -> show(strings.unreachable, isError = true)
        }
    }

    /** Salva e devolve o Mac como ficou gravado (id preservado em update). */
    private suspend fun save(
        mac: MacDevice,
        strings: PairingStrings,
        announceSuccess: Boolean = true,
    ): MacDevice? {
        val outcome = container.settingsStore.addOrUpdateMac(mac)
        return when (outcome.result) {
            AddMacResult.LIMIT_REACHED -> {
                show(strings.limitReached, isError = true)
                null
            }
            AddMacResult.UNREADABLE,
            AddMacResult.WRITE_FAILED,
            AddMacResult.INVALID_INPUT,
            -> {
                show(strings.saveFailed, isError = true)
                null
            }
            AddMacResult.ADDED, AddMacResult.UPDATED -> {
                // Só o Mac relido e confirmado do disco; sem confirmação
                // não navega para um UUID que talvez não foi salvo.
                val saved = outcome.mac
                if (saved == null) {
                    show(strings.saveFailed, isError = true)
                    null
                } else {
                    if (announceSuccess) {
                        show(strings.success, isError = false)
                    }
                    saved
                }
            }
        }
    }

    private fun endpointFrom(
        form: ManualForm,
        strings: PairingStrings,
    ): MacEndpoint? {
        val host = form.host.trim()
        if (!PairingParser.isValidHost(host)) {
            show(strings.errorHost, isError = true)
            return null
        }
        val port = form.port.trim().toIntOrNull()
        if (port == null || port !in 1..65535) {
            show(strings.errorPort, isError = true)
            return null
        }
        val fingerprint = form.tlsFingerprint.trim()
            .takeIf { it.isNotEmpty() }
        if (form.tls && !TlsFingerprint.isValid(fingerprint)) {
            show(strings.errorTlsFingerprint, isError = true)
            return null
        }
        return MacEndpoint(
            host = host,
            port = port,
            tls = form.tls,
            // Fingerprint sem TLS não viaja: não degrada nem confunde.
            tlsFingerprint = if (form.tls) fingerprint else null,
        )
    }
}

/** Nome vindo da rede: sem controles, limitado, nunca vazio. */
private fun sanitizeMacName(raw: String, fallback: String): String =
    raw.filter { !it.isISOControl() }.trim().take(80)
        .ifEmpty { fallback }

/** Textos resolvidos na UI para o ViewModel não guardar strings fixas. */
data class PairingStrings(
    val invalidCode: String,
    val unreachable: String,
    val rateLimited: String,
    val unauthorized: String,
    val errorHost: String,
    val errorPort: String,
    val errorCredential: String,
    val limitReached: String,
    val success: String,
    val infoFailedSaved: String,
    val errorTlsFingerprint: String,
    val saveFailed: String,
    val testOk: (String, String) -> String,
    val testOkCode: (String) -> String,
)

@Composable
private fun pairingStrings(): PairingStrings {
    val context = LocalContext.current
    return remember(context) {
        PairingStrings(
            invalidCode = context.getString(R.string.pair_error_invalid_code),
            unreachable = context.getString(R.string.pair_error_unreachable),
            rateLimited = context.getString(R.string.pair_error_rate_limited),
            unauthorized = context.getString(R.string.unauthorized_message),
            errorHost = context.getString(R.string.manual_error_host),
            errorPort = context.getString(R.string.manual_error_port),
            errorCredential = context.getString(R.string.manual_error_credential),
            limitReached = context.getString(R.string.mac_limit_reached),
            success = context.getString(R.string.pair_success),
            infoFailedSaved = context.getString(R.string.pair_info_failed_saved),
            errorTlsFingerprint = context.getString(
                R.string.manual_error_tls_fingerprint,
            ),
            saveFailed = context.getString(R.string.pair_error_save_failed),
            testOk = { name, version ->
                context.getString(R.string.manual_test_ok, name, version)
            },
            testOkCode = { name ->
                context.getString(R.string.manual_test_ok_code, name)
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddMacScreen(
    onBack: () -> Unit,
    onPaired: (MacDevice) -> Unit,
) {
    val context = LocalContext.current
    val container = (context.applicationContext as PainelMacApp).container
    val viewModel: AddMacViewModel = viewModel(
        factory = remember {
            object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    AddMacViewModel(container) as T
            }
        },
    )
    val strings = pairingStrings()
    val busy by viewModel.busy.collectAsState()
    val message by viewModel.message.collectAsState()
    val messageIsError by viewModel.messageIsError.collectAsState()
    var selectedTab by rememberSaveable { mutableStateOf(0) }
    var qrResetTick by rememberSaveable { mutableStateOf(0) }
    // Pareamento falhou: libera o QR para tentar de novo sem sair da aba.
    LaunchedEffect(busy, message, messageIsError) {
        if (!busy && message != null && messageIsError) qrResetTick++
    }
    var form by rememberSaveable(stateSaver = ManualFormSaver) {
        mutableStateOf(ManualForm())
    }
    // Fase crítica do pareamento: sair no meio perderia o token do código
    // já consumido. Voltar fica bloqueado enquanto busy.
    BackHandler(enabled = busy) { }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.add_title)) },
                navigationIcon = {
                    TextButton(onClick = onBack, enabled = !busy) {
                        Text(stringResource(R.string.back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            TabRow(selectedTabIndex = selectedTab) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { if (!busy) selectedTab = 0 },
                    text = { Text(stringResource(R.string.add_tab_qr)) },
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { if (!busy) selectedTab = 1 },
                    text = { Text(stringResource(R.string.add_tab_discovery)) },
                )
                Tab(
                    selected = selectedTab == 2,
                    onClick = { if (!busy) selectedTab = 2 },
                    text = { Text(stringResource(R.string.add_tab_manual)) },
                )
            }
            if (message != null) {
                Surface(
                    color = if (messageIsError) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                ) {
                    Text(
                        text = message.orEmpty(),
                        modifier = Modifier.padding(12.dp),
                        color = if (messageIsError) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        },
                    )
                }
            }
            when (selectedTab) {
                0 -> QrTab(
                    busy = busy,
                    resetTick = qrResetTick,
                    onQr = { request ->
                        viewModel.pairFromQr(request, strings, onPaired)
                    },
                    onInvalidQr = {
                        viewModel.clearMessage()
                    },
                )
                1 -> DiscoveryTab(
                    onPick = { discovered ->
                        // Endpoint novo: credencial/TLS do anterior não
                        // são reaproveitados para outro Mac.
                        form = ManualForm(
                            name = discovered.displayName,
                            host = discovered.host,
                            port = discovered.port.toString(),
                        )
                        selectedTab = 2
                    },
                )
                else -> ManualTab(
                    form = form,
                    onFormChange = { updated ->
                        form = if (updated.host != form.host ||
                            updated.port != form.port
                        ) {
                            updated.copy(
                                credential = "",
                                tls = false,
                                tlsFingerprint = "",
                            )
                        } else {
                            updated
                        }
                    },
                    busy = busy,
                    onTest = { viewModel.testConnection(form, strings) },
                    onPair = { viewModel.pairManual(form, strings, onPaired) },
                )
            }
        }
    }
}

@Composable
private fun QrTab(
    busy: Boolean,
    resetTick: Int,
    onQr: (PairingRequest) -> Unit,
    onInvalidQr: () -> Unit,
) {
    val context = LocalContext.current
    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.CAMERA,
            ) == PackageManager.PERMISSION_GRANTED,
        )
    }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> hasPermission = granted }
    var invalidQr by rememberSaveable { mutableStateOf(false) }
    // Callbacks sempre atuais no analyzer (sem capturar busy/onQr velhos).
    val currentBusy by rememberUpdatedState(busy)
    val currentOnQr by rememberUpdatedState(onQr)
    val currentOnInvalidQr by rememberUpdatedState(onInvalidQr)
    var lastInvalidMs by remember { mutableStateOf(0L) }
    // Anti-duplo atômico: o analyzer roda em outra thread e pode entregar
    // o mesmo QR várias vezes antes de a UI reagir.
    val handled = remember { AtomicBoolean(false) }
    LaunchedEffect(resetTick) {
        if (resetTick > 0) handled.set(false)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.qr_explanation),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (!hasPermission) {
            Text(
                text = stringResource(R.string.qr_permission_needed),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }) {
                Text(stringResource(R.string.qr_permission_button))
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(360.dp),
            ) {
                QrCameraPreview(
                    onBarcode = { raw ->
                        if (currentBusy) return@QrCameraPreview
                        val request = PairingParser.parse(raw)
                        if (request == null) {
                            // QR estranho não trava a leitura do próximo,
                            // com debounce: a câmera entrega o mesmo código
                            // dezenas de vezes por segundo.
                            val now = System.currentTimeMillis()
                            if (now - lastInvalidMs >= 2_000) {
                                lastInvalidMs = now
                                invalidQr = true
                                currentOnInvalidQr()
                            }
                            return@QrCameraPreview
                        }
                        if (!handled.compareAndSet(false, true)) {
                            return@QrCameraPreview
                        }
                        invalidQr = false
                        currentOnQr(request)
                    },
                )
            }
            Text(
                text = stringResource(
                    if (invalidQr) R.string.qr_invalid
                    else R.string.qr_scanning,
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = if (invalidQr) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            if (busy) {
                Text(stringResource(R.string.loading))
            }
        }
    }
}

@OptIn(ExperimentalGetImage::class)
@Composable
private fun QrCameraPreview(onBarcode: (String) -> Unit) {
    val currentOnBarcode by rememberUpdatedState(onBarcode)
    val lastDeliveredMs = remember {
        java.util.concurrent.atomic.AtomicLong(0L)
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    val providerRef = remember {
        java.util.concurrent.atomic.AtomicReference<ProcessCameraProvider?>()
    }
    val disposed = remember { AtomicBoolean(false) }
    DisposableEffect(Unit) {
        onDispose {
            disposed.set(true)
            try {
                providerRef.get()?.unbindAll()
            } catch (error: Exception) {
                // Câmera já liberada.
            }
            executor.shutdown()
        }
    }
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            val previewView = PreviewView(ctx)
            val providerFuture = ProcessCameraProvider.getInstance(ctx)
            providerFuture.addListener({
                val provider = try {
                    providerFuture.get()
                } catch (error: Exception) {
                    DiagLog.log(
                        "Câmera QR indisponível (${error.javaClass.simpleName})",
                    )
                    return@addListener
                }
                providerRef.set(provider)
                if (disposed.get()) {
                    try {
                        provider.unbindAll()
                    } catch (error: Exception) {
                        // Nada vinculado.
                    }
                    return@addListener
                }
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(
                        ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST,
                    )
                    .build()
                val mainExecutor = ContextCompat.getMainExecutor(ctx)
                analysis.setAnalyzer(executor) { imageProxy: ImageProxy ->
                    try {
                        // Callback sempre na main: mexe em estado Compose.
                        // Throttle de entrega: no máximo 2/s para a UI.
                        decodeQr(imageProxy)?.let { raw ->
                            val now = System.currentTimeMillis()
                            val last = lastDeliveredMs.get()
                            if (now - last >= 500 &&
                                lastDeliveredMs.compareAndSet(last, now)
                            ) {
                                mainExecutor.execute {
                                    currentOnBarcode(raw)
                                }
                            }
                        }
                    } finally {
                        imageProxy.close()
                    }
                }
                try {
                    provider.unbindAll()
                    provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        analysis,
                    )
                } catch (error: Exception) {
                    DiagLog.log("Câmera QR indisponível (${error.javaClass.simpleName})")
                }
            }, ContextCompat.getMainExecutor(ctx))
            previewView
        },
    )
}


/**
 * Lê um QR do quadro da câmera com ZXing (Java puro, sem Play Services).
 * Usa só o plano Y (luminância) do YUV_420_888; QR é invariante a rotação.
 */
private fun decodeQr(imageProxy: ImageProxy): String? {
    return try {
        val plane = imageProxy.planes.firstOrNull() ?: return null
        val width = imageProxy.width
        val height = imageProxy.height
        if (width <= 0 || height <= 0 || width > 4096 || height > 4096 ||
            width.toLong() * height > 16_000_000L
        ) {
            return null
        }
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (rowStride < width || pixelStride < 1) return null
        val buffer = plane.buffer.duplicate()
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        // Compacta respeitando rowStride E pixelStride (plano Y pode vir
        // intercalado em alguns aparelhos).
        val compact = ByteArray(width * height)
        for (row in 0 until height) {
            val rowStart = row * rowStride
            if (pixelStride == 1) {
                if (rowStart + width > bytes.size) return null
                System.arraycopy(bytes, rowStart, compact, row * width, width)
            } else {
                for (col in 0 until width) {
                    val index = rowStart + col * pixelStride
                    if (index >= bytes.size) return null
                    compact[row * width + col] = bytes[index]
                }
            }
        }
        val source = PlanarYUVLuminanceSource(
            compact, width, height, 0, 0, width, height, false,
        )
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        val reader = MultiFormatReader()
        reader.setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to
                    listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true,
            ),
        )
        try {
            reader.decodeWithState(bitmap).text
        } catch (error: Exception) {
            null
        } finally {
            reader.reset()
        }
    } catch (error: Exception) {
        null
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiscoveryTab(onPick: (DiscoveredMac) -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as PainelMacApp).container
    var discovered by remember { mutableStateOf<List<DiscoveredMac>>(emptyList()) }
    var searchingSeconds by remember { mutableStateOf(0) }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        // mDNS (e o MulticastLock) só com a tela em primeiro plano.
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch {
                while (true) {
                    delay(1_000)
                    searchingSeconds++
                }
            }
            container.discovery.discover().collect { found ->
                // serviceName duplicado derrubaria a LazyColumn.
                discovered = Dedupe.by(found) { it.serviceName }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.discovery_searching),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (discovered.isEmpty()) {
            Text(
                text = stringResource(R.string.discovery_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (searchingSeconds >= 10) {
                Text(
                    text = stringResource(R.string.same_network_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Text(
                text = stringResource(R.string.discovery_found_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(discovered, key = { it.serviceName }) { mac ->
                    Card(
                        onClick = { onPick(mac) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = mac.displayName,
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = stringResource(
                                    R.string.mac_address, mac.host, mac.port,
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ManualTab(
    form: ManualForm,
    onFormChange: (ManualForm) -> Unit,
    busy: Boolean,
    onTest: () -> Unit,
    onPair: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedTextField(
            value = form.name,
            onValueChange = { onFormChange(form.copy(name = it)) },
            label = { Text(stringResource(R.string.manual_name_label)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = form.host,
            onValueChange = { onFormChange(form.copy(host = it)) },
            label = { Text(stringResource(R.string.manual_host_label)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Uri,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = form.port,
            onValueChange = { value ->
                onFormChange(form.copy(port = value.filter { it.isDigit() }))
            },
            label = { Text(stringResource(R.string.manual_port_label)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = form.credential,
            onValueChange = { onFormChange(form.copy(credential = it)) },
            label = { Text(stringResource(R.string.manual_credential_label)) },
            supportingText = {
                Text(stringResource(R.string.manual_credential_hint))
            },
            singleLine = true,
            // Sem capitalização/autocorreção: código e token são exatos.
            // Token (43) ganha visual de senha; código curto fica legível.
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Ascii,
            ),
            visualTransformation = if (form.credential.trim().length > 8) {
                PasswordVisualTransformation()
            } else {
                VisualTransformation.None
            },
            modifier = Modifier.fillMaxWidth(),
        )
        SwitchRow(
            title = stringResource(R.string.manual_tls_label),
            subtitle = stringResource(R.string.manual_tls_hint),
            checked = form.tls,
            onCheckedChange = { onFormChange(form.copy(tls = it)) },
        )
        if (form.tls) {
            OutlinedTextField(
                value = form.tlsFingerprint,
                onValueChange = {
                    onFormChange(form.copy(tlsFingerprint = it))
                },
                label = {
                    Text(stringResource(R.string.manual_tls_fingerprint_label))
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Ascii,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onTest, enabled = !busy) {
                Text(stringResource(R.string.manual_test_button))
            }
            Button(onClick = onPair, enabled = !busy) {
                Text(stringResource(R.string.manual_pair_button))
            }
        }
        if (busy) {
            Text(stringResource(R.string.loading))
        }
    }
}
