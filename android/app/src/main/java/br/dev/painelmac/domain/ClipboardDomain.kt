package br.dev.painelmac.domain

import java.io.File

/** Filtros de privacidade da área de transferência (seção 8.7). */
object ClipboardFilter {
    const val MAX_ITEM_BYTES = 100 * 1024

    enum class Decision { STORE, EMPTY, TOO_LARGE, SENSITIVE, SECRET_LIKE }

    fun evaluate(
        text: String?,
        isSensitive: Boolean = false,
        ignoreSecretLike: Boolean = true,
        maxBytes: Int = MAX_ITEM_BYTES,
    ): Decision {
        if (isSensitive) return Decision.SENSITIVE
        val value = text ?: return Decision.EMPTY
        if (value.isBlank()) return Decision.EMPTY
        if (value.toByteArray(Charsets.UTF_8).size > maxBytes) {
            return Decision.TOO_LARGE
        }
        if (ignoreSecretLike && looksLikeSecret(value)) return Decision.SECRET_LIKE
        return Decision.STORE
    }

    fun shouldStore(
        text: String?,
        isSensitive: Boolean = false,
        ignoreSecretLike: Boolean = true,
    ): Boolean = evaluate(text, isSensitive, ignoreSecretLike) == Decision.STORE

    // Padrões espelhados do agente (clipboard.py): mesmos casos de teste
    // dos dois lados. Quantificadores limitados e prefixos fixos: busca
    // linear, sem backtracking catastrófico em item de até 100 KB.
    private val SECRET_PREFIX_RE = Regex(
        "(?<![A-Za-z0-9])(?:sk-[A-Za-z0-9_-]{8,256}" +
            "|sk_(?:live|test)_[A-Za-z0-9]{8,256}" +
            "|ghp_[A-Za-z0-9]{10,256}|gho_[A-Za-z0-9]{10,256}" +
            "|github_pat_[A-Za-z0-9_]{10,256}" +
            "|glpat-[A-Za-z0-9_-]{8,256}|npm_[A-Za-z0-9]{10,256}" +
            "|AIza[A-Za-z0-9_-]{10,256})",
    )
    private val AWS_RE = Regex("AKIA[0-9A-Z]{16}")
    private val SLACK_RE = Regex("(?<![A-Za-z0-9])xox[baprs]-[A-Za-z0-9-]{8,256}")

    // Webhook com segredo no caminho (R7-5): o identificador depois do
    // prefixo é a credencial. Sem identificador (só a URL base, ex.:
    // documentação) não bloqueia. Vale também no meio de frase/URL.
    private val WEBHOOK_RE = Regex(
        "(?:hooks\\.slack\\.com/services/" +
            "|discord(?:app)?\\.com/api/(?:v[0-9]+/)?webhooks/)[A-Za-z0-9_-]{4,256}" +
            "(?:/[A-Za-z0-9._-]{4,256}){0,3}",
        RegexOption.IGNORE_CASE,
    )

    // URL com credencial longa na query (token/secret/key/auth/...);
    // senha na query conta mesmo curta. Valor curto (?token=abc12) não é
    // credencial plausível e continua passando, como antes.
    private val URL_SECRET_QUERY_RE = Regex(
        "[#?&](?:(?:token|secret|key|auth|api[_-]?key|apikey" +
            "|access[_-]?token|auth[_-]?token)" +
            "=[A-Za-z0-9._~%+\\-]{16,512}|(?:password|passwd|pwd)=[^&\\s]{4,512})",
        RegexOption.IGNORE_CASE,
    )
    private val PRIVATE_KEY_RE =
        Regex("-----BEGIN [A-Z ]{0,32}PRIVATE KEY-----")

    // "Bearer <token>" com dígito/símbolo (prosa "bearer bonds" não).
    private val BEARER_RE = Regex(
        "\\bbearer\\s+(?=[A-Za-z0-9._~+/=-]{0,256}\\d)[A-Za-z0-9._~+/=-]{8,512}",
        RegexOption.IGNORE_CASE,
    )

    // Atribuições password=.../token=... fora de query string (na query
    // vale a regra acima, com mínimo maior para token).
    private val ASSIGNMENT_RE = Regex(
        "(?<![?&\\w])(?:password|passwd|pwd)\\s*[:=]\\s*\\S{4,512}" +
            "|(?<![?&\\w])(?:secret|api[_-]?key|access[_-]?token" +
            "|auth[_-]?token|token)\\s*[:=]\\s*[A-Za-z0-9._~+/=-]{8,512}",
        RegexOption.IGNORE_CASE,
    )

