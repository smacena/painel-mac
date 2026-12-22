package br.dev.painelmac.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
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

class StreamLeaseSelectorTest {

    @Test
    fun `tela manda no mac e servico assume quando ela libera`() {
        val service = StreamLease(StreamConsumer.SERVICE, "mac-a", 5)
        val dashboard = StreamLease(StreamConsumer.DASHBOARD, "mac-b", 1)
        assertEquals(
            dashboard,
            StreamLeaseSelector.effective(listOf(service, dashboard)),
        )
        // Liberar o dashboard não mata o stream: o serviço assume.
        assertEquals(service, StreamLeaseSelector.effective(listOf(service)))
        assertNull(StreamLeaseSelector.effective(emptyList()))
    }

    @Test
    fun `painel tem prioridade sobre dashboard e servico`() {
        val leases = listOf(
            StreamLease(StreamConsumer.SERVICE, "mac-a", 5),
            StreamLease(StreamConsumer.DASHBOARD, "mac-a", 1),
            StreamLease(StreamConsumer.PANEL, "mac-a", 30),
        )
        assertEquals(
            StreamConsumer.PANEL,
            StreamLeaseSelector.effective(leases)?.consumer,
        )
    }
}

class ReconnectCloseCodeTest {

    @Test
    fun `4429 e 1013 esperam bem mais que o backoff comum`() {
        assertEquals(30_000L, ReconnectPolicy.closeDelayMs(4429, 0))
        assertEquals(60_000L, ReconnectPolicy.closeDelayMs(1013, 1))
        assertEquals(120_000L, ReconnectPolicy.closeDelayMs(4429, 9))
        assertEquals(36_000L, ReconnectPolicy.closeDelayMs(4429, 0, 0.2))
    }

    @Test
    fun `codigo comum usa o backoff normal`() {
        assertEquals(1_000L, ReconnectPolicy.closeDelayMs(1006, 0))
        assertEquals(30_000L, ReconnectPolicy.rateLimitedDelayMs(0))
    }
}

class ReleaseTokenGateTest {

    @Test
    fun `graca nao apaga lease readquirido`() {
        val gate = ReleaseTokenGate<StreamConsumer>()
        val token = gate.issue(StreamConsumer.DASHBOARD)
        // Readquirir invalida o release pendente.
        gate.invalidate(StreamConsumer.DASHBOARD)
        assertFalse(gate.consume(StreamConsumer.DASHBOARD, token))
    }

    @Test
    fun `token vigente consome uma vez so`() {
        val gate = ReleaseTokenGate<StreamConsumer>()
        val first = gate.issue(StreamConsumer.PANEL)
        val second = gate.issue(StreamConsumer.PANEL)
        assertFalse(gate.consume(StreamConsumer.PANEL, first))
        assertTrue(gate.consume(StreamConsumer.PANEL, second))
        assertFalse(gate.consume(StreamConsumer.PANEL, second))
    }
}

class StreamConnectionKeyTest {

    private fun key(
        host: String = "mac.local",
        token: String = "token-a",
        tls: Boolean = false,
        fingerprint: String? = null,
        interval: Int = 1,
    ) = StreamConnectionKey.of(
        macId = "mac-1", host = host, port = 8765, token = token,
        tls = tls, tlsFingerprint = fingerprint, intervalSeconds = interval,
    )

    @Test
    fun `trocar host token ou tls muda a chave do mesmo mac`() {
        assertNotEquals(key(), key(host = "outro.local"))
        assertNotEquals(key(), key(token = "token-b"))
        assertNotEquals(key(), key(tls = true, fingerprint = "ab".repeat(32)))
        assertNotEquals(key(), key(interval = 5))
    }

    @Test
    fun `host e fingerprint normalizados nao mudam a chave`() {
        assertEquals(key(), key(host = "MAC.local"))
        assertEquals(
            key(tls = true, fingerprint = "AB".repeat(32)),
            key(tls = true, fingerprint = "ab:".repeat(32).dropLast(1)),
        )
    }
}
