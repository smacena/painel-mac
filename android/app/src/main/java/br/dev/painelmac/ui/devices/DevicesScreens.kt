package br.dev.painelmac.ui.devices

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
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
import br.dev.painelmac.domain.PairingParser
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class DevicesViewModel(
    private val container: br.dev.painelmac.AppContainer,
) : ViewModel() {
    private val _online = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val online: StateFlow<Map<String, Boolean>> = _online.asStateFlow()

    /** Online/offline por /health a cada 30 s com a lista aberta. */
    fun startHealthPolling() {
        viewModelScope.launch {
            while (true) {
                val settings = container.settingsStore.settings.first()
                val results = mutableMapOf<String, Boolean>()
                for (mac in settings.macs) {
                    results[mac.id] = container.repository.health(mac)
                }
                _online.value = results
                delay(30_000)
            }
        }
    }

    fun rename(mac: MacDevice, name: String) {
        viewModelScope.launch {
            container.settingsStore.renameMac(mac.id, name)
        }
    }

    fun remove(mac: MacDevice) {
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
    LaunchedEffect(Unit) { viewModel.startHealthPolling() }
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
                            container.settingsStore.setPanel(
                                settings.panel.copy(enabled = true),
                            )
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
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                EmptyState(
                    title = stringResource(R.string.devices_empty_title),
                    message = stringResource(R.string.devices_empty_message),
                    actionLabel = stringResource(R.string.add_mac),
                    onAction = onAddMac,
                )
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
                items(settings.macs, key = { it.id }) { mac ->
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
                    Text("⋮")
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

    /** Pareia a partir do QR validado. */
    fun pairFromQr(
        request: PairingRequest,
        strings: PairingStrings,
        onSuccess: (MacDevice) -> Unit,
    ) {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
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
        viewModelScope.launch {
            _busy.value = true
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
            PairingCode.CredentialKind.CODE -> viewModelScope.launch {
                _busy.value = true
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
            PairingCode.CredentialKind.TOKEN -> viewModelScope.launch {
                _busy.value = true
                try {
                    val token = form.credential.trim()
                    when (val info = container.apiClient.info(endpoint, token)) {
                        is ApiResult.Success -> {
                            val mac = MacDevice(
                                id = UUID.randomUUID().toString(),
                                name = form.name.trim()
                                    .ifEmpty { info.data.machineName },
                                host = endpoint.host,
                                port = endpoint.port,
                                token = token,
                                tls = endpoint.tls,
                                tlsFingerprint = endpoint.tlsFingerprint,
                            )
                            save(mac, strings, onSuccess)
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

    private suspend fun pairWithCode(
        endpoint: MacEndpoint,
        code: String,
        preferredName: String?,
        strings: PairingStrings,
        onSuccess: (MacDevice) -> Unit,
    ) {
        val deviceName = listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .ifBlank { "Android" }
        when (val result = container.apiClient.pair(endpoint, code, deviceName)) {
            is ApiResult.Success -> {
                val pair = result.data
                // Confirma com /info autenticado antes de salvar.
                val info = container.apiClient.info(endpoint, pair.token)
                if (info is ApiResult.Unauthorized) {
                    show(strings.unauthorized, isError = true)
                    return
                }
                val machineName = (info as? ApiResult.Success)?.data?.machineName
                    ?: pair.machineName
                val mac = MacDevice(
                    id = UUID.randomUUID().toString(),
                    name = preferredName?.takeIf { it.isNotBlank() }
                        ?: machineName,
                    host = endpoint.host,
                    port = endpoint.port,
                    token = pair.token,
                    deviceId = pair.deviceId.takeIf { it.isNotBlank() },
                    tls = endpoint.tls,
                    tlsFingerprint = endpoint.tlsFingerprint,
                )
                DiagLog.log("Pareamento concluído com ${mac.name}")
                save(mac, strings, onSuccess)
            }
            ApiResult.Unauthorized -> show(strings.invalidCode, isError = true)
            ApiResult.RateLimited -> show(strings.rateLimited, isError = true)
            is ApiResult.NetworkError -> show(strings.unreachable, isError = true)
            else -> show(strings.unreachable, isError = true)
        }
    }

    private suspend fun save(
        mac: MacDevice,
        strings: PairingStrings,
        onSuccess: (MacDevice) -> Unit,
    ) {
        when (container.settingsStore.addOrUpdateMac(mac)) {
            AddMacResult.LIMIT_REACHED ->
                show(strings.limitReached, isError = true)
            AddMacResult.ADDED, AddMacResult.UPDATED -> {
                val saved = container.settingsStore.settings.first().macs
                    .firstOrNull { it.endpointKey == mac.endpointKey } ?: mac
                show(strings.success, isError = false)
                onSuccess(saved)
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
        return MacEndpoint(
            host = host,
            port = port,
            tls = form.tls,
            tlsFingerprint = form.tlsFingerprint.trim()
                .takeIf { it.isNotEmpty() },
        )
    }
}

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
    var form by remember { mutableStateOf(ManualForm()) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.add_title)) },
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
                .padding(padding),
        ) {
            TabRow(selectedTabIndex = selectedTab) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    text = { Text(stringResource(R.string.add_tab_qr)) },
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    text = { Text(stringResource(R.string.add_tab_discovery)) },
                )
                Tab(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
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
                    onQr = { request ->
                        viewModel.pairFromQr(request, strings, onPaired)
                    },
                    onInvalidQr = {
                        viewModel.clearMessage()
                    },
                )
                1 -> DiscoveryTab(
                    onPick = { discovered ->
                        form = form.copy(
                            name = discovered.displayName,
                            host = discovered.host,
                            port = discovered.port.toString(),
                        )
                        selectedTab = 2
                    },
                )
                else -> ManualTab(
                    form = form,
                    onFormChange = { form = it },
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
    var handled by rememberSaveable { mutableStateOf(false) }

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
                        if (handled || busy) return@QrCameraPreview
                        val request = PairingParser.parse(raw)
                        if (request == null) {
                            invalidQr = true
                            onInvalidQr()
                        } else {
                            handled = true
                            invalidQr = false
                            onQr(request)
                        }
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
    val lifecycleOwner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(Unit) {
        onDispose { executor.shutdown() }
    }
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            val previewView = PreviewView(ctx)
            val providerFuture = ProcessCameraProvider.getInstance(ctx)
            providerFuture.addListener({
                val provider = providerFuture.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(
                        ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST,
                    )
                    .build()
                analysis.setAnalyzer(executor) { imageProxy: ImageProxy ->
                    try {
                        decodeQr(imageProxy)?.let(onBarcode)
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
    val plane = imageProxy.planes.firstOrNull() ?: return null
    val buffer = plane.buffer
    val bytes = ByteArray(buffer.remaining())
    buffer.get(bytes)
    val width = imageProxy.width
    val height = imageProxy.height
    val rowStride = plane.rowStride
    val source = if (rowStride == width) {
        PlanarYUVLuminanceSource(bytes, width, height, 0, 0, width, height, false)
    } else {
        // Linhas com preenchimento: compacta para largura exata.
        val compact = ByteArray(width * height)
        for (row in 0 until height) {
            System.arraycopy(bytes, row * rowStride, compact, row * width, width)
        }
        PlanarYUVLuminanceSource(compact, width, height, 0, 0, width, height, false)
    }
    val bitmap = BinaryBitmap(HybridBinarizer(source))
    val reader = MultiFormatReader()
    reader.setHints(
        mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.TRY_HARDER to true,
        ),
    )
    return try {
        reader.decodeWithState(bitmap).text
    } catch (error: Exception) {
        null
    } finally {
        reader.reset()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiscoveryTab(onPick: (DiscoveredMac) -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as PainelMacApp).container
    var discovered by remember { mutableStateOf<List<DiscoveredMac>>(emptyList()) }
    var searchingSeconds by remember { mutableStateOf(0) }

    LaunchedEffect(Unit) {
        launch {
            while (true) {
                delay(1_000)
                searchingSeconds++
            }
        }
        container.discovery.discover().collect { found ->
            discovered = found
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
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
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
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Characters,
            ),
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
