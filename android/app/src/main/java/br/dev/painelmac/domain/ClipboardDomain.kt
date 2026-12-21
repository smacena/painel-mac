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

    /**
     * Aparência de segredo. Falsos positivos são aceitáveis: é melhor perder
     * um item do que expor um segredo. URL e e-mail comuns não são segredo.
     */
    fun looksLikeSecret(raw: String): Boolean {
        val text = raw.trim()
        if (text.isEmpty()) return false
        if (text.startsWith("-----BEGIN") && text.contains("PRIVATE KEY")) return true
        val knownPrefixes = listOf(
            "sk-", "ghp_", "gho_", "github_pat_", "glpat-", "AIza",
        )
        if (knownPrefixes.any { text.startsWith(it) }) return true
        if (Regex("^xox[a-zA-Z]-").containsMatchIn(text)) return true
        if (Regex("^AKIA[0-9A-Z]{16}").containsMatchIn(text)) return true
        // JWT: eyJ... com dois pontos separando três blocos.
        if (text.startsWith("eyJ") && text.count { it == '.' } == 2 &&
            !text.contains(' ') && !text.contains('\n')
        ) {
            return true
        }
        if (isUrl(text) || isEmail(text)) return false
        // Uma linha só, sem espaços, 20+ caracteres, letras e dígitos e ao
        // menos um símbolo ou maiúscula misturada: cara de token/senha gerada.
        if (text.length >= 20 && !text.contains(' ') && !text.contains('\n') &&
            !text.contains('\t')
        ) {
            val hasLetter = text.any { it.isLetter() }
            val hasDigit = text.any { it.isDigit() }
            val hasSymbol = text.any { !it.isLetterOrDigit() }
            val hasUpper = text.any { it.isUpperCase() }
            val hasLower = text.any { it.isLowerCase() }
            if (hasLetter && hasDigit && (hasSymbol || (hasUpper && hasLower))) {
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

    fun restorePhone(items: List<PhoneClipboardItem>, nowMs: Long) {
        phone.clear()
        phone.addAll(
            sanitizeRestored(items)
                .filter { it.timestampMs <= nowMs + FUTURE_SKEW_MS }
                .sortedByDescending { it.timestampMs },
        )
        pruneExpired(nowMs)
        while (phone.size > maxPhoneItems) phone.removeAt(phone.lastIndex)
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
     * Decide a colagem. Item truncado exige buscar o texto completo;
     * se a busca falhar, NUNCA cola a prévia.
     */
    fun decidePaste(
        item: PanelItem,
        passwordField: Boolean,
        fetchedFullText: String? = null,
        fetchAttempted: Boolean = false,
    ): PasteDecision {
        if (passwordField) return PasteDecision.BlockedPassword
        val local = item.fullText
        if (local != null) return PasteDecision.Paste(local)
        if (!item.truncated) return PasteDecision.Paste(item.preview)
        val macId = item.macId ?: return PasteDecision.FailedNoPaste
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