    // URL com userinfo: https://usuario:senha@host (porta :8080 não casa).
    private val USERINFO_URL_RE = Regex("://[^/\\s:@]{1,128}:[^/\\s:@]{1,256}@")

    // Token em caminho: /reset/<segmento longo com dígito> etc. É o que
    // faz caminho de arquivo com token embutido continuar bloqueado.
    private val PATH_TOKEN_RE = Regex(
        "/(?:token|reset|auth|verify|confirm|magic|invite)/" +
            "(?=[A-Za-z0-9._~-]{0,128}\\d)[A-Za-z0-9._~-]{16,512}",
        RegexOption.IGNORE_CASE,
    )

    // CPF formatado (123.456.789-09) ou 11 dígitos seguidos; a validade é
    // dos dígitos verificadores, checada à mão. Fronteiras alfanuméricas
    // evitam casar pedaço de número/identificador maior.
    private val CPF_RE = Regex(
        "(?<![0-9A-Za-z])(?:\\d{3}\\.\\d{3}\\.\\d{3}-\\d{2}|\\d{11})" +
            "(?![0-9A-Za-z])",
    )

    // Cartão: 13-19 dígitos, espaços/hífens simples opcionais entre
    // dígitos. A regex é gulosa (pega o máximo), então um número inválido
    // de 16 dígitos não casa um subtrecho de 13-15 que passe no Luhn por
    // acaso; o Luhn em si é checado à mão.
    private val CARD_RE = Regex("(?<![0-9A-Za-z])(?:\\d[ -]?){12,18}\\d(?![0-9A-Za-z])")

    // Hex longo (32+): 64 exatos (SHA-256/token hex) bloqueiam sempre;
    // os demais tamanhos (ex.: SHA-1 de git, 40) só com palavra de
    // segredo junto — hash de commit copiado solto entra no histórico.
    // (No agente, hex vindo de terminal também bloqueia; o app não sabe
    // a origem da cópia, então só vale o contexto.)
    private val HEX_RE = Regex("(?<![0-9A-Fa-f])[0-9A-Fa-f]{32,}(?![0-9A-Fa-f])")
    private val HEX_CONTEXT_RE = Regex(
        "(?<![A-Za-z])(?:token|secret|key|auth|api[_-]?key)(?![A-Za-z])",
        RegexOption.IGNORE_CASE,
    )
    private val PURE_HEX_RE = Regex("^[0-9A-Fa-f]{32,}$")
    private val BENIGN_URL_RE =
        Regex("^(?:(?:https?|ftp|file)://\\S+|www\\.\\S+\\.\\S+)$")

    // Extensões de arquivo comuns: "Relatorio2026_final-v2.pdf" é nome de
    // arquivo, não token. Fora da lista de propósito: key/pem/p12/env.
    private val KNOWN_FILE_EXTENSIONS = setOf(
        "pdf", "md", "markdown", "txt", "rtf", "log", "csv", "tsv", "json",
        "xml", "html", "htm", "yaml", "yml", "toml", "ini", "png", "jpg",
        "jpeg", "gif", "webp", "svg", "heic", "tiff", "bmp", "ico", "zip",
        "tar", "gz", "bz2", "xz", "7z", "rar", "doc", "docx", "xls", "xlsx",
        "ppt", "pptx", "odt", "ods", "odp", "epub", "mobi", "mp4", "mov",
        "mkv", "avi", "webm", "mp3", "wav", "flac", "ogg", "m4a", "dmg",
        "pkg", "apk", "ipa", "exe", "msi", "app", "py", "js", "ts", "java",
        "kt", "swift", "c", "h", "cpp", "rs", "go", "rb", "php", "sh",
    )

