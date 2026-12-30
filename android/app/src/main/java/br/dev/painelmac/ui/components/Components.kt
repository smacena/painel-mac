package br.dev.painelmac.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import br.dev.painelmac.R
import br.dev.painelmac.domain.ConnectionState
import br.dev.painelmac.domain.Formatters
import br.dev.painelmac.domain.GaugeLevel
import br.dev.painelmac.ui.theme.GaugeGreen
import br.dev.painelmac.ui.theme.GaugeRed
import br.dev.painelmac.ui.theme.GaugeYellow

fun gaugeColor(level: GaugeLevel): Color = when (level) {
    GaugeLevel.GREEN -> GaugeGreen
    GaugeLevel.YELLOW -> GaugeYellow
    GaugeLevel.RED -> GaugeRed
}

fun percentColor(percent: Double): Color =
    gaugeColor(Formatters.gaugeLevel(percent))

/** Medidor circular de 270°, desenhado em Canvas, sem biblioteca. */
@Composable
fun GaugeView(
    percent: Double,
    label: String,
    subtitle: String,
    color: Color,
    modifier: Modifier = Modifier,
    size: Dp = 132.dp,
    peakPercent: Double? = null,
    animate: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    val clamped = Formatters.sanitizePercent(percent).toFloat()
    val animated by animateFloatAsState(
        targetValue = clamped,
        animationSpec = tween(durationMillis = if (animate) 200 else 0),
        label = "gauge",
    )
    val trackColor = MaterialTheme.colorScheme.surfaceVariant
    val peakColor = MaterialTheme.colorScheme.onSurface
    val description = stringResource(
        R.string.percent_accessibility, label, Formatters.percent(percent),
    )
    val boxModifier = modifier
        .size(size)
        .semantics { contentDescription = description }
        .then(
            if (onClick != null) {
                Modifier.clickable(role = Role.Button, onClick = onClick)
            } else {
                Modifier
            },
        )
    Box(modifier = boxModifier, contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.size(size)) {
            val strokeWidth = this.size.minDimension * 0.09f
            val inset = strokeWidth / 2 + 2f
            val arcSize = Size(
                this.size.width - inset * 2,
                this.size.height - inset * 2,
            )
            val topLeft = Offset(inset, inset)
            drawArc(
                color = trackColor,
                startAngle = 135f,
                sweepAngle = 270f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
            )
            drawArc(
                color = color,
                startAngle = 135f,
                sweepAngle = 270f * (animated / 100f),
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
            )
            // Marcador de pico da janela agregada.
            val peak = peakPercent?.let { Formatters.sanitizePercent(it) }
            if (peak != null && peak > percent + 0.5) {
                val angleRad = Math.toRadians(135.0 + 270.0 * peak / 100.0)
                val radius = arcSize.width / 2
                val center = Offset(
                    topLeft.x + radius, topLeft.y + radius,
                )
                val inner = Offset(
                    center.x + (radius - strokeWidth) *
                        kotlin.math.cos(angleRad).toFloat(),
                    center.y + (radius - strokeWidth) *
                        kotlin.math.sin(angleRad).toFloat(),
                )
                val outer = Offset(
                    center.x + (radius + strokeWidth * 0.4f) *
                        kotlin.math.cos(angleRad).toFloat(),
                    center.y + (radius + strokeWidth * 0.4f) *
                        kotlin.math.sin(angleRad).toFloat(),
                )
                drawLine(
                    color = peakColor,
                    start = inner,
                    end = outer,
                    strokeWidth = strokeWidth * 0.45f,
                    cap = StrokeCap.Round,
                )
            }
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 12.dp),
        ) {
            Text(
                text = stringResource(
                    R.string.percent_value, Formatters.percent(percent),
                ),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

data class ChartSeries(
    val values: List<Double>,
    val color: Color,
    val label: String,
)

/** Gráfico de linhas com área suave e grade leve, em Canvas. */
@Composable
fun LineChart(
    series: List<ChartSeries>,
    modifier: Modifier = Modifier,
    yMax: Double? = 100.0,
    height: Dp = 160.dp,
) {
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val description = series.joinToString(", ") { it.label }
    Column(modifier = modifier) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(height)
                .semantics { contentDescription = description },
        ) {
            val rawMax = yMax ?: series.maxOfOrNull { s ->
                s.values.filter { it.isFinite() }.maxOrNull() ?: 0.0
            } ?: 100.0
            val maxValue = if (rawMax.isFinite()) {
                rawMax.coerceIn(1.0, 1.0e15)
            } else {
                100.0
            }
            // Grade horizontal em 0/25/50/75/100%.
            for (step in 0..4) {
                val y = size.height - size.height * step / 4f
                drawLine(
                    color = gridColor,
                    start = Offset(0f, y),
                    end = Offset(size.width, y),
                    strokeWidth = 1f,
                )
            }
            for (item in series) {
                if (item.values.size < 2) continue
                val stepX = size.width / (item.values.size - 1)
                val points = item.values.mapIndexed { index, value ->
                    val safeValue = if (value.isFinite()) value else 0.0
                    val fraction = (safeValue / maxValue).coerceIn(0.0, 1.0)
                    Offset(
                        x = index * stepX,
                        y = size.height - (fraction * size.height).toFloat(),
                    )
                }
                val area = Path().apply {
                    moveTo(points.first().x, size.height)
                    points.forEach { lineTo(it.x, it.y) }
                    lineTo(points.last().x, size.height)
                    close()
                }
                drawPath(area, color = item.color.copy(alpha = 0.15f))
                val line = Path().apply {
                    moveTo(points.first().x, points.first().y)
                    points.drop(1).forEach { lineTo(it.x, it.y) }
                }
                drawPath(
                    line,
                    color = item.color,
                    style = Stroke(width = 3f, cap = StrokeCap.Round),
                )
            }
        }
        if (series.size > 1) {
            Spacer(modifier = Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                series.forEach { item ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Canvas(modifier = Modifier.size(10.dp)) {
                            drawCircle(color = item.color)
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = item.label,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun MetricCard(
    title: String,
    value: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: (@Composable () -> Unit)? = null,
) {
    Card(
        modifier = modifier.then(
            if (onClick != null) Modifier.clickable(onClick = onClick)
            else Modifier,
        ),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (content != null) {
                Spacer(modifier = Modifier.height(8.dp))
                content()
            }
        }
    }
}

@Composable
fun ConnectionChip(
    state: ConnectionState,
    modifier: Modifier = Modifier,
    certificateChanged: Boolean = false,
) {
    // Certificado mudado não é "Sem conexão": a saída é parear de novo.
    val (labelRes, color) = if (certificateChanged) {
        R.string.conn_certificate_changed to GaugeRed
    } else when (state) {
        ConnectionState.CONNECTED -> R.string.conn_connected to GaugeGreen
        ConnectionState.CONNECTING -> R.string.conn_connecting to GaugeYellow
        ConnectionState.STALE -> R.string.conn_stale to GaugeYellow
        ConnectionState.DISCONNECTED -> R.string.conn_disconnected to GaugeRed
        ConnectionState.UNAUTHORIZED -> R.string.conn_unauthorized to GaugeRed
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = color.copy(alpha = 0.15f),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Canvas(modifier = Modifier.size(8.dp)) { drawCircle(color = color) }
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = stringResource(labelRes),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
fun EmptyState(
    title: String,
    message: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (actionLabel != null && onAction != null) {
            Button(onClick = onAction) { Text(actionLabel) }
        }
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier.padding(top = 20.dp, bottom = 8.dp),
    )
}

@Composable
fun SwitchRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Switch(
            checked = checked,
            // A linha inteira é o toggle (um alvo só para acessibilidade).
            onCheckedChange = null,
            enabled = enabled,
        )
    }
}

@Composable
fun PercentBar(percent: Double, color: Color, modifier: Modifier = Modifier) {
    val track = MaterialTheme.colorScheme.surfaceVariant
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(8.dp),
    ) {
        val radius = size.height / 2
        drawRoundRect(
            color = track,
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(radius, radius),
        )
        val fraction = (Formatters.sanitizePercent(percent) / 100.0).toFloat()
        if (fraction > 0f) {
            drawRoundRect(
                color = color,
                size = Size(size.width * fraction, size.height),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(radius, radius),
            )
        }
    }
}
