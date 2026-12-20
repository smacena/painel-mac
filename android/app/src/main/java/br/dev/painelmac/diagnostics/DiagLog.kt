package br.dev.painelmac.diagnostics

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Log de depuração em memória, exportável e SEM segredos: nunca registrar
 * token, código de pareamento nem conteúdo copiado. A sanitização é uma
 * segunda barreira, não a primeira.
 */
object DiagLog {
    private const val MAX_LINES = 200
    private val lines = ArrayDeque<String>()
    private val _state = MutableStateFlow<List<String>>(emptyList())
    val state: StateFlow<List<String>> = _state.asStateFlow()

    @Synchronized
    fun log(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        lines.addLast("$time ${sanitize(message)}")
        while (lines.size > MAX_LINES) lines.removeFirst()
        _state.value = lines.toList()
    }

    @Synchronized
    fun clear() {
        lines.clear()
        _state.value = emptyList()
    }

    fun exportText(): String = _state.value.joinToString("\n")

    fun sanitize(message: String): String = message
        .replace(Regex("(?i)Bearer\\s+\\S+"), "Bearer ***")
        .replace(Regex("(?i)(token|codigo|code)=[^&\\s]+"), "$1=***")
}
