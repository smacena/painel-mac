package br.dev.painelmac.service

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import br.dev.painelmac.PainelMacApp
import br.dev.painelmac.diagnostics.DiagLog
import br.dev.painelmac.notification.AlertNotifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Serviço em primeiro plano opcional: mantém o stream do Mac padrão e os
 * alertas com o app fechado. Notificação discreta, atualizada no máximo a
 * cada 15 s, com ação Parar. Sem wake lock nem wifi lock.
 */
class MonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var lastNotificationMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val container = (application as PainelMacApp).container
        container.alertNotifier.ensureChannels()
        scope.launch {
            val settings = container.settingsStore.settings.first()
            val mac = settings.defaultMac
            if (mac == null) {
                stopSelf()
                return@launch
            }
            startForegroundWith(mac.id, mac.name, null, null)
            container.repository.start(mac, MONITOR_INTERVAL_SECONDS)
            launch {
                container.repository.alerts.collect { event ->
                    val currentMac = container.repository.state.value.mac ?: mac
                    container.alertNotifier.notifyAlert(
                        currentMac.id, currentMac.name, event,
                    )
                }
            }
            combine(
                container.repository.state,
                container.settingsStore.settings,
            ) { state, currentSettings -> state to currentSettings }
                .collect { (state, currentSettings) ->
                    if (!currentSettings.monitorService) {
                        stopSelf()
                        return@collect
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastNotificationMs < NOTIFICATION_MIN_INTERVAL_MS) {
                        return@collect
                    }
                    lastNotificationMs = now
                    val currentMac = state.mac ?: mac
                    val notification = container.alertNotifier.monitorNotification(
                        macId = currentMac.id,
                        macName = currentMac.name,
                        cpuPercent = state.stats?.displayCpuPercent,
                        memoryPercent = state.stats?.memory?.percent,
                        stopIntent = stopPendingIntent(),
                    )
                    val manager = getSystemService(
                        android.app.NotificationManager::class.java,
                    )
                    manager?.notify(
                        AlertNotifier.MONITOR_NOTIFICATION_ID, notification,
                    )
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            scope.launch {
                val container = (application as PainelMacApp).container
                container.settingsStore.setMonitorService(false)
                container.repository.pause()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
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

        fun start(context: Context) {
            val intent = Intent(context, MonitorService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MonitorService::class.java))
        }
    }
}
