package br.dev.painelmac.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import br.dev.painelmac.PainelMacApp
import br.dev.painelmac.R
import br.dev.painelmac.diagnostics.DiagLog
import br.dev.painelmac.domain.ConnectionState
import br.dev.painelmac.domain.StreamConsumer
import br.dev.painelmac.notification.AlertNotifier
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Serviço em primeiro plano opcional: mantém o stream do Mac padrão e os
 * alertas com o app fechado, segurando o lease SERVICE do repositório
 * (pausar a tela não derruba o serviço e vice-versa). Notificação discreta,
 * atualizada no máximo a cada 15 s, com ação Parar. Sem wake lock.
 *
 * startForeground é imediato, com notificação provisória, antes de ler
 * qualquer configuração; sem Mac padrão ou com o monitoramento desligado,
 * encerra logo depois. Troca de Mac padrão troca o lease (e o stream).
 *
 * Heartbeat: a UI só suprime os próprios alertas se o serviço estiver
 * realmente vivo (heartbeat recente), não só porque a config está ligada.
 */
class MonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var lastNotificationMs = 0L
    private var serviceMacId: String? = null
    private var serviceMacName: String? = null
    private var instanceId = 0L
    private val stopping = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instanceId = nextInstance.incrementAndGet()
        currentInstance = instanceId
        touchHeartbeat()
        val container = (application as PainelMacApp).container
        container.alertNotifier.ensureChannels()
        // Foreground já, antes de qualquer leitura assíncrona: o sistema
        // mata quem demora a chamar startForeground após startForegroundService.
        startForegroundWith(
            macId = "",
            macName = getString(R.string.app_name),
            cpu = null,
            memory = null,
        )
        scope.launch {
            while (true) {
                delay(HEARTBEAT_INTERVAL_MS)
                if (currentInstance == instanceId) {
                    touchHeartbeat()
                    // Notificação não envelhece em silêncio: sem amostra
                    // nova, o refresh periódico troca os números velhos
                    // pelo estado de espera (ver updateNotification).
                    updateNotification(force = false)
                }
            }
        }
        scope.launch {
            container.repository.alerts.collect { event ->
                val macId = event.macId.ifBlank { serviceMacId.orEmpty() }
                val macName = event.macName.ifBlank {
                    serviceMacName.orEmpty()
                }
                if (macId.isNotBlank()) {
                    container.alertNotifier.notifyAlert(macId, macName, event)
                }
            }
        }
        scope.launch {
            container.settingsStore.settings
                .map { settings ->
                    Triple(
                        settings.monitorService,
                        settings.defaultMac,
                        settings.defaultMac?.id,
                    )
                }
                .distinctUntilChanged { old, new ->
                    old.first == new.first &&
                        old.second?.id == new.second?.id &&
                        old.second?.host == new.second?.host &&
                        old.second?.port == new.second?.port &&
                        old.second?.name == new.second?.name &&
                        old.second?.token == new.second?.token &&
                        old.second?.deviceId == new.second?.deviceId &&
                        old.second?.tls == new.second?.tls &&
                        old.second?.tlsFingerprint == new.second?.tlsFingerprint
                }
                .collect { (enabled, mac, _) ->
                    touchHeartbeat()
                    if (!enabled || mac == null) {
                        DiagLog.log(
                            "Serviço de monitoramento encerrado " +
                                "(desligado ou sem Mac padrão)",
                        )
                        shutdown(releaseLease = true)
                        return@collect
                    }
                    // Adquirir de novo com outro Mac troca o stream; com o
                    // mesmo Mac/intervalo é no-op no repositório.
                    serviceMacId = mac.id
                    serviceMacName = mac.name
                    container.repository.acquire(
                        StreamConsumer.SERVICE, mac, MONITOR_INTERVAL_SECONDS,
                    )
                    updateNotification(force = true)
                }
        }
        scope.launch {
            container.repository.state.collect { state ->
                touchHeartbeat()
                if (state.mac?.id != serviceMacId) return@collect
                updateNotification(force = false)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        touchHeartbeat()
        if (intent?.action == ACTION_STOP) {
            if (!stopping.compareAndSet(false, true)) {
                return START_NOT_STICKY
            }
            val stopToken = stopGeneration.incrementAndGet()
            val container = (application as PainelMacApp).container
            // Persiste ANTES de stopSelf, em escopo supervisionado de
            // aplicação (não morre com o serviço): a config desligada é o
            // que impede o app de religar o serviço ao abrir. Se um
            // religamento explícito chegar no meio, ele vence: este stop
            // velho não sobrescreve a config nem encerra o serviço novo.
            container.appScope.launch {
                if (stopToken != stopGeneration.get()) return@launch
                val persisted = container.settingsStore
                    .setMonitorService(false)
                if (!persisted) {
                    DiagLog.log(
                        "Parar monitoramento: falha ao persistir a config",
                    )
                }
                withContext(Dispatchers.Main) {
                    if (stopToken == stopGeneration.get()) {
                        shutdown(releaseLease = true)
                    }
                }
            }
            return START_NOT_STICKY
        }
        // Start explícito (boot, religar nas configurações) invalida
        // qualquer stop pendente desta instância.
        stopGeneration.incrementAndGet()
        stopping.set(false)
        return START_STICKY
    }

    /**
     * Android 15: cota do FGS dataSync estourou. Libera o lease, tira a
     * notificação e encerra — sem isso o sistema mata o processo.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        DiagLog.log("Serviço de monitoramento: timeout do FGS dataSync")
        shutdown(releaseLease = true)
    }

    override fun onDestroy() {
        // Só a instância vigente solta o lease: uma instância nova pode já
        // ter assumido o SERVICE enquanto esta morre.
        if (currentInstance == instanceId) {
            currentInstance = 0L
            lastHeartbeatMs = 0L
            val container = (application as PainelMacApp).container
            container.repository.release(
                StreamConsumer.SERVICE, immediate = true,
            )
        }
        scope.cancel()
        super.onDestroy()
    }

    private fun shutdown(releaseLease: Boolean) {
        if (currentInstance == instanceId) {
            currentInstance = 0L
            lastHeartbeatMs = 0L
        }
        if (releaseLease) {
            val container = (application as PainelMacApp).container
            container.repository.release(
                StreamConsumer.SERVICE, immediate = true,
            )
        }
        serviceMacId = null
        serviceMacName = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun touchHeartbeat() {
        if (currentInstance == instanceId) {
            lastHeartbeatMs = System.currentTimeMillis()
        }
    }

    private fun updateNotification(force: Boolean) {
        val macId = serviceMacId ?: return
        val container = (application as PainelMacApp).container
        val state = container.repository.state.value
        val now = System.currentTimeMillis()
        if (!force && now - lastNotificationMs < NOTIFICATION_MIN_INTERVAL_MS) {
            return
        }
        lastNotificationMs = now
        // Nome/CPU só do Mac do serviço: se a tela está em outro Mac, a
        // notificação mostra o Mac do serviço aguardando, nunca dados
        // velhos de outro Mac.
        val stateMatches = state.mac?.id == macId
        // Amostra velha/desconectado não vira número "atual" na
        // notificação: mostra o estado de espera.
        val lastUpdatedMs = state.lastUpdatedMs
        val fresh = stateMatches &&
            state.connection == ConnectionState.CONNECTED &&
            lastUpdatedMs != null &&
            now - lastUpdatedMs <= NOTIFICATION_STALE_MS
        val notification = container.alertNotifier.monitorNotification(
            macId = macId,
            macName = serviceMacName
                ?: state.mac?.takeIf { stateMatches }?.name
                ?: getString(R.string.app_name),
            cpuPercent = if (fresh) {
                state.stats?.displayCpuPercent
            } else {
                null
            },
            memoryPercent = if (fresh) {
                state.stats?.memory?.percent
            } else {
                null
            },
            stopIntent = stopPendingIntent(),
        )
        getSystemService(NotificationManager::class.java)?.notify(
            AlertNotifier.MONITOR_NOTIFICATION_ID, notification,
        )
    }

    private fun startForegroundWith(
        macId: String,
        macName: String,
        cpu: Double?,
        memory: Double?,
    ) {
        val container = (application as PainelMacApp).container
        val notification = container.alertNotifier.monitorNotification(
            macId, macName, cpu, memory, stopPendingIntent(),
        )
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                AlertNotifier.MONITOR_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(AlertNotifier.MONITOR_NOTIFICATION_ID, notification)
        }
        lastNotificationMs = System.currentTimeMillis()
        DiagLog.log("Serviço de monitoramento iniciado")
    }

    private fun stopPendingIntent(): PendingIntent {
        val intent = Intent(this, MonitorService::class.java).apply {
            action = ACTION_STOP
        }
        return PendingIntent.getService(
            this, 901, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val ACTION_STOP = "br.dev.painelmac.action.STOP_MONITOR"
        private const val MONITOR_INTERVAL_SECONDS = 5
        private const val NOTIFICATION_MIN_INTERVAL_MS = 15_000L
        private const val HEARTBEAT_INTERVAL_MS = 5_000L
        private const val HEARTBEAT_MAX_AGE_MS = 15_000L
        private const val NOTIFICATION_STALE_MS = 20_000L

        private val nextInstance = AtomicLong(0)
        /** Geração stop/start: religamento invalida stop pendente. */
        private val stopGeneration = AtomicLong(0)

        @Volatile
        private var currentInstance = 0L

        @Volatile
        private var lastHeartbeatMs = 0L

        /** Serviço realmente vivo agora (não só config ligada). */
        fun isAlive(nowMs: Long = System.currentTimeMillis()): Boolean =
            currentInstance != 0L &&
                nowMs - lastHeartbeatMs in 0..HEARTBEAT_MAX_AGE_MS

        /** Devolve false se o sistema recusar o FGS neste momento. */
        fun start(context: Context): Boolean {
            return try {
                val intent = Intent(context, MonitorService::class.java)
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (error: Exception) {
                DiagLog.log(
                    "Monitoramento: FGS recusado " +
                        "(${error.javaClass.simpleName})",
                )
                false
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MonitorService::class.java))
        }
    }
}
