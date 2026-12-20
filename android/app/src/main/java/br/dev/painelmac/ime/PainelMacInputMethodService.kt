package br.dev.painelmac.ime

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.inputmethodservice.InputMethodService
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import br.dev.painelmac.AppContainer
import br.dev.painelmac.MainActivity
import br.dev.painelmac.PainelMacApp
import br.dev.painelmac.R
import br.dev.painelmac.data.remote.ApiResult
import br.dev.painelmac.diagnostics.DiagLog
import br.dev.painelmac.domain.ClipboardFilter
import br.dev.painelmac.domain.ClipboardPanelLogic
import br.dev.painelmac.domain.ClipboardTab
import br.dev.painelmac.domain.Formatters
import br.dev.painelmac.domain.ImageInsert
import br.dev.painelmac.domain.MacClipboardState
import br.dev.painelmac.domain.PanelItem
import br.dev.painelmac.domain.PasswordFieldDetector
import br.dev.painelmac.domain.TempFileCleaner
import br.dev.painelmac.ui.theme.PainelMacTheme
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Teclado somente de colagem: sem teclas de letras, nunca lê o que o
 * usuário digita e só fala com o Mac pareado.
 *
 * Compose dentro do IME exige LifecycleOwner, ViewModelStoreOwner e
 * SavedStateRegistryOwner na raiz da janela antes de anexar o ComposeView.
 */
