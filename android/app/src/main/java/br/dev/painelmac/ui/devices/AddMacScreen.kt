package br.dev.painelmac.ui.devices

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import br.dev.painelmac.PainelMacApp
import br.dev.painelmac.R
import br.dev.painelmac.data.model.MacDevice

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
