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
import br.dev.painelmac.domain.Dedupe
import br.dev.painelmac.domain.ClipboardSnapshotMerge
import br.dev.painelmac.domain.ClipboardClosePolicy
import br.dev.painelmac.domain.ClipboardTab
import br.dev.painelmac.domain.MacClipboardState
import br.dev.painelmac.domain.MacFullTextCache
import br.dev.painelmac.domain.PanelItem
import br.dev.painelmac.domain.ReconnectPolicy
import java.time.Instant
import kotlin.random.Random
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    /** Aba/dono capturados ao pedir a limpeza (não reler na confirmação). */
    val confirmClearTab: ClipboardTab? = null,
    val confirmClearMacId: String? = null,
    /** Histórico do celular ilegível: mutações bloqueadas, sem fingir. */
    val historyUnreadable: Boolean = false,
    /** Miniaturas chaveadas por "macId:itemId" (nunca vazam entre Macs). */
    val thumbnails: Map<String, ByteArray> = emptyMap(),
    /** Mac dono dos itens/miniaturas atuais. */
    val macId: String? = null,
) {
    fun thumbnailFor(item: PanelItem): ByteArray? {
        val owner = macId ?: return null
        val itemId = item.macId ?: return null
        return thumbnails["$owner:$itemId"]
    }

    fun visibleItems(): List<PanelItem> {
        val source = when (tab) {
            ClipboardTab.MAC -> macItems
            ClipboardTab.PHONE -> phoneItems
            ClipboardTab.PINNED -> pinnedItems
        }
        // Chave duplicada derrubaria a LazyColumn do IME.
        return Dedupe.by(
            ClipboardPanelLogic.filter(source, appliedQuery),
        ) { it.key }
    }
}

enum class PanelMessage {
    FULL_TEXT_ERROR, IMPORT_EMPTY, IMPORT_DONE, IMPORT_IGNORED,
    PINNED_FULL, DELETED, DELETE_ERROR, IMAGE_ERROR, IMAGE_COPIED,
    HISTORY_UNREADABLE, HISTORY_ERROR, PASTE_ERROR,
}

/**
 * Alvo capturado no toque: pacote, inputType e mimes do campo, mais o Mac
 * dono do item. Antes de inserir, o serviço revalida que o campo continua
 * sendo o mesmo (e não virou campo de senha).
 */
data class PasteTarget(
    val packageName: String?,
    val inputType: Int,
    val contentMimeTypes: List<String>,
    /** Geração do campo: troca/fim de input invalida o alvo capturado. */
    val inputGeneration: Long = 0L,
)

sealed interface PasteEvent {
    val target: PasteTarget?
    val macId: String?

    data class Text(
        val text: String,
        override val target: PasteTarget?,
        override val macId: String?,
    ) : PasteEvent

    data class Image(
        val item: PanelItem,
        override val target: PasteTarget?,
        override val macId: String?,
    ) : PasteEvent

    data class CopyImage(
        val item: PanelItem,
        override val target: PasteTarget?,
        override val macId: String?,
    ) : PasteEvent

    data class ShareImage(
        val item: PanelItem,
        override val target: PasteTarget?,
        override val macId: String?,
    ) : PasteEvent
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
    private var socketKey: String? = null
    private var closeSocketJob: Job? = null
    private var shownJob: Job? = null
    private var reloadJob: Job? = null
    private var panelGeneration = 0L
    private var macItemsRaw: List<ClipboardItemDto> = emptyList()
    private var fetchPasteJob: Job? = null
    private val thumbnailsInFlight = mutableSetOf<String>()
    private val thumbnailsFailed = mutableSetOf<String>()
    // Eventos do socket x snapshot: ids vindos de evento sobrevivem a
    // snapshots velhos até o servidor confirmá-los; removidos/limpos não
    // ressuscitam. Cargas são serializadas (mutex) e invalidadas por
    // geração ao esconder o painel.
    private val loadMutex = Mutex()
    private var loadGeneration = 0L
    private val eventAddedIds = mutableSetOf<Long>()
    private val eventRemovedIds = mutableSetOf<Long>()
    // R7-3: texto completo em memória da sessão (prévia certa de
    // agente >= 1.2.0 ou texto já buscado), para colar/fixar/exibir
    // com o Mac inacessível. `agentVersion` vem de /info na listagem;
    // desconhecida = agente antigo (busca obrigatória).
    private val fullTextCache = MacFullTextCache()
    private var agentVersion: String? = null
    private var agentVersionSocketKey: String? = null