class PainelMacInputMethodService :
    InputMethodService(),
    LifecycleOwner,
    ViewModelStoreOwner,
    SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry

    private val store = ViewModelStore()
    override val viewModelStore: ViewModelStore get() = store

    private val savedStateController = SavedStateRegistryController.create(this)
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateController.savedStateRegistry

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var container: AppContainer
    private lateinit var panelViewModel: ClipboardPanelViewModel
    private var inputViewShown = false
    private var currentEditorInfo: EditorInfo? = null
    private var lastOwnClipText: String? = null

    private val clipboardListener =
        ClipboardManager.OnPrimaryClipChangedListener {
            capturePhoneClipboard()
        }

    override fun onCreate() {
        super.onCreate()
        savedStateController.performRestore(null)
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        container = (application as PainelMacApp).container
        panelViewModel = ClipboardPanelViewModel(container)
        store.put("clipboard_panel", panelViewModel)
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE)
            as? ClipboardManager
        clipboard?.addPrimaryClipChangedListener(clipboardListener)
        serviceScope.launch {
            panelViewModel.pasteEvents.collect { event ->
                handlePasteEvent(event)
            }
        }
        TempFileCleaner.cleanOld(imageTempDir(), System.currentTimeMillis())
    }

    override fun onDestroy() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE)
            as? ClipboardManager
        clipboard?.removePrimaryClipChangedListener(clipboardListener)
        TempFileCleaner.cleanAll(imageTempDir())
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        store.clear()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onCreateInputView(): View {
        lifecycleRegistry.currentState = Lifecycle.State.STARTED
        val composeView = ComposeView(this).apply {
            setViewTreeLifecycleOwner(this@PainelMacInputMethodService)
            setViewTreeViewModelStoreOwner(this@PainelMacInputMethodService)
            setViewTreeSavedStateRegistryOwner(
                this@PainelMacInputMethodService,
            )
            setContent {
                val settings by container.settingsStore.settings
                    .collectAsState(
                        initial = br.dev.painelmac.data.local.AppSettings(),
                    )
                PainelMacTheme(themeMode = settings.theme) {
                    ClipboardPanel(
                        viewModel = panelViewModel,
                        onBackspace = { deleteBackward() },
                        onSpace = { commitText(" ") },
                        onEnter = { performEnter() },
                        onSwitchKeyboard = { switchKeyboard() },
                        onImport = { importCurrentClipboard() },
                        onOpenApp = { openApp() },
                    )
                }
            }
        }
        window?.window?.decorView?.let { decor ->
            decor.setViewTreeLifecycleOwner(this)
            decor.setViewTreeViewModelStoreOwner(this)
            decor.setViewTreeSavedStateRegistryOwner(this)
        }
        return composeView
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        inputViewShown = true
        currentEditorInfo = info
        panelViewModel.onPanelShown(
            passwordField = PasswordFieldDetector.isPassword(
                info?.inputType ?: 0,
            ),
        )
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        inputViewShown = false
        lifecycleRegistry.currentState = Lifecycle.State.STARTED
        panelViewModel.onPanelHidden()
        super.onFinishInputView(finishingInput)
    }

    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting)
        currentEditorInfo = info
        panelViewModel.onPasswordFieldChanged(
            PasswordFieldDetector.isPassword(info?.inputType ?: 0),
        )
    }

    // ------------------------------------------------------------------
    // Colagem
    // ------------------------------------------------------------------

    private fun handlePasteEvent(event: PasteEvent) {
        when (event) {
            is PasteEvent.Text -> commitText(event.text)
            is PasteEvent.Image -> pasteImage(event.item)
            is PasteEvent.CopyImage -> copyImageToClipboard(event.item)
            is PasteEvent.ShareImage -> shareImage(event.item)
        }
    }

    private fun commitText(text: String) {
        if (PasswordFieldDetector.isPassword(
                currentEditorInfo?.inputType ?: 0,
            )
        ) {
            return
        }
        val connection = currentInputConnection ?: return
        for (chunk in ClipboardPanelLogic.chunkText(text)) {
            connection.commitText(chunk, 1)
        }
        vibrate()
    }

    private fun deleteBackward() {
        val connection = currentInputConnection ?: return
        connection.deleteSurroundingText(1, 0)
    }

    private fun performEnter() {
        val connection = currentInputConnection ?: return
        val action = (currentEditorInfo?.imeOptions ?: 0) and
            EditorInfo.IME_MASK_ACTION
        if (action != EditorInfo.IME_ACTION_NONE &&
            action != EditorInfo.IME_ACTION_UNSPECIFIED
        ) {
            connection.performEditorAction(action)
        } else {
            connection.sendKeyEvent(
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER),
            )
            connection.sendKeyEvent(
                KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER),
            )
        }
    }

    private fun switchKeyboard() {
        val switched = if (Build.VERSION.SDK_INT >= 28) {
            try {
                switchToPreviousInputMethod()
            } catch (error: Exception) {
                false
            }
        } else {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE)
                as? InputMethodManager
            val token = window?.window?.attributes?.token
            if (imm != null && token != null) {
                @Suppress("DEPRECATION")
                imm.switchToLastInputMethod(token)
            } else {
                false
            }
        }
        if (!switched) {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE)
                as? InputMethodManager
            imm?.showInputMethodPicker()
        }
    }

    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        startActivity(intent)
    }

    private fun vibrate() {
        try {
            val vibrator = getSystemService(Context.VIBRATOR_SERVICE)
                as? Vibrator
            vibrator?.vibrate(
                VibrationEffect.createOneShot(
                    15, VibrationEffect.DEFAULT_AMPLITUDE,
                ),
            )
        } catch (error: Exception) {
            // Sem vibração neste aparelho; a colagem já aconteceu.
        }
    }

    // ------------------------------------------------------------------
    // Captura do celular (só com o teclado ativo)
    // ------------------------------------------------------------------

    private fun capturePhoneClipboard() {
        if (!inputViewShown) return
        serviceScope.launch {
            val settings = container.settingsStore.settings.first()
            if (!settings.clipboard.capturePhone ||
                !settings.clipboard.panelEnabled
            ) {
                return@launch
            }
            val text = readCurrentClipText() ?: return@launch
            if (text == lastOwnClipText) return@launch
            val item = container.phoneHistoryStore.addPhone(text)
            if (item != null) panelViewModel.onPhoneCaptured()
        }
    }

    private fun importCurrentClipboard() {
        serviceScope.launch {
            val text = readCurrentClipText()
            if (text.isNullOrBlank()) {
                panelViewModel.onImportResult(
                    ClipboardPanelViewModel.ImportResult.EMPTY,
                )
                return@launch
            }
            val decision = ClipboardFilter.evaluate(
                text, isSensitive = isCurrentClipSensitive(),
            )
            if (decision != ClipboardFilter.Decision.STORE) {
                panelViewModel.onImportResult(
                    ClipboardPanelViewModel.ImportResult.IGNORED,
                )
                return@launch
            }
            container.phoneHistoryStore.addPhone(text)
            panelViewModel.onImportResult(
                ClipboardPanelViewModel.ImportResult.DONE,
            )
        }
    }

    private fun readCurrentClipText(): String? {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE)
            as? ClipboardManager ?: return null
        if (isCurrentClipSensitive()) return null
        val clip = clipboard.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0).text?.toString()
    }

    private fun isCurrentClipSensitive(): Boolean {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE)
            as? ClipboardManager ?: return false
        val description = clipboard.primaryClipDescription ?: return false
        val extras = description.extras
        // Chave literal: EXTRA_IS_SENSITIVE só existe no Android 13+.
        return extras?.getBoolean("android.content.extra.IS_SENSITIVE", false)
            ?: false
    }

    // ------------------------------------------------------------------
    // Imagens
    // ------------------------------------------------------------------

    private fun imageTempDir(): File =
        File(cacheDir, "clipboard_images").apply { mkdirs() }

    private fun pasteImage(item: PanelItem) {
        if (PasswordFieldDetector.isPassword(
                currentEditorInfo?.inputType ?: 0,
            )
        ) {
            return
        }
        val mimeTypes = currentEditorInfo?.let {
            EditorInfoCompat.getContentMimeTypes(it)
        }
        when (ImageInsert.decide(mimeTypes)) {
            ImageInsert.Decision.COMMIT_CONTENT -> {
                serviceScope.launch {
                    val uri = downloadImageToCache(item)
                    if (uri == null) {
                        panelViewModel.showMessage(PanelMessage.IMAGE_ERROR)
                        return@launch
                    }
                    val connection = currentInputConnection
                    val editorInfo = currentEditorInfo
                    if (connection == null || editorInfo == null) {
                        panelViewModel.showImageActions(item)
                        return@launch
                    }
                    val content = InputContentInfoCompat(
                        uri,
                        android.content.ClipDescription(
                            getString(R.string.ime_kind_image),
                            arrayOf("image/png"),
                        ),
                        null,
                    )
                    val committed = InputConnectionCompat.commitContent(
                        connection,
                        editorInfo,
                        content,
                        InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
                        null,
                    )
                    if (committed) {
                        vibrate()
                    } else {
                        panelViewModel.showImageActions(item)
                    }
                }
            }
            ImageInsert.Decision.ACTIONS -> panelViewModel.showImageActions(item)
        }
    }

    private fun copyImageToClipboard(item: PanelItem) {
        serviceScope.launch {
            val uri = downloadImageToCache(item)
            if (uri == null) {
                panelViewModel.showMessage(PanelMessage.IMAGE_ERROR)
                return@launch
            }
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE)
                as? ClipboardManager
            clipboard?.setPrimaryClip(
                ClipData.newUri(
                    contentResolver,
                    getString(R.string.ime_kind_image),
                    uri,
                ),
            )
            panelViewModel.showMessage(PanelMessage.IMAGE_COPIED)
        }
    }

    private fun shareImage(item: PanelItem) {
        serviceScope.launch {
            val uri = downloadImageToCache(item)
            if (uri == null) {
                panelViewModel.showMessage(PanelMessage.IMAGE_ERROR)
                return@launch
            }
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(
                send, getString(R.string.share),
            ).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
            }
            try {
                startActivity(chooser)
            } catch (error: Exception) {
                panelViewModel.showMessage(PanelMessage.IMAGE_ERROR)
            }
        }
    }

    private suspend fun downloadImageToCache(item: PanelItem): Uri? {
        val macId = item.macId ?: return null
        val settings = container.settingsStore.settings.first()
        val mac = settings.defaultMac ?: return null
        val result = container.apiClient.clipboardImage(mac, macId)
        if (result !is ApiResult.Success) return null
        val directory = imageTempDir()
        TempFileCleaner.cleanOld(directory, System.currentTimeMillis())
        val file = File(
            directory, "img_${macId}_${System.currentTimeMillis()}.png",
        )
        return try {
            file.writeBytes(result.data)
            // Apagar após 10 minutos (e ao encerrar o teclado, no onDestroy).
            serviceScope.launch {
                delay(TempFileCleaner.MAX_AGE_MS)
                file.delete()
            }
            FileProvider.getUriForFile(
                this, "$packageName.fileprovider", file,
            )
        } catch (error: Exception) {
            DiagLog.log("Imagem temporária falhou (${error.javaClass.simpleName})")
            null
        }
    }
}

