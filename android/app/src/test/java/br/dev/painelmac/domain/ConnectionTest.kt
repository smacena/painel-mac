package br.dev.painelmac.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconnectPolicyTest {

    @Test
    fun `sequencia de esperas e teto`() {
        assertEquals(1_000L, ReconnectPolicy.delayMs(0))
        assertEquals(2_000L, ReconnectPolicy.delayMs(1))
        assertEquals(4_000L, ReconnectPolicy.delayMs(2))
        assertEquals(8_000L, ReconnectPolicy.delayMs(3))
        assertEquals(15_000L, ReconnectPolicy.delayMs(4))
        assertEquals(15_000L, ReconnectPolicy.delayMs(20))
    }

    @Test
    fun `variacao de vinte por cento`() {
        assertEquals(1_200L, ReconnectPolicy.delayMs(0, 0.2))
        assertEquals(800L, ReconnectPolicy.delayMs(0, -0.2))
        // Fora da faixa é limitado.
        assertEquals(1_200L, ReconnectPolicy.delayMs(0, 5.0))
    }

    @Test
    fun `http tem teto de sessenta segundos`() {
        assertEquals(1_000L, ReconnectPolicy.httpDelayMs(0))
        assertEquals(32_000L, ReconnectPolicy.httpDelayMs(5))
        assertEquals(60_000L, ReconnectPolicy.httpDelayMs(6))
        assertEquals(60_000L, ReconnectPolicy.httpDelayMs(30))
    }
}

class StaleThresholdTest {

    @Test
    fun `limite e o maior entre cinco segundos e duas vezes e meia o intervalo`() {
        assertEquals(5_000L, StaleThreshold.thresholdMs(1_000))
        assertEquals(5_000L, StaleThreshold.thresholdMs(2_000))
        assertEquals(25_000L, StaleThreshold.thresholdMs(10_000))
        assertEquals(300_000L, StaleThreshold.thresholdMs(120_000))
    }

    @Test
    fun `atualizacao lenta nao vira stale indevidamente`() {
        // Intervalo ocioso de 120 s: 200 s sem mensagem ainda é normal.
        assertFalse(StaleThreshold.isStale(0L, 200_000L, 120_000L))
        assertTrue(StaleThreshold.isStale(0L, 300_000L, 120_000L))
    }
}

class DashboardStateMachineTest {

    @Test
    fun `transicoes connecting connected stale disconnected`() {
        val machine = ConnectionStateMachine()
        machine.onConnecting()
        assertEquals(ConnectionState.CONNECTING, machine.state)
        machine.onMessage(nowMs = 1_000)
        assertEquals(ConnectionState.CONNECTED, machine.state)
        assertTrue(machine.hasConnectedOnce)
        assertEquals(
            ConnectionState.CONNECTED, machine.onTick(5_000, 1_000),
        )
        assertEquals(
            ConnectionState.STALE, machine.onTick(6_000, 1_000),
        )
        machine.onMessage(nowMs = 7_000)
        assertEquals(ConnectionState.CONNECTED, machine.state)
        assertTrue(machine.onClosed(1006))
        assertEquals(ConnectionState.DISCONNECTED, machine.state)
    }

    @Test
    fun `unauthorized nao reconecta`() {
        val machine = ConnectionStateMachine()
        machine.onConnecting()
        assertFalse(machine.onClosed(4401))
        assertEquals(ConnectionState.UNAUTHORIZED, machine.state)
        machine.onConnecting()
        assertEquals(ConnectionState.UNAUTHORIZED, machine.state)
        assertFalse(machine.onFailure())
    }

    @Test
    fun `falha reconecta e zera apos sucesso`() {
        val machine = ConnectionStateMachine()
        assertTrue(machine.onFailure())
        assertEquals(1, machine.reconnectAttempt)
        machine.onMessage(nowMs = 10_000)
        assertEquals(0, machine.reconnectAttempt)
    }
}
