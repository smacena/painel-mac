package br.dev.painelmac.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import br.dev.painelmac.data.model.MacDevice
import br.dev.painelmac.data.model.PainelJson
import br.dev.painelmac.domain.AlertConfig
import br.dev.painelmac.domain.AlertThresholds
import br.dev.painelmac.domain.MacName
import br.dev.painelmac.domain.PairingParser
import br.dev.painelmac.domain.SettingsRetryPolicy
import br.dev.painelmac.domain.TlsFingerprint
import br.dev.painelmac.domain.ByteUnit
import br.dev.painelmac.domain.DisplayModeChoice
import br.dev.painelmac.domain.PowerProfileChoice
import br.dev.painelmac.domain.QuietHours
import br.dev.painelmac.diagnostics.DiagLog
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.shareIn
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.decodeFromJsonElement

/**
 * Corrupção do arquivo do DataStore: o arquivo é posto em quarentena
 * (cópia preservada) antes de o ReplaceFileCorruptionHandler trocá-lo por
 * um vazio. O aviso fica pendente num marcador persistente (sobrevive à
 * morte do processo) até o usuário confirmar — escrita comum não apaga.
 */
private object SettingsCorruption {
    private const val MARKER_NAME = "painelmac_settings_corrupt_pending"
    private const val QUARANTINE_PREFIX = "painelmac_settings.corrupt-"

    @Volatile
    var pendingAcknowledgement: Boolean = false

    @Volatile
    var appContext: Context? = null

    /** Chamado ao produzir o arquivo: marcador de processo anterior volta. */
    fun onContextReady(context: Context) {
        appContext = context.applicationContext
        if (markerFile(context)?.exists() == true) {
            // Aviso sobrevive à morte do processo: só some com o
            // reconhecimento explícito do usuário, nunca sozinho.
            pendingAcknowledgement = true
        }
    }

    private fun markerFile(context: Context?): File? =
        context?.let { File(it.filesDir, MARKER_NAME) }

    fun quarantine() {
        pendingAcknowledgement = true
        val context = appContext ?: return
        try {
            // Marcador persistente ANTES da quarentena: mesmo que a cópia
            // falhe ou o processo morra, o aviso continua pendente.
            markerFile(context)?.writeText(
                System.currentTimeMillis().toString(),
            )
            val source = File(
                context.filesDir, "datastore/painelmac_settings.preferences_pb",
            )
            if (source.exists()) {
                val copy = File(
                    context.filesDir,
                    QUARANTINE_PREFIX +
                        "${System.currentTimeMillis()}.preferences_pb",
                )
                source.copyTo(copy, overwrite = false)
                DiagLog.log("Configurações corrompidas postas em quarentena")
                pruneQuarantine(context)
            }
        } catch (error: Exception) {
            DiagLog.log(
                "Quarentena das configurações falhou " +
                    "(${error.javaClass.simpleName})",
            )
        }
    }

    /** Mantém só as 3 cópias mais recentes de quarentena. */
    private fun pruneQuarantine(context: Context) {
        try {
            val copies = context.filesDir.listFiles { file ->
                file.name.startsWith(QUARANTINE_PREFIX)
            }?.sortedByDescending { it.lastModified() }.orEmpty()
            copies.drop(3).forEach { it.delete() }
        } catch (error: Exception) {
            // Limpeza é best-effort; a quarentena em si já aconteceu.
        }
    }

    /**
     * Limpa o aviso somente no reconhecimento explícito. Devolve false se
     * o marcador não pôde ser apagado (aviso continua, sem fingir).
     */
    fun acknowledge(): Boolean {
        val marker = markerFile(appContext)
        if (marker != null && marker.exists() && !marker.delete()) {
            DiagLog.log("Não foi possível limpar o aviso de corrupção")
            return false
        }
        pendingAcknowledgement = false
        return true
    }
}

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "painelmac_settings",
    corruptionHandler = ReplaceFileCorruptionHandler { _ ->
        SettingsCorruption.quarantine()
        emptyPreferences()
    },
)

enum class ThemeMode { SYSTEM, LIGHT, DARK }

data class PanelSettings(
    val enabled: Boolean = false,
    val displayMode: DisplayModeChoice = DisplayModeChoice.AUTO,
    val profile: PowerProfileChoice = PowerProfileChoice.AUTO,
    val screenOnSeconds: Int = 60,
    val showWhenLocked: Boolean = true,
    val lockTask: Boolean = false,
    val nightEnabled: Boolean = false,
    val nightStartHour: Int = 23,
    val nightEndHour: Int = 7,
)