// ---------------------------------------------------------------------------
// Painel Compose do teclado
// ---------------------------------------------------------------------------

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ClipboardPanel(
    viewModel: ClipboardPanelViewModel,
    onBackspace: () -> Unit,
    onSpace: () -> Unit,
    onEnter: () -> Unit,
    onSwitchKeyboard: () -> Unit,
    onImport: () -> Unit,
    onOpenApp: () -> Unit,
) {
    val state by viewModel.state.collectAsState()
    var showSearchKeyboard by rememberSaveable { mutableStateOf(false) }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(state.panelHeightDp.dp),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (!state.panelEnabled) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.ime_panel_disabled),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                return@Column
            }
            if (state.passwordField) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.ime_password_blocked),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = state.query,
                    onValueChange = { viewModel.onQueryChange(it) },
                    placeholder = {
                        Text(stringResource(R.string.ime_search_hint))
                    },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = { showSearchKeyboard = !showSearchKeyboard },
                ) {
                    val searchKeyboardDescription =
                        stringResource(R.string.ime_key_search_keyboard)
                    Text(
                        text = "⌨",
                        modifier = Modifier.semantics {
                            contentDescription = searchKeyboardDescription
                        },
                    )
                }
                MacStateDot(state.macState)
            }

            if (showSearchKeyboard) {
                SearchKeyboard(
                    onKey = { key ->
                        viewModel.onQueryChange(state.query + key)
                    },
                    onBackspace = {
                        viewModel.onQueryChange(state.query.dropLast(1))
                    },
                )
            }

            TabRow(selectedTabIndex = state.tab.ordinal) {
                Tab(
                    selected = state.tab == ClipboardTab.MAC,
                    onClick = { viewModel.selectTab(ClipboardTab.MAC) },
                    text = { Text(stringResource(R.string.ime_tab_mac)) },
                )
                Tab(
                    selected = state.tab == ClipboardTab.PHONE,
                    onClick = { viewModel.selectTab(ClipboardTab.PHONE) },
                    text = { Text(stringResource(R.string.ime_tab_phone)) },
                )
                Tab(
                    selected = state.tab == ClipboardTab.PINNED,
                    onClick = { viewModel.selectTab(ClipboardTab.PINNED) },
                    text = { Text(stringResource(R.string.ime_tab_pinned)) },
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                PanelList(
                    state = state,
                    viewModel = viewModel,
                    onOpenApp = onOpenApp,
                )
            }

            state.message?.let { message ->
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(
                                when (message) {
                                    PanelMessage.FULL_TEXT_ERROR ->
                                        R.string.ime_full_text_error
                                    PanelMessage.IMPORT_EMPTY ->
                                        R.string.ime_import_empty
                                    PanelMessage.IMPORT_DONE ->
                                        R.string.ime_import_done
                                    PanelMessage.IMPORT_IGNORED ->
                                        R.string.ime_import_ignored
                                    PanelMessage.PINNED_FULL ->
                                        R.string.ime_pinned_full
                                    PanelMessage.DELETED -> R.string.ime_deleted
                                    PanelMessage.DELETE_ERROR ->
                                        R.string.ime_delete_error
                                    PanelMessage.IMAGE_ERROR ->
                                        R.string.ime_image_error
                                    PanelMessage.IMAGE_COPIED ->
                                        R.string.ime_image_copied
                                },
                            ),
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        TextButton(onClick = { viewModel.clearMessage() }) {
                            Text(stringResource(R.string.close))
                        }
                    }
                }
            }

            BottomBar(
                onBackspace = onBackspace,
                onSpace = onSpace,
                onEnter = onEnter,
                onSwitchKeyboard = onSwitchKeyboard,
                onImport = onImport,
                onClearAll = { viewModel.requestClearAll() },
            )
        }
    }

    PanelDialogs(state = state, viewModel = viewModel)
}