    /**
     * Aparência de segredo. Falsos positivos são aceitáveis: é melhor perder
     * um item do que expor um segredo. URL e e-mail comuns não são segredo.
     * Mesmos casos do agente (agent/tests/test_clipboard_filter.py).
     */
    fun looksLikeSecret(raw: String): Boolean {
        val text = raw.trim()
        if (text.isEmpty()) return false
        if (SECRET_PREFIX_RE.containsMatchIn(text)) return true
        if (URL_SECRET_QUERY_RE.containsMatchIn(text)) return true
        if (AWS_RE.containsMatchIn(text) || SLACK_RE.containsMatchIn(text)) {
            return true
        }
        if (WEBHOOK_RE.containsMatchIn(text)) return true
        if (PRIVATE_KEY_RE.containsMatchIn(text)) return true
        // JWT: eyJ... com dois pontos separando três blocos.
        if (text.startsWith("eyJ") && text.count { it == '.' } == 2 &&
            !text.contains(' ') && !text.contains('\n')
        ) {
            return true
        }
        if (BEARER_RE.containsMatchIn(text)) return true
        if (ASSIGNMENT_RE.containsMatchIn(text) ||
            USERINFO_URL_RE.containsMatchIn(text)
        ) {
            return true
        }
        if (PATH_TOKEN_RE.containsMatchIn(text)) return true
        // CPF válido e cartão que passa no Luhn, mesmo no meio de frase.
        if (containsCpf(text) || containsCard(text)) return true
        if (containsSecretHex(text)) return true
        // Uma linha só, sem espaços, 20+ caracteres, letras e dígitos e ao
        // menos um símbolo ou maiúscula misturada: cara de token/senha
        // gerada. Caminho (absoluto com 2+ barras ou extensão
        // conhecida, sem +/=), nome de arquivo com extensão
        // conhecida, URL sem credencial, e-mail e hex puro sem
        // contexto (hash de commit) NÃO são segredo para esta
        // heurística — os padrões conhecidos acima já rodaram e
        // continuam bloqueando.
        if (text.length < 20 || text.any { it.isWhitespace() }) return false
        if (isPathOrFilename(text) || isBenignUrl(text) || isEmail(text) ||
            PURE_HEX_RE.matches(text)
        ) {
            return false
        }
        val hasLetter = text.any { it.isLetter() }
        val hasDigit = text.any { it.isDigit() }
        val hasSymbol = text.any { !it.isLetterOrDigit() }
        val hasUpper = text.any { it.isUpperCase() }
        val hasLower = text.any { it.isLowerCase() }
        return hasLetter && hasDigit && (hasSymbol || (hasUpper && hasLower))
    }

    /**
     * Caminho ou nome de arquivo com extensão conhecida (R7-4).
     *
     * Uma barra só não basta: "/K7MDENG+bPxR..." é token com cara de
     * caminho, não caminho. Caminho absoluto só com duas ou mais
     * barras OU extensão conhecida, e nunca com `+` nem `=` (base64)
     * em qualquer forma — inclusive `~/...` e nome de arquivo solto.
     * `//` inicial continua fora, como antes. Mesma regra do agente
     * (_is_path_or_filename em clipboard.py).
     */
    private fun isPathOrFilename(token: String): Boolean {
        if ('+' in token || '=' in token) return false
        if (token.startsWith("~/")) return true
        if (token.startsWith("/") && !token.startsWith("//") &&
            token.count { it == '/' } >= 2
        ) {
            return true
        }
        // Uma barra só: cai para a checagem de extensão conhecida.
        val basename = token.substringAfterLast('/')
        val stem = basename.substringBeforeLast('.', "")
        val extension = basename.substringAfterLast('.', "")
        return stem.isNotEmpty() && extension.isNotEmpty() &&
            extension.lowercase() in KNOWN_FILE_EXTENSIONS &&
            stem.any { it.isLetterOrDigit() }
    }

    /**
     * URL sem credencial: sem userinfo, sem parâmetro sensível longo
     * e sem webhook com identificador. (Os três casos já são
     * bloqueados antes da heurística; a checagem aqui deixa a exceção
     * explícita e segura se a ordem mudar.)
     */
    private fun isBenignUrl(token: String): Boolean =
        BENIGN_URL_RE.matches(token) &&
            !USERINFO_URL_RE.containsMatchIn(token) &&
            !URL_SECRET_QUERY_RE.containsMatchIn(token) &&
            !WEBHOOK_RE.containsMatchIn(token)

