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
        val jitter = sanitizeJitter(jitterFraction)
        return (baseDelaysMs[index] * (1.0 + jitter)).toLong().coerceAtLeast(0)
    }

    /**
     * Fechamentos 4429 (rate limit do agente) e 1013 (try again later)
     * pedem espera bem maior: 30/60/120 s com variação, nunca o backoff comum.
     */
    fun closeDelayMs(code: Int, attempt: Int, jitterFraction: Double = 0.0): Long {
        if (code != CLOSE_RATE_LIMITED && code != CLOSE_TRY_AGAIN_LATER) {
            return delayMs(attempt, jitterFraction)
        }
        val shift = attempt.coerceIn(0, 2)
        val base = minOf(120_000L, 30_000L shl shift)
        val jitter = sanitizeJitter(jitterFraction)
        return (base * (1.0 + jitter)).toLong().coerceAtLeast(0)
    }

    /** HTTP 429: espera longa crescente (30/60/120 s) com variação. */
    fun rateLimitedDelayMs(attempt: Int, jitterFraction: Double = 0.0): Long =
        closeDelayMs(CLOSE_RATE_LIMITED, attempt, jitterFraction)

    const val CLOSE_RATE_LIMITED = 4429
    const val CLOSE_TRY_AGAIN_LATER = 1013

    /** Transporte HTTP (intervalo lento) tem teto de 60 s. */
    fun httpDelayMs(attempt: Int, jitterFraction: Double = 0.0): Long {
        val capped = attempt.coerceIn(0, 6)
        val base = minOf(60_000L, 1_000L shl capped)
        val jitter = sanitizeJitter(jitterFraction)
        return (base * (1.0 + jitter)).toLong().coerceAtLeast(0)
    }

    /** NaN/infinito de jitter nunca vira espera negativa ou infinita. */
    private fun sanitizeJitter(jitterFraction: Double): Double =
        if (jitterFraction.isFinite()) {
            jitterFraction.coerceIn(-0.2, 0.2)
        } else {
            0.0
        }
}

object StaleThreshold {
    /** STALE depois de max(5 s, 2,5 × intervalo atual). */
    fun thresholdMs(intervalMs: Long): Long =
        maxOf(
            5_000L,
            (intervalMs.coerceIn(0L, MAX_INTERVAL_MS) * 2.5).toLong(),
        )

    private const val MAX_INTERVAL_MS = 86_400_000L

    fun isStale(lastMessageMs: Long?, nowMs: Long, intervalMs: Long): Boolean {
        val last = lastMessageMs ?: return false
        if (nowMs < last) return false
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

/** Quem está segurando o stream de estatísticas (posse por consumidor). */
enum class StreamConsumer { DASHBOARD, PANEL, SERVICE }

data class StreamLease(
    val consumer: StreamConsumer,
    val macId: String,
    val intervalSeconds: Int,
)

/**
 * Escolhe o lease efetivo entre os consumidores ativos. Tela em primeiro
 * plano (painel/dashboard) manda no Mac exibido; o serviço só assume quando
 * nenhuma tela segura o stream. Entre leases do mesmo Mac vale o menor
 * intervalo (o mais exigente). Liberar um lease nunca derruba os outros:
 * o próximo da fila assume na reconciliação.
 */
object StreamLeaseSelector {
    private fun priority(consumer: StreamConsumer): Int = when (consumer) {
        StreamConsumer.PANEL -> 0
        StreamConsumer.DASHBOARD -> 1
        StreamConsumer.SERVICE -> 2
    }

    fun effective(leases: Collection<StreamLease>): StreamLease? {
        if (leases.isEmpty()) return null
        val bestPriority = leases.minOf { priority(it.consumer) }
        val top = leases.filter { priority(it.consumer) == bestPriority }
        // Mesmo nível de prioridade: menor intervalo vence; se houver Macs
        // diferentes no mesmo nível (não deveria), o menor intervalo decide.
        return top.minByOrNull { it.intervalSeconds }
    }
}

/**
 * Identidade completa de um transporte: trocar host, porta, token ou TLS
 * do mesmo Mac reinicia o stream (não é "o mesmo transporte").
 */
data class StreamConnectionKey(
    val macId: String,
    val host: String,
    val port: Int,
    val token: String,
    val tls: Boolean,
    val tlsFingerprint: String?,
    val intervalSeconds: Int,
) {
    companion object {
        fun of(
            macId: String,
            host: String,
            port: Int,
            token: String,
            tls: Boolean,
            tlsFingerprint: String?,
            intervalSeconds: Int,
        ): StreamConnectionKey = StreamConnectionKey(
            macId = macId,
            host = host.trim().lowercase(),
            port = port,
            token = token,
            tls = tls,
            tlsFingerprint = tlsFingerprint
                ?.lowercase()
                ?.filter { it.isLetterOrDigit() }
                ?.takeIf { it.isNotEmpty() },
            intervalSeconds = intervalSeconds.coerceAtLeast(1),
        )
    }
}

/**
 * Token/geração por release pendente: readquirir (ou liberar na hora)
 * invalida o release agendado antes, que assim nunca apaga um lease
 * readquirido depois dele. Uso sob o lock do dono; não é thread-safe.
 */
class ReleaseTokenGate<K> {
    private var nextToken = 0L
    private val current = mutableMapOf<K, Long>()

    /** Emite o token do release pendente deste consumidor. */
    fun issue(key: K): Long {
        val token = ++nextToken
        current[key] = token
        return token
    }

    /** Invalida qualquer release pendente (readquirir/liberação imediata). */
    fun invalidate(key: K) {
        current.remove(key)
    }

    fun isCurrent(key: K, token: Long): Boolean = current[key] == token

    fun clearAll() {
        current.clear()
    }

    /** Consome o token se ainda for o vigente. */
    fun consume(key: K, token: Long): Boolean {
        if (current[key] != token) return false
        current.remove(key)
        return true
    }
}
