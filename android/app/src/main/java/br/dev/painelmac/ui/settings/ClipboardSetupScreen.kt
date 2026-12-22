package br.dev.painelmac.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import br.dev.painelmac.PainelMacApp
import br.dev.painelmac.R
import br.dev.painelmac.data.local.AppSettings
import br.dev.painelmac.data.local.ThemeMode
import br.dev.painelmac.data.remote.ApiResult
import br.dev.painelmac.domain.PhoneClipboardItem
import br.dev.painelmac.ui.components.SectionTitle
import br.dev.painelmac.ui.components.SwitchRow
import br.dev.painelmac.ui.theme.PainelMacTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

// ---------------------------------------------------------------------------
// Ativação do teclado de colagem
// ---------------------------------------------------------------------------

class ClipboardSetupActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as PainelMacApp).container
        lifecycle.addObserver(
            androidx.lifecycle.LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START ->
                        container.repository.activityStarted()
                    Lifecycle.Event.ON_STOP ->
                        container.repository.activityStopped()
                    else -> Unit
                }
            },
        )
        setContent {
            // Sem AppSettings() inicial: nada de settings velho/padrão
            // piscando como se fosse o gravado.
            val settings by container.settingsStore.settings
                .collectAsState(initial = null)
            PainelMacTheme(
                themeMode = settings?.theme ?: ThemeMode.SYSTEM,
            ) {
                val current = settings
                if (current == null) {
                    androidx.compose.foundation.layout.Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        androidx.compose.material3.CircularProgressIndicator()
                    }
                } else {
                    ClipboardSetupScreen(
                        settings = current,
                        onBack = { finish() },
                    )
                }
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
    var clipboardFeature by remember { mutableStateOf<String?>(null) }
    var clipboardFeatureMacId by remember { mutableStateOf<String?>(null) }
    // Texto de teste não vai para SavedState.
    var testText by remember { mutableStateOf("") }
    var pinned by remember { mutableStateOf<List<PhoneClipboardItem>>(emptyList()) }
    var historyUnreadable by remember { mutableStateOf(false) }
    var clearPhoneConfirm by remember { mutableStateOf(false) }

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
            container.phoneHistoryStore.retryLoad()
            pinned = container.phoneHistoryStore.pinnedItems()
            historyUnreadable = container.phoneHistoryStore.unreadable.value
            // Settings fresco da fonte, não a cópia capturada na composição.
            val mac = container.settingsStore.settings.first().defaultMac
            val feature = if (mac == null) {
                null
            } else {
                when (val info = container.apiClient.info(mac)) {
                    is ApiResult.Success -> info.data.features.clipboard
                    else -> null
                }
            }
            clipboardFeatureMacId = mac?.id
            clipboardFeature = feature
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
                done = clipboardFeature == "on" &&
                    clipboardFeatureMacId == settings.defaultMac?.id,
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
                        clipboardFeature
                            ?.takeIf {
                                clipboardFeatureMacId ==
                                    settings.defaultMac?.id
                            }
                            ?.let { featureLabel(context, it) }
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
                        container.settingsStore.updateClipboard {
                            it.copy(panelEnabled = value)
                        }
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
                        container.settingsStore.updateClipboard {
                            it.copy(capturePhone = value)
                        }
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
                        container.settingsStore.updateClipboard {
                            it.copy(panelHeightDp = heightDp.toInt())
                        }
                    }
                },
                valueRange = 280f..420f,
                steps = 13,
            )
            if (historyUnreadable) {
                Text(
                    text = stringResource(R.string.ime_history_unreadable),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            OutlinedButton(onClick = { clearPhoneConfirm = true }) {
                Text(
                    stringResource(
                        if (historyUnreadable) {
                            R.string.clipboard_clear_unreadable
                        } else {
                            R.string.clipboard_clear_phone
                        },
                    ),
                )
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
                Text(
                    stringResource(
                        if (historyUnreadable) {
                            R.string.ime_clear_unreadable_message
                        } else {
                            R.string.clipboard_clear_phone_message
                        },
                    ),
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        clearPhoneConfirm = false
                        scope.launch {
                            if (historyUnreadable) {
                                container.phoneHistoryStore
                                    .clearUnreadableHistory()
                            } else {
                                container.phoneHistoryStore.clearPhone()
                            }
                            pinned = container.phoneHistoryStore
                                .pinnedItems()
                            historyUnreadable = container.phoneHistoryStore
                                .unreadable.value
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
internal fun StepCard(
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
