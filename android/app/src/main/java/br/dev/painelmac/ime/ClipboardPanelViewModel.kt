package br.dev.painelmac.ime

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import br.dev.painelmac.AppContainer
import br.dev.painelmac.data.model.ClipboardItemDto
import br.dev.painelmac.data.model.MacDevice
import br.dev.painelmac.data.remote.ApiResult
import br.dev.painelmac.data.remote.ClipboardSocketEvent
import br.dev.painelmac.diagnostics.DiagLog
import br.dev.painelmac.domain.ClipboardPanelLogic
import br.dev.painelmac.domain.ClipboardTab
import br.dev.painelmac.domain.MacClipboardState
import br.dev.painelmac.domain.PanelItem
import java.time.Instant
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ClipboardPanelState(
    val tab: ClipboardTab = ClipboardTab.MAC,
    val query: String = "",
    val appliedQuery: String = "",
    val macState: MacClipboardState = MacClipboardState.LOADING,
    val macItems: List<PanelItem> = emptyList(),
    val phoneItems: List<PanelItem> = emptyList(),
    val pinnedItems: List<PanelItem> = emptyList(),
    val pinnedTexts: Set<String> = emptySet(),
    val passwordField: Boolean = false,
    val panelEnabled: Boolean = true,
    val panelHeightDp: Int = 340,
    val loadingItemKey: String? = null,
    val message: PanelMessage? = null,
    val actionItem: PanelItem? = null,
    val viewFullItem: PanelItem? = null,
    val viewFullText: String? = null,
    val imageActionItem: PanelItem? = null,
    val confirmClear: Boolean = false,
    val thumbnails: Map<Long, ByteArray> = emptyMap(),
) {
    fun visibleItems(): List<PanelItem> {
        val source = when (tab) {
            ClipboardTab.MAC -> macItems
            ClipboardTab.PHONE -> phoneItems
            ClipboardTab.PINNED -> pinnedItems
        }
        return ClipboardPanelLogic.filter(source, appliedQuery)
    }
}

enum class PanelMessage {
    FULL_TEXT_ERROR, IMPORT_EMPTY, IMPORT_DONE, IMPORT_IGNORED,
    PINNED_FULL, DELETED, DELETE_ERROR, IMAGE_ERROR, IMAGE_COPIED,
}

sealed interface PasteEvent {
    data class Text(val text: String) : PasteEvent
    data class Image(val item: PanelItem) : PasteEvent
    data class CopyImage(val item: PanelItem) : PasteEvent
    data class ShareImage(val item: PanelItem) : PasteEvent
}

/**
 * Estado do painel do teclado. Itens do Mac ficam só em memória;
 * celular e fixados vêm do arquivo criptografado.
 */
