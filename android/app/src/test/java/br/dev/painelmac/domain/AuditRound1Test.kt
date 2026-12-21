package br.dev.painelmac.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regressões da auditoria rodada 1 (domínio puro). */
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

class AlertQuietBackOnlineTest {

    private fun sample(atMs: Long, connected: Boolean) = AlertSample(
        timestampMs = atMs,
        cpuPercent = 10.0,
        memoryPercent = 10.0,
        swapPercent = 0.0,
        diskPercent = 10.0,
        batteryPercent = 90,
        batteryPlugged = true,
        connected = connected,
    )

    @Test
    fun `horario silencioso tambem cala o voltou`() {
        val engine = AlertEngine(AlertConfig(offlineEnabled = true))
        engine.evaluate(sample(0, connected = true), quiet = false)
        engine.evaluate(sample(1_000, connected = false), quiet = false)
        val offline = engine.evaluate(
            sample(1_000 + AlertEngine.OFFLINE_MIN_MS, connected = false),
            quiet = false,
        )
        assertEquals(listOf(AlertType.OFFLINE), offline.map { it.type })
        // Voltou durante o silêncio: nenhum evento, e sem atraso depois.
        val backQuiet = engine.evaluate(
            sample(400_000, connected = true), quiet = true,
        )
        assertTrue(backQuiet.none { it.type == AlertType.BACK_ONLINE })
        val backLater = engine.evaluate(
            sample(500_000, connected = true), quiet = false,
        )
        assertTrue(backLater.none { it.type == AlertType.BACK_ONLINE })
    }

    @Test
    fun `voltou fora do silencio notifica`() {
        val engine = AlertEngine(AlertConfig(offlineEnabled = true))
        engine.evaluate(sample(0, connected = true), quiet = false)
        engine.evaluate(sample(1_000, connected = false), quiet = false)
        engine.evaluate(
            sample(1_000 + AlertEngine.OFFLINE_MIN_MS, connected = false),
            quiet = false,
        )
        val back = engine.evaluate(sample(400_000, connected = true), false)
        assertEquals(listOf(AlertType.BACK_ONLINE), back.map { it.type })
    }
}

class TlsFingerprintTest {

    @Test
    fun `aceita 64 hex com ou sem separadores`() {
        val hex = "0123456789abcdef".repeat(4)
        assertTrue(TlsFingerprint.isValid(hex))
        assertTrue(TlsFingerprint.isValid(hex.uppercase()))
        assertTrue(
            TlsFingerprint.isValid(
                hex.chunked(2).joinToString(":"),
            ),
        )
    }

    @Test
    fun `recusa vazio curto e nao hex`() {
        assertFalse(TlsFingerprint.isValid(null))
        assertFalse(TlsFingerprint.isValid(""))
        assertFalse(TlsFingerprint.isValid("abcd"))
        assertFalse(TlsFingerprint.isValid("g".repeat(64)))
    }

    @Test
    fun `qr tls sem fingerprint valido e recusado`() {
        val base = "painelmac://pair?host=mac.local&port=8765&code=ABCD2345"
        assertNull(PairingParser.parse("$base&tls=1"))
        assertNull(PairingParser.parse("$base&tls=1&fp=abcd"))
        val hex = "0123456789abcdef".repeat(4)
        val parsed = PairingParser.parse("$base&tls=1&fp=$hex")
        assertEquals(true, parsed?.tls)
        assertEquals(hex, parsed?.tlsFingerprint)
    }
}
