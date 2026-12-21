package br.dev.painelmac.domain

enum class AlertType { CPU, MEMORY, SWAP, DISK, BATTERY, OFFLINE, BACK_ONLINE }

data class AlertConfig(
    val enabled: Boolean = true,
    val cpuThreshold: Double = 90.0,
    val memoryThreshold: Double = 90.0,
    val swapThreshold: Double = 80.0,
    val diskThreshold: Double = 90.0,
    val batteryThreshold: Double = 20.0,
    /** Desligado por padrão: na bateria o Mac dorme e o agente some. */
    val offlineEnabled: Boolean = false,
)

data class QuietHours(
    val enabled: Boolean = false,
    val startHour: Int = 22,
    val endHour: Int = 7,
) {
    fun contains(hour: Int): Boolean {
        val start = startHour.coerceIn(0, 23)
        val end = endHour.coerceIn(0, 23)
        val safeHour = hour.coerceIn(0, 23)
        if (!enabled || start == end) return false
        return if (start < end) {
            safeHour in start until end
        } else {
            safeHour >= start || safeHour < end
        }
    }
}

data class AlertSample(
    val timestampMs: Long,
    val cpuPercent: Double,
    val cpuMaxPercent: Double = cpuPercent,
    val memoryPercent: Double,
    val swapPercent: Double,
    val diskPercent: Double,
    val batteryPercent: Int?,
    val batteryPlugged: Boolean,
    val connected: Boolean = true,
)

data class AlertEvent(
    val type: AlertType,
    val value: Double,
    val timestampMs: Long,
    /** Mac de origem, preenchido pelo repositório (notificação por Mac). */
    val macId: String = "",
    val macName: String = "",
)

/**
 * Regras de alerta puras, medidas por timestamps (nunca assume 1 amostra/s,
 * porque no modo painel a atualização pode ser de 120 s).
 */
class AlertEngine(private var config: AlertConfig = AlertConfig()) {

    private class RuleState {
        var sinceMs: Long? = null
        var armed: Boolean = true
        var lastNotifiedMs: Long? = null
        var firedOffline: Boolean = false
        /** Não dispara antes disto (quiet hours / mudança de threshold). */
        var notBeforeMs: Long = 0L
    }

    init {
        config = sanitize(config)
    }

    private val states = AlertType.values().associateWith { RuleState() }
    private var hasConnectedOnce: Boolean = false
    private var lastDiskCheckMs: Long? = null
    /** Regras que ganham carência na próxima amostra (sem relógio aqui). */
    private val pendingGrace = mutableSetOf<AlertType>()

    fun updateConfig(newConfig: AlertConfig) {
        val sanitized = sanitize(newConfig)
        // Desligar (geral ou offline) zera o estado: ao reativar, nenhum
        // alerta antigo dispara de imediato por tempo acumulado velho.
        val turnedOff = (config.enabled && !sanitized.enabled) ||
            (config.offlineEnabled && !sanitized.offlineEnabled)
        val turnedOn = (!config.enabled && sanitized.enabled) ||
            (!config.offlineEnabled && sanitized.offlineEnabled)
        // Mudança de threshold não dispara na hora (ex.: subir o limite
        // de bateria com a bateria já abaixo do novo valor): a regra
        // alterada ganha carência e recomeça a contagem de duração.
        val changed = mutableSetOf<AlertType>()
        if (config.cpuThreshold != sanitized.cpuThreshold) {
            changed += AlertType.CPU
        }
        if (config.memoryThreshold != sanitized.memoryThreshold) {
            changed += AlertType.MEMORY
        }
        if (config.swapThreshold != sanitized.swapThreshold) {
            changed += AlertType.SWAP
        }
        if (config.diskThreshold != sanitized.diskThreshold) {
            changed += AlertType.DISK
        }
        if (config.batteryThreshold != sanitized.batteryThreshold) {
            changed += AlertType.BATTERY
        }
        config = sanitized
        if (turnedOff || turnedOn) {
            reset()
            // Religar não dispara disco/bateria de imediato pelo reset.
            pendingGrace += AlertType.values()
        } else {
            pendingGrace += changed
        }
    }

