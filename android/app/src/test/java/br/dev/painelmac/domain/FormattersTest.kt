package br.dev.painelmac.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class FormattersTest {

    @Test
    fun `bytes base 1024 com virgula decimal`() {
        assertEquals("512 B", Formatters.bytes(512))
        assertEquals("1,0 KB", Formatters.bytes(1024))
        assertEquals("1,5 GB", Formatters.bytes(1_610_612_736))
        assertEquals("16,0 GB", Formatters.bytes(17_179_869_184))
    }

    @Test
    fun `bytes base 1000`() {
        assertEquals("999 B", Formatters.bytes(999, ByteUnit.BASE_1000))
        assertEquals("1,5 GB", Formatters.bytes(1_500_000_000, ByteUnit.BASE_1000))
        assertEquals("1,0 KB", Formatters.bytes(1000, ByteUnit.BASE_1000))
    }

    @Test
    fun `taxa de rede`() {
        assertEquals("1,5 MB/s", Formatters.rate(1_572_864.0))
        assertEquals("0 B/s", Formatters.rate(0.0))
    }

    @Test
    fun `porcentagem com e sem casas`() {
        assertEquals("23", Formatters.percent(23.4))
        assertEquals("23,4", Formatters.percent(23.44, decimals = 1))
        assertEquals("100", Formatters.percent(99.6))
    }

    @Test
    fun `duracoes com no maximo duas unidades`() {
        assertEquals("45 s", Formatters.duration(45))
        assertEquals("12 min", Formatters.duration(12 * 60))
        assertEquals("4 h 12 min", Formatters.duration(4 * 3600 + 12 * 60))
        assertEquals("3 d 4 h", Formatters.duration(3 * 86_400 + 4 * 3600))
        assertEquals("2 d", Formatters.duration(2 * 86_400))
    }

    @Test
    fun `texto de bateria`() {
        assertEquals("Na tomada", Formatters.batteryText(80, true, null))
        assertEquals("Carregada", Formatters.batteryText(100, true, null))
        assertEquals("Carregada", Formatters.batteryText(99, true, 3600))
        assertEquals("Calculando…", Formatters.batteryText(50, false, null))
        assertEquals(
            "3 h 20 min restantes",
            Formatters.batteryText(50, false, 3 * 3600 + 20 * 60),
        )
    }

    @Test
    fun `tempo relativo`() {
        val now = 1_000_000_000L
        assertEquals("agora", Formatters.relativeTime(now - 10_000, now))
        assertEquals("2 min", Formatters.relativeTime(now - 120_000, now))
        assertEquals("1 h", Formatters.relativeTime(now - 3_600_000, now))
        assertEquals("ontem", Formatters.relativeTime(now - 90_000_000, now))
    }

    @Test
    fun `cores dos medidores e bateria invertida`() {
        assertEquals(GaugeLevel.GREEN, Formatters.gaugeLevel(69.9))
        assertEquals(GaugeLevel.YELLOW, Formatters.gaugeLevel(70.0))
        assertEquals(GaugeLevel.RED, Formatters.gaugeLevel(90.0))
        assertEquals(GaugeLevel.RED, Formatters.batteryLevel(10, false))
        assertEquals(GaugeLevel.YELLOW, Formatters.batteryLevel(25, false))
        assertEquals(GaugeLevel.GREEN, Formatters.batteryLevel(26, false))
        assertEquals(GaugeLevel.GREEN, Formatters.batteryLevel(5, true))
    }
}