    /** Dígitos verificadores do CPF; repetidos (111.111.111-11) não valem. */
    private fun validCpf(digits: String): Boolean {
        if (digits.length != 11 || digits.toSet().size == 1) return false
        for (pos in listOf(9, 10)) {
            var total = 0
            for (i in 0 until pos) {
                total += (digits[i] - '0') * (pos + 1 - i)
            }
            var check = (total * 10) % 11
            if (check == 10) check = 0
            if (check != digits[pos] - '0') return false
        }
        return true
    }

    private fun containsCpf(text: String): Boolean =
        CPF_RE.findAll(text).any { match ->
            validCpf(match.value.filter { it.isDigit() })
        }

    private fun luhnOk(digits: String): Boolean {
        var total = 0
        for ((index, ch) in digits.reversed().withIndex()) {
            var value = ch - '0'
            if (index % 2 == 1) {
                value *= 2
                if (value > 9) value -= 9
            }
            total += value
        }
        return total % 10 == 0
    }

    private fun containsCard(text: String): Boolean {
        for (match in CARD_RE.findAll(text)) {
            val start = match.range.first
            val end = match.range.last + 1
            // Pedaço de sequência numérica maior (ex.: 20+ dígitos com
            // separadores): não é um cartão isolado, não casa subtrecho.
            if (start >= 2 && text[start - 1] in " -" &&
                text[start - 2].isDigit()
            ) {
                continue
            }
            if (end + 1 < text.length && text[end] in " -" &&
                text[end + 1].isDigit()
            ) {
                continue
            }
            val digits = match.value.filter { it.isDigit() }
            if (digits.length in 13..19 && digits.toSet().size > 1 &&
                luhnOk(digits)
            ) {
                return true
            }
        }
        return false
    }

    private fun containsSecretHex(text: String): Boolean {
        for (match in HEX_RE.findAll(text)) {
            val run = match.value
            if (run.length == 64) return true // SHA-256/token hex
            if (run.none { it in "abcdefABCDEF" }) continue
            val start = match.range.first
            val end = match.range.last + 1
            val before = text.substring(maxOf(0, start - 64), start)
            val after = text.substring(end, minOf(text.length, end + 64))
            if (HEX_CONTEXT_RE.containsMatchIn(before) ||
                HEX_CONTEXT_RE.containsMatchIn(after)
            ) {
                return true
            }
        }
        return false
    }

    fun isUrl(text: String): Boolean =
        Regex("^https?://\\S+$").matches(text.trim())

    fun isEmail(text: String): Boolean {
        val value = text.trim()
        return !value.contains(' ') &&
            Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$").matches(value)
    }

    fun kindOf(text: String): String = when {
        isUrl(text) -> "url"
        isEmail(text) -> "email"
        else -> "text"
    }
}

/** Detecção de campo de senha pelo inputType (valores de android.text.InputType). */
object PasswordFieldDetector {
    private const val TYPE_MASK_CLASS = 0x0000000f
    private const val TYPE_MASK_VARIATION = 0x00000ff0
    private const val TYPE_CLASS_TEXT = 0x00000001
    private const val TYPE_CLASS_NUMBER = 0x00000002
    private const val TYPE_TEXT_VARIATION_PASSWORD = 0x00000080
    private const val TYPE_TEXT_VARIATION_VISIBLE_PASSWORD = 0x00000090
    private const val TYPE_TEXT_VARIATION_WEB_PASSWORD = 0x000000e0
    private const val TYPE_NUMBER_VARIATION_PASSWORD = 0x00000010