@Composable
private fun MacStateDot(macState: MacClipboardState) {
    val label = stringResource(
        when (macState) {
            MacClipboardState.READY, MacClipboardState.EMPTY ->
                R.string.conn_connected
            MacClipboardState.LOADING -> R.string.conn_connecting
            MacClipboardState.OFFLINE -> R.string.ime_mac_offline
            MacClipboardState.DISABLED -> R.string.disabled
            MacClipboardState.UNAUTHORIZED -> R.string.conn_unauthorized
            MacClipboardState.NO_MAC -> R.string.ime_no_mac
        },
    )
    Text(
        text = "● $label",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PanelList(
    state: ClipboardPanelState,
    viewModel: ClipboardPanelViewModel,
    onOpenApp: () -> Unit,
) {
    val items = state.visibleItems()
    val searching = state.appliedQuery.isNotBlank()

    if (state.tab == ClipboardTab.MAC) {
        when (state.macState) {
            MacClipboardState.LOADING -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
                return
            }
            MacClipboardState.DISABLED -> {
                PanelEmptyMessage(
                    text = stringResource(R.string.ime_mac_disabled),
                )
                return
            }
            MacClipboardState.UNAUTHORIZED -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(stringResource(R.string.ime_mac_unauthorized))
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(onClick = onOpenApp) {
                        Text(stringResource(R.string.ime_open_app))
                    }
                }
                return
            }
            MacClipboardState.NO_MAC -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(stringResource(R.string.ime_no_mac))
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(onClick = onOpenApp) {
                        Text(stringResource(R.string.ime_open_app))
                    }
                }
                return
            }
            MacClipboardState.OFFLINE -> {
                Column(modifier = Modifier.fillMaxSize()) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.ime_mac_offline),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(8.dp),
                        )
                    }
                    ItemList(items, state, viewModel, searching)
                }
                return
            }
            MacClipboardState.READY, MacClipboardState.EMPTY -> Unit
        }
    }

    if (items.isEmpty()) {
        PanelEmptyMessage(
            text = stringResource(
                when {
                    searching -> R.string.ime_search_empty
                    state.tab == ClipboardTab.MAC -> R.string.ime_mac_empty
                    state.tab == ClipboardTab.PHONE -> R.string.ime_phone_empty
                    else -> R.string.ime_pinned_empty
                },
            ),
        )
        return
    }
    ItemList(items, state, viewModel, searching)
}

