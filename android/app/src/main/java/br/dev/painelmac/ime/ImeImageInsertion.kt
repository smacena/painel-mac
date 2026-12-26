package br.dev.painelmac.ime

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.core.content.FileProvider
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import br.dev.painelmac.AppContainer
import br.dev.painelmac.R
import br.dev.painelmac.data.remote.ApiResult
import br.dev.painelmac.diagnostics.DiagLog
import br.dev.painelmac.domain.ImageInsert
import br.dev.painelmac.domain.PanelItem
import br.dev.painelmac.domain.TempFileCleaner
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Inserção/compartilhamento de imagens do painel (extraído do
 * PainelMacInputMethodService, auditoria N7): commit de conteúdo no
 * campo, cópia para o clipboard do celular, share e download para
 * arquivo temporário via FileProvider.
 *
 * Estado do campo e ciclo de vida dos jobs continuam no service e são
 * acessados pelas lambdas nos mesmos pontos do código original.
 */
internal class ImeImageInsertion(
    private val context: Context,
    private val container: AppContainer,
    private val panelViewModel: ClipboardPanelViewModel,
    private val serviceScope: CoroutineScope,
    private val inputGeneration: () -> Long,
    private val currentEditorInfo: () -> EditorInfo?,
    private val currentInputConnection: () -> InputConnection?,
    private val isPasswordFieldNow: () -> Boolean,
    private val isTargetStillValid: (PasteTarget?) -> Boolean,
    private val launchPasteJob: (suspend () -> Unit) -> Job,
    private val vibrate: () -> Unit,
    private val recordOwnClipText: (String) -> Unit,
) {
    private fun launchPaste(block: suspend () -> Unit): Job =
        launchPasteJob(block)

    fun pasteImage(item: PanelItem, event: PasteEvent) {
        if (!isTargetStillValid(event.target)) return
        val mimeTypes = event.target?.contentMimeTypes?.toTypedArray()
            ?: currentEditorInfo()?.let {
                EditorInfoCompat.getContentMimeTypes(it)
            }
        when (ImageInsert.decide(mimeTypes)) {
            ImageInsert.Decision.COMMIT_CONTENT -> {
                val generation = inputGeneration()
                launchPaste {
                    val uri = downloadImageToCache(item, event.macId)
                    if (uri == null) {
                        panelViewModel.showMessage(PanelMessage.IMAGE_ERROR)
                        return@launchPaste
                    }
                    // Revalida após o download: mesmo campo, sem senha.
                    if (generation != inputGeneration() ||
                        !isTargetStillValid(event.target)
                    ) {
                        return@launchPaste
                    }
                    val connection = currentInputConnection()
                    val editorInfo = currentEditorInfo()
                    if (connection == null || editorInfo == null) {
                        panelViewModel.showImageActions(item)
                        return@launchPaste
                    }
                    val content = InputContentInfoCompat(
                        uri,
                        android.content.ClipDescription(
                            context.getString(R.string.ime_kind_image),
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

    fun copyImageToClipboard(item: PanelItem, event: PasteEvent) {
        if (isPasswordFieldNow()) return
        val generation = inputGeneration()
        launchPaste {
            val uri = downloadImageToCache(item, event.macId)
            if (uri == null) {
                panelViewModel.showMessage(PanelMessage.IMAGE_ERROR)
                return@launchPaste
            }
            // Revalida após o download: campo não virou senha/acabou.
            if (generation != inputGeneration() || isPasswordFieldNow() ||
                panelViewModel.state.value.passwordField
            ) {
                return@launchPaste
            }
            // Registra o próprio clipe para a captura não o regravar.
            recordOwnClipText(uri.toString())
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
                as? ClipboardManager
            clipboard?.setPrimaryClip(
                ClipData.newUri(
                    context.contentResolver,
                    context.getString(R.string.ime_kind_image),
                    uri,
                ),
            )
            panelViewModel.showMessage(PanelMessage.IMAGE_COPIED)
        }
    }

    fun shareImage(item: PanelItem, event: PasteEvent) {
        if (isPasswordFieldNow()) return
        val generation = inputGeneration()
        launchPaste {
            val uri = downloadImageToCache(item, event.macId)
            if (uri == null) {
                panelViewModel.showMessage(PanelMessage.IMAGE_ERROR)
                return@launchPaste
            }
            if (generation != inputGeneration() || isPasswordFieldNow() ||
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
                    context.contentResolver,
                    context.getString(R.string.ime_kind_image),
                    uri,
                )
            }
            val chooser = Intent.createChooser(
                send, context.getString(R.string.share),
            ).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                clipData = send.clipData
            }
            try {
                context.startActivity(chooser)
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
        val directory = context.imageTempDir()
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
                context, "${context.packageName}.fileprovider", file,
            )
        } catch (error: Exception) {
            DiagLog.log("Imagem temporária falhou (${error.javaClass.simpleName})")
            null
        }
    }
}

/** Diretório dos PNGs temporários colados/compartilhados. */
internal fun Context.imageTempDir(): File =
    File(cacheDir, "clipboard_images").apply { mkdirs() }
