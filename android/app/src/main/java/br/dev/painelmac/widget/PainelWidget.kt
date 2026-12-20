package br.dev.painelmac.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.background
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
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import br.dev.painelmac.MainActivity
import br.dev.painelmac.PainelMacApp
import br.dev.painelmac.R
import br.dev.painelmac.data.remote.ApiResult
import br.dev.painelmac.domain.Formatters
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first

private val KeyMacName = stringPreferencesKey("widget_mac_name")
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
    val cpu = prefs[KeyCpu]
    val memory = prefs[KeyMemory]
    val disk = prefs[KeyDisk]
    val status = prefs[KeyStatus]
    val updatedAt = prefs[KeyUpdatedAt]

    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .background(ColorProvider(Color(0xFF0B2E35)))
            .padding(12.dp)
            .clickable(actionStartActivity<MainActivity>()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = macName ?: context.getString(R.string.widget_title),
            style = TextStyle(
                color = ColorProvider(Color.White),
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            ),
            maxLines = 1,
        )
        Spacer(modifier = GlanceModifier.height(6.dp))
        if (cpu != null && memory != null && disk != null) {
            Row(modifier = GlanceModifier.fillMaxWidth()) {
                WidgetMetric(context.getString(R.string.metric_cpu), cpu)
                Spacer(modifier = GlanceModifier.width(12.dp))
                WidgetMetric(context.getString(R.string.metric_memory), memory)
                Spacer(modifier = GlanceModifier.width(12.dp))
                WidgetMetric(context.getString(R.string.metric_disk), disk)
            }
        } else {
            Text(
                text = status ?: context.getString(R.string.widget_no_connection),
                style = TextStyle(
                    color = ColorProvider(Color(0xFFB9D6DB)),
                    fontSize = 13.sp,
                ),
                maxLines = 2,
            )
        }
        if (updatedAt != null) {
            Spacer(modifier = GlanceModifier.height(4.dp))
            Text(
                text = context.getString(R.string.widget_updated_at, updatedAt),
                style = TextStyle(
                    color = ColorProvider(Color(0xFF8FB4BA)),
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
}

class WidgetUpdateWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? PainelMacApp ?: return Result.success()
        val container = app.container
        val settings = container.settingsStore.settings.first()
        val mac = settings.defaultMac
        val widget = PainelWidget()
        val glanceIds = try {
            androidx.glance.appwidget.GlanceAppWidgetManager(applicationContext)
                .getGlanceIds(PainelWidget::class.java)
        } catch (error: Exception) {
            emptyList()
        }
        if (glanceIds.isEmpty()) return Result.success()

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
                            this[KeyCpu] = percentText(stats.displayCpuPercent)
                            this[KeyMemory] = percentText(stats.memory.percent)
                            this[KeyDisk] = percentText(
                                stats.primaryDisk?.percent ?: 0.0,
                            )
                            remove(KeyStatus)
                            this[KeyUpdatedAt] = time
                        }
                    }
                    widget.update(applicationContext, glanceId)
                }
            }
            else -> {
                glanceIds.forEach { glanceId ->
                    updateAppWidgetState(
                        applicationContext,
                        PreferencesGlanceStateDefinition,
                        glanceId,
                    ) { prefs ->
                        prefs.toMutablePreferences().apply {
                            this[KeyMacName] = mac.name
                            remove(KeyCpu)
                            remove(KeyMemory)
                            remove(KeyDisk)
                            this[KeyStatus] = applicationContext
                                .getString(R.string.widget_no_connection)
                        }
                    }
                    widget.update(applicationContext, glanceId)
                }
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

        fun enqueue(context: Context) {
            val request = PeriodicWorkRequestBuilder<WidgetUpdateWorker>(
                15, TimeUnit.MINUTES,
            )
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request,
            )
            val immediate = OneTimeWorkRequestBuilder<WidgetUpdateWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .build()
            WorkManager.getInstance(context).enqueue(immediate)
        }
    }
}