@Composable
private fun PanelEmptyMessage(text: String) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ItemList(
    items: List<PanelItem>,
    state: ClipboardPanelState,
    viewModel: ClipboardPanelViewModel,
    searching: Boolean,
) {
    if (items.isEmpty()) {
        PanelEmptyMessage(
            text = stringResource(
                if (searching) R.string.ime_search_empty
                else R.string.ime_mac_empty,
            ),
        )
        return
    }
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(items, key = { it.key }) { item ->
            PanelItemRow(
                item = item,
                thumbnail = item.macId?.let { state.thumbnails[it] },
                loading = state.loadingItemKey == item.key,
                onTap = { viewModel.onItemTap(item) },
                onLongPress = { viewModel.onItemLongPress(item) },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PanelItemRow(
    item: PanelItem,
    thumbnail: ByteArray?,
    loading: Boolean,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
) {
    val kindLabel = stringResource(
        when (item.kind) {
            "url" -> R.string.ime_kind_url
            "email" -> R.string.ime_kind_email
            "image" -> R.string.ime_kind_image
            else -> R.string.ime_kind_text
        },
    )
    val relative = Formatters.relativeTime(
        item.timestampMs, System.currentTimeMillis(),
    )
    val description = stringResource(
        R.string.ime_item_accessibility,
        kindLabel,
        listOfNotNull(item.sourceApp, relative).joinToString(", "),
    )
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onTap, onLongClick = onLongPress)
            .semantics { contentDescription = description },
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (item.isImage) {
                val bitmap = remember(thumbnail) {
                    thumbnail?.let {
                        BitmapFactory.decodeByteArray(it, 0, it.size)
                    }
                }
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = kindLabel,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.size(56.dp),
                    )
                } else {
                    Box(
                        modifier = Modifier.size(56.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("🖼")
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = kindLabel,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    if (item.imageWidth != null && item.imageHeight != null) {
                        Text(
                            text = stringResource(
                                R.string.ime_image_size,
                                item.imageWidth,
                                item.imageHeight,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = listOfNotNull(item.sourceApp, relative)
                            .joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                Text(
                    text = when (item.kind) {
                        "url" -> "🔗"
                        "email" -> "✉"
                        else -> "📝"
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.preview,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = listOfNotNull(item.sourceApp, relative)
                            .joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (loading) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun BottomBar(
    onBackspace: () -> Unit,
    onSpace: () -> Unit,
    onEnter: () -> Unit,
    onSwitchKeyboard: () -> Unit,
    onImport: () -> Unit,
    onClearAll: () -> Unit,
) {
    var backspaceRepeating by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(backspaceRepeating) {
        if (backspaceRepeating) {
            delay(400)
            while (backspaceRepeating) {
                onBackspace()
                delay(60)
            }
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RepeatButton(
            label = "⌫",
            description = stringResource(R.string.ime_key_backspace),
            onPress = {
                onBackspace()
                backspaceRepeating = true
            },
            onRelease = { backspaceRepeating = false },
            modifier = Modifier.weight(1f),
        )
        OutlinedButton(onClick = onSpace, modifier = Modifier.weight(2f)) {
            Text(stringResource(R.string.ime_key_space))
        }
        OutlinedButton(onClick = onEnter, modifier = Modifier.weight(1.2f)) {
            Text(stringResource(R.string.ime_key_enter))
        }
        OutlinedButton(onClick = onImport, modifier = Modifier.weight(1.2f)) {
            Text("📥 " + stringResource(R.string.ime_import))
        }
        OutlinedButton(
            onClick = onSwitchKeyboard,
            modifier = Modifier.weight(1f),
        ) {
            val switchDescription = stringResource(R.string.ime_key_switch)
            Text(
                text = "🌐",
                modifier = Modifier.semantics {
                    contentDescription = switchDescription
                },
            )
        }
        TextButton(onClick = onClearAll) {
            Text(stringResource(R.string.ime_clear_all))
        }
    }
}

@Composable
private fun RepeatButton(
    label: String,
    description: String,
    onPress: () -> Unit,
    onRelease: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .height(40.dp)
            .semantics { contentDescription = description },
        shape = MaterialTheme.shapes.small,
        border = androidx.compose.foundation.BorderStroke(
            1.dp, MaterialTheme.colorScheme.outline,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures(
                        onPress = {
                            onPress()
                            try {
                                tryAwaitRelease()
                            } finally {
                                onRelease()
                            }
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(label)
        }
    }
}

@Composable
private fun SearchKeyboard(
    onKey: (String) -> Unit,
    onBackspace: () -> Unit,
) {
    val rows = listOf("1234567890", "qwertyuiop", "asdfghjkl", "zxcvbnm")
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        rows.forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                row.forEach { key ->
                    OutlinedButton(
                        onClick = { onKey(key.toString()) },
                        modifier = Modifier.weight(1f),
                        contentPadding = androidx.compose.foundation.layout
                            .PaddingValues(horizontal = 2.dp, vertical = 6.dp),
                    ) {
                        Text(key.toString())
                    }
                }
                if (row == rows.last()) {
                    OutlinedButton(
                        onClick = onBackspace,
                        modifier = Modifier.weight(1.4f),
                        contentPadding = androidx.compose.foundation.layout
                            .PaddingValues(horizontal = 2.dp, vertical = 6.dp),
                    ) {
                        Text("⌫")
                    }
                }
            }
        }
    }
}

@Composable
private fun PanelDialogs(
    state: ClipboardPanelState,
    viewModel: ClipboardPanelViewModel,
) {
    state.actionItem?.let { item ->
        val isPinned = item.fullText?.let { state.pinnedTexts.contains(it) }
            ?: state.pinnedTexts.contains(item.preview)
        AlertDialog(
            onDismissRequest = { viewModel.dismissActions() },
            title = {
                Text(
                    text = item.preview.ifBlank {
                        stringResource(R.string.ime_kind_image)
                    },
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            text = {
                Column {
                    if (!item.isImage) {
                        TextButton(onClick = { viewModel.togglePin(item) }) {
                            Text(
                                stringResource(
                                    if (isPinned) R.string.ime_action_unpin
                                    else R.string.ime_action_pin,
                                ),
                            )
                        }
                        TextButton(onClick = { viewModel.viewFull(item) }) {
                            Text(stringResource(R.string.ime_action_view_full))
                        }
                    }
                    TextButton(onClick = { viewModel.deleteItem(item) }) {
                        Text(stringResource(R.string.ime_action_delete))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissActions() }) {
                    Text(stringResource(R.string.close))
                }
            },
        )
    }

    state.viewFullItem?.let {
        AlertDialog(
            onDismissRequest = { viewModel.dismissViewFull() },
            title = { Text(stringResource(R.string.ime_action_view_full)) },
            text = {
                Text(
                    text = state.viewFullText
                        ?: stringResource(R.string.ime_full_text_error),
                    modifier = Modifier.height(200.dp),
                )
            },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissViewFull() }) {
                    Text(stringResource(R.string.close))
                }
            },
        )
    }

    state.imageActionItem?.let { item ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissImageActions() },
            title = { Text(stringResource(R.string.ime_image_actions_title)) },
            text = {
                Column {
                    TextButton(onClick = { viewModel.copyImage(item) }) {
                        Text(stringResource(R.string.ime_image_copy_phone))
                    }
                    TextButton(onClick = { viewModel.shareImage(item) }) {
                        Text(stringResource(R.string.ime_image_share))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissImageActions() }) {
                    Text(stringResource(R.string.close))
                }
            },
        )
    }

    if (state.confirmClear) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissClearAll() },
            title = { Text(stringResource(R.string.ime_clear_all_title)) },
            text = {
                Text(
                    stringResource(
                        when (state.tab) {
                            ClipboardTab.MAC ->
                                R.string.ime_clear_all_message_mac
                            ClipboardTab.PHONE ->
                                R.string.ime_clear_all_message_phone
                            ClipboardTab.PINNED ->
                                R.string.ime_clear_all_message_pinned
                        },
                    ),
                )
            },
            confirmButton = {
                Button(onClick = { viewModel.clearAll() }) {
                    Text(stringResource(R.string.delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissClearAll() }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}
