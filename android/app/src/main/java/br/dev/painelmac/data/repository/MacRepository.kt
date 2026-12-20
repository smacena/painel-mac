package br.dev.painelmac.data.repository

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
import br.dev.painelmac.domain.PollingScheduler
import br.dev.painelmac.domain.ReconnectPolicy
import java.util.Calendar
import kotlin.random.Random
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
 */
class MacRepository(
    private val apiClient: ApiClient,
    private val statsSocket: StatsSocket,
    private val settingsStore: SettingsStore,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(DashboardState())
    val state: StateFlow<DashboardState> = _state.asStateFlow()

    private val _alerts = MutableSharedFlow<AlertEvent>(extraBufferCapacity = 16)
    val alerts: SharedFlow<AlertEvent> = _alerts.asSharedFlow()

    private val machine = ConnectionStateMachine()
    private val alertEngine = AlertEngine()
    private var transportJob: Job? = null
    private var staleJob: Job? = null
    private var runningMacId: String? = null
    private var runningIntervalSeconds: Int = -1

    @Volatile
    private var latestSettings: br.dev.painelmac.data.local.AppSettings? = null

    init {
        scope.launch {
            settingsStore.settings.collect { latestSettings = it }
        }
    }

    private suspend fun currentSettings() =
        latestSettings ?: settingsStore.settings.first()

    /** Começa (ou mantém) o stream do Mac no intervalo pedido. */
    fun start(mac: MacDevice, intervalSeconds: Int) {
        val interval = intervalSeconds.coerceAtLeast(1)
        if (runningMacId == mac.id && runningIntervalSeconds == interval &&
            transportJob?.isActive == true && !_state.value.paused
        ) {
            _state.update { it.copy(mac = mac) }
            return
        }
        stopTransport()
        runningMacId = mac.id
        runningIntervalSeconds = interval
        machine.reset()
        _state.update {
            it.copy(
                mac = mac,
                connection = ConnectionState.CONNECTING,
                intervalSeconds = interval,
                paused = false,
                buffer = if (it.mac?.id == mac.id) it.buffer else emptyList(),
                stats = if (it.mac?.id == mac.id) it.stats else null,
                info = if (it.mac?.id == mac.id) it.info else null,
            )
        }
        DiagLog.log("Stream iniciado (${interval}s, ${transportName(interval)})")
        scope.launch { refreshInfo(mac) }
        startStaleWatcher(interval)
        transportJob = scope.launch {
            when (PollingScheduler.transport(interval)) {
                PollingScheduler.Transport.WEBSOCKET -> runWebSocketLoop(mac, interval)
                PollingScheduler.Transport.HTTP -> runHttpLoop(mac, interval)
                PollingScheduler.Transport.NONE -> Unit
            }
        }
    }

    /** Pausa rede sem perder o estado (tela apagada, Proteção, sob demanda). */
    fun pause() {
        stopTransport()
        runningMacId = null
        runningIntervalSeconds = -1
        _state.update {
            it.copy(paused = true, connection = ConnectionState.DISCONNECTED)
        }
        DiagLog.log("Stream pausado (sem rede)")
    }

    fun stop() {
        pause()
        machine.reset()
        _state.update { DashboardState(mac = it.mac) }
    }

    fun refreshNow() {
        val mac = _state.value.mac ?: return
        val interval = _state.value.intervalSeconds
        runningMacId = null
        start(mac, interval)
    }

    private fun stopTransport() {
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

    private fun startStaleWatcher(intervalSeconds: Int) {
        staleJob = scope.launch {
            while (isActive) {
                delay(1_000)
                val before = machine.state
                val after = machine.onTick(
                    System.currentTimeMillis(), intervalSeconds * 1_000L,
                )
                if (after != before) {
                    _state.update { it.copy(connection = after) }
                    if (after == ConnectionState.STALE) {
                        evaluateOffline()
                    }
                }
            }
        }
    }

    private suspend fun runWebSocketLoop(mac: MacDevice, intervalSeconds: Int) {
        var attempt = 0
        while (true) {
            machine.onConnecting()
            _state.update { it.copy(connection = machine.state) }
            var shouldReconnect = true
            var unauthorized = false
            try {
                statsSocket.events(mac, intervalSeconds * 1_000L).collect { event ->
                    when (event) {
                        SocketEvent.Connected -> {
                            attempt = 0
                            _state.update {
                                it.copy(connection = ConnectionState.CONNECTING)
                            }
                        }
                        is SocketEvent.Stats -> onStats(mac, event.data)
                        is SocketEvent.Closed -> {
                            shouldReconnect = machine.onClosed(event.code)
                            unauthorized =
                                machine.state == ConnectionState.UNAUTHORIZED
                            _state.update { it.copy(connection = machine.state) }
                            DiagLog.log("WS fechado (${event.code})")
                        }
                        is SocketEvent.Failure -> {
                            shouldReconnect = machine.onFailure()
                            _state.update { it.copy(connection = machine.state) }
                            DiagLog.log("WS falhou: ${event.message}")
                        }
                    }
                }
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                shouldReconnect = machine.onFailure()
                _state.update { it.copy(connection = machine.state) }
            }
            if (unauthorized || !shouldReconnect) {
                DiagLog.log("WS sem reconexão (token inválido)")
                return
            }
            evaluateOffline()
            val wait = ReconnectPolicy.delayMs(attempt, jitter())
            attempt++
            delay(wait)
        }
    }

    private suspend fun runHttpLoop(mac: MacDevice, intervalSeconds: Int) {
        var attempt = 0
        while (true) {
            machine.onConnecting()
            if (_state.value.stats == null) {
                _state.update { it.copy(connection = machine.state) }
            }
            when (val result = apiClient.stats(mac, aggregateSeconds = intervalSeconds)) {
                is ApiResult.Success -> {
                    attempt = 0
                    onStats(mac, result.data)
                    delay(intervalSeconds * 1_000L)
                }
                ApiResult.Unauthorized -> {
                    machine.onClosed(ConnectionStateMachine.CLOSE_UNAUTHORIZED)
                    _state.update { it.copy(connection = machine.state) }
                    DiagLog.log("HTTP 401: sem reconexão")
                    return
                }
                else -> {
                    machine.onFailure()
                    _state.update { it.copy(connection = machine.state) }
                    evaluateOffline()
                    val wait = ReconnectPolicy.httpDelayMs(attempt, jitter())
                    attempt++
                    delay(wait)
                }
            }
        }
    }

    private fun jitter(): Double = Random.nextDouble(-0.2, 0.2)

    private fun onStats(mac: MacDevice, stats: StatsDto) {
        val now = System.currentTimeMillis()
        machine.onMessage(now)
        val point = SamplePoint(
            timestampMs = now,
            cpu = stats.displayCpuPercent,
            cpuMax = stats.aggregate?.cpuMax ?: stats.cpu.percent,
            memory = stats.memory.percent,
            swap = stats.memory.swapPercent,
            disk = stats.primaryDisk?.percent ?: 0.0,
            netUp = stats.displayUploadBps,
            netDown = stats.displayDownloadBps,
            battery = stats.battery?.percent,
        )
        _state.update { current ->
            if (current.mac?.id != mac.id) {
                current
            } else {
                current.copy(
                    connection = ConnectionState.CONNECTED,
                    stats = stats,
                    buffer = (current.buffer + point).takeLast(MAX_BUFFER),
                    lastUpdatedMs = now,
                )
            }
        }
        scope.launch { evaluateAlerts(mac, stats, now, connected = true) }
    }

    private fun evaluateOffline() {
        if (_state.value.mac == null) return
        val stats = _state.value.stats
        val now = System.currentTimeMillis()
        scope.launch {
            val settings = currentSettings()
            alertEngine.updateConfig(settings.alerts)
            val sample = AlertSample(
                timestampMs = now,
                cpuPercent = stats?.displayCpuPercent ?: 0.0,
                memoryPercent = stats?.memory?.percent ?: 0.0,
                swapPercent = stats?.memory?.swapPercent ?: 0.0,
                diskPercent = stats?.primaryDisk?.percent ?: 0.0,
                batteryPercent = stats?.battery?.percent,
                batteryPlugged = stats?.battery?.plugged ?: false,
                connected = false,
            )
            val quiet = settings.quietHours.contains(currentHour())
            alertEngine.evaluate(sample, quiet).forEach { _alerts.tryEmit(it) }
        }
    }

    private suspend fun evaluateAlerts(
        mac: MacDevice,
        stats: StatsDto,
        nowMs: Long,
        connected: Boolean,
    ) {
        val settings = currentSettings()
        alertEngine.updateConfig(settings.alerts)
        val sample = AlertSample(
            timestampMs = nowMs,
            cpuPercent = stats.displayCpuPercent,
            cpuMaxPercent = stats.aggregate?.cpuMax ?: stats.cpu.percent,
            memoryPercent = stats.memory.percent,
            swapPercent = stats.memory.swapPercent,
            diskPercent = stats.primaryDisk?.percent ?: 0.0,
            batteryPercent = stats.battery?.percent,
            batteryPlugged = stats.battery?.plugged ?: false,
            connected = connected,
        )
        val quiet = settings.quietHours.contains(currentHour())
        alertEngine.evaluate(sample, quiet).forEach { event ->
            DiagLog.log("Alerta ${event.type} em ${mac.name}")
            _alerts.tryEmit(event)
        }
    }

    private fun currentHour(): Int =
        Calendar.getInstance().get(Calendar.HOUR_OF_DAY)

    suspend fun refreshInfo(mac: MacDevice): InfoDto? {
        val info = when (val result = apiClient.info(mac)) {
            is ApiResult.Success -> result.data
            else -> null
        }
        if (info != null) {
            _state.update { current ->
                if (current.mac?.id == mac.id) current.copy(info = info)
                else current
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
    }
}
