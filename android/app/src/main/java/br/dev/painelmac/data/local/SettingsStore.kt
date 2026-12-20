package br.dev.painelmac.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import br.dev.painelmac.data.model.MacDevice
import br.dev.painelmac.data.model.PainelJson
import br.dev.painelmac.domain.AlertConfig
import br.dev.painelmac.domain.ByteUnit
import br.dev.painelmac.domain.DisplayModeChoice
import br.dev.painelmac.domain.PowerProfileChoice
import br.dev.painelmac.domain.QuietHours
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "painelmac_settings",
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

enum class AddMacResult { ADDED, UPDATED, LIMIT_REACHED }

class SettingsStore(
    private val context: Context,
    private val tokenCipher: KeystoreCrypto,
) {
    private object Keys {
        val macsJson = stringPreferencesKey("macs_json")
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
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map { prefs ->
        val stored = decodeMacs(prefs[Keys.macsJson])
        val macs = stored.mapNotNull { entry ->
            val token = tokenCipher.decrypt(entry.tokenEncrypted)
                ?: return@mapNotNull null
            MacDevice(
                id = entry.id,
                name = entry.name,
                host = entry.host,
                port = entry.port,
                token = token,
                deviceId = entry.deviceId,
                tls = entry.tls,
                tlsFingerprint = entry.tlsFingerprint,
            )
        }
        AppSettings(
            macs = macs,
            defaultMacId = prefs[Keys.defaultMacId],
            theme = enumOrDefault(prefs[Keys.theme], ThemeMode.SYSTEM),
            byteUnit = enumOrDefault(prefs[Keys.byteUnit], ByteUnit.BASE_1024),
            keepScreenOn = prefs[Keys.keepScreenOn] ?: false,
            alerts = AlertConfig(
                enabled = prefs[Keys.alertsEnabled] ?: true,
                cpuThreshold = (prefs[Keys.alertCpu] ?: 90).toDouble(),
                memoryThreshold = (prefs[Keys.alertMemory] ?: 90).toDouble(),
                swapThreshold = (prefs[Keys.alertSwap] ?: 80).toDouble(),
                diskThreshold = (prefs[Keys.alertDisk] ?: 90).toDouble(),
                batteryThreshold = (prefs[Keys.alertBattery] ?: 20).toDouble(),
                offlineEnabled = prefs[Keys.alertOffline] ?: false,
            ),
            quietHours = QuietHours(
                enabled = prefs[Keys.quietEnabled] ?: false,
                startHour = prefs[Keys.quietStart] ?: 22,
                endHour = prefs[Keys.quietEnd] ?: 7,
            ),
            monitorService = prefs[Keys.monitorService] ?: false,
            panel = PanelSettings(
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
                nightStartHour = prefs[Keys.panelNightStart] ?: 23,
                nightEndHour = prefs[Keys.panelNightEnd] ?: 7,
            ),
            clipboard = ClipboardSettings(
                panelEnabled = prefs[Keys.clipboardPanelEnabled] ?: true,
                capturePhone = prefs[Keys.clipboardCapturePhone] ?: true,
                panelHeightDp = (prefs[Keys.clipboardPanelHeight] ?: 340)
                    .coerceIn(280, 420),
            ),
            panelSuggestionShown = prefs[Keys.panelSuggestionShown] ?: false,
        )
    }

    suspend fun current(): AppSettings = settings.first()

    /**
     * Mesmo host:port é o mesmo Mac: atualiza nome/token em vez de duplicar.
     * Máximo de 10 Macs pareados.
     */
    suspend fun addOrUpdateMac(mac: MacDevice): AddMacResult {
        var result = AddMacResult.ADDED
        context.dataStore.edit { prefs ->
            val stored = decodeMacs(prefs[Keys.macsJson]).toMutableList()
            val existingIndex = stored.indexOfFirst {
                it.host.equals(mac.host, ignoreCase = true) && it.port == mac.port
            }
            val entry = StoredMac(
                id = if (existingIndex >= 0) stored[existingIndex].id else mac.id,
                name = mac.name,
                host = mac.host,
                port = mac.port,
                tokenEncrypted = tokenCipher.encrypt(mac.token),
                deviceId = mac.deviceId,
                tls = mac.tls,
                tlsFingerprint = mac.tlsFingerprint,
            )
            if (existingIndex >= 0) {
                stored[existingIndex] = entry
                result = AddMacResult.UPDATED
            } else if (stored.size >= MAX_MACS) {
                result = AddMacResult.LIMIT_REACHED
                return@edit
            } else {
                stored.add(entry)
                result = AddMacResult.ADDED
            }
            prefs[Keys.macsJson] = PainelJson.encodeToString(stored)
            if (prefs[Keys.defaultMacId] == null || stored.size == 1) {
                prefs[Keys.defaultMacId] = entry.id
            }
        }
        return result
    }

    suspend fun renameMac(id: String, name: String) {
        context.dataStore.edit { prefs ->
            val stored = decodeMacs(prefs[Keys.macsJson]).map {
                if (it.id == id) it.copy(name = name) else it
            }
            prefs[Keys.macsJson] = PainelJson.encodeToString(stored)
        }
    }

    suspend fun removeMac(id: String) {
        context.dataStore.edit { prefs ->
            val stored = decodeMacs(prefs[Keys.macsJson])
                .filterNot { it.id == id }
            prefs[Keys.macsJson] = PainelJson.encodeToString(stored)
            if (prefs[Keys.defaultMacId] == id) {
                val next = stored.firstOrNull()?.id
                if (next == null) prefs.remove(Keys.defaultMacId)
                else prefs[Keys.defaultMacId] = next
            }
        }
    }

    suspend fun setDefaultMac(id: String) {
        context.dataStore.edit { it[Keys.defaultMacId] = id }
    }

    suspend fun setTheme(theme: ThemeMode) =
        edit { it[Keys.theme] = theme.name }

    suspend fun setByteUnit(unit: ByteUnit) =
        edit { it[Keys.byteUnit] = unit.name }

    suspend fun setKeepScreenOn(value: Boolean) =
        edit { it[Keys.keepScreenOn] = value }

    suspend fun setAlerts(alerts: AlertConfig) = edit { prefs ->
        prefs[Keys.alertsEnabled] = alerts.enabled
        prefs[Keys.alertCpu] = alerts.cpuThreshold.toInt()
        prefs[Keys.alertMemory] = alerts.memoryThreshold.toInt()
        prefs[Keys.alertSwap] = alerts.swapThreshold.toInt()
        prefs[Keys.alertDisk] = alerts.diskThreshold.toInt()
        prefs[Keys.alertBattery] = alerts.batteryThreshold.toInt()
        prefs[Keys.alertOffline] = alerts.offlineEnabled
    }

    suspend fun setQuietHours(quiet: QuietHours) = edit { prefs ->
        prefs[Keys.quietEnabled] = quiet.enabled
        prefs[Keys.quietStart] = quiet.startHour
        prefs[Keys.quietEnd] = quiet.endHour
    }

    suspend fun setMonitorService(value: Boolean) =
        edit { it[Keys.monitorService] = value }

    suspend fun setPanel(panel: PanelSettings) = edit { prefs ->
        prefs[Keys.panelEnabled] = panel.enabled
        prefs[Keys.panelDisplayMode] = panel.displayMode.name
        prefs[Keys.panelProfile] = panel.profile.name
        prefs[Keys.panelScreenOnSeconds] = panel.screenOnSeconds.coerceIn(15, 300)
        prefs[Keys.panelShowWhenLocked] = panel.showWhenLocked
        prefs[Keys.panelLockTask] = panel.lockTask
        prefs[Keys.panelNightEnabled] = panel.nightEnabled
        prefs[Keys.panelNightStart] = panel.nightStartHour
        prefs[Keys.panelNightEnd] = panel.nightEndHour
    }

    suspend fun setClipboard(clipboard: ClipboardSettings) = edit { prefs ->
        prefs[Keys.clipboardPanelEnabled] = clipboard.panelEnabled
        prefs[Keys.clipboardCapturePhone] = clipboard.capturePhone
        prefs[Keys.clipboardPanelHeight] = clipboard.panelHeightDp.coerceIn(280, 420)
    }

    suspend fun setPanelSuggestionShown() =
        edit { it[Keys.panelSuggestionShown] = true }

    private suspend fun edit(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        context.dataStore.edit(block)
    }

    private fun decodeMacs(json: String?): List<StoredMac> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            PainelJson.decodeFromString<List<StoredMac>>(json)
        } catch (error: Exception) {
            emptyList()
        }
    }

    private inline fun <reified T : Enum<T>> enumOrDefault(
        name: String?,
        default: T,
    ): T = enumValues<T>().firstOrNull { it.name == name } ?: default

    companion object {
        const val MAX_MACS = 10
    }
}