data class ClipboardSettings(
    val panelEnabled: Boolean = true,
    val capturePhone: Boolean = true,
    val panelHeightDp: Int = 340,
)

data class AppSettings(
    val macs: List<MacDevice> = emptyList(),
    val defaultMacId: String? = null,
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val byteUnit: ByteUnit = ByteUnit.BASE_1024,
    val keepScreenOn: Boolean = false,
    val alerts: AlertConfig = AlertConfig(),
    val quietHours: QuietHours = QuietHours(),
    val monitorService: Boolean = false,
    val panel: PanelSettings = PanelSettings(),
    val clipboard: ClipboardSettings = ClipboardSettings(),
    val panelSuggestionShown: Boolean = false,
    /** Macs cujo token não decifra: sinalizados, nunca somem em silêncio. */
    val unreadableMacNames: List<String> = emptyList(),
    /** DataStore ilegível/corrompido nesta leitura (reseta após escrita ok). */
    val settingsUnreadable: Boolean = false,
    /** JSON de Macs corrompido: escrita destrutiva bloqueada, bruto preservado. */
    val macsUnreadable: Boolean = false,
    /** Itens de Macs descartados na recuperação item a item do JSON. */
    val macsDroppedCount: Int = 0,
) {
    val defaultMac: MacDevice?
        get() = macs.firstOrNull { it.id == defaultMacId } ?: macs.firstOrNull()

    fun macById(id: String?): MacDevice? = macs.firstOrNull { it.id == id }
}

@Serializable
private data class StoredMac(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    /** Token criptografado com Keystore; nunca em texto claro no disco. */
    val tokenEncrypted: String,
    val deviceId: String? = null,
    val tls: Boolean = false,
    val tlsFingerprint: String? = null,
)

enum class AddMacResult {
    ADDED, UPDATED, LIMIT_REACHED, UNREADABLE, WRITE_FAILED, INVALID_INPUT,
}

/**
 * Resultado do pareamento com o Mac COMO FICOU GRAVADO (relido do disco e
 * conferido). [mac] só vem preenchido em ADDED/UPDATED confirmados: quem
 * navega usa este objeto, nunca uma cópia local não salva.
 */
data class AddMacOutcome(
    val result: AddMacResult,
    val mac: MacDevice? = null,
    /**
     * deviceId do pareamento anterior substituído neste update (só
     * quando o novo pareamento tem deviceId próprio e diferente):
     * quem chamou revoga o anterior no Mac para os dispositivos não se
     * acumularem até o limite. Null em ADDED e em update sem troca de
     * identidade (ex.: token colado à mão, que pode ser do próprio
     * deviceId anterior — revogar derrubaria a credencial recém-salva).
     */
    val previousDeviceId: String? = null,
)

/**
 * Resultado selado da leitura dos Macs gravados: ausente, legível (talvez
 * com itens recuperados/descartados) ou corrompido. Corrompido NUNCA vira
 * lista vazia silenciosa que a próxima escrita sobrescreve.
 */
private sealed interface StoredMacsResult {
    data object Absent : StoredMacsResult
    data class Ok(
        val macs: List<StoredMac>,
        val dropped: Int,
        val raw: String?,
    ) : StoredMacsResult

    data class Corrupt(val raw: String) : StoredMacsResult
}

