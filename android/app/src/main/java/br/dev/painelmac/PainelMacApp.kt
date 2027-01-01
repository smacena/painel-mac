package br.dev.painelmac

import android.app.Application
import br.dev.painelmac.clipboard.PhoneHistoryStore
import br.dev.painelmac.data.local.KeystoreCrypto
import br.dev.painelmac.data.local.SettingsStore
import br.dev.painelmac.data.remote.ApiClient
import br.dev.painelmac.data.remote.ClipboardSocket
import br.dev.painelmac.data.remote.LocalNameDns
import br.dev.painelmac.data.remote.MacDiscovery
import br.dev.painelmac.data.remote.StatsSocket
import br.dev.painelmac.data.repository.MacRepository
import br.dev.painelmac.notification.AlertNotifier
import br.dev.painelmac.widget.WidgetUpdateWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Injeção manual, sem framework. */
class AppContainer(application: Application) {
    /**
     * Escopo de aplicação para fases críticas que não podem morrer com a
     * tela/ViewModel (pareamento após consumir o código, revogação,
     * persistir parar monitoramento).
     */
    val appScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val discovery: MacDiscovery = MacDiscovery(application)
    val apiClient: ApiClient = ApiClient(LocalNameDns({ discovery.discover() }))
    val statsSocket: StatsSocket = StatsSocket(apiClient)
    val clipboardSocket: ClipboardSocket = ClipboardSocket(apiClient)
    val settingsStore: SettingsStore = SettingsStore(
        application, KeystoreCrypto(KeystoreCrypto.ALIAS_TOKENS),
    )
    val repository: MacRepository = MacRepository(
        apiClient, statsSocket, settingsStore,
    )
    val alertNotifier: AlertNotifier = AlertNotifier(application)
    val phoneHistoryStore: PhoneHistoryStore = PhoneHistoryStore(
        application, KeystoreCrypto(KeystoreCrypto.ALIAS_CLIPBOARD),
    )
}

class PainelMacApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.alertNotifier.ensureChannels()
        // Widget opcional (Fire OS pode não ter widgets): se falhar, segue.
        try {
            WidgetUpdateWorker.enqueue(this)
        } catch (error: Exception) {
            // WorkManager indisponível neste aparelho; o app continua.
        }
    }
}
