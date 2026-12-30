package br.dev.painelmac.ime

import android.content.ClipboardManager
import android.content.Context
import br.dev.painelmac.AppContainer
import br.dev.painelmac.R
import br.dev.painelmac.domain.ClipboardFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Captura/importação do clipboard do celular para o histórico do
 * telefone (extraído do PainelMacInputMethodService, auditoria N7).
 *
 * O estado do campo (geração, senha, painel visível, último clipe
 * próprio) continua no service e é lido pelas lambdas no mesmo ponto
 * em que o código original lia os campos; o mutex de captura, que só
 * captura e importação usam, mora aqui.
 */
internal class ImeClipboardCapture(
    private val context: Context,
    private val container: AppContainer,
    private val panelViewModel: ClipboardPanelViewModel,
    private val serviceScope: CoroutineScope,
    private val isInputViewShown: () -> Boolean,
    private val isPasswordFieldNow: () -> Boolean,
    private val inputGeneration: () -> Long,
    private val lastOwnClipText: () -> String?,
) {
    /** Serializa capturas/importações do clipboard do celular. */
    private val captureMutex = Mutex()

    fun capturePhoneClipboard() {
        if (!isInputViewShown()) return
        if (isPasswordFieldNow() ||
            panelViewModel.state.value.passwordField
        ) {
            return
        }
        val generation = inputGeneration()
        serviceScope.launch {
            // Leitura do clipboard fora da main: conteúdo enorme (HTML/Uri)
            // não trava a UI do teclado. A decisão final revalida campo,
            // geração e sensibilidade na main, antes de gravar.
            val snapshot = withContext(Dispatchers.IO) { readCurrentClip() }
                ?: return@launch
            if (snapshot.sensitive || snapshot.tooLarge) return@launch
            if (snapshot.text == lastOwnClipText()) return@launch
            captureMutex.withLock {
                if (generation != inputGeneration() || isPasswordFieldNow() ||
                    panelViewModel.state.value.passwordField ||
                    !isInputViewShown()
                ) {
                    return@withLock
                }
                val settings = container.settingsStore.settings.first()
                if (!settings.clipboard.capturePhone ||
                    !settings.clipboard.panelEnabled
                ) {
                    return@withLock
                }
                if (generation != inputGeneration() || isPasswordFieldNow()) {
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

    fun importCurrentClipboard() {
        if (panelViewModel.state.value.passwordField ||
            isPasswordFieldNow()
        ) {
            return
        }
        val generation = inputGeneration()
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
                    generation != inputGeneration() || isPasswordFieldNow() ||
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
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
            as? ClipboardManager ?: return null
        val clip = clipboard.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        val description = clip.description
        // Clipe criado pelo próprio app (comando copiado, imagem) não entra.
        if (description?.label?.toString() == context.getString(R.string.app_name)) {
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
            item.coerceToText(context)?.toString()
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
}
