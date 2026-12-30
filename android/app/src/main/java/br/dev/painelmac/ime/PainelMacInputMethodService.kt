package br.dev.painelmac.ime

import android.content.ClipboardManager
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.inputmethod.EditorInfoCompat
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
import br.dev.painelmac.domain.ClipboardPanelLogic
import br.dev.painelmac.domain.PasswordFieldDetector
import br.dev.painelmac.domain.TempFileCleaner
import br.dev.painelmac.ui.theme.PainelMacTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Teclado somente de colagem: sem teclas de letras, nunca lê o que o
 * usuário digita e só fala com o Mac pareado.
 *
 * Compose dentro do IME exige LifecycleOwner, ViewModelStoreOwner e
 * SavedStateRegistryOwner na raiz da janela antes de anexar o ComposeView.
 *
 * Captura do clipboard, inserção de imagens e o painel Compose moram
 * em arquivos próprios (ImeClipboardCapture, ImeImageInsertion,
 * ImeClipboardPanel; auditoria N7); estado de input, geração de campo
 * e jobs de colagem continuam aqui, lidos via lambdas.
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
    private lateinit var clipboardCapture: ImeClipboardCapture
    private lateinit var imageInsertion: ImeImageInsertion

    private val clipboardListener =
        ClipboardManager.OnPrimaryClipChangedListener {
            clipboardCapture.capturePhoneClipboard()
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
        clipboardCapture = ImeClipboardCapture(
            context = this,
            container = container,
            panelViewModel = panelViewModel,
            serviceScope = serviceScope,
            isInputViewShown = { inputViewShown },
            isPasswordFieldNow = { isPasswordFieldNow() },
            inputGeneration = { inputGeneration },
            lastOwnClipText = { lastOwnClipText },
        )
        imageInsertion = ImeImageInsertion(
            context = this,
            container = container,
            panelViewModel = panelViewModel,
            serviceScope = serviceScope,
            inputGeneration = { inputGeneration },
            currentEditorInfo = { currentEditorInfo },
            currentInputConnection = { currentInputConnection },
            isPasswordFieldNow = { isPasswordFieldNow() },
            isTargetStillValid = { target -> isTargetStillValid(target) },
            launchPasteJob = { block -> launchPaste(block) },
            vibrate = { vibrate() },
            recordOwnClipText = { text -> lastOwnClipText = text },
        )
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

    /** DESTROYED é terminal: callbacks tardios não podem sair dele. */
    private fun moveLifecycle(state: Lifecycle.State) {
        if (lifecycleRegistry.currentState != Lifecycle.State.DESTROYED) {
            lifecycleRegistry.currentState = state
        }
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onCreateInputView(): View {
        moveLifecycle(Lifecycle.State.STARTED)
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
                        onImport = { clipboardCapture.importCurrentClipboard() },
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
        moveLifecycle(Lifecycle.State.RESUMED)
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
        moveLifecycle(Lifecycle.State.STARTED)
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
            is PasteEvent.Image -> imageInsertion.pasteImage(event.item, event)
            // Copiar/compartilhar não insere no campo, mas campo de senha
            // (ou editor desconhecido) bloqueia mesmo assim.
            is PasteEvent.CopyImage -> {
                if (!isPasswordFieldNow() &&
                    !panelViewModel.state.value.passwordField
                ) {
                    imageInsertion.copyImageToClipboard(event.item, event)
                }
            }
            is PasteEvent.ShareImage -> {
                if (!isPasswordFieldNow() &&
                    !panelViewModel.state.value.passwordField
                ) {
                    imageInsertion.shareImage(event.item, event)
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
}
