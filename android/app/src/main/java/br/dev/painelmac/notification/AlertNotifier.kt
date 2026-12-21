package br.dev.painelmac.notification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import br.dev.painelmac.MainActivity
import br.dev.painelmac.R
import br.dev.painelmac.domain.AlertEvent
import br.dev.painelmac.domain.AlertType
import br.dev.painelmac.domain.Formatters

/** Notificações de alerta com canais separados por tipo. */
class AlertNotifier(private val context: Context) {

    fun ensureChannels() {
        val manager = context.getSystemService(NotificationManager::class.java)
            ?: return
        val channels = listOf(
            NotificationChannel(
                CHANNEL_CPU_MEMORY,
                context.getString(R.string.alert_channel_cpu_memory),
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
            NotificationChannel(
                CHANNEL_DISK,
                context.getString(R.string.alert_channel_disk),
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
            NotificationChannel(
                CHANNEL_BATTERY,
                context.getString(R.string.alert_channel_battery),
                NotificationManager.IMPORTANCE_HIGH,
            ),
            NotificationChannel(
                CHANNEL_CONNECTION,
                context.getString(R.string.alert_channel_connection),
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
            NotificationChannel(
                CHANNEL_MONITOR,
                context.getString(R.string.alert_channel_monitor),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        channels.forEach { manager.createNotificationChannel(it) }
    }

    /**
     * Dedupe por identidade do alerta (Mac, tipo, instante): o mesmo
     * evento coletado pela tela e pelo serviço notifica uma vez só.
     */
    private val notifiedKeys = LinkedHashMap<String, Long>()

    private fun markNotified(macId: String, event: AlertEvent): Boolean =
        synchronized(notifiedKeys) {
            val key = "$macId|${event.type}|${event.timestampMs}"
            if (notifiedKeys.containsKey(key)) {
                false
            } else {
                notifiedKeys[key] = System.currentTimeMillis()
                while (notifiedKeys.size > MAX_DEDUPE_KEYS) {
                    notifiedKeys.remove(notifiedKeys.keys.first())
                }
                true
            }
        }

    fun notifyAlert(macId: String, macName: String, event: AlertEvent) {
        ensureChannels()
        if (!canPost()) return
        if (!markNotified(macId, event)) return
        val channel = when (event.type) {
            AlertType.CPU, AlertType.MEMORY, AlertType.SWAP -> CHANNEL_CPU_MEMORY
            AlertType.DISK -> CHANNEL_DISK
            AlertType.BATTERY -> CHANNEL_BATTERY
            AlertType.OFFLINE, AlertType.BACK_ONLINE -> CHANNEL_CONNECTION
        }
        val value = Formatters.percent(event.value)
        val text = when (event.type) {
            AlertType.CPU -> context.getString(R.string.alert_text_cpu, value)
            AlertType.MEMORY -> context.getString(R.string.alert_text_memory, value)
            AlertType.SWAP -> context.getString(R.string.alert_text_swap, value)
            AlertType.DISK -> context.getString(R.string.alert_text_disk, value)
            AlertType.BATTERY -> context.getString(R.string.alert_text_battery, value)
            AlertType.OFFLINE -> context.getString(R.string.alert_text_offline)
            AlertType.BACK_ONLINE -> context.getString(R.string.alert_text_back_online)
        }
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(macName)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openMacIntent(macId, notificationId(macId, event)))
            .build()
        try {
            // ID por (Mac, tipo): alertas de Macs diferentes não se apagam.
            NotificationManagerCompat.from(context)
                .notify(notificationId(macId, event), notification)
        } catch (error: SecurityException) {
            // Sem permissão de notificação: o alerta fica só no app.
        }
    }

    fun monitorNotification(
        macId: String,
        macName: String,
        cpuPercent: Double?,
        memoryPercent: Double?,
        stopIntent: PendingIntent,
    ): Notification {
        ensureChannels()
        val text = if (cpuPercent != null && memoryPercent != null) {
            context.getString(
                R.string.monitor_notification_text,
                macName,
                Formatters.percent(cpuPercent),
                Formatters.percent(memoryPercent),
            )
        } else {
            context.getString(R.string.monitor_notification_waiting, macName)
        }
        return NotificationCompat.Builder(context, CHANNEL_MONITOR)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openMacIntent(macId, MONITOR_REQUEST_CODE))
            .addAction(
                android.R.drawable.ic_media_pause,
                context.getString(R.string.monitor_action_stop),
                stopIntent,
            )
            .build()
    }

    private fun notificationId(macId: String, event: AlertEvent): Int =
        notificationIdFor(macId, event.type)

    private fun openMacIntent(macId: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_MAC_ID, macId)
            putExtra(MainActivity.EXTRA_NAVIGATE, true)
        }
        return PendingIntent.getActivity(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun canPost(): Boolean {
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = context.checkSelfPermission(
                android.Manifest.permission.POST_NOTIFICATIONS,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    companion object {
        const val CHANNEL_CPU_MEMORY = "alert_cpu_memory"
        const val CHANNEL_DISK = "alert_disk"
        const val CHANNEL_BATTERY = "alert_battery"
        const val CHANNEL_CONNECTION = "alert_connection"
        const val CHANNEL_MONITOR = "monitor"
        const val MONITOR_NOTIFICATION_ID = 1001
        private const val NOTIFICATION_BASE = 2000
        private const val MONITOR_REQUEST_CODE = 900
        private const val MAX_DEDUPE_KEYS = 128

        /**
         * ID estável por (Mac, tipo) com faixa larga (20 bits do hash):
         * colisão entre Macs diferentes é rara, não 1 em 1024.
         */
        fun notificationIdFor(macId: String, type: AlertType): Int =
            NOTIFICATION_BASE +
                (macId.hashCode() and 0xFFFFF) * AlertType.values().size +
                type.ordinal
    }
}
