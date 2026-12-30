package br.dev.painelmac.clipboard

import android.content.Context
import br.dev.painelmac.data.model.PainelJson
import br.dev.painelmac.domain.PhoneClipboardItem
import br.dev.painelmac.domain.PhoneHistory
import br.dev.painelmac.domain.TextCipher
import br.dev.painelmac.diagnostics.DiagLog
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
 *
 * Arquivo ilegível é estado explícito ([unreadable]): mutações são
 * bloqueadas (sem fingir sucesso e sem sobrescrever o arquivo), e só a
 * limpeza confirmada pelo usuário apaga o arquivo ilegível. Nada
 * "ressuscita" depois: o estado em memória é zerado junto.
 *
 * Concorrência: o mutex de estado nunca segura IO. Cada mutação tira um
 * snapshot sob o mutex e persiste fora dele, serializado por um mutex de
 * persistência com geração (snapshot velho nunca sobrescreve um novo).
 * Falha de escrita devolve false ao chamador em vez de propagar exceção.
 */
class PhoneHistoryStore(
    context: Context,
    private val cipher: TextCipher,
) {
    private val file = File(context.filesDir, FILE_NAME)
    private val stateMutex = Mutex()
    private val loadMutex = Mutex()
    private val persistMutex = Mutex()
    private val history = PhoneHistory()

    // Protegidos por stateMutex.
    private var loaded = false
    private var loadAttempted = false
    private var snapshotGeneration = 0L

    // Protegido por persistMutex.
    private var lastPersistedGeneration = 0L

    private val _unreadable = MutableStateFlow(false)
    val unreadable: StateFlow<Boolean> = _unreadable.asStateFlow()

    /** Última gravação falhou (estado revertido ou aguardando retry). */
    private val _persistError = MutableStateFlow(false)
    val persistError: StateFlow<Boolean> = _persistError.asStateFlow()

    suspend fun phoneItems(): List<PhoneClipboardItem> {
        if (!ensureLoaded()) return emptyList()
        return stateMutex.withLock {
            history.phoneItems(System.currentTimeMillis())
        }
    }

    suspend fun pinnedItems(): List<PhoneClipboardItem> {
        if (!ensureLoaded()) return emptyList()
        return stateMutex.withLock { history.pinnedItems() }
    }

    /** true se o arquivo está legível (ou ausente = histórico vazio). */
    suspend fun isReadable(): Boolean = ensureLoaded()

    /** Nova tentativa de leitura (ex.: painel reaberto após falha). */
    suspend fun retryLoad(): Boolean {
        stateMutex.withLock {
            if (!loaded) loadAttempted = false
        }
        return ensureLoaded()
    }

    suspend fun addPhone(text: String): PhoneClipboardItem? {
        if (!ensureLoaded()) return null
        val (item, snapshot, before) = stateMutex.withLock {
            val before = history.snapshotLists()
            val item = history.addPhone(
                text, System.currentTimeMillis(), UUID.randomUUID().toString(),
            ) ?: return null
            Triple(item, nextSnapshotLocked(), before)
        }
        // Falha de gravação não finge sucesso: reverte e devolve null.
        return if (persistOrRollback(snapshot, before)) item else null
    }

    suspend fun pin(text: String): Boolean {
        if (!ensureLoaded()) return false
        val (snapshot, before) = stateMutex.withLock {
            val before = history.snapshotLists()
            if (!history.pin(
                    text, System.currentTimeMillis(),
                    UUID.randomUUID().toString(),
                )
            ) {
                return false
            }
            nextSnapshotLocked() to before
        }
        return persistOrRollback(snapshot, before)
    }

    suspend fun unpinByText(text: String): Boolean {
        if (!ensureLoaded()) return false
        val (snapshot, before) = stateMutex.withLock {
            val before = history.snapshotLists()
            history.unpinByText(text)
            nextSnapshotLocked() to before
        }
        return persistOrRollback(snapshot, before)
    }

    suspend fun isPinned(text: String): Boolean {
        if (!ensureLoaded()) return false
        return stateMutex.withLock { history.isPinned(text) }
    }

    suspend fun removePhone(id: String): Boolean =
        mutate { it.removePhone(id) }

    suspend fun removePinned(id: String): Boolean =
        mutate { it.removePinned(id) }

    suspend fun clearPhone(): Boolean = mutate { it.clearPhone() }

    suspend fun clearPinned(): Boolean = mutate { it.clearPinned() }

    /** Mutação + persistência com rollback em falha (ver abaixo). */
    private suspend fun mutate(
        block: (PhoneHistory) -> Unit,
    ): Boolean {
        if (!ensureLoaded()) return false
        val (snapshot, before) = stateMutex.withLock {
            val before = history.snapshotLists()
            block(history)
            nextSnapshotLocked() to before
        }
        return persistOrRollback(snapshot, before)
    }

    /**
     * Persiste; em falha, reverte a mutação se nenhuma mais nova entrou
     * (geração ainda é a desta mutação). Se já há mutação mais nova, o
     * estado atual é regravado uma vez — a geração monotônica garante
     * que snapshot velho nunca sobrescreve um novo já gravado.
     */
    private suspend fun persistOrRollback(
        snapshot: Snapshot,
        before: Pair<List<PhoneClipboardItem>, List<PhoneClipboardItem>>,
    ): Boolean {
        if (persist(snapshot)) {
            _persistError.value = false
            return true
        }
        _persistError.value = true
        var retry: Snapshot? = null
        stateMutex.withLock {
            if (snapshotGeneration == snapshot.generation) {
                history.restoreLists(before)
                // Geração só anda para frente, mesmo no rollback.
                snapshotGeneration++
            } else {
                retry = nextSnapshotLocked()
            }
        }
        val retrySnapshot = retry ?: return false
        val retried = persist(retrySnapshot)
        if (retried) _persistError.value = false
        return retried
    }

    /**
     * Limpeza confirmada do arquivo ilegível: zera memória e grava um
     * histórico vazio por cima (rename atômico). Sem confirmação da UI,
     * nunca é chamado.
     */
    suspend fun clearUnreadableHistory(): Boolean {
        val snapshot = stateMutex.withLock {
            history.clearAll()
            loaded = true
            loadAttempted = true
            _unreadable.value = false
            nextSnapshotLocked()
        }
        if (persist(snapshot)) {
            _persistError.value = false
            return true
        }
        // Arquivo ilegível continua lá: volta ao estado ilegível em vez
        // de fingir que limpou (só se nada mais novo entrou).
        _persistError.value = true
        stateMutex.withLock {
            if (snapshotGeneration == snapshot.generation) {
                loaded = false
                loadAttempted = true
                _unreadable.value = true
                snapshotGeneration++
            }
        }
        return false
    }

    private data class Snapshot(
        val generation: Long,
        val stored: StoredPhoneHistory,
    )

    /** Chamado sob stateMutex: snapshot completo + geração nova. */
    private fun nextSnapshotLocked(): Snapshot {
        val now = System.currentTimeMillis()
        return Snapshot(
            generation = ++snapshotGeneration,
            stored = StoredPhoneHistory(
                phone = history.phoneItems(now).map { it.toStored() },
                pinned = history.pinnedItems().map { it.toStored() },
            ),
        )
    }

    /**
     * Carrega uma vez. Arquivo ausente = vazio legível. Falha de
     * decifra/parse = ilegível explícito, arquivo preservado, mutações
     * bloqueadas. O IO acontece fora do mutex de estado.
     */
    private suspend fun ensureLoaded(): Boolean {
        stateMutex.withLock {
            if (loaded) return true
            if (loadAttempted) return false
        }
        return loadMutex.withLock load@{
            val alreadyDecided = stateMutex.withLock {
                when {
                    loaded -> true
                    loadAttempted -> false
                    else -> null
                }
            }
            if (alreadyDecided != null) return@load alreadyDecided
            val result: Result<StoredPhoneHistory?> =
                withContext(Dispatchers.IO) {
                    try {
                        if (!file.exists()) {
                            Result.success<StoredPhoneHistory?>(null)
                        } else {
                            if (file.length() > MAX_FILE_BYTES) {
                                return@withContext Result.failure(
                                    IllegalStateException(
                                        "histórico grande demais",
                                    ),
                                )
                            }
                            val encrypted = file.readText(Charsets.UTF_8)
                            if (encrypted.isBlank()) {
                                return@withContext Result.failure(
                                    IllegalStateException("histórico vazio"),
                                )
                            }
                            val plain = cipher.decrypt(encrypted)
                                ?: return@withContext Result.failure(
                                    IllegalStateException(
                                        "histórico ilegível",
                                    ),
                                )
                            Result.success<StoredPhoneHistory?>(
                                PainelJson.decodeFromString<StoredPhoneHistory>(
                                    plain,
                                ),
                            )
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Result.failure(error)
                    }
                }
            val stored = result.getOrElse { error ->
                DiagLog.log(
                    "Histórico do celular ilegível " +
                        "(${error.javaClass.simpleName}); arquivo preservado",
                )
                stateMutex.withLock {
                    loadAttempted = true
                    _unreadable.value = true
                }
                return@load false
            }
            var rewriteSnapshot: Snapshot? = null
            stateMutex.withLock {
                // Uma limpeza confirmada pode ter vencido a corrida.
                if (!loaded) {
                    val now = System.currentTimeMillis()
                    val expiredDropped = history.restorePhone(
                        stored?.phone?.map { it.toDomain() }.orEmpty(), now,
                    )
                    history.restorePinned(
                        stored?.pinned?.map { it.toDomain() }.orEmpty(),
                    )
                    loaded = true
                    loadAttempted = true
                    _unreadable.value = false
                    if (expiredDropped > 0) {
                        // Expirado descartado na carga sai do arquivo já,
                        // não só na próxima mutação.
                        rewriteSnapshot = nextSnapshotLocked()
                    }
                }
            }
            // Persistência fora do mutex de estado, como nas mutações.
            // Falha aqui não torna o histórico ilegível: o estado em
            // memória está certo e a próxima gravação regrava tudo.
            rewriteSnapshot?.let { snapshot ->
                if (!persist(snapshot)) {
                    _persistError.value = true
                    DiagLog.log(
                        "Regravação sem expirados falhou; arquivo antigo " +
                            "continua até a próxima gravação",
                    )
                }
            }
            true
        }
    }

    /**
     * Persiste o snapshot fora do mutex de estado, serializado e por
     * geração: se um snapshot mais novo já foi gravado, este é dispensado
     * (o novo já inclui esta mutação). Erro vira false, nunca exceção.
     */
    private suspend fun persist(snapshot: Snapshot): Boolean =
        persistMutex.withLock {
            if (snapshot.generation <= lastPersistedGeneration) {
                return@withLock true
            }
            try {
                withContext(Dispatchers.IO) {
                    val encrypted = cipher.encrypt(
                        PainelJson.encodeToString(snapshot.stored),
                    )
                    val temp = File(file.parentFile, "$FILE_NAME.tmp")
                    FileOutputStream(temp).use { output ->
                        output.write(encrypted.toByteArray(Charsets.UTF_8))
                        output.flush()
                        output.fd.sync()
                    }
                    if (!temp.renameTo(file)) {
                        FileOutputStream(file).use { output ->
                            output.write(
                                encrypted.toByteArray(Charsets.UTF_8),
                            )
                            output.flush()
                            output.fd.sync()
                        }
                        temp.delete()
                    }
                    // fsync do diretório: o rename sobrevive a queda de energia.
                    try {
                        RandomAccessFile(file.parentFile, "r").use { dir ->
                            dir.channel.force(true)
                        }
                    } catch (error: Exception) {
                        // Nem todo filesystem aceita; arquivo já sincronizado.
                    }
                }
                lastPersistedGeneration = snapshot.generation
                true
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                DiagLog.log(
                    "Gravação do histórico falhou " +
                        "(${error.javaClass.simpleName})",
                )
                false
            }
        }

    private fun StoredPhoneItem.toDomain(): PhoneClipboardItem =
        PhoneClipboardItem(id, text, timestampMs, kind)

    private fun PhoneClipboardItem.toStored(): StoredPhoneItem =
        StoredPhoneItem(id, text, timestampMs, kind)

    companion object {
        private const val FILE_NAME = "phone_clipboard.enc"
        private const val MAX_FILE_BYTES = 32L * 1024 * 1024
    }
}