    fun isPassword(inputType: Int): Boolean {
        val inputClass = inputType and TYPE_MASK_CLASS
        val variation = inputType and TYPE_MASK_VARIATION
        return when (inputClass) {
            TYPE_CLASS_TEXT -> variation == TYPE_TEXT_VARIATION_PASSWORD ||
                variation == TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == TYPE_TEXT_VARIATION_WEB_PASSWORD
            TYPE_CLASS_NUMBER -> variation == TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }
}

data class PhoneClipboardItem(
    val id: String,
    val text: String,
    val timestampMs: Long,
    val kind: String = ClipboardFilter.kindOf(text),
)

/**
 * Lógica pura do histórico do celular e dos fixados.
 * Celular: até 100 itens, expira em 24 h. Fixados: até 20, persistem.
 */
class PhoneHistory(
    private val maxPhoneItems: Int = MAX_PHONE_ITEMS,
    private val maxPinnedItems: Int = MAX_PINNED_ITEMS,
    private val expireMs: Long = EXPIRE_MS,
) {
    private val phone = mutableListOf<PhoneClipboardItem>()
    private val pinned = mutableListOf<PhoneClipboardItem>()

    fun phoneItems(nowMs: Long): List<PhoneClipboardItem> {
        pruneExpired(nowMs)
        return phone.toList()
    }

    fun pinnedItems(): List<PhoneClipboardItem> = pinned.toList()

    /** Duplicata sobe para o topo com novo id e novo instante. */
    fun addPhone(text: String, nowMs: Long, newId: String): PhoneClipboardItem? {
        if (!ClipboardFilter.shouldStore(text)) return null
        phone.removeAll { it.text == text }
        val item = PhoneClipboardItem(newId, text, nowMs)
        phone.add(0, item)
        pruneExpired(nowMs)
        while (phone.size > maxPhoneItems) phone.removeAt(phone.lastIndex)
        return item
    }

    /**
     * Restaura do arquivo e devolve quantos itens expirados foram
     * descartados: quem persiste regrava o arquivo sem eles, para o
     * expirado não continuar no disco até a próxima mutação.
     */
    fun restorePhone(items: List<PhoneClipboardItem>, nowMs: Long): Int {
        phone.clear()
        phone.addAll(
            sanitizeRestored(items)
                .filter { it.timestampMs <= nowMs + FUTURE_SKEW_MS }
                .sortedByDescending { it.timestampMs },
        )
        val expired = phone.count { nowMs - it.timestampMs > expireMs }
        pruneExpired(nowMs)
        while (phone.size > maxPhoneItems) phone.removeAt(phone.lastIndex)
        return expired
    }

    fun restorePinned(items: List<PhoneClipboardItem>) {
        pinned.clear()
        pinned.addAll(
            sanitizeRestored(items).sortedByDescending { it.timestampMs },
        )
        while (pinned.size > maxPinnedItems) pinned.removeAt(pinned.lastIndex)
    }

    /** Arquivo adulterado/corrompido não injeta item gigante nem duplicado. */
    private fun sanitizeRestored(
        items: List<PhoneClipboardItem>,
    ): List<PhoneClipboardItem> {
        val seenIds = mutableSetOf<String>()
        val seenTexts = mutableSetOf<String>()
        return items.filter { item ->
            item.id.isNotBlank() && item.text.isNotBlank() &&
                item.text.length <= ClipboardFilter.MAX_ITEM_BYTES &&
                item.timestampMs > 0 &&
                seenIds.add(item.id) && seenTexts.add(item.text)
        }.map { item ->
            item.copy(
                kind = if (item.kind in KNOWN_KINDS) {
                    item.kind
                } else {
                    ClipboardFilter.kindOf(item.text)
                },
            )
        }
    }

    /** Devolve false se já houver 20 fixados (e o texto não estiver fixado). */
    fun pin(text: String, nowMs: Long, newId: String): Boolean {
        if (text.isBlank() ||
            text.toByteArray(Charsets.UTF_8).size > ClipboardFilter.MAX_ITEM_BYTES
        ) {
            return false
        }
        val existing = pinned.firstOrNull { it.text == text }
        if (existing != null) {
            pinned.remove(existing)
            pinned.add(0, existing.copy(timestampMs = nowMs))
            return true
        }
        if (pinned.size >= maxPinnedItems) return false
        pinned.add(0, PhoneClipboardItem(newId, text, nowMs))
        return true
    }

    fun isPinned(text: String): Boolean = pinned.any { it.text == text }

    fun unpinByText(text: String) {
        pinned.removeAll { it.text == text }
    }

    fun removePhone(id: String) {
        phone.removeAll { it.id == id }
    }

    fun removePinned(id: String) {
        pinned.removeAll { it.id == id }
    }

    fun clearPhone() = phone.clear()

    fun clearPinned() = pinned.clear()

    fun clearAll() {
        phone.clear()
        pinned.clear()
    }

    /** Cópia exata para rollback se a persistência falhar. */
    fun snapshotLists(): Pair<List<PhoneClipboardItem>, List<PhoneClipboardItem>> =
        phone.toList() to pinned.toList()

    fun restoreLists(
        snapshot: Pair<List<PhoneClipboardItem>, List<PhoneClipboardItem>>,
    ) {
        phone.clear()
        phone.addAll(snapshot.first)
        pinned.clear()
        pinned.addAll(snapshot.second)
    }

    private fun pruneExpired(nowMs: Long) {
        phone.removeAll { nowMs - it.timestampMs > expireMs }
    }

    companion object {
        private val KNOWN_KINDS = setOf("text", "url", "email")
        private const val FUTURE_SKEW_MS = 5L * 60 * 1000
        const val MAX_PHONE_ITEMS = 100
        const val MAX_PINNED_ITEMS = 20
        const val EXPIRE_MS = 24L * 60 * 60 * 1000
    }
}

/** Cifra de texto injetável: Keystore no app, falsa nos testes. */
interface TextCipher {
    fun encrypt(plainText: String): String
    fun decrypt(cipherText: String): String?
}

enum class ClipboardTab { MAC, PHONE, PINNED }

enum class MacClipboardState {
    LOADING, READY, EMPTY, OFFLINE, DISABLED, UNAUTHORIZED, NO_MAC,
    CERTIFICATE_CHANGED,
}

/**
 * Mapeamento dos códigos de fechamento do WebSocket de clipboard
 * (entregues via onClosing): 4401 token revogado e 4409 histórico
 * desativado no Mac são terminais, sem reconexão; 4429/1013 (limite)
 * reconectam com a espera longa de ReconnectPolicy.closeDelayMs.
 */
object ClipboardClosePolicy {
    fun stateFor(code: Int): MacClipboardState? = when (code) {
        ConnectionStateMachine.CLOSE_UNAUTHORIZED ->
            MacClipboardState.UNAUTHORIZED
        ConnectionStateMachine.CLOSE_CLIPBOARD_DISABLED ->
            MacClipboardState.DISABLED
        else -> null
    }

