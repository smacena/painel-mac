package br.dev.painelmac.domain

import kotlin.math.abs
import kotlin.math.roundToLong

enum class ByteUnit(val base: Double) {
    BASE_1024(1024.0),
    BASE_1000(1000.0),
}

enum class GaugeLevel { GREEN, YELLOW, RED }

object Formatters {
    private val byteSuffixes = listOf("B", "KB", "MB", "GB", "TB", "PB")

    /** Bytes com vírgula decimal (pt-BR): "1,5 GB", "512 B". */
    fun bytes(value: Long, unit: ByteUnit = ByteUnit.BASE_1024): String {
        if (value < 0) return "-" + bytes(-value, unit)
        var scaled = value.toDouble()
        var index = 0
        while (scaled >= unit.base && index < byteSuffixes.lastIndex) {
            scaled /= unit.base
            index++
        }
        if (index == 0) return "$value B"
        val decimals = if (scaled >= 100.0) 0 else 1
        return "${decimal(scaled, decimals)} ${byteSuffixes[index]}"
    }

    fun rate(bytesPerSecond: Double, unit: ByteUnit = ByteUnit.BASE_1024): String =
        bytes(bytesPerSecond.roundToLong().coerceAtLeast(0), unit) + "/s"

    /** Porcentagem sem casas nos medidores, 1 casa nos detalhes. */
    fun percent(value: Double, decimals: Int = 0): String = decimal(value, decimals)

    fun decimal(value: Double, decimals: Int): String {
        val factor = when (decimals) {
            0 -> 1.0
            1 -> 10.0
            2 -> 100.0
            else -> Math.pow(10.0, decimals.toDouble())
        }
        val rounded = Math.round(value * factor) / factor
        if (decimals == 0) return rounded.roundToLong().toString()
        val sign = if (rounded < 0) "-" else ""
        val absolute = abs(rounded)
        val whole = absolute.toLong()
        var fraction = Math.round((absolute - whole) * factor).toLong()
        var wholeAdjusted = whole
        if (fraction >= factor.toLong()) {
            wholeAdjusted += 1
            fraction = 0
        }
        return sign + wholeAdjusted.toString() + "," +
            fraction.toString().padStart(decimals, '0')
    }

    /** No máximo duas unidades: "3 d 4 h", "4 h 12 min", "12 min", "45 s". */
    fun duration(totalSeconds: Long): String {
        val seconds = totalSeconds.coerceAtLeast(0)
        val days = seconds / 86_400
        val hours = (seconds % 86_400) / 3_600
        val minutes = (seconds % 3_600) / 60
        val secs = seconds % 60
        return when {
            days > 0 -> if (hours > 0) "$days d $hours h" else "$days d"
            hours > 0 -> if (minutes > 0) "$hours h $minutes min" else "$hours h"
            minutes > 0 -> "$minutes min"
            else -> "$secs s"
        }
    }

    /**
     * Rótulo da bateria do Mac. O psutil não distingue "carregando" de
     * "na tomada sem carregar", então o rótulo honesto é "Na tomada".
     */
    fun batteryText(percent: Int, plugged: Boolean, secsLeft: Long?): String = when {
        plugged && percent >= 99 -> "Carregada"
        plugged -> "Na tomada"
        secsLeft == null -> "Calculando…"
        else -> "${duration(secsLeft)} restantes"
    }

    /** Tempo relativo curto: "agora", "2 min", "1 h", "ontem", "3 d". */
    fun relativeTime(timestampMs: Long, nowMs: Long): String {
        val diffSeconds = ((nowMs - timestampMs) / 1000).coerceAtLeast(0)
        return when {
            diffSeconds < 45 -> "agora"
            diffSeconds < 3_600 -> "${(diffSeconds / 60).coerceAtLeast(1)} min"
            diffSeconds < 86_400 -> "${diffSeconds / 3_600} h"
            diffSeconds < 172_800 -> "ontem"
            else -> "${diffSeconds / 86_400} d"
        }
    }

    fun gaugeLevel(percent: Double): GaugeLevel = when {
        percent >= 90.0 -> GaugeLevel.RED
        percent >= 70.0 -> GaugeLevel.YELLOW
        else -> GaugeLevel.GREEN
    }

    /** Bateria tem lógica invertida; na tomada é sempre verde. */
    fun batteryLevel(percent: Int, plugged: Boolean): GaugeLevel = when {
        plugged -> GaugeLevel.GREEN
        percent <= 10 -> GaugeLevel.RED
        percent <= 25 -> GaugeLevel.YELLOW
        else -> GaugeLevel.GREEN
    }
}