    private fun sanitize(raw: AlertConfig): AlertConfig =
        AlertThresholds.clamp(raw)

    fun reset() {
        states.values.forEach {
            it.sinceMs = null
            it.armed = true
            it.lastNotifiedMs = null
            it.firedOffline = false
            it.notBeforeMs = 0L
        }
        pendingGrace.clear()
        hasConnectedOnce = false
        lastDiskCheckMs = null
    }

    fun evaluate(rawSample: AlertSample, quiet: Boolean): List<AlertEvent> {
        if (!config.enabled) return emptyList()
        if (pendingGrace.isNotEmpty()) {
            pendingGrace.forEach { type ->
                val state = state(type)
                state.sinceMs = null
                state.notBeforeMs = rawSample.timestampMs + GRACE_MS
            }
            pendingGrace.clear()
        }
        val sample = rawSample.copy(
            cpuPercent = Formatters.sanitizePercent(rawSample.cpuPercent),
            cpuMaxPercent = Formatters.sanitizePercent(rawSample.cpuMaxPercent),
            memoryPercent = Formatters.sanitizePercent(rawSample.memoryPercent),
            swapPercent = Formatters.sanitizePercent(rawSample.swapPercent),
            diskPercent = Formatters.sanitizePercent(rawSample.diskPercent),
            batteryPercent = rawSample.batteryPercent?.coerceIn(0, 100),
        )
        val events = mutableListOf<AlertEvent>()
        if (sample.connected) {
            val offlineState = state(AlertType.OFFLINE)
            if (offlineState.firedOffline) {
                offlineState.firedOffline = false
                // Horário silencioso também cala o "voltou": sem notificação
                // atrasada quando o silêncio acabar.
                if (!quiet) {
                    events += AlertEvent(
                        AlertType.BACK_ONLINE, 0.0, sample.timestampMs,
                    )
                }
            }
            offlineState.sinceMs = null
            offlineState.armed = true
            hasConnectedOnce = true
        } else {
            evaluateOffline(sample, quiet)?.let { events += it }
            return events
        }

        evaluateThreshold(
            type = AlertType.CPU,
            // Com janela agregada vale a média; o pico sozinho não dispara.
            value = sample.cpuPercent,
            threshold = config.cpuThreshold,
            minDurationMs = CPU_MIN_MS,
            sample = sample,
            quiet = quiet,
        )?.let { events += it }
        evaluateThreshold(
            AlertType.MEMORY, sample.memoryPercent, config.memoryThreshold,
            MEMORY_MIN_MS, sample, quiet,
        )?.let { events += it }
        evaluateThreshold(
            AlertType.SWAP, sample.swapPercent, config.swapThreshold,
            SWAP_MIN_MS, sample, quiet,
        )?.let { events += it }

        // Disco muda devagar: verificar no máximo a cada 60 s.
        val lastDisk = lastDiskCheckMs
        if (lastDisk == null || sample.timestampMs - lastDisk >= DISK_CHECK_MS) {
            lastDiskCheckMs = sample.timestampMs
            evaluateThreshold(
                AlertType.DISK, sample.diskPercent, config.diskThreshold,
                0L, sample, quiet,
            )?.let { events += it }
        }

        evaluateBattery(sample, quiet)?.let { events += it }
        return events
    }