    fun shouldReconnect(code: Int): Boolean = stateFor(code) == null
}

/** Item unificado do painel do teclado (Mac, celular ou fixado). */
data class PanelItem(
    val key: String,
    val macId: Long?,
    val localId: String?,
    val kind: String,
    val preview: String,
    val fullText: String?,
    val truncated: Boolean,
    val sourceApp: String?,
    val timestampMs: Long,
    val imageWidth: Int? = null,
    val imageHeight: Int? = null,
    /** Mac dono do item (itens locais: null). Ações usam o dono, não a aba. */
    val ownerMacId: String? = null,
) {
    val isImage: Boolean get() = kind == "image"
}

/**
 * Comparação de `agent_version` (campo de `/info`) para o R7-3.
 * Versão ausente ou ilegível é "antiga" (fail-closed): sem certeza da
 * versão, a prévia nunca vira texto completo em cache.
 */
object AgentVersion {
    /** Primeira versão em que `truncated=false` garante prévia íntegra. */
    const val PREVIEW_IS_FULL_SINCE = "1.2.0"

    private val VERSION_RE =
        Regex("^v?(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?(?:[-+].*)?$")

    fun isAtLeast(version: String?, minimum: String): Boolean {
        val parsed = parse(version) ?: return false
        val floor = parse(minimum) ?: return false
        for (index in parsed.indices) {
            if (parsed[index] != floor[index]) {
                return parsed[index] > floor[index]
            }
        }
        return true
    }

    private fun parse(version: String?): List<Int>? {
        val match = VERSION_RE.matchEntire(version?.trim().orEmpty())
            ?: return null
        return match.groupValues.drop(1).map { part ->
            if (part.isEmpty()) 0 else part.toIntOrNull() ?: return null
        }
    }
}

/**
 * Cache em memória (sessão) do texto completo de itens do Mac (R7-3).
 *
 * Duas fontes, com certezas diferentes:
 * - buscado: texto completo vindo de `GET /clipboard/{id}` nesta
 *   sessão — íntegro em qualquer versão do agente;
 * - prévia certa: na listagem, `truncated=false` com agente
 *   >= [AgentVersion.PREVIEW_IS_FULL_SINCE] — só então a prévia é
 *   certamente o texto inteiro. Agente antigo/desconhecido ou item
 *   truncado: nada entra por esta fonte e a busca continua obrigatória.
 *
 * Chaveado por Mac dono + id (nunca vaza entre Macs), com teto de
 * itens e de caracteres; item que sai da listagem sai do cache
 * ([retain]). Nada aqui é persistido.
 */
class MacFullTextCache(
    private val maxItems: Int = MAX_ITEMS,
    private val maxChars: Int = MAX_CHARS,
) {
    private data class Entry(val text: String, val fromPreview: Boolean)

    // LinkedHashMap em ordem de acesso: o mais velho sai primeiro.
    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)
    private var totalChars = 0

