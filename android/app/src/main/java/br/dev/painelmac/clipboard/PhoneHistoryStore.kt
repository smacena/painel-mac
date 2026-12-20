package br.dev.painelmac.clipboard

import android.content.Context
import br.dev.painelmac.data.model.PainelJson
import br.dev.painelmac.domain.PhoneClipboardItem
import br.dev.painelmac.domain.PhoneHistory
import br.dev.painelmac.domain.TextCipher
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
private data class StoredPhoneItem(
    val id: String,
    val text: String,
    val timestampMs: Long,
    val kind: String,
)

@Serializable
private data class StoredPhoneHistory(
    val phone: List<StoredPhoneItem> = emptyList(),
    val pinned: List<StoredPhoneItem> = emptyList(),
)

/**
 * Histórico do celular e fixados em arquivo privado criptografado com
 * AES-GCM do Keystore. Itens do Mac não fixados ficam só em memória.
 */
class PhoneHistoryStore(
    context: Context,
    private val cipher: TextCipher,
) {
    private val file = File(context.filesDir, FILE_NAME)
    private val mutex = Mutex()
    private val history = PhoneHistory()
    private var loaded = false

    suspend fun phoneItems(): List<PhoneClipboardItem> = mutex.withLock {
        ensureLoaded()
        history.phoneItems(System.currentTimeMillis())
    }

    suspend fun pinnedItems(): List<PhoneClipboardItem> = mutex.withLock {
        ensureLoaded()
        history.pinnedItems()
    }

    suspend fun addPhone(text: String): PhoneClipboardItem? = mutex.withLock {
        ensureLoaded()
        val item = history.addPhone(
            text, System.currentTimeMillis(), UUID.randomUUID().toString(),
        )
        if (item != null) persist()
        item
    }

    suspend fun pin(text: String): Boolean = mutex.withLock {
        ensureLoaded()
        val pinned = history.pin(
            text, System.currentTimeMillis(), UUID.randomUUID().toString(),
        )
        if (pinned) persist()
        pinned
    }

    suspend fun unpinByText(text: String) = mutex.withLock {
        ensureLoaded()
        history.unpinByText(text)
        persist()
    }

    suspend fun isPinned(text: String): Boolean = mutex.withLock {
        ensureLoaded()
        history.isPinned(text)
    }

    suspend fun removePhone(id: String) = mutex.withLock {
        ensureLoaded()
        history.removePhone(id)
        persist()
    }

    suspend fun removePinned(id: String) = mutex.withLock {
        ensureLoaded()
        history.removePinned(id)
        persist()
    }

    suspend fun clearPhone() = mutex.withLock {
        ensureLoaded()
        history.clearPhone()
        persist()
    }

    suspend fun clearPinned() = mutex.withLock {
        ensureLoaded()
        history.clearPinned()
        persist()
    }

    private suspend fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val stored = withContext(Dispatchers.IO) {
            try {
                if (!file.exists()) {
                    null
                } else {
                    val encrypted = file.readText(Charsets.UTF_8)
                    val plain = cipher.decrypt(encrypted)
                    plain?.let {
                        PainelJson.decodeFromString<StoredPhoneHistory>(it)
                    }
                }
            } catch (error: Exception) {
                null
            }
        } ?: return
        val now = System.currentTimeMillis()
        history.restorePhone(stored.phone.map { it.toDomain() }, now)
        history.restorePinned(stored.pinned.map { it.toDomain() })
    }

    private suspend fun persist() {
        val now = System.currentTimeMillis()
        val stored = StoredPhoneHistory(
            phone = history.phoneItems(now).map { it.toStored() },
            pinned = history.pinnedItems().map { it.toStored() },
        )
        val encrypted = cipher.encrypt(PainelJson.encodeToString(stored))
        withContext(Dispatchers.IO) {
            val temp = File(file.parentFile, "$FILE_NAME.tmp")
            temp.writeText(encrypted, Charsets.UTF_8)
            if (!temp.renameTo(file)) {
                file.writeText(encrypted, Charsets.UTF_8)
                temp.delete()
            }
        }
    }

    private fun StoredPhoneItem.toDomain(): PhoneClipboardItem =
        PhoneClipboardItem(id, text, timestampMs, kind)

    private fun PhoneClipboardItem.toStored(): StoredPhoneItem =
        StoredPhoneItem(id, text, timestampMs, kind)

    companion object {
        private const val FILE_NAME = "phone_clipboard.enc"
    }
}
