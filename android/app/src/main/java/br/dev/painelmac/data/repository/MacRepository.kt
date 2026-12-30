package br.dev.painelmac.data.repository

import br.dev.painelmac.data.local.AppSettings
import br.dev.painelmac.data.local.SettingsStore
import br.dev.painelmac.data.model.HistoryDto
import br.dev.painelmac.data.model.InfoDto
import br.dev.painelmac.data.model.MacDevice
import br.dev.painelmac.data.model.ProcessesDto
import br.dev.painelmac.data.model.StatsDto
import br.dev.painelmac.data.remote.ApiClient
import br.dev.painelmac.data.remote.ApiResult
import br.dev.painelmac.data.remote.MacEndpoint
import br.dev.painelmac.data.remote.SocketEvent
import br.dev.painelmac.data.remote.StatsSocket
import br.dev.painelmac.diagnostics.DiagLog
import br.dev.painelmac.domain.AlertEngine
import br.dev.painelmac.domain.AlertEvent
import br.dev.painelmac.domain.AlertSample
import br.dev.painelmac.domain.ConnectionState
import br.dev.painelmac.domain.ConnectionStateMachine
import br.dev.painelmac.domain.Formatters
import br.dev.painelmac.domain.PollingScheduler
import br.dev.painelmac.domain.ReconnectPolicy
import br.dev.painelmac.domain.ReleaseTokenGate
import br.dev.painelmac.domain.StreamConnectionKey
import br.dev.painelmac.domain.StreamConsumer
import br.dev.painelmac.domain.StreamLease
import br.dev.painelmac.domain.StreamLeaseSelector
import java.util.Calendar
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class SamplePoint(
    val timestampMs: Long,
    val cpu: Double,
    val cpuMax: Double,
    val memory: Double,
    val swap: Double,
    val disk: Double,
    val netUp: Double,
    val netDown: Double,
    val battery: Int?,
)

data class DashboardState(
    val mac: MacDevice? = null,
    val connection: ConnectionState = ConnectionState.DISCONNECTED,
    /**
     * Fingerprint TLS não confere: certificado do Mac mudou e a saída é
     * parear de novo. Separado de [connection] para a UI não mostrar
     * "Sem conexão" nesse caso.
     */
    val certificateChanged: Boolean = false,
    val stats: StatsDto? = null,
    val info: InfoDto? = null,
    val buffer: List<SamplePoint> = emptyList(),
    val lastUpdatedMs: Long? = null,
    val intervalSeconds: Int = 1,
    val paused: Boolean = false,
)

/**
 * Fonte única da verdade do Mac ativo: une API, socket e configurações,
 * mantém buffer local de 300 amostras e avalia os alertas a cada amostra.
 * Intervalo >= 10 s usa HTTP com janela agregada, sem socket aberto.
 *
 * Concorrência: um lock único ([transportLock]) protege leases, releases
 * pendentes, jobs de transporte/stale, chave vigente e a máquina de
 * estados. A geração é atômica; callbacks de geração velha são
 * descartados. Release com graça carrega token: readquirir invalida o
 * release agendado, que nunca apaga um lease readquirido.
 *
 * A identidade do transporte é a chave completa (Mac, host, porta, token,
 * TLS, fingerprint, intervalo): trocar qualquer um reinicia o stream.
 * Falha terminal (401/config) cancela o stale watcher e não reinicia até
 * a chave mudar ou o usuário pedir refresh.
 *
 * Alertas passam por uma fila serial única: amostras são avaliadas na
 * ordem, sem corridas entre online/offline.
 */
