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
            params[key] = paramValue
        }
        val host = params["host"]?.trim().orEmpty()
        if (!isValidHost(host)) return null
        val port = params["port"]?.toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        val code = params["code"].orEmpty()
        if (!PairingCode.isValid(code)) return null
        val tls = params["tls"] == "1" || params["tls"]?.equals("true", true) == true
        val fingerprint = params["fp"]?.trim()?.takeIf { it.isNotEmpty() }
        if (tls && fingerprint == null) return null
        return PairingRequest(
            host = host,
            port = port,
            code = PairingCode.normalize(code),
            name = params["name"]?.trim()?.takeIf { it.isNotEmpty() },
            tls = tls,
            tlsFingerprint = fingerprint,
        )
    }

    fun isValidHost(host: String): Boolean {
        val value = host.trim()
        if (value.isEmpty() || value.length > 253) return false
        if (value.any { it.isWhitespace() || it == '/' || it == '?' || it == '#' || it == '@' }) {
            return false
        }
        // IPv6 entre colchetes é aceito e normalizado depois.
        val bare = value.removeSurrounding("[", "]")
        return bare.isNotEmpty() && bare.all {
            it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' || it == ':'
        }
    }

    private fun decode(value: String): String? = try {
        URLDecoder.decode(value, "UTF-8")
    } catch (error: Exception) {
        null
    }
}