@OptIn(FlowPreview::class)
class ClipboardPanelViewModel(
    private val container: AppContainer,
) : ViewModel() {
    private val _state = MutableStateFlow(ClipboardPanelState())
    val state: StateFlow<ClipboardPanelState> = _state.asStateFlow()

    private val _pasteEvents = MutableSharedFlow<PasteEvent>(
        extraBufferCapacity = 8,
    )
    val pasteEvents: SharedFlow<PasteEvent> = _pasteEvents.asSharedFlow()

    private var mac: MacDevice? = null
    private var socketJob: Job? = null
    private var closeSocketJob: Job? = null
    private var macItemsRaw: List<ClipboardItemDto> = emptyList()

    init {
        // Busca com atraso de 200 ms depois da digitação.
        viewModelScope.launch {
            _state
                .map { it.query }
                .distinctUntilChanged()
                .debounce(200)
                .collect { query ->
                    _state.update { it.copy(appliedQuery = query) }
                }
        }
    }

    /** Chamado em onStartInputView: busca a lista e abre o WebSocket. */
    fun onPanelShown(passwordField: Boolean) {
        closeSocketJob?.cancel()
        closeSocketJob = null
        _state.update { it.copy(passwordField = passwordField) }
        viewModelScope.launch {
            val settings = container.settingsStore.settings.first()
            _state.update {
                it.copy(
                    panelEnabled = settings.clipboard.panelEnabled,
                    panelHeightDp = settings.clipboard.panelHeightDp,
                )
            }
            mac = settings.defaultMac
            refreshLocalItems()
            val currentMac = mac
            if (currentMac == null) {
                _state.update { it.copy(macState = MacClipboardState.NO_MAC) }
                return@launch
            }
            loadMacItems(currentMac)
            startSocket(currentMac)
        }
    }

    /** Fecha o WebSocket 10 s depois de o painel sumir. */
    fun onPanelHidden() {
        closeSocketJob?.cancel()
        closeSocketJob = viewModelScope.launch {
            delay(10_000)
            socketJob?.cancel()
            socketJob = null
            DiagLog.log("Teclado: WebSocket do histórico fechado")
        }
    }

    fun onPasswordFieldChanged(passwordField: Boolean) {
        _state.update { it.copy(passwordField = passwordField) }
    }

    fun selectTab(tab: ClipboardTab) {
        _state.update { it.copy(tab = tab) }
        if (tab != ClipboardTab.MAC) {
            viewModelScope.launch { refreshLocalItems() }
        }
    }

    fun onQueryChange(query: String) {
        _state.update { it.copy(query = query) }
    }

    fun clearMessage() {
        _state.update { it.copy(message = null) }
    }

    private suspend fun loadMacItems(currentMac: MacDevice) {
        if (_state.value.macItems.isEmpty()) {
            _state.update { it.copy(macState = MacClipboardState.LOADING) }
        }
        when (val result = container.apiClient.clipboardList(currentMac)) {
            is ApiResult.Success -> {
                macItemsRaw = result.data.items
                publishMacItems()
            }
            is ApiResult.Disabled -> {
                _state.update { it.copy(macState = MacClipboardState.DISABLED) }
            }
            ApiResult.Unauthorized -> {
                _state.update {
                    it.copy(macState = MacClipboardState.UNAUTHORIZED)
                }
            }
            else -> {
                // Offline: mostra os itens da sessão em memória com a faixa.
                _state.update { it.copy(macState = MacClipboardState.OFFLINE) }
            }
        }
    }

    private fun startSocket(currentMac: MacDevice) {
        if (socketJob?.isActive == true) return
        socketJob = viewModelScope.launch {
            var attempt = 0
            while (true) {
                var closedCode: Int? = null
                try {
                    container.clipboardSocket.events(currentMac)
                        .collect { event ->
                            when (event) {
                                ClipboardSocketEvent.Connected -> {
                                    attempt = 0
                                    if (_state.value.macState ==
                                        MacClipboardState.OFFLINE
                                    ) {
                                        loadMacItems(currentMac)
                                    }
                                }
                                is ClipboardSocketEvent.Item -> {
                                    macItemsRaw = (
                                        listOf(event.item) + macItemsRaw
                                            .filterNot { it.id == event.item.id }
                                        )
                                    publishMacItems()
                                }
                                is ClipboardSocketEvent.Removed -> {
                                    macItemsRaw = macItemsRaw
                                        .filterNot { it.id == event.id }
                                    publishMacItems()
                                }
                                ClipboardSocketEvent.Cleared -> {
                                    macItemsRaw = emptyList()
                                    publishMacItems()
                                }
                                is ClipboardSocketEvent.Closed -> {
                                    closedCode = event.code
                                    when (event.code) {
                                        4401 -> _state.update {
                                            it.copy(
                                                macState = MacClipboardState
                                                    .UNAUTHORIZED,
                                            )
                                        }
                                        4409 -> _state.update {
                                            it.copy(
                                                macState = MacClipboardState
                                                    .DISABLED,
                                            )
                                        }
                                    }
                                }
                                is ClipboardSocketEvent.Failure -> {
                                    if (_state.value.macState ==
                                        MacClipboardState.READY ||
                                        _state.value.macState ==
                                        MacClipboardState.EMPTY
                                    ) {
                                        _state.update {
                                            it.copy(
                                                macState = MacClipboardState
                                                    .OFFLINE,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) {
                        throw error
                    }
                }
                if (closedCode == 4401 || closedCode == 4409) return@launch
                val wait = br.dev.painelmac.domain.ReconnectPolicy
                    .delayMs(attempt, 0.0)
                attempt++
                delay(wait)
            }
        }
    }

    private fun publishMacItems() {
        val items = macItemsRaw.map { dto -> dto.toPanelItem() }
        _state.update {
            it.copy(
                macItems = items,
                macState = if (items.isEmpty()) {
                    MacClipboardState.EMPTY
                } else {
                    MacClipboardState.READY
                },
            )
        }
        loadThumbnails()
    }

    private fun loadThumbnails() {
        val currentMac = mac ?: return
        val imageIds = macItemsRaw
            .filter { it.kind == "image" }
            .map { it.id }
            .filterNot { _state.value.thumbnails.containsKey(it) }
        if (imageIds.isEmpty()) return
        viewModelScope.launch {
            for (id in imageIds) {
                val result = container.apiClient.clipboardThumbnail(
                    currentMac, id,
                )
                if (result is ApiResult.Success) {
                    _state.update {
                        it.copy(
                            thumbnails = it.thumbnails + (id to result.data),
                        )
                    }
                }
            }
        }
    }

    private suspend fun refreshLocalItems() {
        val phone = container.phoneHistoryStore.phoneItems()
        val pinned = container.phoneHistoryStore.pinnedItems()
        _state.update {
            it.copy(
                phoneItems = phone.map { item ->
                    PanelItem(
                        key = "phone:${item.id}",
                        macId = null,
                        localId = item.id,
                        kind = item.kind,
                        preview = item.text,
                        fullText = item.text,
                        truncated = false,
                        sourceApp = null,
                        timestampMs = item.timestampMs,
                    )
                },
                pinnedItems = pinned.map { item ->
                    PanelItem(
                        key = "pinned:${item.id}",
                        macId = null,
                        localId = item.id,
                        kind = item.kind,
                        preview = item.text,
                        fullText = item.text,
                        truncated = false,
                        sourceApp = null,
                        timestampMs = item.timestampMs,
                    )
                },
                pinnedTexts = pinned.map { item -> item.text }.toSet(),
            )
        }
    }

    /** Toque em um item: cola texto, ou trata imagem. */
    fun onItemTap(item: PanelItem) {
        if (_state.value.passwordField) return
        if (item.isImage) {
            _pasteEvents.tryEmit(PasteEvent.Image(item))
            return
        }
        when (val decision = ClipboardPanelLogic.decidePaste(
            item = item,
            passwordField = _state.value.passwordField,
        )) {
            is ClipboardPanelLogic.PasteDecision.Paste ->
                _pasteEvents.tryEmit(PasteEvent.Text(decision.text))
            is ClipboardPanelLogic.PasteDecision.FetchFull ->
                fetchFullAndPaste(item, decision.macId)
            ClipboardPanelLogic.PasteDecision.BlockedPassword -> Unit
            ClipboardPanelLogic.PasteDecision.FailedNoPaste ->
                showMessage(PanelMessage.FULL_TEXT_ERROR)
        }
    }

    private fun fetchFullAndPaste(item: PanelItem, macId: Long) {
        val currentMac = mac ?: run {
            showMessage(PanelMessage.FULL_TEXT_ERROR)
            return
        }
        _state.update { it.copy(loadingItemKey = item.key) }
        viewModelScope.launch {
            val fetched = when (
                val result = container.apiClient.clipboardItem(currentMac, macId)
            ) {
                is ApiResult.Success -> result.data.text
                else -> null
            }
            _state.update { it.copy(loadingItemKey = null) }
            // Se falhar, NÃO cola a prévia.
            when (val decision = ClipboardPanelLogic.decidePaste(
                item = item,
                passwordField = _state.value.passwordField,
                fetchedFullText = fetched,
                fetchAttempted = true,
            )) {
                is ClipboardPanelLogic.PasteDecision.Paste ->
                    _pasteEvents.tryEmit(PasteEvent.Text(decision.text))
                else -> showMessage(PanelMessage.FULL_TEXT_ERROR)
            }
        }
    }

    fun onItemLongPress(item: PanelItem) {
        _state.update { it.copy(actionItem = item) }
    }

    fun dismissActions() {
        _state.update { it.copy(actionItem = null) }
    }

    fun togglePin(item: PanelItem) {
        dismissActions()
        if (item.isImage) return
        viewModelScope.launch {
            val text = resolveFullText(item)
            if (text == null) {
                showMessage(PanelMessage.FULL_TEXT_ERROR)
                return@launch
            }
            if (_state.value.pinnedTexts.contains(text)) {
                container.phoneHistoryStore.unpinByText(text)
            } else {
                val pinned = container.phoneHistoryStore.pin(text)
                if (!pinned) {
                    showMessage(PanelMessage.PINNED_FULL)
                    return@launch
                }
            }
            refreshLocalItems()
        }
    }

    fun viewFull(item: PanelItem) {
        dismissActions()
        viewModelScope.launch {
            val text = resolveFullText(item)
            _state.update {
                it.copy(viewFullItem = item, viewFullText = text)
            }
        }
    }

    fun dismissViewFull() {
        _state.update { it.copy(viewFullItem = null, viewFullText = null) }
    }

    fun deleteItem(item: PanelItem) {
        dismissActions()
        viewModelScope.launch {
            when (_state.value.tab) {
                ClipboardTab.MAC -> {
                    val currentMac = mac
                    val macId = item.macId
                    if (currentMac == null || macId == null) return@launch
                    when (container.apiClient.clipboardDelete(currentMac, macId)) {
                        is ApiResult.Success -> {
                            macItemsRaw = macItemsRaw.filterNot { it.id == macId }
                            publishMacItems()
                            showMessage(PanelMessage.DELETED)
                        }
                        else -> showMessage(PanelMessage.DELETE_ERROR)
                    }
                }
                ClipboardTab.PHONE -> {
                    item.localId?.let {
                        container.phoneHistoryStore.removePhone(it)
                    }
                    refreshLocalItems()
                    showMessage(PanelMessage.DELETED)
                }
                ClipboardTab.PINNED -> {
                    item.localId?.let {
                        container.phoneHistoryStore.removePinned(it)
                    }
                    refreshLocalItems()
                    showMessage(PanelMessage.DELETED)
                }
            }
        }
    }

    fun requestClearAll() {
        _state.update { it.copy(confirmClear = true) }
    }

    fun dismissClearAll() {
        _state.update { it.copy(confirmClear = false) }
    }

    fun clearAll() {
        dismissClearAll()
        viewModelScope.launch {
            when (_state.value.tab) {
                ClipboardTab.MAC -> {
                    val currentMac = mac ?: return@launch
                    when (container.apiClient.clipboardClear(currentMac)) {
                        is ApiResult.Success -> {
                            macItemsRaw = emptyList()
                            publishMacItems()
                        }
                        else -> showMessage(PanelMessage.DELETE_ERROR)
                    }
                }
                ClipboardTab.PHONE -> {
                    container.phoneHistoryStore.clearPhone()
                    refreshLocalItems()
                }
                ClipboardTab.PINNED -> {
                    container.phoneHistoryStore.clearPinned()
                    refreshLocalItems()
                }
            }
        }
    }

    fun showImageActions(item: PanelItem) {
        _state.update { it.copy(imageActionItem = item) }
    }

    fun dismissImageActions() {
        _state.update { it.copy(imageActionItem = null) }
    }

    fun copyImage(item: PanelItem) {
        dismissImageActions()
        _pasteEvents.tryEmit(PasteEvent.CopyImage(item))
    }

    fun shareImage(item: PanelItem) {
        dismissImageActions()
        _pasteEvents.tryEmit(PasteEvent.ShareImage(item))
    }

    fun onImportResult(result: ImportResult) {
        when (result) {
            ImportResult.EMPTY -> showMessage(PanelMessage.IMPORT_EMPTY)
            ImportResult.IGNORED -> showMessage(PanelMessage.IMPORT_IGNORED)
            ImportResult.DONE -> {
                showMessage(PanelMessage.IMPORT_DONE)
                viewModelScope.launch { refreshLocalItems() }
            }
        }
    }

    fun onPhoneCaptured() {
        viewModelScope.launch { refreshLocalItems() }
    }

    fun showMessage(message: PanelMessage) {
        _state.update { it.copy(message = message) }
    }

    private suspend fun resolveFullText(item: PanelItem): String? {
        item.fullText?.let { return it }
        if (!item.truncated) return item.preview
        val currentMac = mac ?: return null
        val macId = item.macId ?: return null
        return when (val result = container.apiClient.clipboardItem(currentMac, macId)) {
            is ApiResult.Success -> result.data.text
            else -> null
        }
    }

    private fun ClipboardItemDto.toPanelItem(): PanelItem = PanelItem(
        key = "mac:$id",
        macId = id,
        localId = null,
        kind = kind,
        preview = preview,
        fullText = null,
        truncated = truncated,
        sourceApp = sourceApp,
        timestampMs = parseTimestampMs(ts),
        imageWidth = image?.width,
        imageHeight = image?.height,
    )

    private fun parseTimestampMs(value: String): Long = try {
        Instant.parse(value).toEpochMilli()
    } catch (error: Exception) {
        System.currentTimeMillis()
    }

    enum class ImportResult { EMPTY, IGNORED, DONE }
}