    fun get(ownerMacId: String?, macId: Long?): String? {
        if (ownerMacId == null || macId == null) return null
        return entries[key(ownerMacId, macId)]?.text
    }

    /** Texto completo já buscado na sessão: sempre pode ficar. */
    fun putFetched(ownerMacId: String?, macId: Long?, text: String) {
        if (ownerMacId == null || macId == null) return
        put(key(ownerMacId, macId), Entry(text, fromPreview = false))
    }

    /**
     * Sincroniza a fonte "prévia" de um item listado. Devolve true se
     * a prévia entrou (ou já havia texto buscado). Se a prévia deixou
     * de ser certa (truncou, agente antigo/desconhecido), a entrada
     * derivada da prévia sai; a buscada fica.
     */
    fun syncPreview(
        ownerMacId: String?,
        macId: Long?,
        preview: String,
        truncated: Boolean,
        agentVersion: String?,
    ): Boolean {
        if (ownerMacId == null || macId == null) return false
        val entryKey = key(ownerMacId, macId)
        val existing = entries[entryKey]
        if (existing != null && !existing.fromPreview) return true
        val certain = !truncated && preview.isNotEmpty() &&
            AgentVersion.isAtLeast(
                agentVersion,
                AgentVersion.PREVIEW_IS_FULL_SINCE,
            )
        if (!certain) {
            if (existing != null) remove(entryKey)
            return false
        }
        put(entryKey, Entry(preview, fromPreview = true))
        return entries.containsKey(entryKey)
    }

    fun remove(ownerMacId: String?, macId: Long?) {
        if (ownerMacId == null || macId == null) return
        remove(key(ownerMacId, macId))
    }

    /** Só sobrevivem itens ainda listados deste Mac. */
    fun retain(ownerMacId: String?, liveMacIds: Set<Long>) {
        if (ownerMacId == null) return
        val prefix = keyPrefix(ownerMacId)
        val liveKeys = liveMacIds.map { key(ownerMacId, it) }.toSet()
        val stale = entries.keys.filter {
            it.startsWith(prefix) && it !in liveKeys
        }
        stale.forEach { remove(it) }
    }

    fun clear() {
        entries.clear()
        totalChars = 0
    }

    private fun put(entryKey: String, entry: Entry) {
        remove(entryKey)
        if (entry.text.length > maxChars) return
        entries[entryKey] = entry
        totalChars += entry.text.length
        while (entries.isNotEmpty() &&
            (entries.size > maxItems || totalChars > maxChars)
        ) {
            remove(entries.keys.first())
        }
    }

    private fun remove(entryKey: String) {
        entries.remove(entryKey)?.let { totalChars -= it.text.length }
    }

    // Comprimento do dono na chave: prefixo de um Mac nunca casa com
    // a chave de outro, mesmo se um id contiver ":".
    private fun keyPrefix(ownerMacId: String): String =
        "${ownerMacId.length}:$ownerMacId:"

    private fun key(ownerMacId: String, macId: Long): String =
        keyPrefix(ownerMacId) + macId

    companion object {
        const val MAX_ITEMS = 200
        const val MAX_CHARS = 4 * 1024 * 1024
    }
}

object ClipboardPanelLogic {
    /** Busca sem diferenciar maiúsculas; imagens ficam fora da busca. */
    fun filter(items: List<PanelItem>, query: String): List<PanelItem> {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return items
        return items.filter { item ->
            !item.isImage && (
                item.preview.lowercase().contains(needle) ||
                    (item.fullText?.lowercase()?.contains(needle) == true) ||
                    (item.sourceApp?.lowercase()?.contains(needle) == true)
                )
        }
    }

    sealed interface PasteDecision {
        data class Paste(val text: String) : PasteDecision
        data class FetchFull(val macId: Long) : PasteDecision
        data object BlockedPassword : PasteDecision
        data object FailedNoPaste : PasteDecision
    }

