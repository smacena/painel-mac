package br.dev.painelmac.domain

import java.net.URLDecoder

data class PairingRequest(
    val host: String,
    val port: Int,
    val code: String,
    val name: String?,
    val tls: Boolean,
    val tlsFingerprint: String?,
)

object PairingCode {
    /** Alfabeto sem 0, O, 1 e I para não confundir na leitura. */
    const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    fun normalize(raw: String): String =
        raw.uppercase().filter { it != '-' && it != ' ' }

    fun isValid(raw: String): Boolean {
        val normalized = normalize(raw)
        return normalized.length == 8 && normalized.all { it in ALPHABET }
    }

    fun format(raw: String): String {
        val normalized = normalize(raw)
        return if (normalized.length == 8) {
            normalized.substring(0, 4) + "-" + normalized.substring(4)
        } else {
            normalized
        }
    }

    /** Token do dispositivo: 43 caracteres url-safe (secrets.token_urlsafe(32)). */
    fun isToken(raw: String): Boolean {
        val value = raw.trim()
        return value.length == 43 && value.all {
            it.isLetterOrDigit() || it == '-' || it == '_'
        }
    }

    enum class CredentialKind { CODE, TOKEN, INVALID }

    fun classify(raw: String): CredentialKind = when {
        isValid(raw) -> CredentialKind.CODE
        isToken(raw) -> CredentialKind.TOKEN
        else -> CredentialKind.INVALID
    }
}

object PairingParser {
    /**
     * Aceita somente painelmac://pair?host=..&port=..&code=..&name=..[&tls=1&fp=..].
     * Qualquer parâmetro obrigatório faltando ou fora da faixa devolve null.
     */
    fun parse(raw: String): PairingRequest? {
        val value = raw.trim()
        val prefix = "painelmac://pair?"
        if (!value.startsWith(prefix)) return null
        val query = value.substring(prefix.length)
        if (query.isEmpty()) return null
        val params = mutableMapOf<String, String>()
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val separator = part.indexOf('=')
            if (separator <= 0) return null
            val key = decode(part.substring(0, separator)) ?: return null
            val paramValue = decode(part.substring(separator + 1)) ?: return null
            // Parâmetro duplicado é ambíguo: recusa em vez de escolher um.
            if (params.put(key, paramValue) != null) return null
        }
        val host = params["host"]?.trim().orEmpty()
        if (!isValidHost(host)) return null
        val port = params["port"]?.toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        val code = params["code"].orEmpty()
        if (!PairingCode.isValid(code)) return null
        // Fail-closed: parâmetro tls presente com valor desconhecido, ou
        // fingerprint presente sem TLS ligado, é ambíguo — nunca degrada
        // silenciosamente para HTTP em texto claro.
        val tlsParam = params["tls"]?.trim()?.lowercase()
        val tls = when (tlsParam) {
            null, "", "0", "false" -> false
            "1", "true" -> true
            else -> return null
        }
        val fingerprint = params["fp"]?.trim()?.takeIf { it.isNotEmpty() }
        if (fingerprint != null && !tls) return null
        // TLS sem fingerprint válido não degrada para confiança genérica.
        if (tls && !TlsFingerprint.isValid(fingerprint)) return null
        return PairingRequest(
            host = host,
            port = port,
            code = PairingCode.normalize(code),
            name = params["name"]
                ?.filter { !it.isISOControl() }
                ?.trim()?.take(80)?.takeIf { it.isNotEmpty() },
            tls = tls,
            tlsFingerprint = fingerprint,
        )
    }

    /**
     * Host compatível com o OkHttp (HttpUrl.host): hostname LDH, IPv4
     * canônico ou IPv6 (com ou sem colchetes). Espaço, underscore, zona
     * IPv6 (%eth0), porta embutida e formas numéricas exóticas que o
     * OkHttp interpretaria diferente (octal/hex/inteiro único) são
     * recusados aqui, não na hora de montar a URL.
     */
    fun isValidHost(host: String): Boolean {
        val value = host.trim()
        if (value.isEmpty() || value.length > 255) return false
        if (value.any { it.isWhitespace() || it.isISOControl() }) return false
        if (value.startsWith("[") || value.endsWith("]")) {
            if (!(value.startsWith("[") && value.endsWith("]"))) return false
            return isValidIpv6(value.substring(1, value.length - 1))
        }
        if (':' in value) return isValidIpv6(value)
        if (value.any { it in "/?#@\\%_~" }) return false
        // Só dígitos e pontos: tem de ser IPv4 canônico, senão o OkHttp
        // pode interpretar como outro endereço (ex.: 0x7f.1, 2130706433).
        if (value.all { it.isDigit() || it == '.' }) return isValidIpv4(value)
        val labels = value.removeSuffix(".").split('.')
        if (labels.isEmpty() || labels.size > 127) return false
        // TLD todo numérico é forma de IP disfarçada: recusa.
        if (labels.last().all { it.isDigit() }) return false
        return labels.all { label ->
            label.length in 1..63 &&
                !label.startsWith("-") && !label.endsWith("-") &&
                label.all {
                    it in 'a'..'z' || it in 'A'..'Z' || it.isDigit() || it == '-'
                }
        }
    }

    private fun isValidIpv4(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.length in 1..3 &&
                part.all { it.isDigit() } &&
                // Sem zero à esquerda: "010" é octal para alguns parsers.
                (part.length == 1 || part[0] != '0') &&
                (part.toIntOrNull() ?: -1) in 0..255
        }
    }

    private fun isValidIpv6(value: String): Boolean {
        if (value.isEmpty() || value.length > 45 || '%' in value) return false
        if (!value.contains(':')) return false
        val doubleColon = value.indexOf("::")
        if (doubleColon >= 0 &&
            value.indexOf("::", doubleColon + 2) >= 0
        ) {
            return false
        }
        // IPv4 embutido no fim (ex.: ::ffff:192.168.0.1) vale por 2 grupos.
        var groups = 0
        val sides = if (doubleColon >= 0) {
            listOf(
                value.substring(0, doubleColon),
                value.substring(doubleColon + 2),
            )
        } else {
            listOf(value)
        }
        for ((sideIndex, side) in sides.withIndex()) {
            if (side.isEmpty()) {
                if (doubleColon < 0) return false
                continue
            }
            val parts = side.split(':')
            for ((index, part) in parts.withIndex()) {
                val isLastOverall = sideIndex == sides.lastIndex &&
                    index == parts.lastIndex
                if ('.' in part) {
                    if (!isLastOverall || !isValidIpv4(part)) return false
                    groups += 2
                } else {
                    if (part.length !in 1..4 ||
                        !part.all {
                            it.isDigit() || it in 'a'..'f' || it in 'A'..'F'
                        }
                    ) {
                        return false
                    }
                    groups += 1
                }
            }
        }
        return if (doubleColon >= 0) groups < 8 else groups == 8
    }

    private fun decode(value: String): String? = try {
        URLDecoder.decode(value, "UTF-8")
    } catch (error: Exception) {
        null
    }
}

/** Fingerprint SHA-256 do certificado: 64 hex, com ou sem separadores. */
object TlsFingerprint {
    fun normalize(value: String?): String =
        value.orEmpty().lowercase().filter { it.isLetterOrDigit() }

    fun isValid(value: String?): Boolean {
        val normalized = normalize(value)
        return normalized.length == 64 &&
            normalized.all { it in '0'..'9' || it in 'a'..'f' }
    }
}