    /** O serviço informa o campo atual; capturado no toque de cada item. */
    var targetSnapshotProvider: (() -> PasteTarget?)? = null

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

    /**
     * Chamado em onStartInputView: busca a lista e abre o WebSocket.
     * Geração do painel: esconder/reabrir invalida a abertura anterior,
     * que nunca abre socket depois de o painel já ter sumido.
     */
    fun onPanelShown(passwordField: Boolean) {
        val generation = ++panelGeneration
        closeSocketJob?.cancel()
        closeSocketJob = null
        shownJob?.cancel()
        _state.update { it.copy(passwordField = passwordField) }
        if (passwordField) clearSensitiveState()
        shownJob = viewModelScope.launch {
            val settings = container.settingsStore.settings.first()
            if (generation != panelGeneration) return@launch
            _state.update {
                it.copy(
                    panelEnabled = settings.clipboard.panelEnabled,
                    panelHeightDp = settings.clipboard.panelHeightDp,
                )
            }
            if (!settings.clipboard.panelEnabled) {
                // Painel desligado: barra mínima, sem buscar e sem socket.
                stopSocket()
                return@launch
            }
            val newMac = settings.defaultMac
            if (newMac?.socketKey != mac?.socketKey) {
                // Troca de Mac/endpoint/token/TLS: itens, miniaturas e
                // socket do anterior saem (mesmo id com token novo conta).
                stopSocket()
                loadGeneration++
                eventAddedIds.clear()
                eventRemovedIds.clear()
                fullTextCache.clear()
                agentVersion = null
                agentVersionSocketKey = null
                macItemsRaw = emptyList()
                thumbnailsInFlight.clear()
                thumbnailsFailed.clear()
                _state.update {
                    it.copy(
                        macItems = emptyList(),
                        thumbnails = emptyMap(),
                        macId = newMac?.id,
                        macState = MacClipboardState.LOADING,
                        actionItem = null,
                        viewFullItem = null,
                        viewFullText = null,
                        imageActionItem = null,
                        confirmClear = false,
                    )
                }
            }
            mac = newMac
            refreshLocalItems(retryHistory = true)
            if (generation != panelGeneration) return@launch
            val currentMac = mac
            if (currentMac == null) {
                _state.update { it.copy(macState = MacClipboardState.NO_MAC) }
                return@launch
            }
            loadMacItems(currentMac)
            if (generation != panelGeneration) return@launch
            startSocket(currentMac)
        }
    }

    private fun stopSocket() {
        socketJob?.cancel()
        socketJob = null
        socketKey = null
        reloadJob?.cancel()
        reloadJob = null
    }

    /** Cancela colagem assíncrona pendente (onFinishInput). */
    fun cancelPendingPaste() {
        fetchPasteJob?.cancel()
        fetchPasteJob = null
        _state.update { it.copy(loadingItemKey = null) }
    }

    /** Fecha o WebSocket 10 s depois de o painel sumir. */
    fun onPanelHidden() {
        panelGeneration++
        // Carga em voo não mergeia depois do fechamento; reabrir sempre
        // recarrega o snapshot (onPanelShown), sem estado velho preso.
        loadGeneration++
        reloadJob?.cancel()
        reloadJob = null
        shownJob?.cancel()
        shownJob = null
        clearSensitiveState()
        closeSocketJob?.cancel()
        val generation = panelGeneration
        closeSocketJob = viewModelScope.launch {
            delay(10_000)
            if (generation != panelGeneration) return@launch
            stopSocket()
            DiagLog.log("Teclado: WebSocket do histórico fechado")
        }
    }