    /**
     * Decide a colagem. A prévia nunca é conteúdo: ela troca quebras
     * de linha por espaço (e corta em 200 caracteres), então colar a
     * prévia corrompe texto curto de várias linhas mesmo sem
     * `truncated`.
     *
     * Item local (fullText, sem macId) cola direto. Item do Mac cola
     * direto só com texto completo em cache na sessão
     * ([cachedFullText], ver [MacFullTextCache]: prévia certa de
     * agente >= 1.2.0 ou texto já buscado) — é o que permite colar
     * com o Mac em repouso. Sem cache, busca o texto completo; se a
     * busca falhar, não cola. `fullText` de item do Mac é ignorado de
     * propósito: quem decide é o cache, não um item capturado velho.
     */
    fun decidePaste(
        item: PanelItem,
        passwordField: Boolean,
        fetchedFullText: String? = null,
        fetchAttempted: Boolean = false,
        cachedFullText: String? = null,
    ): PasteDecision {
        if (passwordField) return PasteDecision.BlockedPassword
        val macId = item.macId
        if (macId == null) {
            val local = item.fullText ?: return PasteDecision.FailedNoPaste
            return PasteDecision.Paste(local)
        }
        if (cachedFullText != null) {
            return PasteDecision.Paste(cachedFullText)
        }
        if (!fetchAttempted) return PasteDecision.FetchFull(macId)
        val fetched = fetchedFullText ?: return PasteDecision.FailedNoPaste
        return PasteDecision.Paste(fetched)
    }

    /**
     * Blocos de até 8000 caracteres para o commitText, nunca partindo um
     * par de surrogates (emoji) entre dois blocos.
     */
    fun chunkText(text: String, chunkSize: Int = 8000): List<String> {
        if (text.isEmpty()) return emptyList()
        val size = chunkSize.coerceAtLeast(1)
        if (text.length <= size) return listOf(text)
        val chunks = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            var end = minOf(start + size, text.length)
            if (end < text.length && end > start + 1 &&
                text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()
            ) {
                end -= 1
            }
            chunks += text.substring(start, end)
            start = end
        }
        return chunks
    }
}

object ImageInsert {
    enum class Decision { COMMIT_CONTENT, ACTIONS }

    /** Cola direto só se o campo declara aceitar image/png ou qualquer imagem. */
    fun decide(contentMimeTypes: Array<String>?): Decision {
        val types = contentMimeTypes?.map { it.lowercase() }.orEmpty()
        return if ("image/png" in types || "image/*" in types) {
            Decision.COMMIT_CONTENT
        } else {
            Decision.ACTIONS
        }
    }
}

object TempFileCleaner {
    const val MAX_AGE_MS = 10L * 60 * 1000

    /** Apaga arquivos temporários mais velhos que o limite. Devolve quantos saíram. */
    fun cleanOld(directory: File, nowMs: Long, maxAgeMs: Long = MAX_AGE_MS): Int {
        val files = directory.listFiles() ?: return 0
        var removed = 0
        for (file in files) {
            if (file.isFile && nowMs - file.lastModified() > maxAgeMs) {
                if (file.delete()) removed++
            }
        }
        return removed
    }

    fun cleanAll(directory: File): Int {
        val files = directory.listFiles() ?: return 0
        var removed = 0
        for (file in files) {
            if (file.isFile && file.delete()) removed++
        }
        return removed
    }
}

/**
 * Merge do snapshot HTTP com eventos do socket recebidos durante a carga:
 * item que chegou por evento não some porque o snapshot é mais velho, e
 * remoção/limpeza durante a carga não ressuscita item.
 */
object ClipboardSnapshotMerge {
    fun <T> merge(
        server: List<T>,
        current: List<T>,
        idOf: (T) -> Long,
        addedIds: Set<Long>,
        removedIds: Set<Long>,
        cleared: Boolean,
    ): List<T> {
        if (cleared) {
            // Só sobrevivem itens presentes agora e vindos de evento
            // (chegaram depois da limpeza ou o snapshot os traria de volta).
            return current.filter { idOf(it) in addedIds }
        }
        val serverIds = server.map(idOf).toSet()
        val fromEvents = current.filter {
            idOf(it) in addedIds && idOf(it) !in serverIds &&
                idOf(it) !in removedIds
        }
        return fromEvents + server.filter { idOf(it) !in removedIds }
    }
}
