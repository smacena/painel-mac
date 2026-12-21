package br.dev.painelmac.domain

/**
 * Utilidades puras da rodada 3 da auditoria: deduplicação determinística,
 * dimensionamento de miniatura, clamp de thresholds, idade do widget e
 * backspace sem partir surrogate. Sem Android: testável na JVM.
 */
object Dedupe {
    /**
     * Mantém a primeira ocorrência de cada chave, na ordem original.
     * IDs duplicados vindos do agente derrubariam LazyColumn (chave
     * repetida); a entrada deduplica antes de qualquer lista.
     */
    fun <T, K> by(items: List<T>, key: (T) -> K): List<T> {
        if (items.size < 2) return items
        val seen = HashSet<K>(items.size)
        return items.filter { seen.add(key(it)) }
    }
}

object ThumbnailSizing {
    const val MAX_DIMENSION = 256
    const val MAX_PIXELS = MAX_DIMENSION * MAX_DIMENSION

    /**
     * Menor potência de 2 que traz largura, altura E total de pixels para
     * dentro do teto. O cálculo antigo só crescia se largura E altura
     * fossem >= 128: uma imagem 100000x10 decodificava inteira (OOM).
     * Dimensão inválida devolve 1 (o chamador rejeita antes).
     */
    fun sampleSize(
        width: Int,
        height: Int,
        maxDimension: Int = MAX_DIMENSION,
        maxPixels: Int = MAX_PIXELS,
    ): Int {
        if (width <= 0 || height <= 0) return 1
        val dimensionCap = maxDimension.coerceAtLeast(1)
        val pixelCap = maxPixels.coerceAtLeast(1).toLong()
        var sample = 1
        while (sample < (1 shl 30)) {
            val sampledWidth = ceilDiv(width, sample)
            val sampledHeight = ceilDiv(height, sample)
            if (sampledWidth <= dimensionCap &&
                sampledHeight <= dimensionCap &&
                sampledWidth.toLong() * sampledHeight.toLong() <= pixelCap
            ) {
                return sample
            }
            sample *= 2
        }
        return sample
    }

    private fun ceilDiv(value: Int, divisor: Int): Int =
        ((value.toLong() + divisor - 1) / divisor).toInt()
}

/**
 * Faixas reais dos sliders de alerta. Valor gravado fora da faixa (arquivo
 * adulterado/corrompido) é clampado na leitura e na escrita: Slider com
 * valor fora do valueRange derruba a tela de alertas.
 */
object AlertThresholds {
    val CPU_RANGE = 50.0..100.0
    val MEMORY_RANGE = 50.0..100.0
    val SWAP_RANGE = 10.0..100.0
    val DISK_RANGE = 50.0..99.0
    val BATTERY_RANGE = 5.0..50.0

    fun clamp(config: AlertConfig): AlertConfig = config.copy(
        cpuThreshold = clampValue(config.cpuThreshold, CPU_RANGE, 90.0),
        memoryThreshold = clampValue(
            config.memoryThreshold, MEMORY_RANGE, 90.0,
        ),
        swapThreshold = clampValue(config.swapThreshold, SWAP_RANGE, 80.0),
        diskThreshold = clampValue(config.diskThreshold, DISK_RANGE, 90.0),
        batteryThreshold = clampValue(
            config.batteryThreshold, BATTERY_RANGE, 20.0,
        ),
    )

    private fun clampValue(
        value: Double,
        range: ClosedFloatingPointRange<Double>,
        fallback: Double,
    ): Double = if (value.isFinite()) {
        value.coerceIn(range.start, range.endInclusive)
    } else {
        fallback
    }
}

object WidgetFreshness {
    /** Acima disto o dado do widget é antigo (worker roda a cada 15 min). */
    const val STALE_AFTER_MS = 45L * 60 * 1000

    fun isStale(updatedAtMs: Long?, nowMs: Long): Boolean {
        val updated = updatedAtMs ?: return false
        // Relógio andou para trás: idade negativa não é "atual" confiável,
        // mas também não marca stale eterno; trata como não-stale.
        return nowMs - updated > STALE_AFTER_MS
    }

    /** Idade em minutos inteiros (>= 0), para sinalizar dado velho. */
    fun ageMinutes(updatedAtMs: Long, nowMs: Long): Long =
        ((nowMs - updatedAtMs) / 60_000L).coerceAtLeast(0L)
}

object TextEditing {
    /**
     * Quantos code units o backspace deve apagar antes do cursor: 2 para
     * par de surrogates (emoji), 1 caso contrário. [beforeCursor] é o
     * trecho imediatamente antes do cursor (pode ser null/vazio).
     */
    fun backspaceLength(beforeCursor: CharSequence?): Int {
        if (beforeCursor.isNullOrEmpty()) return 1
        val last = beforeCursor[beforeCursor.length - 1]
        if (last.isLowSurrogate() && beforeCursor.length >= 2 &&
            beforeCursor[beforeCursor.length - 2].isHighSurrogate()
        ) {
            return 2
        }
        return 1
    }
}

object SettingsRetryPolicy {
    /**
     * Backoff do fluxo de configurações após erro de IO: 1, 2, 4, 8, 16,
     * 30, 30... segundos. Nunca loop quente, nunca desiste de vez.
     */
    fun delayMs(attempt: Int): Long {
        val shift = attempt.coerceIn(0, 5)
        return minOf(30_000L, 1_000L shl shift)
    }
}