    fun onPasswordFieldChanged(passwordField: Boolean) {
        _state.update { it.copy(passwordField = passwordField) }
        if (passwordField) {
            cancelPendingPaste()
            clearSensitiveState()
        }
    }

    /** Diálogos/texto completo/busca não sobrevivem a esconder ou senha. */
    fun clearSensitiveState() {
        _state.update {
            it.copy(
                actionItem = null,
                viewFullItem = null,
                viewFullText = null,
                imageActionItem = null,
                confirmClear = false,
                confirmClearTab = null,
                confirmClearMacId = null,
                query = "",
                appliedQuery = "",
                message = null,
            )
        }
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
        // Serializado: duas cargas concorrentes não compartilham estado
        // de merge; a segunda roda depois, com snapshot fresco.
        loadMutex.withLock {
            val generation = ++loadGeneration
            if (_state.value.macItems.isEmpty()) {
                _state.update { it.copy(macState = MacClipboardState.LOADING) }
            }
            val result = try {
                container.apiClient.clipboardList(currentMac)
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            }
            // Painel fechou/reabriu ou Mac trocou durante a carga: este
            // snapshot velho não sobrescreve o estado atual.
            if (generation != loadGeneration ||
                mac?.socketKey != currentMac.socketKey
            ) {
                return@withLock
            }
            when (result) {
                is ApiResult.Success -> {
                    val serverItems = Dedupe.by(result.data.items) { it.id }
                        .take(MAX_MAC_ITEMS)
                    // Snapshot não apaga evento que chegou durante a carga
                    // (nem em carga anterior ainda não confirmado).
                    macItemsRaw = Dedupe.by(
                        ClipboardSnapshotMerge.merge(
                            server = serverItems,
                            current = macItemsRaw,
                            idOf = { it.id },
                            addedIds = eventAddedIds.toSet(),
                            removedIds = eventRemovedIds.toSet(),
                            cleared = false,
                        ),
                    ) { it.id }.take(MAX_MAC_ITEMS)
                    // Poda: confirmado pelo servidor sai do pendente;
                    // removido que o servidor já não lista também.
                    val serverIds = serverItems.map { it.id }.toSet()
                    eventAddedIds.retainAll { it !in serverIds }
                    eventRemovedIds.retainAll { it in serverIds }
                    // R7-3: versão do agente (/info) decide se a prévia
                    // não truncada já é o texto completo. Publica a
                    // lista primeiro (com a versão já conhecida) e só
                    // então busca /info — Mac alcançável, pois a lista
                    // veio; se a versão mudar, republica e o cache
                    // preenche. Se /info falhar, mantém a versão
                    // conhecida deste endpoint — sem nenhuma, vale
                    // "agente antigo" e a busca do texto completo
                    // continua obrigatória.
                    if (agentVersionSocketKey != currentMac.socketKey) {
                        agentVersion = null
                        agentVersionSocketKey = currentMac.socketKey
                    }
                    publishMacItems()
                    val info = try {
                        container.apiClient.info(currentMac)
                    } catch (error: kotlinx.coroutines.CancellationException) {
                        throw error
                    }
                    if (generation != loadGeneration ||
                        mac?.socketKey != currentMac.socketKey
                    ) {
                        return@withLock
                    }
                    if (info is ApiResult.Success &&
                        info.data.agentVersion != agentVersion
                    ) {
                        agentVersion = info.data.agentVersion
                        publishMacItems()
                    }
                }
                is ApiResult.Disabled -> {
                    _state.update {
                        it.copy(macState = MacClipboardState.DISABLED)
                    }
                }
                ApiResult.Unauthorized -> {
                    _state.update {
                        it.copy(macState = MacClipboardState.UNAUTHORIZED)
                    }
                }
                is ApiResult.NetworkError -> {
                    // Certificado mudou não é "sem conexão": parear de novo.
                    _state.update {
                        it.copy(
                            macState = if (result.certificateChanged) {
                                MacClipboardState.CERTIFICATE_CHANGED
                            } else {
                                MacClipboardState.OFFLINE
                            },
                        )
                    }
                }
                else -> {
                    // Offline: mostra os itens da sessão em memória.
                    _state.update {
                        it.copy(macState = MacClipboardState.OFFLINE)
                    }
                }
            }
        }
    }

