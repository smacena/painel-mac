package br.dev.painelmac.domain

enum class ConnectionState {
    CONNECTING, CONNECTED, STALE, DISCONNECTED, UNAUTHORIZED,
}

object ReconnectPolicy {
    private val baseDelaysMs = longArrayOf(1_000, 2_000, 4_000, 8_000, 15_000)

    /**
     * Espera crescente 1/2/4/8/15 s com variação de ±20%.
     * [jitterFraction] em [-0.2, 0.2] é injetado para o teste ser determinístico.
     */
    fun delayMs(attempt: Int, jitterFraction: Double = 0.0): Long {
        val index = attempt.coerceIn(0, baseDelaysMs.lastIndex)
        val jitter = jitterFraction.coerceIn(-0.2, 0.2)
        return (baseDelaysMs[index] * (1.0 + jitter)).toLong().coerceAtLeast(0)
    }

    /** Transporte HTTP (intervalo lento) tem teto de 60 s. */
    fun httpDelayMs(attempt: Int, jitterFraction: Double = 0.0): Long {
        val capped = minOf(attempt, 6)
        val base = minOf(60_000L, 1_000L shl capped)
        val jitter = jitterFraction.coerceIn(-0.2, 0.2)
        return (base * (1.0 + jitter)).toLong().coerceAtLeast(0)
    }
}

object StaleThreshold {
    /** STALE depois de max(5 s, 2,5 × intervalo atual). */
    fun thresholdMs(intervalMs: Long): Long =
        maxOf(5_000L, (intervalMs.coerceAtLeast(0) * 2.5).toLong())

    fun isStale(lastMessageMs: Long?, nowMs: Long, intervalMs: Long): Boolean {
        val last = lastMessageMs ?: return false
        return nowMs - last >= thresholdMs(intervalMs)
    }
}

/**
 * Máquina de estados da conexão, pura e testável.
 * UNAUTHORIZED (4401) nunca reconecta sozinho.
 */
class ConnectionStateMachine {
    var state: ConnectionState = ConnectionState.DISCONNECTED
        private set
    var lastMessageMs: Long? = null
        private set
    var hasConnectedOnce: Boolean = false
        private set
    var reconnectAttempt: Int = 0
        private set

    fun onConnecting() {
        if (state != ConnectionState.UNAUTHORIZED) {
            state = ConnectionState.CONNECTING
        }
    }

    fun onMessage(nowMs: Long) {
        lastMessageMs = nowMs
        hasConnectedOnce = true
        reconnectAttempt = 0
        state = ConnectionState.CONNECTED
    }

    fun onTick(nowMs: Long, intervalMs: Long): ConnectionState {
        if (state == ConnectionState.CONNECTED &&
            StaleThreshold.isStale(lastMessageMs, nowMs, intervalMs)
        ) {
            state = ConnectionState.STALE
        }
        return state
    }

    /** Devolve true se deve tentar reconectar. */
    fun onClosed(code: Int): Boolean {
        return if (code == CLOSE_UNAUTHORIZED) {
            state = ConnectionState.UNAUTHORIZED
            false
        } else {
            state = ConnectionState.DISCONNECTED
            reconnectAttempt++
            true
        }
    }

    fun onFailure(): Boolean {
        if (state == ConnectionState.UNAUTHORIZED) return false
        state = ConnectionState.DISCONNECTED
        reconnectAttempt++
        return true
    }

    fun reset() {
        state = ConnectionState.DISCONNECTED
        lastMessageMs = null
        hasConnectedOnce = false
        reconnectAttempt = 0
    }

    companion object {
        const val CLOSE_UNAUTHORIZED = 4401
        const val CLOSE_CLIPBOARD_DISABLED = 4409
        const val CLOSE_INVALID_INTERVAL = 4400
    }
}
