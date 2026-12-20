package br.dev.painelmac.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import br.dev.painelmac.data.local.ThemeMode

// Esquema fixo azul-petróleo para API < 31; Material You quando disponível.
private val LightColors = lightColorScheme(
    primary = Color(0xFF0E5A66),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFC7E8EC),
    onPrimaryContainer = Color(0xFF06323A),
    secondary = Color(0xFF2F6F5E),
    tertiary = Color(0xFF8A6D1F),
    background = Color(0xFFF7FAFA),
    surface = Color.White,
    onBackground = Color(0xFF12282C),
    onSurface = Color(0xFF12282C),
    error = Color(0xFFB3261E),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF7FD1DE),
    onPrimary = Color(0xFF06323A),
    primaryContainer = Color(0xFF0E4A54),
    onPrimaryContainer = Color(0xFFC7E8EC),
    secondary = Color(0xFF8FD0BC),
    tertiary = Color(0xFFE3C878),
    background = Color(0xFF0E1517),
    surface = Color(0xFF162124),
    onBackground = Color(0xFFDCE9EB),
    onSurface = Color(0xFFDCE9EB),
    error = Color(0xFFF2B8B5),
)

val GaugeGreen = Color(0xFF2E9E5B)
val GaugeYellow = Color(0xFFE0A800)
val GaugeRed = Color(0xFFD64541)
val ChartCpu = Color(0xFF0E7C8C)
val ChartMemory = Color(0xFF7C4DBD)
val ChartUp = Color(0xFF2E9E5B)
val ChartDown = Color(0xFF1565C0)

@Composable
fun PainelMacTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    content: @Composable () -> Unit,
) {
    val dark = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val context = LocalContext.current
    val colors = if (Build.VERSION.SDK_INT >= 31) {
        if (dark) dynamicDarkColorScheme(context)
        else dynamicLightColorScheme(context)
    } else {
        if (dark) DarkColors else LightColors
    }
    MaterialTheme(colorScheme = colors, content = content)
}