class MacRepository(
    private val apiClient: ApiClient,
    private val statsSocket: StatsSocket,
    private val settingsStore: SettingsStore,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(DashboardState())
    val state: StateFlow<DashboardState> = _state.asStateFlow()

    private val _alerts = MutableSharedFlow<AlertEvent>(extraBufferCapacity = 64)
    val alerts: SharedFlow<AlertEvent> = _alerts.asSharedFlow()

    private val transportLock = Any()
    private val machine = ConnectionStateMachine()
    private val leases = mutableMapOf<StreamConsumer, HeldLease>()
    private val pendingReleases = mutableMapOf<StreamConsumer, Job>()
    private val releaseGate = ReleaseTokenGate<StreamConsumer>()
    private var foregroundCount = 0
    /** Graça de rotação: contador zerou mas a activity nova já vem. */
    private var foregroundGraceActive = false
    private var foregroundGraceJob: Job? = null
    private var foregroundGraceToken = 0L
    private var transportJob: Job? = null
    private var staleJob: Job? = null
    private var runningKey: StreamConnectionKey? = null
    private var terminalKey: StreamConnectionKey? = null

    private val generation = AtomicLong(0)

    @Volatile
    private var latestSettings: AppSettings? = null

    private val alertEngine = AlertEngine()
    private var alertMacId: String? = null
    private val alertQueue = MutableSharedFlow<AlertWork>(
        extraBufferCapacity = 64,
    )

    private data class HeldLease(
        val consumer: StreamConsumer,
        val mac: MacDevice,
        val intervalSeconds: Int,
    ) {
        val key: StreamConnectionKey get() = mac.connectionKey(intervalSeconds)
    }

    private data class AlertWork(
        val mac: MacDevice,
        val stats: StatsDto?,
        val nowMs: Long,
        val connected: Boolean,
        val gen: Long,
    )

    init {
        scope.launch {
            settingsStore.settings.collect { latestSettings = it }
        }
        // Consumidor único da fila de alertas: ordem preservada.
        scope.launch {
            alertQueue.collect { work -> processAlertWork(work) }
        }
    }

    private suspend fun currentSettings(): AppSettings =
        latestSettings ?: settingsStore.settings.first()

    private fun isCurrent(gen: Long): Boolean = gen == generation.get()

    // ------------------------------------------------------------------
    // Posse do stream (tudo sob transportLock)
    // ------------------------------------------------------------------

    /** Adquire (ou atualiza) o lease deste consumidor e reconcilia. */
    fun acquire(consumer: StreamConsumer, mac: MacDevice, intervalSeconds: Int) {
        synchronized(transportLock) {
            releaseGate.invalidate(consumer)
            pendingReleases.remove(consumer)?.cancel()
            leases[consumer] = HeldLease(
                consumer, mac, intervalSeconds.coerceAtLeast(1),
            )
            reconcileLocked()
        }
    }

    /**
     * Libera o lease. Sem [immediate], aguarda uma graça curta: rotação e
     * troca de tela (dashboard -> detalhe) readquirem sem reiniciar o
     * stream. O token garante que a graça só apaga o lease que ela viu.
     */
    fun release(consumer: StreamConsumer, immediate: Boolean = false) {
        synchronized(transportLock) {
            if (immediate) {
                releaseGate.invalidate(consumer)
                pendingReleases.remove(consumer)?.cancel()
                leases.remove(consumer)
                reconcileLocked()
            } else if (leases.containsKey(consumer) &&
                pendingReleases[consumer]?.isActive != true
            ) {
                val token = releaseGate.issue(consumer)
                pendingReleases[consumer] = scope.launch {
                    delay(RELEASE_GRACE_MS)
                    synchronized(transportLock) {
                        // Só apaga se ninguém readquiriu/libertou no meio.
                        if (releaseGate.consume(consumer, token)) {
                            pendingReleases.remove(consumer)
                            leases.remove(consumer)
                            reconcileLocked()
                        }
                    }
                }
            }
        }
    }

    /**
     * Contador de activities em primeiro plano (multi-window/rotação):
     * leases de tela só suspendem quando a última activity para; o lease
     * do serviço continua sempre.
     */
    fun activityStarted() {
        synchronized(transportLock) {
            // Activity nova dentro da graça: cancela a suspensão e o
            // transporte nem percebe a rotação.
            foregroundGraceToken++
            foregroundGraceJob?.cancel()
            foregroundGraceJob = null
            val wasGrace = foregroundGraceActive
            foregroundGraceActive = false
            foregroundCount++
            if (foregroundCount == 1 && !wasGrace) reconcileLocked()
        }
    }

    fun activityStopped() {
        synchronized(transportLock) {
            if (foregroundCount > 0) foregroundCount--
            if (foregroundCount == 0 && !foregroundGraceActive) {
                // Rotação recria a activity: ON_STOP da velha chega antes
                // do ON_START da nova e o contador zera no meio. Sem
                // graça, o transporte reiniciava apesar do lease.
                foregroundGraceActive = true
                val token = ++foregroundGraceToken
                foregroundGraceJob = scope.launch {
                    delay(RELEASE_GRACE_MS)
                    synchronized(transportLock) {
                        if (token == foregroundGraceToken &&
                            foregroundCount == 0
                        ) {
                            foregroundGraceActive = false
                            foregroundGraceJob = null
                            reconcileLocked()
                        }
                    }
                }
            }
        }
    }

    /** Compatibilidade: força primeiro/segundo plano (sem graça). */
    fun setForegroundActive(active: Boolean) {
        synchronized(transportLock) {
            val was = foregroundCount > 0 || foregroundGraceActive
            foregroundGraceToken++
            foregroundGraceJob?.cancel()
            foregroundGraceJob = null
            foregroundGraceActive = false
            foregroundCount = if (active) maxOf(foregroundCount, 1) else 0
            if (was != active) reconcileLocked()
        }
    }

    /** Mac removido/esquecido: solta leases dele e limpa o estado. */
    fun onMacRemoved(macId: String) {
        synchronized(transportLock) {
            val affected = leases.filterValues { it.mac.id == macId }.keys
                .toList()
            affected.forEach { consumer ->
                releaseGate.invalidate(consumer)
                pendingReleases.remove(consumer)?.cancel()
                leases.remove(consumer)
            }
            if (_state.value.mac?.id == macId || runningKey?.macId == macId) {
                generation.incrementAndGet()
                stopTransportLocked()
                runningKey = null
                terminalKey = null
                machine.reset()
                _state.value = DashboardState(paused = true)
            }
            reconcileLocked()
        }
    }

    /** Compatibilidade: tela genérica segura o lease do dashboard. */
    fun start(mac: MacDevice, intervalSeconds: Int) =
        acquire(StreamConsumer.DASHBOARD, mac, intervalSeconds)

    /** Compatibilidade: pausa só o lease do dashboard, não os outros. */
    fun pause() = release(StreamConsumer.DASHBOARD, immediate = true)

    fun stop() {
        synchronized(transportLock) {
            foregroundGraceToken++
            foregroundGraceJob?.cancel()
            foregroundGraceJob = null
            foregroundGraceActive = false
            releaseGate.clearAll()
            pendingReleases.values.forEach { it.cancel() }
            pendingReleases.clear()
            leases.clear()
            generation.incrementAndGet()
            stopTransportLocked()
            runningKey = null
            terminalKey = null
            machine.reset()
            _state.update { DashboardState(mac = it.mac, paused = true) }
        }
    }

    /**
     * Reinicia o transporte do lease efetivo (botão Atualizar). Com
     * [onlyConsumer], só reinicia se esse consumidor é o efetivo — o
     * wake do painel nunca mexe no stream do serviço.
     */
    fun refreshNow(onlyConsumer: StreamConsumer? = null) {
        synchronized(transportLock) {
            val effective = effectiveLeaseLocked() ?: return
            if (onlyConsumer != null &&
                effective.consumer != onlyConsumer
            ) {
                return
            }
            terminalKey = null
            startTransportLocked(effective)
        }
    }

    private fun effectiveLeaseLocked(): HeldLease? {
        val foregroundActive = foregroundCount > 0 || foregroundGraceActive
        val visible = leases.entries
            .filter { (consumer, _) ->
                foregroundActive || consumer == StreamConsumer.SERVICE
            }
            .map { (consumer, held) ->
                StreamLease(consumer, held.mac.id, held.intervalSeconds) to held
            }
        val winner = StreamLeaseSelector.effective(visible.map { it.first })
            ?: return null
        return visible.firstOrNull { it.first == winner }?.second
    }

    private fun reconcileLocked() {
        val effective = effectiveLeaseLocked()
        if (effective == null) {
            if (transportJob?.isActive == true || runningKey != null) {
                generation.incrementAndGet()
                stopTransportLocked()
                runningKey = null
                terminalKey = null
                machine.reset()
                _state.update {
                    it.copy(
                        paused = true,
                        connection = ConnectionState.DISCONNECTED,
                    )
                }
                DiagLog.log("Stream pausado (sem consumidor ativo)")
            } else {
                _state.update { it.copy(paused = true) }
            }
            return
        }
        if (effective.key == terminalKey) {
            // Terminal (401/config) para esta chave exata: não martela
            // reconexão; chave nova ou refreshNow destrava.
            _state.update {
                it.copy(
                    mac = effective.mac,
                    paused = false,
                    connection = machine.state,
                    intervalSeconds = effective.intervalSeconds,
                )
            }
            return
        }
        if (runningKey == effective.key && transportJob?.isActive == true) {
            // Mesmo transporte de verdade: só atualiza nome/dados do Mac.
            _state.update { it.copy(mac = effective.mac, paused = false) }
            return
        }
        startTransportLocked(effective)
    }

    private fun startTransportLocked(effective: HeldLease) {
        val mac = effective.mac
        val interval = effective.intervalSeconds
        val previousKey = runningKey
        val gen = generation.incrementAndGet()
        stopTransportLocked()
        runningKey = effective.key
        terminalKey = null
        machine.reset()
        // Buffer/amostras só sobrevivem se o endpoint é o mesmo (intervalo
        // pode mudar); host/token/TLS novos começam limpos.
        val sameEndpoint = previousKey != null &&
            previousKey.copy(intervalSeconds = interval) == effective.key
        _state.update {
            it.copy(
                mac = mac,
                connection = ConnectionState.CONNECTING,
                intervalSeconds = interval,
                paused = false,
                buffer = if (sameEndpoint) it.buffer else emptyList(),
                stats = if (sameEndpoint) it.stats else null,
                info = if (sameEndpoint) it.info else null,
                lastUpdatedMs = if (sameEndpoint) it.lastUpdatedMs else null,
            )
        }
        DiagLog.log("Stream iniciado (${interval}s, ${transportName(interval)})")
        scope.launch { refreshInfo(mac, gen) }
        staleJob = scope.launch { runStaleWatcher(interval, gen) }
        transportJob = scope.launch {
            when (PollingScheduler.transport(interval)) {
                PollingScheduler.Transport.WEBSOCKET ->
                    runWebSocketLoop(mac, interval, gen)
                PollingScheduler.Transport.HTTP ->
                    runHttpLoop(mac, interval, gen)
                PollingScheduler.Transport.NONE -> Unit
            }
        }
    }

    private fun stopTransportLocked() {
        transportJob?.cancel()
        transportJob = null
        staleJob?.cancel()
        staleJob = null
    }

    private fun transportName(intervalSeconds: Int): String =
        if (intervalSeconds >= PollingScheduler.HTTP_MIN_INTERVAL_SECONDS) {
            "HTTP agregado"
        } else {
            "WebSocket"
        }

    // ------------------------------------------------------------------
    // Máquina de estados (sempre sob transportLock)
    // ------------------------------------------------------------------

    private fun machineConnecting(
        gen: Long,
        onlyIfNoStats: Boolean = false,
    ): Boolean = synchronized(transportLock) {
        if (!isCurrent(gen)) return@synchronized false
        machine.onConnecting()
        if (!onlyIfNoStats || _state.value.stats == null) {
            _state.update { it.copy(connection = machine.state) }
        }
        true
    }

    /** Devolve (deveReconectar, estado) ou null se geração velha. */
    private fun machineClosed(
        gen: Long,
        code: Int,
    ): Pair<Boolean, ConnectionState>? = synchronized(transportLock) {
        if (!isCurrent(gen)) return@synchronized null
        val reconnect = machine.onClosed(code)
        _state.update { it.copy(connection = machine.state) }
        reconnect to machine.state
    }

    private fun machineFailure(
        gen: Long,
    ): Pair<Boolean, ConnectionState>? = synchronized(transportLock) {
        if (!isCurrent(gen)) return@synchronized null
        val reconnect = machine.onFailure()
        _state.update { it.copy(connection = machine.state) }
        reconnect to machine.state
    }

    /**
     * Falha terminal desta geração: cancela o stale watcher (não vaza após
     * unauthorized) e marca a chave para não reiniciar sozinha.
     */
    private fun markTerminal(gen: Long) {
        synchronized(transportLock) {
            if (!isCurrent(gen)) return
            terminalKey = runningKey
            staleJob?.cancel()
            staleJob = null
        }
    }

    // ------------------------------------------------------------------
    // Transporte
    // ------------------------------------------------------------------

    private suspend fun runStaleWatcher(intervalSeconds: Int, gen: Long) {
        var lastOfflineEvalMs = 0L
        while (isCurrent(gen)) {
            delay(staleTickMs(intervalSeconds))
            if (!isCurrent(gen)) return
            val tick = synchronized(transportLock) {
                if (!isCurrent(gen)) return@synchronized null
                val before = machine.state
                val after = machine.onTick(
                    System.currentTimeMillis(), intervalSeconds * 1_000L,
                )
                if (after != before) {
                    _state.update { it.copy(connection = after) }
                }
                after to machine.hasConnectedOnce
            } ?: return
            val (after, hasConnected) = tick
            // Tick offline também em STALE/desconectado: o alerta de
            // "inacessível há 5 min" precisa de amostras periódicas.
            val now = System.currentTimeMillis()
            if ((after == ConnectionState.STALE ||
                    after == ConnectionState.DISCONNECTED) &&
                hasConnected &&
                now - lastOfflineEvalMs >= OFFLINE_EVAL_INTERVAL_MS
            ) {
                lastOfflineEvalMs = now
                evaluateOffline(gen)
            }
        }
    }

    private fun staleTickMs(intervalSeconds: Int): Long =
        (intervalSeconds * 250L).coerceIn(1_000L, 15_000L)

    private suspend fun runWebSocketLoop(
        mac: MacDevice,
        intervalSeconds: Int,
        gen: Long,
    ) {
        var attempt = 0
        while (isCurrent(gen)) {
            if (!machineConnecting(gen)) return
            var shouldReconnect = true
            var terminal = false
            var closeCode: Int? = null
            try {
                statsSocket.events(mac, intervalSeconds * 1_000L)
                    .collect { event ->
                        if (!isCurrent(gen)) return@collect
                        when (event) {
                            SocketEvent.Connected -> {
                                // Abrir o socket não zera o backoff: só a
                                // primeira mensagem válida prova que funciona.
                                _state.update {
                                    it.copy(
                                        connection =
                                            ConnectionState.CONNECTING,
                                    )
                                }
                            }
                            is SocketEvent.Stats -> {
                                attempt = 0
                                onStats(mac, event.data, gen)
                            }
                            is SocketEvent.Closed -> {
                                closeCode = event.code
                                val result = machineClosed(gen, event.code)
                                shouldReconnect = result?.first ?: false
                                terminal = result?.second ==
                                    ConnectionState.UNAUTHORIZED
                                DiagLog.log("WS fechado (${event.code})")
                            }
                            is SocketEvent.Failure -> {
                                val result = machineFailure(gen)
                                shouldReconnect = result?.first ?: false
                                if (event.configError) terminal = true
                                if (event.certificateChanged) {
                                    _state.update {
                                        it.copy(certificateChanged = true)
                                    }
                                }
                                DiagLog.log("WS falhou: ${event.message}")
                            }
                        }
                    }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!isCurrent(gen)) return
                shouldReconnect = machineFailure(gen)?.first ?: false
            }
            if (!isCurrent(gen)) return
            if (terminal || !shouldReconnect) {
                markTerminal(gen)
                DiagLog.log("WS sem reconexão (terminal)")
                return
            }
            evaluateOffline(gen)
            val wait = closeCode?.let {
                ReconnectPolicy.closeDelayMs(it, attempt, jitter())
            } ?: ReconnectPolicy.delayMs(attempt, jitter())
            attempt++
            delay(wait)
        }
    }

    private suspend fun runHttpLoop(
        mac: MacDevice,
        intervalSeconds: Int,
        gen: Long,
    ) {
        var attempt = 0
        while (isCurrent(gen)) {
            if (!machineConnecting(gen, onlyIfNoStats = true)) return
            when (val result = apiClient.stats(
                mac, aggregateSeconds = intervalSeconds,
            )) {
                is ApiResult.Success -> {
                    if (!isCurrent(gen)) return
                    attempt = 0
                    onStats(mac, result.data, gen)
                    delay(intervalSeconds * 1_000L)
                }
                ApiResult.Unauthorized -> {
                    if (!isCurrent(gen)) return
                    machineClosed(
                        gen, ConnectionStateMachine.CLOSE_UNAUTHORIZED,
                    )
                    markTerminal(gen)
                    DiagLog.log("HTTP 401: sem reconexão")
                    return
                }
                is ApiResult.NetworkError -> {
                    if (!isCurrent(gen)) return
                    machineFailure(gen)
                    if (result.certificateChanged) {
                        _state.update {
                            it.copy(certificateChanged = true)
                        }
                    }
                    if (result.configError) {
                        markTerminal(gen)
                        DiagLog.log("HTTP erro de configuração: terminal")
                        return
                    }
                    evaluateOffline(gen)
                    val wait = ReconnectPolicy.httpDelayMs(attempt, jitter())
                    attempt++
                    delay(wait)
                }
                ApiResult.RateLimited -> {
                    if (!isCurrent(gen)) return
                    machineFailure(gen)
                    val wait = ReconnectPolicy.rateLimitedDelayMs(
                        attempt, jitter(),
                    )
                    attempt++
                    delay(wait)
                }
                else -> {
                    if (!isCurrent(gen)) return
                    machineFailure(gen)
                    evaluateOffline(gen)
                    val wait = ReconnectPolicy.httpDelayMs(attempt, jitter())
                    attempt++
                    delay(wait)
                }
            }
        }
    }

    private fun jitter(): Double = Random.nextDouble(-0.2, 0.2)

    private fun onStats(mac: MacDevice, stats: StatsDto, gen: Long) {
        val now = System.currentTimeMillis()
        synchronized(transportLock) {
            if (!isCurrent(gen)) return
            machine.onMessage(now)
            val point = SamplePoint(
                timestampMs = now,
                cpu = stats.displayCpuPercent,
                cpuMax = Formatters.sanitizePercent(
                    stats.aggregate?.cpuMax ?: stats.cpu.percent,
                ),
                memory = Formatters.sanitizePercent(stats.memory.percent),
                swap = Formatters.sanitizePercent(stats.memory.swapPercent),
                disk = Formatters.sanitizePercent(
                    stats.primaryDisk?.percent ?: 0.0,
                ),
                netUp = stats.displayUploadBps,
                netDown = stats.displayDownloadBps,
                battery = stats.battery?.percent?.coerceIn(0, 100),
            )
            _state.update { current ->
                if (current.mac?.id != mac.id) {
                    current
                } else {
                    current.copy(
                        connection = ConnectionState.CONNECTED,
                        certificateChanged = false,
                        stats = stats,
                        buffer = (current.buffer + point).takeLast(MAX_BUFFER),
                        lastUpdatedMs = now,
                    )
                }
            }
            // Na fila serial, ainda sob o lock: ordem = ordem de chegada.
            enqueueAlert(AlertWork(mac, stats, now, connected = true, gen))
        }
    }

    // ------------------------------------------------------------------
    // Alertas (fila serial, reset por Mac)
    // ------------------------------------------------------------------

    private fun evaluateOffline(gen: Long) {
        val mac = _state.value.mac ?: return
        enqueueAlert(
            AlertWork(
                mac = mac,
                stats = _state.value.stats,
                nowMs = System.currentTimeMillis(),
                connected = false,
                gen = gen,
            ),
        )
    }

    private fun enqueueAlert(work: AlertWork) {
        if (!alertQueue.tryEmit(work)) {
            DiagLog.log("Fila de alertas cheia: amostra descartada")
        }
    }

    private suspend fun processAlertWork(work: AlertWork) {
        if (!isCurrent(work.gen)) return
        val settings = currentSettings()
        if (!isCurrent(work.gen)) return
        if (alertMacId != work.mac.id) {
            alertEngine.reset()
            alertMacId = work.mac.id
        }
        alertEngine.updateConfig(settings.alerts)
        val stats = work.stats
        val sample = AlertSample(
            timestampMs = work.nowMs,
            cpuPercent = stats?.displayCpuPercent ?: 0.0,
            cpuMaxPercent = stats?.aggregate?.cpuMax
                ?: stats?.cpu?.percent ?: 0.0,
            memoryPercent = stats?.memory?.percent ?: 0.0,
            swapPercent = stats?.memory?.swapPercent ?: 0.0,
            diskPercent = stats?.primaryDisk?.percent ?: 0.0,
            batteryPercent = stats?.battery?.percent,
            batteryPlugged = stats?.battery?.plugged ?: false,
            connected = work.connected,
        )
        val quiet = settings.quietHours.contains(currentHour())
        emitAlerts(work.mac, alertEngine.evaluate(sample, quiet))
    }

    private fun emitAlerts(mac: MacDevice, events: List<AlertEvent>) {
        events.forEach { event ->
            DiagLog.log("Alerta ${event.type} em ${mac.name}")
            val delivered = _alerts.tryEmit(
                event.copy(macId = mac.id, macName = mac.name),
            )
            if (!delivered) {
                DiagLog.log("Alerta ${event.type} sem coletor: descartado")
            }
        }
    }

    private fun currentHour(): Int =
        Calendar.getInstance().get(Calendar.HOUR_OF_DAY)

    // ------------------------------------------------------------------
    // Consultas pontuais
    // ------------------------------------------------------------------

    suspend fun refreshInfo(mac: MacDevice): InfoDto? =
        refreshInfo(mac, generation.get())

    private suspend fun refreshInfo(mac: MacDevice, gen: Long): InfoDto? {
        val info = when (val result = apiClient.info(mac)) {
            is ApiResult.Success -> result.data
            else -> null
        }
        if (info != null && isCurrent(gen)) {
            _state.update { current ->
                // Só grava se o Mac exibido é este endpoint exato.
                if (current.mac?.socketKey == mac.socketKey) {
                    current.copy(info = info)
                } else {
                    current
                }
            }
        }
        return info
    }

    suspend fun fetchHistory(mac: MacDevice, seconds: Int): ApiResult<HistoryDto> =
        apiClient.history(mac, seconds)

    suspend fun fetchProcesses(
        mac: MacDevice,
        sort: String,
        limit: Int = 50,
    ): ApiResult<ProcessesDto> = apiClient.processes(mac, sort, limit)

    suspend fun health(mac: MacDevice): Boolean =
        apiClient.health(MacEndpoint.from(mac)) is ApiResult.Success

    companion object {
        const val MAX_BUFFER = 300
        private const val RELEASE_GRACE_MS = 1_500L
        private const val OFFLINE_EVAL_INTERVAL_MS = 15_000L
    }
}
