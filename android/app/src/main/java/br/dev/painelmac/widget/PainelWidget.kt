package br.dev.painelmac.widget

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.background
import androidx.glance.LocalSize
import androidx.glance.currentState
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.width
import androidx.glance.state.PreferencesGlanceStateDefinition
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import br.dev.painelmac.MainActivity
import br.dev.painelmac.PainelMacApp
import br.dev.painelmac.R
import br.dev.painelmac.data.remote.ApiResult
import br.dev.painelmac.domain.Formatters
import br.dev.painelmac.domain.WidgetFreshness
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private val KeyMacName = stringPreferencesKey("widget_mac_name")
private val KeyMacId = stringPreferencesKey("widget_mac_id")
private val KeyUpdatedAtMs = longPreferencesKey("widget_updated_at_ms")
private val KeyCpu = stringPreferencesKey("widget_cpu")
private val KeyMemory = stringPreferencesKey("widget_memory")
private val KeyDisk = stringPreferencesKey("widget_disk")
private val KeyStatus = stringPreferencesKey("widget_status")
private val KeyUpdatedAt = stringPreferencesKey("widget_updated_at")

/**
 * Widget opcional 2x1/4x2 com CPU, memória e disco do Mac padrão.
 * O Fire OS pode não oferecer widgets; nada aqui pode atrapalhar o app.
 */
class PainelWidget : GlanceAppWidget() {
    override val stateDefinition = PreferencesGlanceStateDefinition

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            WidgetContent(context)
        }
    }
}

@Composable
private fun WidgetContent(context: Context) {
    val prefs = currentState<Preferences>()
    val macName = prefs[KeyMacName]
    val macId = prefs[KeyMacId]
    val cpu = prefs[KeyCpu]
    val memory = prefs[KeyMemory]
    val disk = prefs[KeyDisk]
    val status = prefs[KeyStatus]
    val updatedAt = prefs[KeyUpdatedAt]
    val updatedAtMs = prefs[KeyUpdatedAtMs]
    val nowMs = System.currentTimeMillis()
    val stale = WidgetFreshness.isStale(updatedAtMs, nowMs)
    val ageText = updatedAtMs?.let {
        Formatters.duration(WidgetFreshness.ageMinutes(it, nowMs) * 60)
    }
    val hasMetrics = cpu != null && memory != null && disk != null
    // 2x1 (altura mínima) não cabe título + métricas + horário: layout
    // compacto de duas linhas, sem clipar.
    val compact = LocalSize.current.height < 90.dp
    val openIntent = Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_ACTIVITY_SINGLE_TOP
        putExtra(MainActivity.EXTRA_NAVIGATE, true)
        if (!macId.isNullOrBlank()) {
            putExtra(MainActivity.EXTRA_MAC_ID, macId)
        }
    }

    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .background(ColorProvider(Color(0xFF0B2E35)))
            .padding(if (compact) 8.dp else 12.dp)
            .clickable(actionStartActivity(openIntent)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = macName ?: context.getString(R.string.widget_title),
            style = TextStyle(
                color = ColorProvider(Color.White),
                fontSize = if (compact) 13.sp else 15.sp,
                fontWeight = FontWeight.Bold,
            ),
            maxLines = 1,
        )
        Spacer(modifier = GlanceModifier.height(if (compact) 2.dp else 6.dp))
        if (compact) {
            Text(
                text = when {
                    hasMetrics -> {
                        val metrics = context.getString(
                            R.string.metric_cpu,
                        ) + " " + cpu + " · " +
                            context.getString(R.string.metric_memory) +
                            " " + memory + " · " +
                            context.getString(R.string.metric_disk) +
                            " " + disk
                        if (stale && ageText != null) {
                            context.getString(
                                R.string.widget_age, ageText,
                            ) + " · " + metrics
                        } else {
                            metrics
                        }
                    }
                    stale && ageText != null -> context.getString(
                        R.string.widget_stale_age, ageText,
                    )
                    else -> status
                        ?: context.getString(R.string.widget_no_connection)
                },
                style = TextStyle(
                    color = ColorProvider(
                        if (stale) Color(0xFFFFC98A) else Color(0xFFB9D6DB),
                    ),
                    fontSize = 12.sp,
                ),
                maxLines = 1,
            )
            return@Column
        }
        // hasMetrics já exige os três não-nulos; a checagem evita !! e, se um
        // dia a condição mudar, cai no ramo de status em vez de crashar.
        val metrics = if (cpu != null && memory != null && disk != null) {
            Triple(cpu, memory, disk)
        } else {
            null
        }
        if (metrics != null) {
            Row(modifier = GlanceModifier.fillMaxWidth()) {
                WidgetMetric(
                    context.getString(R.string.metric_cpu), metrics.first,
                )
                Spacer(modifier = GlanceModifier.width(12.dp))
                WidgetMetric(
                    context.getString(R.string.metric_memory), metrics.second,
                )
                Spacer(modifier = GlanceModifier.width(12.dp))
                WidgetMetric(
                    context.getString(R.string.metric_disk), metrics.third,
                )
            }
        } else {
            Text(
                text = when {
                    stale && ageText != null -> context.getString(
                        R.string.widget_stale_age, ageText,
                    )
                    stale -> context.getString(R.string.widget_stale)
                    else -> status
                        ?: context.getString(R.string.widget_no_connection)
                },
                style = TextStyle(
                    color = ColorProvider(Color(0xFFB9D6DB)),
                    fontSize = 13.sp,
                ),
                maxLines = 2,
            )
        }
        // Dado velho (ou última atualização falhou) nunca parece atual:
        // a idade aparece junto, em destaque quando stale.
        val footer = when {
            stale && ageText != null -> context.getString(
                R.string.widget_stale_age, ageText,
            )
            status != null && hasMetrics && ageText != null ->
                status + " · " + context.getString(
                    R.string.widget_age, ageText,
                )
            updatedAt != null -> context.getString(
                R.string.widget_updated_at, updatedAt,
            )
            else -> null
        }
        if (footer != null) {
            Spacer(modifier = GlanceModifier.height(4.dp))
            Text(
                text = footer,
                style = TextStyle(
                    color = ColorProvider(
                        if (stale) Color(0xFFFFC98A) else Color(0xFF8FB4BA),
                    ),
                    fontSize = 11.sp,
                ),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun WidgetMetric(label: String, value: String) {
    Column {
        Text(
            text = label,
            style = TextStyle(
                color = ColorProvider(Color(0xFF8FB4BA)),
                fontSize = 11.sp,
            ),
            maxLines = 1,
        )
        Text(
            text = value,
            style = TextStyle(
                color = ColorProvider(Color.White),
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            ),
            maxLines = 1,
        )
    }
}

class PainelWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = PainelWidget()

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        WidgetUpdateWorker.enqueue(context)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        WidgetUpdateWorker.cancel(context)
    }
}

class WidgetUpdateWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        // Sem widget na tela, nem lê configuração nem toca a rede.
        val glanceIds = try {
            androidx.glance.appwidget.GlanceAppWidgetManager(applicationContext)
                .getGlanceIds(PainelWidget::class.java)
        } catch (error: Exception) {
            emptyList()
        }
        if (glanceIds.isEmpty()) return Result.success()
        val app = applicationContext as? PainelMacApp ?: return Result.success()
        val container = app.container
        val settings = container.settingsStore.settings.first()
        val mac = settings.defaultMac
        val widget = PainelWidget()

        if (mac == null) {
            glanceIds.forEach { glanceId ->
                updateAppWidgetState(
                    applicationContext,
                    PreferencesGlanceStateDefinition,
                    glanceId,
                ) { prefs ->
                    prefs.toMutablePreferences().apply {
                        remove(KeyCpu)
                        remove(KeyMemory)
                        remove(KeyDisk)
                        remove(KeyMacName)
                        remove(KeyMacId)
                        remove(KeyUpdatedAt)
                        remove(KeyUpdatedAtMs)
                        this[KeyStatus] = applicationContext
                            .getString(R.string.widget_no_mac)
                    }
                }
                widget.update(applicationContext, glanceId)
            }
            return Result.success()
        }

        when (val result = container.apiClient.stats(mac)) {
            is ApiResult.Success -> {
                val stats = result.data
                val time = SimpleDateFormat("HH:mm", Locale("pt", "BR"))
                    .format(Date())
                glanceIds.forEach { glanceId ->
                    updateAppWidgetState(
                        applicationContext,
                        PreferencesGlanceStateDefinition,
                        glanceId,
                    ) { prefs ->
                        prefs.toMutablePreferences().apply {
                            this[KeyMacName] = mac.name
                            this[KeyMacId] = mac.id
                            this[KeyCpu] = percentText(stats.displayCpuPercent)
                            this[KeyMemory] = percentText(stats.memory.percent)
                            this[KeyDisk] = percentText(
                                stats.primaryDisk?.percent ?: 0.0,
                            )
                            remove(KeyStatus)
                            this[KeyUpdatedAt] = time
                            this[KeyUpdatedAtMs] =
                                System.currentTimeMillis()
                        }
                    }
                    widget.update(applicationContext, glanceId)
                }
            }
            else -> {
                // Erro transitório mantém os últimos dados (com o horário
                // deles; a UI marca stale). Só erro definitivo limpa.
                val definitive = result is ApiResult.Unauthorized ||
                    result is ApiResult.NotFound ||
                    result is ApiResult.Disabled ||
                    (result is ApiResult.NetworkError && result.configError)
                glanceIds.forEach { glanceId ->
                    updateAppWidgetState(
                        applicationContext,
                        PreferencesGlanceStateDefinition,
                        glanceId,
                    ) { prefs ->
                        prefs.toMutablePreferences().apply {
                            this[KeyMacName] = mac.name
                            this[KeyMacId] = mac.id
                            if (definitive) {
                                remove(KeyCpu)
                                remove(KeyMemory)
                                remove(KeyDisk)
                                remove(KeyUpdatedAt)
                                remove(KeyUpdatedAtMs)
                            }
                            this[KeyStatus] = applicationContext.getString(
                                if (result is ApiResult.NetworkError &&
                                    result.certificateChanged
                                ) {
                                    R.string.conn_certificate_changed
                                } else {
                                    R.string.widget_no_connection
                                },
                            )
                        }
                    }
                    widget.update(applicationContext, glanceId)
                }
                if (!definitive) return Result.retry()
            }
        }
        return Result.success()
    }

    private fun percentText(value: Double): String =
        applicationContext.getString(
            R.string.percent_value, Formatters.percent(value),
        )

    companion object {
        private const val WORK_NAME = "painelmac_widget_update"

        /**
         * Só o periódico de 15 min, e só se houver widget na tela. Nada de
         * OneTime a cada processo que nasce (IME, serviço, boot...).
         */
        fun enqueue(context: Context) {
            // Widget é opcional: nenhuma exceção aqui pode derrubar o
            // processo (nem a síncrona, nem a da coroutine lançada).
            try {
                val appContext = context.applicationContext
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val glanceIds = try {
                            androidx.glance.appwidget
                                .GlanceAppWidgetManager(appContext)
                                .getGlanceIds(PainelWidget::class.java)
                        } catch (error: Exception) {
                            // Erro transitório ao listar widgets não
                            // cancela o trabalho periódico.
                            return@launch
                        }
                        if (glanceIds.isEmpty()) {
                            WorkManager.getInstance(appContext)
                                .cancelUniqueWork(WORK_NAME)
                            return@launch
                        }
                        val request =
                            PeriodicWorkRequestBuilder<WidgetUpdateWorker>(
                                15, TimeUnit.MINUTES,
                            )
                                .setConstraints(
                                    Constraints.Builder()
                                        .setRequiredNetworkType(
                                            NetworkType.CONNECTED,
                                        )
                                        .build(),
                                )
                                .build()
                        WorkManager.getInstance(appContext)
                            .enqueueUniquePeriodicWork(
                                WORK_NAME,
                                ExistingPeriodicWorkPolicy.KEEP,
                                request,
                            )
                    } catch (error: Exception) {
                        // WorkManager indisponível neste aparelho.
                    }
                }
            } catch (error: Exception) {
                // Idem: o app continua sem widget.
            }
        }

        fun cancel(context: Context) {
            try {
                WorkManager.getInstance(context.applicationContext)
                    .cancelUniqueWork(WORK_NAME)
            } catch (error: Exception) {
                // Widget opcional; nada a fazer.
            }
        }
    }
}
