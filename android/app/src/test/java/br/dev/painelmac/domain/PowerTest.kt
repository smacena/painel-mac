package br.dev.painelmac.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerProfileSelectorTest {

    @Test
    fun `na tomada e bateria alta sempre visivel em maxima economia`() {
        val plugged = PowerProfileSelector.selectAuto(30, true, null)
        assertEquals(PowerProfile.MAX_ECONOMY, plugged.profile)
        assertEquals(DisplayMode.ALWAYS_VISIBLE, plugged.displayMode)

        val high = PowerProfileSelector.selectAuto(80, false, null)
        assertEquals(PowerProfile.MAX_ECONOMY, high.profile)
        assertEquals(DisplayMode.ALWAYS_VISIBLE, high.displayMode)
    }

    @Test
    fun `faixas de bateria forcam sob demanda`() {
        val mid = PowerProfileSelector.selectAuto(40, false, null)
        assertEquals(DisplayMode.ON_DEMAND, mid.displayMode)
        assertEquals(60, mid.screenOnSeconds)

        val low = PowerProfileSelector.selectAuto(15, false, null)
        assertEquals(DisplayMode.ON_DEMAND, low.displayMode)
        assertEquals(15, low.screenOnSeconds)
    }

    @Test
    fun `protecao em oito por cento ou menos fora da tomada`() {
        val protection = PowerProfileSelector.selectAuto(8, false, null)
        assertEquals(PowerProfile.PROTECTION, protection.profile)
        // Na tomada não entra em proteção.
        val plugged = PowerProfileSelector.selectAuto(5, true, null)
        assertEquals(PowerProfile.MAX_ECONOMY, plugged.profile)
    }

    @Test
    fun `margem de tres pontos evita alternancia`() {
        val onDemand = PowerProfileSelector.selectAuto(50, false, null)
        assertEquals(DisplayMode.ON_DEMAND, onDemand.displayMode)
        // Subiu para 52: continua sob demanda até passar de 53.
        val still = PowerProfileSelector.selectAuto(52, false, onDemand)
        assertEquals(DisplayMode.ON_DEMAND, still.displayMode)
        val released = PowerProfileSelector.selectAuto(54, false, onDemand)
        assertEquals(DisplayMode.ALWAYS_VISIBLE, released.displayMode)

        val protection = PowerProfileSelector.selectAuto(8, false, null)
        val stillProtection =
            PowerProfileSelector.selectAuto(11, false, protection)
        assertEquals(PowerProfile.PROTECTION, stillProtection.profile)
        val out = PowerProfileSelector.selectAuto(12, false, protection)
        assertEquals(PowerProfile.MAX_ECONOMY, out.profile)
    }

    @Test
    fun `escolha manual desliga o automatico`() {
        val selection = PowerProfileSelector.resolve(
            profileChoice = PowerProfileChoice.REALTIME,
            displayChoice = DisplayModeChoice.ALWAYS_VISIBLE,
            configuredScreenOnSeconds = 90,
            batteryPercent = 10,
            plugged = false,
            previous = null,
        )
        assertEquals(PowerProfile.REALTIME, selection.profile)
        assertEquals(DisplayMode.ALWAYS_VISIBLE, selection.displayMode)
        assertEquals(90, selection.screenOnSeconds)
    }
}

class DisplayModeTest {

    @Test
    fun `modo manual prevalece sobre o automatico`() {
        val selection = PowerProfileSelector.resolve(
            profileChoice = PowerProfileChoice.AUTO,
            displayChoice = DisplayModeChoice.ON_DEMAND,
            configuredScreenOnSeconds = 45,
            batteryPercent = 100,
            plugged = true,
            previous = null,
        )
        assertEquals(DisplayMode.ON_DEMAND, selection.displayMode)
        assertEquals(45, selection.screenOnSeconds)
    }
}

class PollingSchedulerTest {

    @Test
    fun `intervalos ativo e ocioso por perfil`() {
        assertEquals(
            2, PollingScheduler.intervalSeconds(PowerProfile.REALTIME, true, false),
        )
        assertEquals(
            5, PollingScheduler.intervalSeconds(PowerProfile.REALTIME, false, false),
        )
        assertEquals(
            10, PollingScheduler.intervalSeconds(PowerProfile.ECONOMY, true, false),
        )
        assertEquals(
            120,
            PollingScheduler.intervalSeconds(PowerProfile.MAX_ECONOMY, false, false),
        )
        assertEquals(
            0, PollingScheduler.intervalSeconds(PowerProfile.PROTECTION, true, false),
        )
    }

    @Test
    fun `websocket abaixo de dez segundos e http acima`() {
        assertEquals(
            PollingScheduler.Transport.WEBSOCKET, PollingScheduler.transport(2),
        )
        assertEquals(
            PollingScheduler.Transport.WEBSOCKET, PollingScheduler.transport(9),
        )
        assertEquals(
            PollingScheduler.Transport.HTTP, PollingScheduler.transport(10),
        )
        assertEquals(
            PollingScheduler.Transport.HTTP, PollingScheduler.transport(120),
        )
        assertEquals(
            PollingScheduler.Transport.NONE, PollingScheduler.transport(0),
        )
    }

    @Test
    fun `ativo por trinta segundos apos o toque`() {
        assertTrue(PollingScheduler.isActive(1_000, 20_000))
        assertFalse(PollingScheduler.isActive(1_000, 31_000))
        assertFalse(PollingScheduler.isActive(null, 31_000))
    }

    @Test
    fun `noturno forca maxima economia e brilho minimo`() {
        assertEquals(
            120,
            PollingScheduler.intervalSeconds(PowerProfile.REALTIME, false, true),
        )
        assertEquals(
            0.01f,
            PollingScheduler.brightness(PowerProfile.REALTIME, true, true),
            0.0001f,
        )
        assertTrue(PollingScheduler.isNight(23, true, 23, 7))
        assertTrue(PollingScheduler.isNight(3, true, 23, 7))
        assertFalse(PollingScheduler.isNight(12, true, 23, 7))
        assertFalse(PollingScheduler.isNight(23, false, 23, 7))
    }
}
