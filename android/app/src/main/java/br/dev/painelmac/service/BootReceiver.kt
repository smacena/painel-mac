package br.dev.painelmac.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import br.dev.painelmac.MainActivity
import br.dev.painelmac.PainelMacApp
import br.dev.painelmac.diagnostics.DiagLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Ao ligar o aparelho: religa o monitoramento se ele estava ligado (mesmo
 * sem modo painel) e abre o painel somente se o modo painel estiver
 * ligado. O Android só entrega BOOT_COMPLETED depois que o app foi
 * aberto uma vez. Se o sistema recusar o FGS no boot, o app religa ao
 * abrir (MainActivity) — a config continua ligada.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.Default).launch {
            try {
                val container = (appContext as PainelMacApp).container
                val settings = container.settingsStore.settings.first()
                if (settings.monitorService && settings.defaultMac != null) {
                    DiagLog.log("Boot: religando monitoramento")
                    MonitorService.start(appContext)
                }
                if (settings.panel.enabled && settings.defaultMac != null) {
                    DiagLog.log("Boot: abrindo modo painel")
                    val launch = Intent(appContext, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                        putExtra(MainActivity.EXTRA_OPEN_PANEL, true)
                    }
                    appContext.startActivity(launch)
                }
            } catch (error: Exception) {
                DiagLog.log("Boot: falha (${error.javaClass.simpleName})")
            } finally {
                pendingResult.finish()
            }
        }
    }
}