    private fun startSocket(currentMac: MacDevice) {
        if (socketJob?.isActive == true &&
            socketKey == currentMac.socketKey
        ) {
            return
        }
        socketJob?.cancel()
        socketKey = currentMac.socketKey
        socketJob = viewModelScope.launch {
            var attempt = 0
            while (true) {
                var closedCode: Int? = null
                var configFailure = false
                try {
                    container.clipboardSocket.events(currentMac)
                        .collect { event ->
                            if (mac?.socketKey != currentMac.socketKey) {
                                return@collect
                            }
                            when (event) {
                                ClipboardSocketEvent.Connected -> {
                                    // Abrir não zera o backoff; só mensagem
                                    // válida (item/remoção/limpeza) zera.
                                    if (_state.value.macState ==
                                        MacClipboardState.OFFLINE &&
                                        reloadJob?.isActive != true
                                    ) {
                                        // Reload FORA do collect: o socket
                                        // continua entregando eventos.
                                        reloadJob = viewModelScope.launch {
                                            loadMacItems(currentMac)
                                        }
                                    }
                                }
                                is ClipboardSocketEvent.Item -> {
                                    attempt = 0
                                    eventAddedIds += event.item.id
                                    eventRemovedIds -= event.item.id
                                    macItemsRaw = (
                                        listOf(event.item) + macItemsRaw
                                            .filterNot { it.id == event.item.id }
                                        ).take(MAX_MAC_ITEMS)
                                    publishMacItems()
                                }
                                is ClipboardSocketEvent.Removed -> {
                                    attempt = 0
                                    eventRemovedIds += event.id
                                    eventAddedIds -= event.id
                                    macItemsRaw = macItemsRaw
                                        .filterNot { it.id == event.id }
                                    publishMacItems()
                                }
                                ClipboardSocketEvent.Cleared -> {
                                    attempt = 0
                                    // Limpeza vira remoção de tudo que
                                    // havia: snapshot velho não ressuscita.
                                    eventRemovedIds += macItemsRaw.map { it.id }
                                    eventAddedIds.clear()
                                    macItemsRaw = emptyList()
                                    publishMacItems()
                                }
                                is ClipboardSocketEvent.Closed -> {
                                    closedCode = event.code
                                    ClipboardClosePolicy.stateFor(event.code)
                                        ?.let { closedState ->
                                            _state.update {
                                                it.copy(
                                                    macState = closedState,
                                                )
                                            }
                                        }
                                }
                                is ClipboardSocketEvent.Failure -> {
                                    if (event.configError) {
                                        configFailure = true
                                    }
                                    if (event.certificateChanged) {
                                        _state.update {
                                            it.copy(
                                                macState = MacClipboardState
                                                    .CERTIFICATE_CHANGED,
                                            )
                                        }
                                    }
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
                val terminalCode = closedCode
                if (configFailure ||
                    (terminalCode != null &&
                        !ClipboardClosePolicy.shouldReconnect(terminalCode))
                ) {
                    return@launch
                }
                if (mac?.socketKey != currentMac.socketKey) return@launch
                val jitter = Random.nextDouble(-0.2, 0.2)
                val wait = closedCode?.let {
                    ReconnectPolicy.closeDelayMs(it, attempt, jitter)
                } ?: ReconnectPolicy.delayMs(attempt, jitter)
                attempt++
                delay(wait)
            }
        }
    }

    private fun publishMacItems() {
        macItemsRaw = Dedupe.by(macItemsRaw) { it.id }.take(MAX_MAC_ITEMS)
        val items = macItemsRaw.map { dto -> dto.toPanelItem() }
        val ownerId = mac?.id
        // R7-3: guarda a prévia certa já na listagem (e em evento do
        // socket) e expulsa do cache item que saiu da lista — remoção,
        // limpeza e teto de itens valem também para o texto completo.
        macItemsRaw.forEach { dto ->
            if (dto.kind != "image") {
                fullTextCache.syncPreview(
                    ownerMacId = ownerId,
                    macId = dto.id,
                    preview = dto.preview,
                    truncated = dto.truncated,
                    agentVersion = agentVersion,
                )
            }
        }
        fullTextCache.retain(ownerId, macItemsRaw.map { it.id }.toSet())
        val liveKeys = macItemsRaw
            .filter { it.kind == "image" }
            .map { "$ownerId:${it.id}" }
            .toSet()
        _state.update {
            it.copy(
                macItems = items,
                macId = ownerId,
                // Evict: miniatura de item removido ou de outro Mac sai.
                thumbnails = it.thumbnails.filterKeys { key -> key in liveKeys },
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
            .filter { id ->
                val key = "${currentMac.id}:$id"
                !_state.value.thumbnails.containsKey(key) &&
                    key !in thumbnailsInFlight &&
                    key !in thumbnailsFailed
            }
            .take(MAX_THUMBNAILS)
        if (imageIds.isEmpty()) return
        imageIds.forEach { thumbnailsInFlight += "${currentMac.id}:$it" }
        viewModelScope.launch {
            for (id in imageIds) {
                val key = "${currentMac.id}:$id"
                try {
                    val result = container.apiClient.clipboardThumbnail(
                        currentMac, id,
                    )
                    val bytes = (result as? ApiResult.Success)?.data
                    if (bytes == null || bytes.size > MAX_THUMBNAIL_BYTES) {
                        // Negative cache: não pede de novo nesta sessão.
                        thumbnailsFailed += key
                        if (thumbnailsFailed.size > MAX_THUMBNAILS * 4) {
                            thumbnailsFailed.clear()
                            thumbnailsFailed += key
                        }
                    } else if (mac?.socketKey == currentMac.socketKey &&
                        macItemsRaw.any { it.id == id }
                    ) {
                        _state.update { state ->
                            val merged = LinkedHashMap(state.thumbnails)
                            merged[key] = bytes
                            // Teto de contagem E de bytes em memória.
                            while (merged.size > MAX_THUMBNAILS ||
                                merged.values.sumOf { it.size } >
                                MAX_THUMBNAIL_TOTAL_BYTES
                            ) {
                                merged.remove(merged.keys.first())
                            }
                            state.copy(thumbnails = merged)
                        }
                    }
                } finally {
                    thumbnailsInFlight -= key
                }
            }
        }
    }

    private suspend fun refreshLocalItems(retryHistory: Boolean = false) {
        if (retryHistory) container.phoneHistoryStore.retryLoad()
        val phone = Dedupe.by(
            container.phoneHistoryStore.phoneItems(),
        ) { it.id }
        val pinned = Dedupe.by(
            container.phoneHistoryStore.pinnedItems(),
        ) { it.id }
        val unreadable = container.phoneHistoryStore.unreadable.value
        _state.update {
            it.copy(
                historyUnreadable = unreadable,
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
        if (_state.value.passwordField || !_state.value.panelEnabled) return
        // Captura pacote/inputType/mimes e o Mac dono no toque.
        val target = targetSnapshotProvider?.invoke()
        val ownerMacId = item.ownerMacId
        if (item.isImage) {
            _pasteEvents.tryEmit(PasteEvent.Image(item, target, ownerMacId))
            return
        }
        when (val decision = ClipboardPanelLogic.decidePaste(
            item = item,
            passwordField = _state.value.passwordField,
            // R7-3: com texto completo em cache, cola mesmo com o Mac
            // inacessível; sem cache, busca (nunca cola a prévia).
            cachedFullText = fullTextCache.get(item.ownerMacId, item.macId),
        )) {
            is ClipboardPanelLogic.PasteDecision.Paste ->
                _pasteEvents.tryEmit(
                    PasteEvent.Text(decision.text, target, ownerMacId),
                )
            is ClipboardPanelLogic.PasteDecision.FetchFull ->
                fetchFullAndPaste(item, decision.macId, target, ownerMacId)
            ClipboardPanelLogic.PasteDecision.BlockedPassword -> Unit
            ClipboardPanelLogic.PasteDecision.FailedNoPaste ->
                showMessage(PanelMessage.FULL_TEXT_ERROR)
        }
    }

    private fun fetchFullAndPaste(
        item: PanelItem,
        macId: Long,
        target: PasteTarget?,
        ownerMacId: String?,
    ) {
        // Fail-closed: sem alvo capturado, não cola nada assíncrono.
        if (target == null || ownerMacId == null) {
            showMessage(PanelMessage.FULL_TEXT_ERROR)
            return
        }
        _state.update { it.copy(loadingItemKey = item.key) }
        fetchPasteJob?.cancel()
        fetchPasteJob = viewModelScope.launch {
            val ownerMac = container.settingsStore.settings.first()
                .macById(ownerMacId)
            val fetched = if (ownerMac == null) {
                null
            } else {
                when (
                    val result = container.apiClient.clipboardItem(
                        ownerMac, macId,
                    )
                ) {
                    is ApiResult.Success -> {
                        // R7-3: buscado uma vez, fica na sessão.
                        fullTextCache.putFetched(
                            ownerMacId, macId, result.data.text,
                        )
                        result.data.text
                    }
                    else -> null
                }
            }
            _state.update { it.copy(loadingItemKey = null) }
            // Revalida antes de inserir: mesmo campo (pacote, inputType e
            // geração) e nada de campo de senha no meio do caminho.
            // Alvo ausente agora = não cola (fail-closed).
            val nowTarget = targetSnapshotProvider?.invoke()
            val sameField = nowTarget != null &&
                target.packageName == nowTarget.packageName &&
                target.inputType == nowTarget.inputType &&
                target.inputGeneration == nowTarget.inputGeneration
            if (!sameField || _state.value.passwordField) {
                showMessage(PanelMessage.FULL_TEXT_ERROR)
                return@launch
            }
            // Se falhar, NÃO cola a prévia.
            when (val decision = ClipboardPanelLogic.decidePaste(
                item = item,
                passwordField = _state.value.passwordField,
                fetchedFullText = fetched,
                fetchAttempted = true,
                cachedFullText = fullTextCache.get(ownerMacId, macId),
            )) {
                is ClipboardPanelLogic.PasteDecision.Paste ->
                    _pasteEvents.tryEmit(
                        PasteEvent.Text(decision.text, target, ownerMacId),
                    )
                else -> showMessage(PanelMessage.FULL_TEXT_ERROR)
            }
        }
    }

    fun onItemLongPress(item: PanelItem) {
        if (_state.value.passwordField) return
        _state.update { it.copy(actionItem = item) }
    }

    fun dismissActions() {
        _state.update { it.copy(actionItem = null) }
    }

    fun togglePin(item: PanelItem) {
        if (_state.value.passwordField) return
        dismissActions()
        if (item.isImage) return
        if (_state.value.historyUnreadable) {
            showMessage(PanelMessage.HISTORY_UNREADABLE)
            return
        }
        viewModelScope.launch {
            val text = resolveFullText(item)
            if (text == null) {
                showMessage(PanelMessage.FULL_TEXT_ERROR)
                return@launch
            }
            val ok = if (_state.value.pinnedTexts.contains(text)) {
                container.phoneHistoryStore.unpinByText(text)
            } else {
                container.phoneHistoryStore.pin(text)
            }
            if (!ok) {
                showMessage(
                    if (container.phoneHistoryStore.unreadable.value) {
                        PanelMessage.HISTORY_UNREADABLE
                    } else {
                        PanelMessage.PINNED_FULL
                    },
                )
                refreshLocalItems()
                return@launch
            }
            refreshLocalItems()
        }
    }

    fun viewFull(item: PanelItem) {
        if (_state.value.passwordField) return
        dismissActions()
        viewModelScope.launch {
            val text = resolveFullText(item)
            // Não abre texto completo se virou campo de senha no caminho.
            if (_state.value.passwordField) return@launch
            _state.update {
                it.copy(viewFullItem = item, viewFullText = text)
            }
        }
    }

    fun dismissViewFull() {
        _state.update { it.copy(viewFullItem = null, viewFullText = null) }
    }

    fun deleteItem(item: PanelItem) {
        if (_state.value.passwordField) return
        dismissActions()
        // Origem pelo item (dono/chave), nunca pela aba atual: trocar de
        // aba/Mac com o diálogo aberto não apaga do lugar errado.
        viewModelScope.launch {
            when {
                item.ownerMacId != null -> {
                    val macId = item.macId ?: return@launch
                    val ownerMac = container.settingsStore.settings.first()
                        .macById(item.ownerMacId)
                    if (ownerMac == null) {
                        showMessage(PanelMessage.DELETE_ERROR)
                        return@launch
                    }
                    when (container.apiClient.clipboardDelete(
                        ownerMac, macId,
                    )) {
                        is ApiResult.Success -> {
                            fullTextCache.remove(ownerMac.id, macId)
                            if (mac?.id == ownerMac.id) {
                                macItemsRaw = macItemsRaw
                                    .filterNot { it.id == macId }
                                publishMacItems()
                            }
                            showMessage(PanelMessage.DELETED)
                        }
                        else -> showMessage(PanelMessage.DELETE_ERROR)
                    }
                }
                item.key.startsWith("phone:") -> {
                    val ok = item.localId?.let {
                        container.phoneHistoryStore.removePhone(it)
                    } ?: false
                    refreshLocalItems()
                    showMessage(
                        if (ok) {
                            PanelMessage.DELETED
                        } else if (_state.value.historyUnreadable) {
                            PanelMessage.HISTORY_UNREADABLE
                        } else {
                            PanelMessage.DELETE_ERROR
                        },
                    )
                }
                item.key.startsWith("pinned:") -> {
                    val ok = item.localId?.let {
                        container.phoneHistoryStore.removePinned(it)
                    } ?: false
                    refreshLocalItems()
                    showMessage(
                        if (ok) {
                            PanelMessage.DELETED
                        } else if (_state.value.historyUnreadable) {
                            PanelMessage.HISTORY_UNREADABLE
                        } else {
                            PanelMessage.DELETE_ERROR
                        },
                    )
                }
                else -> showMessage(PanelMessage.DELETE_ERROR)
            }
        }
    }

    fun requestClearAll() {
        if (_state.value.passwordField) return
        _state.update {
            it.copy(
                confirmClear = true,
                confirmClearTab = it.tab,
                confirmClearMacId = it.macId,
            )
        }
    }

    fun dismissClearAll() {
        _state.update {
            it.copy(
                confirmClear = false,
                confirmClearTab = null,
                confirmClearMacId = null,
            )
        }
    }

    fun clearAll() {
        val tab = _state.value.confirmClearTab ?: _state.value.tab
        val ownerMacId = _state.value.confirmClearMacId
        dismissClearAll()
        viewModelScope.launch {
            when (tab) {
                ClipboardTab.MAC -> {
                    // Só limpa o Mac capturado no pedido; se trocou, aborta.
                    if (ownerMacId == null || mac?.id != ownerMacId) {
                        showMessage(PanelMessage.DELETE_ERROR)
                        return@launch
                    }
                    val ownerMac = container.settingsStore.settings.first()
                        .macById(ownerMacId)
                    if (ownerMac == null) {
                        showMessage(PanelMessage.DELETE_ERROR)
                        return@launch
                    }
                    when (container.apiClient.clipboardClear(ownerMac)) {
                        is ApiResult.Success -> {
                            fullTextCache.retain(ownerMac.id, emptySet())
                            if (mac?.id == ownerMac.id) {
                                macItemsRaw = emptyList()
                                publishMacItems()
                            }
                        }
                        else -> showMessage(PanelMessage.DELETE_ERROR)
                    }
                }
                ClipboardTab.PHONE, ClipboardTab.PINNED -> {
                    if (_state.value.historyUnreadable) {
                        // Limpeza confirmada do arquivo ilegível (apaga
                        // celular e fixados: é um arquivo só).
                        val ok = container.phoneHistoryStore
                            .clearUnreadableHistory()
                        refreshLocalItems()
                        showMessage(
                            if (ok) {
                                PanelMessage.DELETED
                            } else {
                                PanelMessage.HISTORY_ERROR
                            },
                        )
                        return@launch
                    }
                    val ok = if (tab == ClipboardTab.PHONE) {
                        container.phoneHistoryStore.clearPhone()
                    } else {
                        container.phoneHistoryStore.clearPinned()
                    }
                    refreshLocalItems()
                    if (!ok) showMessage(PanelMessage.HISTORY_ERROR)
                }
            }
        }
    }

    fun showImageActions(item: PanelItem) {
        if (_state.value.passwordField) return
        _state.update { it.copy(imageActionItem = item) }
    }

    fun dismissImageActions() {
        _state.update { it.copy(imageActionItem = null) }
    }

    fun copyImage(item: PanelItem) {
        dismissImageActions()
        if (_state.value.passwordField) return
        _pasteEvents.tryEmit(
            PasteEvent.CopyImage(
                item, targetSnapshotProvider?.invoke(), item.ownerMacId,
            ),
        )
    }

    fun shareImage(item: PanelItem) {
        dismissImageActions()
        if (_state.value.passwordField) return
        _pasteEvents.tryEmit(
            PasteEvent.ShareImage(
                item, targetSnapshotProvider?.invoke(), item.ownerMacId,
            ),
        )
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

    /**
     * Texto completo para fixar/exibir. A prévia achata quebras de
     * linha, então usá-la como conteúdo corrompe até texto curto
     * (mesmo sem truncated): item do Mac usa o cache da sessão
     * (R7-3) ou busca no agente — e o buscado entra no cache. Falhou
     * sem cache, devolve null e quem chamou não fixa/exibe a prévia.
     * `fullText` só vale para item local (sem macId).
     */
    private suspend fun resolveFullText(item: PanelItem): String? {
        val macId = item.macId
        if (macId == null) return item.fullText
        val ownerMacId = item.ownerMacId ?: return null
        fullTextCache.get(ownerMacId, macId)?.let { return it }
        val ownerMac = container.settingsStore.settings.first()
            .macById(ownerMacId) ?: return null
        return when (
            val result = container.apiClient.clipboardItem(ownerMac, macId)
        ) {
            is ApiResult.Success -> {
                fullTextCache.putFetched(
                    ownerMacId, macId, result.data.text,
                )
                result.data.text
            }
            else -> null
        }
    }

    private fun ClipboardItemDto.toPanelItem(): PanelItem = PanelItem(
        ownerMacId = mac?.id,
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

    companion object {
        private const val MAX_MAC_ITEMS = 200
        private const val MAX_THUMBNAILS = 30
        private const val MAX_THUMBNAIL_BYTES = 512 * 1024
        private const val MAX_THUMBNAIL_TOTAL_BYTES = 4 * 1024 * 1024
    }
}