    private fun evaluateOffline(sample: AlertSample, quiet: Boolean): AlertEvent? {
        if (!config.offlineEnabled || !hasConnectedOnce) return null
        val state = state(AlertType.OFFLINE)
        var since = state.sinceMs ?: sample.timestampMs.also { state.sinceMs = it }
        if (since > sample.timestampMs) {
            since = sample.timestampMs
            state.sinceMs = since
        }
        if (quiet) {
            // Silêncio não acumula: ao acabar, a contagem recomeça e
            // nada dispara atrasado pelo tempo em silêncio.
            state.sinceMs = sample.timestampMs
            state.notBeforeMs = sample.timestampMs + GRACE_MS
            return null
        }
        if (sample.timestampMs - since < OFFLINE_MIN_MS) return null
        if (!state.armed || !cooldownPassed(state, sample.timestampMs)) return null
        if (sample.timestampMs < state.notBeforeMs) return null
        state.armed = false
        state.firedOffline = true
        state.lastNotifiedMs = sample.timestampMs
        return AlertEvent(AlertType.OFFLINE, 0.0, sample.timestampMs)
    }

    private fun evaluateBattery(sample: AlertSample, quiet: Boolean): AlertEvent? {
        val percent = sample.batteryPercent ?: return null
        val state = state(AlertType.BATTERY)
        val inCondition = !sample.batteryPlugged && percent <= config.batteryThreshold
        if (!inCondition) {
            state.sinceMs = null
            // Rearma com histerese de 5 pontos ou ao plugar.
            if (sample.batteryPlugged || percent > config.batteryThreshold + HYSTERESIS) {
                state.armed = true
            }
            return null
        }
        // Horário silencioso: só bateria abaixo de 10% passa; o resto
        // ganha carência para não disparar atrasado ao fim do silêncio.
        if (quiet && percent >= QUIET_BATTERY_LIMIT) {
            state.notBeforeMs = sample.timestampMs + GRACE_MS
            return null
        }
        if (!state.armed || !cooldownPassed(state, sample.timestampMs)) return null
        // Bateria crítica fura a carência (é o caso que o quiet hours
        // já deixava passar).
        if (percent >= QUIET_BATTERY_LIMIT &&
            sample.timestampMs < state.notBeforeMs
        ) {
            return null
        }
        state.armed = false
        state.lastNotifiedMs = sample.timestampMs
        return AlertEvent(AlertType.BATTERY, percent.toDouble(), sample.timestampMs)
    }

    private fun evaluateThreshold(
        type: AlertType,
        value: Double,
        threshold: Double,
        minDurationMs: Long,
        sample: AlertSample,
        quiet: Boolean,
    ): AlertEvent? {
        val state = state(type)
        if (value < threshold) {
            state.sinceMs = null
            if (value < threshold - HYSTERESIS) state.armed = true
            return null
        }
        var since = state.sinceMs ?: sample.timestampMs.also { state.sinceMs = it }
        if (since > sample.timestampMs) {
            since = sample.timestampMs
            state.sinceMs = since
        }
        if (quiet) {
            // Não acumula duração em silêncio nem dispara atrasado
            // quando ele acaba: contagem e carência recomeçam.
            state.sinceMs = sample.timestampMs
            state.notBeforeMs = sample.timestampMs + GRACE_MS
            return null
        }
        if (sample.timestampMs - since < minDurationMs) return null
        if (!state.armed || !cooldownPassed(state, sample.timestampMs)) return null
        if (sample.timestampMs < state.notBeforeMs) return null
        state.armed = false
        state.lastNotifiedMs = sample.timestampMs
        return AlertEvent(type, value, sample.timestampMs)
    }

    private fun cooldownPassed(state: RuleState, nowMs: Long): Boolean {
        val last = state.lastNotifiedMs ?: return true
        if (nowMs < last) return true
        return nowMs - last >= COOLDOWN_MS
    }

    private fun state(type: AlertType): RuleState = states.getValue(type)

    companion object {
        const val CPU_MIN_MS = 60_000L
        const val MEMORY_MIN_MS = 60_000L
        const val SWAP_MIN_MS = 120_000L
        const val DISK_CHECK_MS = 60_000L
        const val OFFLINE_MIN_MS = 300_000L
        const val COOLDOWN_MS = 600_000L
        const val HYSTERESIS = 5.0
        const val QUIET_BATTERY_LIMIT = 10
        /** Carência após quiet hours/mudança de threshold/religar. */
        const val GRACE_MS = 60_000L
    }
}
