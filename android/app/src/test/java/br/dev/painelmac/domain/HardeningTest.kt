package br.dev.painelmac.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Testes dos objetos de Hardening.kt (domínio puro). */
class SanitizeDomainTest {

    @Test
    fun `formatadores sobrevivem a NaN infinito e extremos`() {
        assertEquals("0", Formatters.percent(Double.NaN))
        assertEquals("0", Formatters.percent(Double.POSITIVE_INFINITY))
        assertEquals("0 B/s", Formatters.rate(Double.NaN))
        assertEquals("0 B/s", Formatters.rate(-5.0))
        assertTrue(Formatters.bytes(Long.MIN_VALUE).isNotEmpty())
        assertEquals(GaugeLevel.GREEN, Formatters.gaugeLevel(Double.NaN))
        assertEquals(0.0, Formatters.sanitizePercent(Double.NaN), 0.0)
        assertEquals(100.0, Formatters.sanitizePercent(250.0), 0.0)
    }

    @Test
    fun `reconexao com jitter NaN e tentativa negativa`() {
        assertEquals(1_000L, ReconnectPolicy.delayMs(0, Double.NaN))
        assertEquals(1_000L, ReconnectPolicy.httpDelayMs(-3))
        assertTrue(ReconnectPolicy.httpDelayMs(-3) >= 0)
        assertFalse(StaleThreshold.isStale(1_000L, 500L, 1_000L))
        assertTrue(
            StaleThreshold.thresholdMs(Long.MAX_VALUE) < Long.MAX_VALUE,
        )
    }

    @Test
    fun `chunk nao parte par de surrogates`() {
        val text = "a".repeat(7) + "😀" + "b".repeat(10)
        val chunks = ClipboardPanelLogic.chunkText(text, chunkSize = 8)
        assertEquals(text, chunks.joinToString(""))
        chunks.forEach { chunk ->
            assertFalse(chunk.last().isHighSurrogate())
            assertFalse(chunk.first().isLowSurrogate())
        }
    }
}

class DedupeTest {

    @Test
    fun `mantem primeira ocorrencia na ordem`() {
        val items = listOf(1 to "a", 2 to "b", 1 to "c", 3 to "d", 2 to "e")
        assertEquals(
            listOf(1 to "a", 2 to "b", 3 to "d"),
            Dedupe.by(items) { it.first },
        )
    }

    @Test
    fun `lista vazia e unitaria intactas`() {
        assertEquals(emptyList<Int>(), Dedupe.by(emptyList<Int>()) { it })
        assertEquals(listOf(7), Dedupe.by(listOf(7)) { it })
    }
}

class ThumbnailSizingTest {

    @Test
    fun `proporcao extrema nao decodifica inteira`() {
        val wide = ThumbnailSizing.sampleSize(100_000, 10)
        assertTrue(100_000 / wide <= ThumbnailSizing.MAX_DIMENSION)
        val tall = ThumbnailSizing.sampleSize(10, 100_000)
        assertTrue(100_000 / tall <= ThumbnailSizing.MAX_DIMENSION)
    }

    @Test
    fun `imagem pequena nao reduz e invalida devolve um`() {
        assertEquals(1, ThumbnailSizing.sampleSize(128, 128))
        assertEquals(1, ThumbnailSizing.sampleSize(0, 100))
        assertEquals(1, ThumbnailSizing.sampleSize(100, -1))
    }

    @Test
    fun `total de pixels limitado`() {
        val sample = ThumbnailSizing.sampleSize(4_096, 4_096)
        val width = (4_096 + sample - 1) / sample
        assertTrue(width * width <= ThumbnailSizing.MAX_PIXELS)
    }
}

class WidgetFreshnessTest {

    @Test
    fun `stale so depois do teto`() {
        val now = 10_000_000_000L
        assertFalse(WidgetFreshness.isStale(null, now))
        assertFalse(
            WidgetFreshness.isStale(now - 44L * 60 * 1000, now),
        )
        assertTrue(
            WidgetFreshness.isStale(now - 46L * 60 * 1000, now),
        )
        assertEquals(46L, WidgetFreshness.ageMinutes(now - 46L * 60 * 1000, now))
        assertEquals(0L, WidgetFreshness.ageMinutes(now + 60_000, now))
    }
}

class SettingsRetryPolicyTest {

    @Test
    fun `backoff cresce e tem teto sem loop quente`() {
        assertEquals(1_000L, SettingsRetryPolicy.delayMs(0))
        assertEquals(2_000L, SettingsRetryPolicy.delayMs(1))
        assertEquals(16_000L, SettingsRetryPolicy.delayMs(4))
        assertEquals(30_000L, SettingsRetryPolicy.delayMs(10))
        assertEquals(1_000L, SettingsRetryPolicy.delayMs(-3))
    }
}

class MacNameTest {

    @Test
    fun `renomear com quinhentos caracteres corta em oitenta`() {
        // Regressão N13: nome de 500 chars gravado cru fazia a leitura
        // descartar o Mac; cortado em 80 ele sobrevive ao recarregar.
        val cleaned = MacName.sanitize("a".repeat(500))
        assertEquals(80, cleaned.length)
        assertEquals(80, MacName.sanitizeInput("b".repeat(500)).length)
    }

    @Test
    fun `remove controle e apara sem esvaziar`() {
        assertEquals(
            "Mac do Sandro",
            MacName.sanitize("  Mac\u0000 do\u001f Sandro\u0007  "),
        )
        assertEquals("host.local", MacName.sanitize("   ", "host.local"))
        assertEquals("", MacName.sanitize("\u0001\u0002"))
        // Campo de texto: espaço entre palavras continua digitável.
        assertEquals("Mac do ", MacName.sanitizeInput("Mac do "))
    }
}

class PanelLockPolicyTest {

    @Test
    fun `showWhenLocked so com rota do painel visivel`() {
        assertTrue(
            PanelLockPolicy.showWhenLocked(
                panelEnabled = true,
                showWhenLockedSetting = true,
                panelRouteVisible = true,
            ),
        )
        // Sair do painel desativa, mesmo com modo painel ligado.
        assertFalse(
            PanelLockPolicy.showWhenLocked(
                panelEnabled = true,
                showWhenLockedSetting = true,
                panelRouteVisible = false,
            ),
        )
        assertFalse(
            PanelLockPolicy.showWhenLocked(
                panelEnabled = false,
                showWhenLockedSetting = true,
                panelRouteVisible = true,
            ),
        )
        assertFalse(
            PanelLockPolicy.showWhenLocked(
                panelEnabled = true,
                showWhenLockedSetting = false,
                panelRouteVisible = true,
            ),
        )
    }

    @Test
    fun `reconhece rota do painel`() {
        assertTrue(PanelLockPolicy.isPanelRoute("panel/{macId}"))
        assertFalse(PanelLockPolicy.isPanelRoute("devices"))
        assertFalse(PanelLockPolicy.isPanelRoute("panelSettings"))
        assertFalse(PanelLockPolicy.isPanelRoute(null))
    }
}