class SettingsStore(
    private val context: Context,
    private val tokenCipher: KeystoreCrypto,
) {
    init {
        // Antes de qualquer leitura do DataStore: marcador de corrupção de
        // processo anterior volta como aviso pendente.
        SettingsCorruption.onContextReady(context)
    }

    private object Keys {
        val macsJson = stringPreferencesKey("macs_json")
        val macsJsonBackup = stringPreferencesKey("macs_json_backup")
        val defaultMacId = stringPreferencesKey("default_mac_id")
        val theme = stringPreferencesKey("theme")
        val byteUnit = stringPreferencesKey("byte_unit")
        val keepScreenOn = booleanPreferencesKey("keep_screen_on")
        val alertsEnabled = booleanPreferencesKey("alerts_enabled")
        val alertCpu = intPreferencesKey("alert_cpu")
        val alertMemory = intPreferencesKey("alert_memory")
        val alertSwap = intPreferencesKey("alert_swap")
        val alertDisk = intPreferencesKey("alert_disk")
        val alertBattery = intPreferencesKey("alert_battery")
        val alertOffline = booleanPreferencesKey("alert_offline")
        val quietEnabled = booleanPreferencesKey("quiet_enabled")
        val quietStart = intPreferencesKey("quiet_start")
        val quietEnd = intPreferencesKey("quiet_end")
        val monitorService = booleanPreferencesKey("monitor_service")
        val panelEnabled = booleanPreferencesKey("panel_enabled")
        val panelDisplayMode = stringPreferencesKey("panel_display_mode")
        val panelProfile = stringPreferencesKey("panel_profile")
        val panelScreenOnSeconds = intPreferencesKey("panel_screen_on_seconds")
        val panelShowWhenLocked = booleanPreferencesKey("panel_show_when_locked")
        val panelLockTask = booleanPreferencesKey("panel_lock_task")
        val panelNightEnabled = booleanPreferencesKey("panel_night_enabled")
        val panelNightStart = intPreferencesKey("panel_night_start")
        val panelNightEnd = intPreferencesKey("panel_night_end")
        val clipboardPanelEnabled = booleanPreferencesKey("clipboard_panel_enabled")
        val clipboardCapturePhone = booleanPreferencesKey("clipboard_capture_phone")
        val clipboardPanelHeight = intPreferencesKey("clipboard_panel_height")
        val panelSuggestionShown = booleanPreferencesKey("panel_suggestion_shown")
        val settingsAckAt = longPreferencesKey("settings_ack_at")
    }

    @Volatile
    private var transientUnreadable = false

    private val shareScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Cache StoredMac -> MacDevice: decifra uma vez por entrada gravada e
     * mantém a identidade do objeto entre emissões (sem decrypt repetido a
     * cada coletor/emissão). Limitado; falha de decifra não é cacheada.
     */
    private val macCache = object : LinkedHashMap<StoredMac, MacDevice>(
        16, 0.75f, true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<StoredMac, MacDevice>?,
        ): Boolean = size > MAX_CACHE_ENTRIES
    }

    /**
     * Uma leitura/decifra compartilhada por todos os coletores (shareIn com
     * replay), fora da main. Erro de leitura vira settingsUnreadable sem
     * apagar o arquivo e o fluxo reinicia com backoff (coletores
     * permanentes não ficam presos num upstream morto).
     */
    val settings: Flow<AppSettings> = flow {
        var attempt = 0
        var lastGood: AppSettings? = null
        while (true) {
            try {
                context.dataStore.data.collect { prefs ->
                    transientUnreadable = false
                    attempt = 0
                    val decoded = settingsFromPrefs(prefs)
                    lastGood = decoded
                    emit(decoded)
                }
                // DataStore não completa sozinho; se completar, reinicia
                // com espera em vez de congelar no último valor.
                DiagLog.log("Fluxo de configurações completou; reiniciando")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // Erro transitório de IO NÃO congela as configurações pelo
                // resto do processo: emite o último valor bom (marcado
                // ilegível) e tenta de novo com backoff, sem loop quente.
                transientUnreadable = true
                DiagLog.log(
                    "Configurações ilegíveis " +
                        "(${error.javaClass.simpleName}); tentando de novo",
                )
                emit(
                    lastGood?.copy(settingsUnreadable = true)
                        ?: AppSettings(settingsUnreadable = true),
                )
            }
            delay(SettingsRetryPolicy.delayMs(attempt))
            attempt++
        }
    }
        .flowOn(Dispatchers.Default)
        .distinctUntilChanged()
        .shareIn(shareScope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    private fun settingsFromPrefs(prefs: Preferences): AppSettings {
        val decoded = decodeMacs(prefs[Keys.macsJson])
        val stored = when (decoded) {
            StoredMacsResult.Absent -> emptyList()
            is StoredMacsResult.Ok -> decoded.macs
            is StoredMacsResult.Corrupt -> emptyList()
        }
        val unreadable = mutableListOf<String>()
        val macs = stored.mapNotNull { entry ->
            val mac = synchronized(macCache) { macCache[entry] }
                ?: run {
                    val token = tokenCipher.decrypt(entry.tokenEncrypted)
                    if (token == null) {
                        unreadable += entry.name
                        return@mapNotNull null
                    }
                    MacDevice(
                        id = entry.id,
                        name = entry.name,
                        host = entry.host,
                        port = entry.port,
                        token = token,
                        deviceId = entry.deviceId,
                        tls = entry.tls,
                        tlsFingerprint = entry.tlsFingerprint,
                    ).also { created ->
                        synchronized(macCache) { macCache[entry] = created }
                    }
                }
            mac
        }
        // Default reconciliado: id gravado que não existe mais (ou só existe
        // ilegível) cai para o primeiro Mac legível, sem default fantasma.
        val storedDefault = prefs[Keys.defaultMacId]
        val reconciledDefault = when {
            macs.isEmpty() -> null
            macs.any { it.id == storedDefault } -> storedDefault
            else -> macs.first().id
        }
        return AppSettings(
            macs = macs,
            defaultMacId = reconciledDefault,
            theme = enumOrDefault(prefs[Keys.theme], ThemeMode.SYSTEM),
            byteUnit = enumOrDefault(prefs[Keys.byteUnit], ByteUnit.BASE_1024),
            keepScreenOn = prefs[Keys.keepScreenOn] ?: false,
            alerts = alertsFromPrefs(prefs),
            quietHours = quietFromPrefs(prefs),
            monitorService = prefs[Keys.monitorService] ?: false,
            panel = panelFromPrefs(prefs),
            clipboard = clipboardFromPrefs(prefs),
            panelSuggestionShown = prefs[Keys.panelSuggestionShown] ?: false,
            unreadableMacNames = unreadable,
            settingsUnreadable = transientUnreadable ||
                SettingsCorruption.pendingAcknowledgement,
            macsUnreadable = decoded is StoredMacsResult.Corrupt,
            macsDroppedCount = (decoded as? StoredMacsResult.Ok)?.dropped ?: 0,
        )
    }

    private fun alertsFromPrefs(prefs: Preferences): AlertConfig =
        AlertThresholds.clamp(
            AlertConfig(
                enabled = prefs[Keys.alertsEnabled] ?: true,
                cpuThreshold = (prefs[Keys.alertCpu] ?: 90).toDouble(),
                memoryThreshold = (prefs[Keys.alertMemory] ?: 90).toDouble(),
                swapThreshold = (prefs[Keys.alertSwap] ?: 80).toDouble(),
                diskThreshold = (prefs[Keys.alertDisk] ?: 90).toDouble(),
                batteryThreshold = (prefs[Keys.alertBattery] ?: 20).toDouble(),
                offlineEnabled = prefs[Keys.alertOffline] ?: false,
            ),
        )

    private fun quietFromPrefs(prefs: Preferences): QuietHours = QuietHours(
        enabled = prefs[Keys.quietEnabled] ?: false,
        startHour = (prefs[Keys.quietStart] ?: 22).coerceIn(0, 23),
        endHour = (prefs[Keys.quietEnd] ?: 7).coerceIn(0, 23),
    )

    private fun panelFromPrefs(prefs: Preferences): PanelSettings = PanelSettings(
        enabled = prefs[Keys.panelEnabled] ?: false,
        displayMode = enumOrDefault(
            prefs[Keys.panelDisplayMode], DisplayModeChoice.AUTO,
        ),
        profile = enumOrDefault(
            prefs[Keys.panelProfile], PowerProfileChoice.AUTO,
        ),
        screenOnSeconds = (prefs[Keys.panelScreenOnSeconds] ?: 60)
            .coerceIn(15, 300),
        showWhenLocked = prefs[Keys.panelShowWhenLocked] ?: true,
        lockTask = prefs[Keys.panelLockTask] ?: false,
        nightEnabled = prefs[Keys.panelNightEnabled] ?: false,
        nightStartHour = (prefs[Keys.panelNightStart] ?: 23).coerceIn(0, 23),
        nightEndHour = (prefs[Keys.panelNightEnd] ?: 7).coerceIn(0, 23),
    )

    private fun clipboardFromPrefs(prefs: Preferences): ClipboardSettings =
        ClipboardSettings(
            panelEnabled = prefs[Keys.clipboardPanelEnabled] ?: true,
            capturePhone = prefs[Keys.clipboardCapturePhone] ?: true,
            panelHeightDp = (prefs[Keys.clipboardPanelHeight] ?: 340)
                .coerceIn(280, 420),
        )

    suspend fun current(): AppSettings = settings.first()

    /**
     * Pré-checagem ANTES de consumir o código de pareamento: endpoint já
     * conhecido (atualização) sempre cabe; novo só abaixo do limite.
     * Persistência ilegível/corrompida = false: não consome o código.
     */
    suspend fun canAddMac(host: String, port: Int): Boolean {
        val prefs = try {
            context.dataStore.data.first()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            return false
        }
        return when (val decoded = decodeMacs(prefs[Keys.macsJson])) {
            is StoredMacsResult.Corrupt -> false
            StoredMacsResult.Absent -> true
            is StoredMacsResult.Ok -> {
                val existing = decoded.macs.any {
                    it.host.equals(host, ignoreCase = true) && it.port == port
                }
                existing || decoded.macs.size < MAX_MACS
            }
        }
    }

    /**
     * Mesmo host:port é o mesmo Mac: atualiza nome/token em vez de duplicar.
     * Máximo de 10 Macs pareados. JSON corrompido bloqueia a escrita (o
     * bruto fica preservado); recuperação parcial guarda o bruto em backup
     * antes de gravar a lista recuperada.
     */
    suspend fun addOrUpdateMac(mac: MacDevice): AddMacOutcome {
        val fingerprint = mac.tlsFingerprint?.trim()?.takeIf { it.isNotEmpty() }
        if (!PairingParser.isValidHost(mac.host) ||
            mac.port !in 1..65535 || mac.token.isBlank() ||
            !SAFE_ID_PATTERN.matches(mac.id) ||
            (mac.deviceId != null &&
                !SAFE_ID_PATTERN.matches(mac.deviceId)) ||
            (mac.tls && !TlsFingerprint.isValid(fingerprint)) ||
            (!mac.tls && fingerprint != null)
        ) {
            return AddMacOutcome(AddMacResult.INVALID_INPUT)
        }
        val encrypted = try {
            tokenCipher.encrypt(mac.token)
        } catch (error: Exception) {
            DiagLog.log(
                "Criptografia do token falhou (${error.javaClass.simpleName})",
            )
            return AddMacOutcome(AddMacResult.WRITE_FAILED)
        }
        var result = AddMacResult.ADDED
        var savedEntry: StoredMac? = null
        var previousDeviceId: String? = null
        val written = edit { prefs ->
            when (val decoded = decodeMacs(prefs[Keys.macsJson])) {
                is StoredMacsResult.Corrupt -> {
                    result = AddMacResult.UNREADABLE
                }
                StoredMacsResult.Absent,
                is StoredMacsResult.Ok,
                -> {
                    val stored = (decoded as? StoredMacsResult.Ok)
                        ?.macs?.toMutableList() ?: mutableListOf()
                    val existingIndex = stored.indexOfFirst {
                        it.host.equals(mac.host, ignoreCase = true) &&
                            it.port == mac.port
                    }
                    if (existingIndex < 0 && stored.size >= MAX_MACS) {
                        result = AddMacResult.LIMIT_REACHED
                        return@edit
                    }
                    preserveRawIfRecovered(prefs, decoded)
                    // Update com identidade nova: o deviceId anterior
                    // vai no resultado para ser revogado no Mac (não
                    // acumula até o limite de dispositivos).
                    if (existingIndex >= 0) {
                        val oldDeviceId = stored[existingIndex].deviceId
                        if (oldDeviceId != null && mac.deviceId != null &&
                            oldDeviceId != mac.deviceId
                        ) {
                            previousDeviceId = oldDeviceId
                        }
                    }
                    val entry = StoredMac(
                        id = if (existingIndex >= 0) {
                            stored[existingIndex].id
                        } else {
                            mac.id
                        },
                        name = MacName.sanitize(mac.name, mac.host),
                        host = mac.host.trim(),
                        port = mac.port,
                        tokenEncrypted = encrypted,
                        deviceId = mac.deviceId,
                        tls = mac.tls,
                        tlsFingerprint = fingerprint?.let {
                            TlsFingerprint.normalize(it)
                        },
                    )
                    if (existingIndex >= 0) {
                        stored[existingIndex] = entry
                        result = AddMacResult.UPDATED
                    } else {
                        stored.add(entry)
                        result = AddMacResult.ADDED
                    }
                    prefs[Keys.macsJson] = PainelJson.encodeToString(stored)
                    if (prefs[Keys.defaultMacId] == null || stored.size == 1) {
                        prefs[Keys.defaultMacId] = entry.id
                    }
                    savedEntry = entry
                }
            }
        }
        if (!written) return AddMacOutcome(AddMacResult.WRITE_FAILED)
        val entry = savedEntry
            ?: return AddMacOutcome(result)
        // Confirma relendo o disco (nunca o replay do fluxo compartilhado,
        // que pode estar velho): só navega para o que foi realmente salvo,
        // com o token conferindo após decifrar.
        val confirmed = try {
            val prefs = context.dataStore.data.first()
            val decoded = decodeMacs(prefs[Keys.macsJson])
            (decoded as? StoredMacsResult.Ok)?.macs
                ?.firstOrNull { it.id == entry.id }
                ?.takeIf { stored ->
                    stored.host.equals(entry.host, ignoreCase = true) &&
                        stored.port == entry.port &&
                        stored.tokenEncrypted == entry.tokenEncrypted &&
                        tokenCipher.decrypt(stored.tokenEncrypted) == mac.token
                }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            null
        }
        if (confirmed == null) {
            DiagLog.log("Pareamento gravado não confirmou na releitura")
            return AddMacOutcome(AddMacResult.WRITE_FAILED)
        }
        return AddMacOutcome(
            result = result,
            mac = MacDevice(
                id = confirmed.id,
                name = confirmed.name,
                host = confirmed.host,
                port = confirmed.port,
                token = mac.token,
                deviceId = confirmed.deviceId,
                tls = confirmed.tls,
                tlsFingerprint = confirmed.tlsFingerprint,
            ),
            previousDeviceId = previousDeviceId,
        )
    }

    suspend fun renameMac(id: String, name: String): Boolean {
        // Corta em 80 e remove controle ANTES de gravar: nome longo
        // gravado cru fazia a leitura descartar o Mac (ele sumia).
        val cleanName = MacName.sanitize(name)
        if (cleanName.isEmpty()) return false
        var changed = false
        val written = edit { prefs ->
            val decoded = decodeMacs(prefs[Keys.macsJson])
            val stored = (decoded as? StoredMacsResult.Ok)?.macs
                ?: return@edit
            if (stored.none { it.id == id }) return@edit
            preserveRawIfRecovered(prefs, decoded)
            prefs[Keys.macsJson] = PainelJson.encodeToString(
                stored.map {
                    if (it.id == id) it.copy(name = cleanName) else it
                },
            )
            changed = true
        }
        return written && changed
    }

    suspend fun removeMac(id: String): Boolean {
        var changed = false
        val written = edit { prefs ->
            val decoded = decodeMacs(prefs[Keys.macsJson])
            val stored = (decoded as? StoredMacsResult.Ok)?.macs
                ?: return@edit
            if (stored.none { it.id == id }) return@edit
            preserveRawIfRecovered(prefs, decoded)
            val remaining = stored.filterNot { it.id == id }
            prefs[Keys.macsJson] = PainelJson.encodeToString(remaining)
            if (prefs[Keys.defaultMacId] == id) {
                val next = remaining.firstOrNull()?.id
                if (next == null) prefs.remove(Keys.defaultMacId)
                else prefs[Keys.defaultMacId] = next
            }
            changed = true
        }
        return written && changed
    }

    suspend fun setDefaultMac(id: String): Boolean {
        var changed = false
        val written = edit { prefs ->
            val stored = (decodeMacs(prefs[Keys.macsJson])
                as? StoredMacsResult.Ok)?.macs ?: return@edit
            if (stored.none { it.id == id }) return@edit
            prefs[Keys.defaultMacId] = id
            changed = true
        }
        return written && changed
    }

    /**
     * Saída explícita e confirmada pelo usuário para JSON de Macs
     * corrompido: o bruto vai para a chave de backup e a lista é limpa.
     * Sem isto, nenhuma escrita destrutiva acontece sobre o corrompido.
     */
    suspend fun discardCorruptMacs(): Boolean {
        var discarded = false
        val written = edit { prefs ->
            when (val decoded = decodeMacs(prefs[Keys.macsJson])) {
                is StoredMacsResult.Corrupt -> {
                    prefs[Keys.macsJsonBackup] = decoded.raw
                    prefs.remove(Keys.macsJson)
                    prefs.remove(Keys.defaultMacId)
                    discarded = true
                }
                is StoredMacsResult.Ok -> {
                    if (decoded.dropped > 0 && decoded.raw != null) {
                        // Só o bruto com itens descartados é arquivado; a
                        // lista recuperada continua valendo.
                        prefs[Keys.macsJsonBackup] = decoded.raw
                        prefs[Keys.macsJson] =
                            PainelJson.encodeToString(decoded.macs)
                        discarded = true
                    }
                }
                StoredMacsResult.Absent -> Unit
            }
        }
        return written && discarded
    }

    /**
     * Confirma o aviso de configurações ilegíveis: escrita prova saúde e
     * só aqui o marcador persistente de corrupção é limpo. Escrita comum
     * NÃO apaga o aviso antes de o usuário vê-lo.
     */
    suspend fun acknowledgeSettingsUnreadable(): Boolean {
        val written = edit { prefs ->
            prefs[Keys.settingsAckAt] = System.currentTimeMillis()
        }
        if (!written) return false
        transientUnreadable = false
        return SettingsCorruption.acknowledge()
    }

    private fun preserveRawIfRecovered(
        prefs: MutablePreferences,
        decoded: StoredMacsResult,
    ) {
        val ok = decoded as? StoredMacsResult.Ok ?: return
        if (ok.dropped > 0 && ok.raw != null &&
            prefs[Keys.macsJsonBackup] != ok.raw
        ) {
            prefs[Keys.macsJsonBackup] = ok.raw
        }
    }

    suspend fun setTheme(theme: ThemeMode): Boolean =
        edit { it[Keys.theme] = theme.name }

    suspend fun setByteUnit(unit: ByteUnit): Boolean =
        edit { it[Keys.byteUnit] = unit.name }

    suspend fun setKeepScreenOn(value: Boolean): Boolean =
        edit { it[Keys.keepScreenOn] = value }

    suspend fun setAlerts(alerts: AlertConfig): Boolean = edit { prefs ->
        writeAlerts(prefs, alerts)
    }

    private fun writeAlerts(prefs: MutablePreferences, rawAlerts: AlertConfig) {
        val alerts = AlertThresholds.clamp(rawAlerts)
        prefs[Keys.alertsEnabled] = alerts.enabled
        prefs[Keys.alertCpu] = alerts.cpuThreshold.toInt()
        prefs[Keys.alertMemory] = alerts.memoryThreshold.toInt()
        prefs[Keys.alertSwap] = alerts.swapThreshold.toInt()
        prefs[Keys.alertDisk] = alerts.diskThreshold.toInt()
        prefs[Keys.alertBattery] = alerts.batteryThreshold.toInt()
        prefs[Keys.alertOffline] = alerts.offlineEnabled
    }

    suspend fun setQuietHours(quiet: QuietHours): Boolean = edit { prefs ->
        writeQuietHours(prefs, quiet)
    }

    private fun writeQuietHours(prefs: MutablePreferences, quiet: QuietHours) {
        prefs[Keys.quietEnabled] = quiet.enabled
        prefs[Keys.quietStart] = quiet.startHour.coerceIn(0, 23)
        prefs[Keys.quietEnd] = quiet.endHour.coerceIn(0, 23)
    }

    suspend fun setMonitorService(value: Boolean): Boolean =
        edit { it[Keys.monitorService] = value }

    suspend fun setPanel(panel: PanelSettings): Boolean = edit { prefs ->
        writePanel(prefs, panel)
    }

    private fun writePanel(prefs: MutablePreferences, panel: PanelSettings) {
        prefs[Keys.panelEnabled] = panel.enabled
        prefs[Keys.panelDisplayMode] = panel.displayMode.name
        prefs[Keys.panelProfile] = panel.profile.name
        prefs[Keys.panelScreenOnSeconds] = panel.screenOnSeconds.coerceIn(15, 300)
        prefs[Keys.panelShowWhenLocked] = panel.showWhenLocked
        prefs[Keys.panelLockTask] = panel.lockTask
        prefs[Keys.panelNightEnabled] = panel.nightEnabled
        prefs[Keys.panelNightStart] = panel.nightStartHour.coerceIn(0, 23)
        prefs[Keys.panelNightEnd] = panel.nightEndHour.coerceIn(0, 23)
    }

    suspend fun setClipboard(clipboard: ClipboardSettings): Boolean =
        edit { prefs -> writeClipboard(prefs, clipboard) }

    private fun writeClipboard(
        prefs: MutablePreferences,
        clipboard: ClipboardSettings,
    ) {
        prefs[Keys.clipboardPanelEnabled] = clipboard.panelEnabled
        prefs[Keys.clipboardCapturePhone] = clipboard.capturePhone
        prefs[Keys.clipboardPanelHeight] = clipboard.panelHeightDp.coerceIn(280, 420)
    }

    /**
     * Updates transacionais: a transformação lê o valor gravado dentro do
     * edit, então dois toggles vizinhos não se sobrescrevem a partir de uma
     * cópia velha da tela.
     */
    suspend fun updateAlerts(
        transform: (AlertConfig) -> AlertConfig,
    ): Boolean = edit { prefs ->
        writeAlerts(prefs, transform(alertsFromPrefs(prefs)))
    }

    suspend fun updateQuietHours(
        transform: (QuietHours) -> QuietHours,
    ): Boolean = edit { prefs ->
        writeQuietHours(prefs, transform(quietFromPrefs(prefs)))
    }

    suspend fun updatePanel(
        transform: (PanelSettings) -> PanelSettings,
    ): Boolean = edit { prefs ->
        writePanel(prefs, transform(panelFromPrefs(prefs)))
    }

    suspend fun updateClipboard(
        transform: (ClipboardSettings) -> ClipboardSettings,
    ): Boolean = edit { prefs ->
        writeClipboard(prefs, transform(clipboardFromPrefs(prefs)))
    }

    suspend fun setPanelSuggestionShown(): Boolean =
        edit { it[Keys.panelSuggestionShown] = true }

    /**
     * Escrita tratada: falha de IO não derruba o app nem finge sucesso —
     * devolve false e registra.
     */
    private suspend fun edit(block: (MutablePreferences) -> Unit): Boolean {
        return try {
            context.dataStore.edit(block)
            transientUnreadable = false
            // Corrupção pendente só limpa no reconhecimento explícito.
            true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            DiagLog.log(
                "Escrita de configurações falhou " +
                    "(${error.javaClass.simpleName})",
            )
            false
        }
    }

    /**
     * Decodifica item a item: um Mac estragado não apaga os outros, e JSON
     * que nem é lista vira Corrupt (bruto preservado), nunca lista vazia.
     */
    private fun decodeMacs(json: String?): StoredMacsResult {
        if (json.isNullOrBlank()) return StoredMacsResult.Absent
        // Teto total: JSON gigante é corrupção preservada, não parse livre.
        if (json.length > MAX_MACS_JSON_CHARS) {
            return StoredMacsResult.Corrupt(json)
        }
        val element = try {
            PainelJson.parseToJsonElement(json)
        } catch (error: Exception) {
            return StoredMacsResult.Corrupt(json)
        }
        val array = element as? JsonArray
            ?: return StoredMacsResult.Corrupt(json)
        val macs = mutableListOf<StoredMac>()
        val seenIds = mutableSetOf<String>()
        val seenEndpoints = mutableSetOf<String>()
        var dropped = 0
        // Teto de itens examinados e de Macs mantidos; excesso conta como
        // descartado (aviso visível), sem derrubar os válidos.
        if (array.size > MAX_STORED_ITEMS_EXAMINED) {
            dropped += array.size - MAX_STORED_ITEMS_EXAMINED
        }
        for (item in array.take(MAX_STORED_ITEMS_EXAMINED)) {
            val stored = try {
                PainelJson.decodeFromJsonElement<StoredMac>(item)
            } catch (error: Exception) {
                null
            }
            val fingerprint = stored?.tlsFingerprint
                ?.trim()?.takeIf { it.isNotEmpty() }
            val valid = stored != null &&
                SAFE_ID_PATTERN.matches(stored.id) &&
                PairingParser.isValidHost(stored.host) &&
                stored.port in 1..65535 &&
                stored.tokenEncrypted.isNotBlank() &&
                stored.tokenEncrypted.length <= MAX_TOKEN_CHARS &&
                stored.tokenEncrypted.none {
                    it.isWhitespace() || it.isISOControl()
                } &&
                (stored.deviceId == null ||
                    SAFE_ID_PATTERN.matches(stored.deviceId)) &&
                // TLS inválido não passa nem degrada para HTTP.
                if (stored.tls) {
                    TlsFingerprint.isValid(fingerprint)
                } else {
                    fingerprint == null
                } &&
                seenIds.add(stored.id) &&
                seenEndpoints.add(
                    "${stored.host.lowercase()}:${stored.port}",
                )
            if (valid && stored != null && macs.size < MAX_MACS) {
                macs += stored.copy(
                    // Nome longo (gravado por versão antiga) é truncado
                    // aqui, nunca motivo para descartar o Mac inteiro.
                    name = MacName.sanitize(stored.name, stored.host),
                    host = stored.host.trim(),
                    tlsFingerprint = fingerprint?.let {
                        TlsFingerprint.normalize(it)
                    },
                )
            } else {
                dropped++
            }
        }
        // Lista gravada só com itens inválidos é corrupção, não "zero Macs".
        if (macs.isEmpty() && array.isNotEmpty()) {
            return StoredMacsResult.Corrupt(json)
        }
        return StoredMacsResult.Ok(macs, dropped, json)
    }

    private inline fun <reified T : Enum<T>> enumOrDefault(
        name: String?,
        default: T,
    ): T = enumValues<T>().firstOrNull { it.name == name } ?: default

    companion object {
        const val MAX_MACS = 10
        private const val MAX_CACHE_ENTRIES = 32
        private const val MAX_MACS_JSON_CHARS = 128 * 1024
        private const val MAX_STORED_ITEMS_EXAMINED = 50
        private const val MAX_TOKEN_CHARS = 4096
        /** ID seguro para rota/URL: sem "/", "?", espaço ou controle. */
        private val SAFE_ID_PATTERN = Regex("[A-Za-z0-9._~-]{1,128}")
    }
}
