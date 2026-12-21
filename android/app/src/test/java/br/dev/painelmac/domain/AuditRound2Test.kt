package br.dev.painelmac.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regressões da auditoria rodada 2 (domínio puro). */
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

class AlertReactivationTest {

    private fun sample(atMs: Long, cpu: Double = 95.0) = AlertSample(
        timestampMs = atMs,
        cpuPercent = cpu,
        memoryPercent = 10.0,
        swapPercent = 0.0,
        diskPercent = 10.0,
        batteryPercent = 90,
        batteryPlugged = true,
        connected = true,
    )

    @Test
    fun `desligar e religar zera o tempo acumulado`() {
        val engine = AlertEngine(AlertConfig(enabled = true))
        engine.evaluate(sample(0), quiet = false)
        engine.updateConfig(AlertConfig(enabled = false))
        engine.updateConfig(AlertConfig(enabled = true))
        // Sem reset, 61 s após o início dispararia de imediato.
        val events = engine.evaluate(
            sample(AlertEngine.CPU_MIN_MS + 1_000), quiet = false,
        )
        assertTrue(events.none { it.type == AlertType.CPU })
        val later = engine.evaluate(
            sample(2 * AlertEngine.CPU_MIN_MS + 1_000), quiet = false,
        )
        assertTrue(later.any { it.type == AlertType.CPU })
    }

    @Test
    fun `amostra NaN nao dispara nem trava`() {
        val engine = AlertEngine(AlertConfig(enabled = true))
        val events = engine.evaluate(
            sample(0, cpu = Double.NaN), quiet = false,
        )
        assertTrue(events.isEmpty())
        val later = engine.evaluate(
            sample(AlertEngine.CPU_MIN_MS + 1_000, cpu = Double.NaN),
            quiet = false,
        )
        assertTrue(later.isEmpty())
    }
}

class ClipboardSnapshotMergeTest {

    @Test
    fun `evento durante a carga nao some no snapshot`() {
        val merged = ClipboardSnapshotMerge.merge(
            server = listOf(1L, 2L),
            current = listOf(3L, 1L, 2L),
            idOf = { it },
            addedIds = setOf(3L),
            removedIds = emptySet(),
            cleared = false,
        )
        assertEquals(listOf(3L, 1L, 2L), merged)
    }

    @Test
    fun `remocao durante a carga nao ressuscita`() {
        val merged = ClipboardSnapshotMerge.merge(
            server = listOf(1L, 2L),
            current = listOf(1L),
            idOf = { it },
            addedIds = emptySet(),
            removedIds = setOf(2L),
            cleared = false,
        )
        assertEquals(listOf(1L), merged)
    }

    @Test
    fun `limpeza durante a carga so mantem evento posterior`() {
        val merged = ClipboardSnapshotMerge.merge(
            server = listOf(1L, 2L),
            current = listOf(4L),
            idOf = { it },
            addedIds = setOf(4L),
            removedIds = emptySet(),
            cleared = true,
        )
        assertEquals(listOf(4L), merged)
    }
}

class PairingParserRound2Test {

    @Test
    fun `parametro duplicado e recusado`() {
        val raw = "painelmac://pair?host=mac.local&host=outro.local" +
            "&port=8765&code=ABCD2345"
        assertNull(PairingParser.parse(raw))
    }
}
