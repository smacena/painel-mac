package br.dev.painelmac.ime

import android.content.ClipData
import android.content.ClipboardManager
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.inputmethodservice.InputMethodService
import android.net.Uri
import android.os.Build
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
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
import br.dev.painelmac.domain.ThumbnailSizing
import br.dev.painelmac.ui.theme.PainelMacTheme
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Teclado somente de colagem: sem teclas de letras, nunca lê o que o
 * usuário digita e só fala com o Mac pareado.
 *
 * Compose dentro do IME exige LifecycleOwner, ViewModelStoreOwner e
 * SavedStateRegistryOwner na raiz da janela antes de anexar o ComposeView.
 *
 * Nota (auditoria A14): este arquivo é grande, mas extrair partes dele
 * sem compilar/testar no aparelho é arriscado — estado de input, geração
 * de campo e jobs de colagem são compartilhados entre os métodos.
 * Divisão fica para quando houver build + teste de IME verdes no CI.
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
    /** Geração do campo atual: troca/fim de input invalida async em voo. */
    private var inputGeneration = 0L
    private val pasteJobs = mutableSetOf<Job>()
    /** Serializa capturas/importações do clipboard do celular. */
    private val captureMutex = Mutex()

    private val clipboardListener =
        ClipboardManager.OnPrimaryClipChangedListener {
            capturePhoneClipboard()
        }

    // ViewModelStore.put é RestrictedApi, mas é o jeito de registrar
    // o ViewModel do painel no store do IME (sem activity).
    @SuppressLint("RestrictedApi")
    override fun onCreate() {
        super.onCreate()
        savedStateController.performRestore(null)
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        container = (application as PainelMacApp).container
        panelViewModel = ClipboardPanelViewModel(container)
        panelViewModel.targetSnapshotProvider = { currentTarget() }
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
        // Só arquivos velhos: imagem recém-colada pode ainda estar em uso
        // pelo app de destino; a limpeza de 10 min cuida do resto.
        TempFileCleaner.cleanOld(imageTempDir(), System.currentTimeMillis())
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
                        onSpace = { commitSpace() },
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
        if (!restarting ||
            info?.packageName != currentEditorInfo?.packageName ||
            info?.inputType != currentEditorInfo?.inputType
        ) {
            inputGeneration++
        }
        currentEditorInfo = info
        panelViewModel.onPasswordFieldChanged(
            PasswordFieldDetector.isPassword(info?.inputType ?: 0),
        )
    }

    override fun onFinishInput() {
        // Nada assíncrono pode inserir depois que o campo acabou; o
        // editor é limpo para nenhum alvo velho validar depois.
        inputGeneration++
        currentEditorInfo = null
        pasteJobs.forEach { it.cancel() }
        pasteJobs.clear()
        panelViewModel.cancelPendingPaste()
        panelViewModel.clearSensitiveState()
        super.onFinishInput()
    }

    private fun currentTarget(): PasteTarget? {
        val info = currentEditorInfo ?: return null
        return PasteTarget(
            packageName = info.packageName,
            inputType = info.inputType,
            contentMimeTypes = EditorInfoCompat.getContentMimeTypes(info)
                .toList(),
            inputGeneration = inputGeneration,
        )
    }

    private fun isPasswordFieldNow(): Boolean =
        currentEditorInfo == null ||
            PasswordFieldDetector.isPassword(currentEditorInfo?.inputType ?: 0)

    /**
     * O campo de agora ainda é o capturado no toque (e não é senha)?
     * Fail-closed: alvo ausente ou editor ausente nunca valida.
     */
    private fun isTargetStillValid(target: PasteTarget?): Boolean {
        if (target == null || isPasswordFieldNow()) return false
        val now = currentTarget() ?: return false
        return target.packageName == now.packageName &&
            target.inputType == now.inputType &&
            target.inputGeneration == now.inputGeneration
    }

    // ------------------------------------------------------------------
    // Colagem
    // ------------------------------------------------------------------

    private fun handlePasteEvent(event: PasteEvent) {
        when (event) {
            is PasteEvent.Text -> {
                if (isTargetStillValid(event.target)) commitText(event.text)
            }
            is PasteEvent.Image -> pasteImage(event.item, event)
            // Copiar/compartilhar não insere no campo, mas campo de senha
            // (ou editor desconhecido) bloqueia mesmo assim.
            is PasteEvent.CopyImage -> {
                if (!isPasswordFieldNow() &&
                    !panelViewModel.state.value.passwordField
                ) {
                    copyImageToClipboard(event.item, event)
                }
            }
            is PasteEvent.ShareImage -> {
                if (!isPasswordFieldNow() &&
                    !panelViewModel.state.value.passwordField
                ) {
                    shareImage(event.item, event)
                }
            }
        }
    }

    private fun launchPaste(block: suspend () -> Unit): Job {
        val job = serviceScope.launch { block() }
        pasteJobs += job
        job.invokeOnCompletion { pasteJobs -= job }
        return job
    }

    private fun commitText(text: String) {
        if (isPasswordFieldNow()) return
        val connection = currentInputConnection ?: return
        for (chunk in ClipboardPanelLogic.chunkText(text)) {
            if (!connection.commitText(chunk, 1)) {
                panelViewModel.showMessage(PanelMessage.PASTE_ERROR)
                return
            }
        }
        vibrate()
    }

    /** Espaço é tecla do usuário (como backspace/enter): vale em senha. */
    private fun commitSpace() {
        val connection = currentInputConnection ?: return
        if (connection.commitText(" ", 1)) vibrate()
    }

    private fun deleteBackward() {
        val connection = currentInputConnection ?: return
        // Apaga 1 code point (emoji/par de surrogates inteiro) sem ler o
        // texto do campo: este teclado nunca lê o que o usuário digita.
        // deleteSurroundingTextInCodePoints é API 24+; minSdk é 26.
        connection.deleteSurroundingTextInCodePoints(1, 0)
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
        if (isPasswordFieldNow() ||
            panelViewModel.state.value.passwordField
        ) {
            return
        }
        val generation = inputGeneration
        serviceScope.launch {
            // Leitura do clipboard fora da main: conteúdo enorme (HTML/Uri)
            // não trava a UI do teclado. A decisão final revalida campo,
            // geração e sensibilidade na main, antes de gravar.
            val snapshot = withContext(Dispatchers.IO) { readCurrentClip() }
                ?: return@launch
            if (snapshot.sensitive || snapshot.tooLarge) return@launch
            if (snapshot.text == lastOwnClipText) return@launch
            captureMutex.withLock {
                if (generation != inputGeneration || isPasswordFieldNow() ||
                    panelViewModel.state.value.passwordField ||
                    !inputViewShown
                ) {
                    return@withLock
                }
                val settings = container.settingsStore.settings.first()
                if (!settings.clipboard.capturePhone ||
                    !settings.clipboard.panelEnabled
                ) {
                    return@withLock
                }
                if (generation != inputGeneration || isPasswordFieldNow()) {
                    return@withLock
                }
                val item = container.phoneHistoryStore.addPhone(snapshot.text)
                if (item != null) {
                    panelViewModel.onPhoneCaptured()
                } else if (container.phoneHistoryStore.persistError.value) {
                    // Falha de gravação visível, sem fingir que capturou.
                    panelViewModel.showMessage(PanelMessage.HISTORY_ERROR)
                }
            }
        }
    }

    private fun importCurrentClipboard() {
        if (panelViewModel.state.value.passwordField ||
            isPasswordFieldNow()
        ) {
            return
        }
        val generation = inputGeneration
        serviceScope.launch {
            val snapshot = withContext(Dispatchers.IO) { readCurrentClip() }
            captureMutex.withLock {
                if (snapshot == null || snapshot.text.isBlank()) {
                    panelViewModel.onImportResult(
                        ClipboardPanelViewModel.ImportResult.EMPTY,
                    )
                    return@withLock
                }
                if (snapshot.tooLarge ||
                    generation != inputGeneration || isPasswordFieldNow() ||
                    panelViewModel.state.value.passwordField
                ) {
                    panelViewModel.onImportResult(
                        ClipboardPanelViewModel.ImportResult.IGNORED,
                    )
                    return@withLock
                }
                val decision = ClipboardFilter.evaluate(
                    snapshot.text, isSensitive = snapshot.sensitive,
                )
                if (decision != ClipboardFilter.Decision.STORE) {
                    panelViewModel.onImportResult(
                        ClipboardPanelViewModel.ImportResult.IGNORED,
                    )
                    return@withLock
                }
                val item = container.phoneHistoryStore
                    .addPhone(snapshot.text)
                panelViewModel.onImportResult(
                    if (item != null) {
                        ClipboardPanelViewModel.ImportResult.DONE
                    } else {
                        ClipboardPanelViewModel.ImportResult.IGNORED
                    },
                )
            }
        }
    }

    private data class ClipSnapshot(
        val text: String,
        val sensitive: Boolean,
        val tooLarge: Boolean = false,
    )

    /**
     * Um único primaryClip: sensível e texto do mesmo objeto. Texto/HTML
     * já presentes são medidos ANTES de qualquer coerção; acima do teto
     * nem converte. Chamado fora da main (ver capturas acima).
     */
    private fun readCurrentClip(): ClipSnapshot? {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE)
            as? ClipboardManager ?: return null
        val clip = clipboard.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        val description = clip.description
        // Clipe criado pelo próprio app (comando copiado, imagem) não entra.
        if (description?.label?.toString() == getString(R.string.app_name)) {
            return null
        }
        val sensitive = description?.extras?.getBoolean(
            "android.content.extra.IS_SENSITIVE", false,
        ) ?: false
        val hasText = description?.let {
            it.hasMimeType("text/plain") || it.hasMimeType("text/html") ||
                it.hasMimeType("text/uri-list")
        } ?: true
        if (!hasText) return null
        val item = clip.getItemAt(0)
        val declaredLength = maxOf(
            item.text?.length ?: 0,
            item.htmlText?.length ?: 0,
        )
        if (declaredLength > MAX_CLIP_CHARS) {
            return ClipSnapshot("", sensitive, tooLarge = true)
        }
        val text = try {
            item.coerceToText(this)?.toString()
        } catch (error: Exception) {
            null
        } ?: return null
        if (text.length > MAX_CLIP_CHARS) {
            return ClipSnapshot("", sensitive, tooLarge = true)
        }
        return ClipSnapshot(text, sensitive)
    }

    private companion object {
        /** Acima do limite de item (100 KB): nem tenta guardar. */
        const val MAX_CLIP_CHARS = 256 * 1024
    }

    // ------------------------------------------------------------------
    // Imagens
    // ------------------------------------------------------------------

    private fun imageTempDir(): File =
        File(cacheDir, "clipboard_images").apply { mkdirs() }

    private fun pasteImage(item: PanelItem, event: PasteEvent) {
        if (!isTargetStillValid(event.target)) return
        val mimeTypes = event.target?.contentMimeTypes?.toTypedArray()
            ?: currentEditorInfo?.let {
                EditorInfoCompat.getContentMimeTypes(it)
            }
        when (ImageInsert.decide(mimeTypes)) {
            ImageInsert.Decision.COMMIT_CONTENT -> {
                val generation = inputGeneration
                launchPaste {
                    val uri = downloadImageToCache(item, event.macId)
                    if (uri == null) {
                        panelViewModel.showMessage(PanelMessage.IMAGE_ERROR)
                        return@launchPaste
                    }
                    // Revalida após o download: mesmo campo, sem senha.
                    if (generation != inputGeneration ||
                        !isTargetStillValid(event.target)
                    ) {
                        return@launchPaste
                    }
                    val connection = currentInputConnection
                    val editorInfo = currentEditorInfo
                    if (connection == null || editorInfo == null) {
                        panelViewModel.showImageActions(item)
                        return@launchPaste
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

    private fun copyImageToClipboard(item: PanelItem, event: PasteEvent) {
        if (isPasswordFieldNow()) return
        val generation = inputGeneration
        launchPaste {
            val uri = downloadImageToCache(item, event.macId)
            if (uri == null) {
                panelViewModel.showMessage(PanelMessage.IMAGE_ERROR)
                return@launchPaste
            }
            // Revalida após o download: campo não virou senha/acabou.
            if (generation != inputGeneration || isPasswordFieldNow() ||
                panelViewModel.state.value.passwordField
            ) {
                return@launchPaste
            }
            // Registra o próprio clipe para a captura não o regravar.
            lastOwnClipText = uri.toString()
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

    private fun shareImage(item: PanelItem, event: PasteEvent) {
        if (isPasswordFieldNow()) return
        val generation = inputGeneration
        launchPaste {
            val uri = downloadImageToCache(item, event.macId)
            if (uri == null) {
                panelViewModel.showMessage(PanelMessage.IMAGE_ERROR)
                return@launchPaste
            }
            if (generation != inputGeneration || isPasswordFieldNow() ||
                panelViewModel.state.value.passwordField
            ) {
                return@launchPaste
            }
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                // Sem clipData, alguns destinos não recebem a concessão
                // de leitura da URI mesmo com a flag.
                clipData = ClipData.newUri(
                    contentResolver,
                    getString(R.string.ime_kind_image),
                    uri,
                )
            }
            val chooser = Intent.createChooser(
                send, getString(R.string.share),
            ).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                clipData = send.clipData
            }
            try {
                startActivity(chooser)
            } catch (error: Exception) {
                panelViewModel.showMessage(PanelMessage.IMAGE_ERROR)
            }
        }
    }

    private suspend fun downloadImageToCache(
        item: PanelItem,
        ownerMacId: String?,
    ): Uri? {
        val macId = item.macId ?: return null
        val settings = container.settingsStore.settings.first()
        // Baixa do Mac dono do item, não necessariamente do padrão atual.
        val mac = settings.macById(ownerMacId) ?: return null
        val result = container.apiClient.clipboardImage(mac, macId)
        if (result !is ApiResult.Success) return null
        val directory = imageTempDir()
        val file = File(
            directory, "img_${macId}_${System.currentTimeMillis()}.png",
        )
        return try {
            withContext(Dispatchers.IO) {
                TempFileCleaner.cleanOld(directory, System.currentTimeMillis())
                file.writeBytes(result.data)
            }
            // Apagar após 10 minutos (arquivo em uso pelo destino até lá).
            serviceScope.launch {
                delay(TempFileCleaner.MAX_AGE_MS)
                withContext(Dispatchers.IO) { file.delete() }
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

/**
 * Miniatura com bounds + downsample por dimensão máxima E total de
 * pixels: proporção extrema (100000x10) não decodifica inteira.
 * OutOfMemoryError é Error, não Exception: tratado à parte.
 */
private fun decodeThumbnail(bytes: ByteArray): android.graphics.Bitmap? {
    if (bytes.isEmpty() || bytes.size > 512 * 1024) return null
    return try {
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = ThumbnailSizing.sampleSize(
                bounds.outWidth, bounds.outHeight,
            )
            inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
        }
        val bitmap = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size, options,
        ) ?: return null
        if (bitmap.width > ThumbnailSizing.MAX_DIMENSION * 2 ||
            bitmap.height > ThumbnailSizing.MAX_DIMENSION * 2 ||
            bitmap.width.toLong() * bitmap.height.toLong() >
            ThumbnailSizing.MAX_PIXELS * 4L
        ) {
            bitmap.recycle()
            null
        } else {
            bitmap
        }
    } catch (error: OutOfMemoryError) {
        null
    } catch (error: Exception) {
        null
    }
}

private fun String.dropLastCodePoint(): String {
    if (isEmpty()) return this
    val lastIndex = length - 1
    return if (lastIndex > 0 && this[lastIndex].isLowSurrogate() &&
        this[lastIndex - 1].isHighSurrogate()
    ) {
        substring(0, lastIndex - 1)
    } else {
        substring(0, lastIndex)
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

    if (!state.panelEnabled) {
        // Barra mínima: só o aviso e trocar de teclado (sem rede/socket).
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .height(72.dp),
            color = MaterialTheme.colorScheme.background,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.ime_panel_disabled),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(onClick = onSwitchKeyboard) {
                    Text(stringResource(R.string.ime_key_switch))
                }
            }
        }
        return
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(state.panelHeightDp.dp),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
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

            if (!state.passwordField) {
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
                        viewModel.onQueryChange(
                            state.query.dropLastCodePoint(),
                        )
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
            } else {
                // Campo de senha: lista e ações de leitura escondidas.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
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
                                    PanelMessage.HISTORY_UNREADABLE ->
                                        R.string.ime_history_unreadable
                                    PanelMessage.HISTORY_ERROR ->
                                        R.string.ime_history_error
                                    PanelMessage.PASTE_ERROR ->
                                        R.string.ime_paste_error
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
                showReadActions = !state.passwordField,
            )
        }
    }

    if (!state.passwordField) {
        PanelDialogs(state = state, viewModel = viewModel)
    }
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
                    state.historyUnreadable &&
                        state.tab != ClipboardTab.MAC ->
                        R.string.ime_history_unreadable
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
                thumbnail = state.thumbnailFor(item),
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
        if (item.isImage) {
            kindLabel
        } else {
            "$kindLabel: ${item.preview.take(80)}"
        },
        listOfNotNull(item.sourceApp, relative).joinToString(", "),
    )
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onTap, onLongClick = onLongPress)
            .semantics(mergeDescendants = true) {
                contentDescription = description
            },
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (item.isImage) {
                val bitmap = remember(thumbnail) {
                    thumbnail?.let { decodeThumbnail(it) }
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
    showReadActions: Boolean = true,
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
        if (showReadActions) {
            OutlinedButton(onClick = onImport, modifier = Modifier.weight(1.2f)) {
                Text("📥 " + stringResource(R.string.ime_import))
            }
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
        if (showReadActions) {
            TextButton(onClick = onClearAll) {
                Text(stringResource(R.string.ime_clear_all))
            }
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
            .height(48.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = description
                role = Role.Button
            },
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
                        val backspaceDescription =
                            stringResource(R.string.ime_key_backspace)
                        Text(
                            text = "⌫",
                            modifier = Modifier.semantics {
                                contentDescription = backspaceDescription
                            },
                        )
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
                    modifier = Modifier
                        .height(200.dp)
                        .verticalScroll(rememberScrollState()),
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
                        when {
                            state.historyUnreadable &&
                                state.confirmClearTab != ClipboardTab.MAC ->
                                R.string.ime_clear_unreadable_message
                            state.confirmClearTab == ClipboardTab.MAC ->
                                R.string.ime_clear_all_message_mac
                            state.confirmClearTab == ClipboardTab.PINNED ->
                                R.string.ime_clear_all_message_pinned
                            else ->
                                R.string.ime_clear_all_message_phone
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
