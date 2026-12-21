package br.dev.painelmac.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regressões da auditoria rodada 3 (domínio puro). */

class DedupeRound3Test {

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

class ThumbnailSizingRound3Test {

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

class AlertThresholdsRound3Test {

    @Test
    fun `threshold corrompido fora da faixa e clampado`() {
        val clamped = AlertThresholds.clamp(
            AlertConfig(
                cpuThreshold = 1_000.0,
                memoryThreshold = -5.0,
                swapThreshold = Double.NaN,
                diskThreshold = 100.0,
                batteryThreshold = 90.0,
            ),
        )
        assertEquals(100.0, clamped.cpuThreshold, 0.0)
        assertEquals(50.0, clamped.memoryThreshold, 0.0)
        assertEquals(80.0, clamped.swapThreshold, 0.0)
        assertEquals(99.0, clamped.diskThreshold, 0.0)
        assertEquals(50.0, clamped.batteryThreshold, 0.0)
    }

    @Test
    fun `threshold valido intacto`() {
        val config = AlertConfig(cpuThreshold = 75.0, batteryThreshold = 15.0)
        assertEquals(config, AlertThresholds.clamp(config))
    }
}

class HostValidationRound3Test {

    @Test
    fun `hosts validos`() {
        assertTrue(PairingParser.isValidHost("macbook.local"))
        assertTrue(PairingParser.isValidHost("192.168.0.10"))
        assertTrue(PairingParser.isValidHost("10.0.0.1"))
        assertTrue(PairingParser.isValidHost("::1"))
        assertTrue(PairingParser.isValidHost("[fe80::1]"))
        assertTrue(PairingParser.isValidHost("2001:db8::ffff:192.168.0.1"))
        assertTrue(PairingParser.isValidHost("mac-1.casa.local."))
    }

    @Test
    fun `hosts que o okhttp rejeita ou interpreta diferente`() {
        assertFalse(PairingParser.isValidHost("mac_book.local"))
        assertFalse(PairingParser.isValidHost("mac book.local"))
        assertFalse(PairingParser.isValidHost("mac.local:8765"))
        assertFalse(PairingParser.isValidHost("192.168.001.1"))
        assertFalse(PairingParser.isValidHost("999.168.0.1"))
        assertFalse(PairingParser.isValidHost("2130706433"))
        assertFalse(PairingParser.isValidHost("0x7f.0.0.1"))
        assertFalse(PairingParser.isValidHost("-mac.local"))
        assertFalse(PairingParser.isValidHost("mac-.local"))
        assertFalse(PairingParser.isValidHost("mac..local"))
        assertFalse(PairingParser.isValidHost("fe80::1%eth0"))
        assertFalse(PairingParser.isValidHost("[::1"))
        assertFalse(PairingParser.isValidHost("::1::2"))
        assertFalse(PairingParser.isValidHost("a/b"))
        assertFalse(PairingParser.isValidHost("a?b"))
        assertFalse(PairingParser.isValidHost(""))
    }
}

class PairingTlsRound3Test {

    private val fingerprint = "a".repeat(64)
    private val base =
        "painelmac://pair?host=mac.local&port=8765&code=ABCD2345"

    @Test
    fun `tls valido com fingerprint valido`() {
        val parsed = PairingParser.parse("$base&tls=1&fp=$fingerprint")
        assertTrue(parsed?.tls == true)
        assertEquals(fingerprint, parsed?.tlsFingerprint)
    }

    @Test
    fun `tls invalido nao degrada para http`() {
        assertNull(PairingParser.parse("$base&tls=2&fp=$fingerprint"))
        assertNull(PairingParser.parse("$base&tls=sim&fp=$fingerprint"))
        assertNull(PairingParser.parse("$base&tls=1&fp=xyz"))
        assertNull(PairingParser.parse("$base&tls=1"))
        // Fingerprint sem TLS ligado é ambíguo: recusa.
        assertNull(PairingParser.parse("$base&fp=$fingerprint"))
        assertNull(PairingParser.parse("$base&tls=0&fp=$fingerprint"))
    }

    @Test
    fun `sem tls e sem fingerprint continua http`() {
        val parsed = PairingParser.parse(base)
        assertTrue(parsed?.tls == false)
        assertNull(parsed?.tlsFingerprint)
    }
}

class WidgetFreshnessRound3Test {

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

class TextEditingRound3Test {

    @Test
    fun `backspace nao parte surrogate`() {
        assertEquals(2, TextEditing.backspaceLength("a\uD83D\uDE00"))
        assertEquals(1, TextEditing.backspaceLength("ab"))
        assertEquals(1, TextEditing.backspaceLength(""))
        assertEquals(1, TextEditing.backspaceLength(null))
    }
}

class SettingsRetryRound3Test {

    @Test
    fun `backoff cresce e tem teto sem loop quente`() {
        assertEquals(1_000L, SettingsRetryPolicy.delayMs(0))
        assertEquals(2_000L, SettingsRetryPolicy.delayMs(1))
        assertEquals(16_000L, SettingsRetryPolicy.delayMs(4))
        assertEquals(30_000L, SettingsRetryPolicy.delayMs(10))
        assertEquals(1_000L, SettingsRetryPolicy.delayMs(-3))
    }
}

class AlertGraceRound3Test {

    private fun sample(
        atMs: Long,
        cpu: Double = 10.0,
        disk: Double = 10.0,
        battery: Int = 90,
        plugged: Boolean = true,
    ) = AlertSample(
        timestampMs = atMs,
        cpuPercent = cpu,
        memoryPercent = 10.0,
        swapPercent = 0.0,
        diskPercent = disk,
        batteryPercent = battery,
        batteryPlugged = plugged,
        connected = true,
    )

    @Test
    fun `mudar threshold de bateria nao dispara na hora`() {
        val engine = AlertEngine(AlertConfig(batteryThreshold = 20.0))
        assertTrue(
            engine.evaluate(
                sample(0, battery = 30, plugged = false), quiet = false,
            ).isEmpty(),
        )
        engine.updateConfig(AlertConfig(batteryThreshold = 50.0))
        assertTrue(
            engine.evaluate(
                sample(1_000, battery = 30, plugged = false), quiet = false,
            ).none { it.type == AlertType.BATTERY },
        )
        val later = engine.evaluate(
            sample(
                1_000 + AlertEngine.GRACE_MS + 1_000,
                battery = 30,
                plugged = false,
            ),
            quiet = false,
        )
        assertTrue(later.any { it.type == AlertType.BATTERY })
    }

    @Test
    fun `quiet hours nao dispara atrasado ao acabar`() {
        val engine = AlertEngine(AlertConfig())
        engine.evaluate(sample(0, cpu = 95.0), quiet = true)
        engine.evaluate(sample(120_000, cpu = 95.0), quiet = true)
        // Silêncio acabou: duração acumulada em silêncio não conta.
        assertTrue(
            engine.evaluate(sample(121_000, cpu = 95.0), quiet = false)
                .none { it.type == AlertType.CPU },
        )
        val later = engine.evaluate(
            sample(120_000 + AlertEngine.GRACE_MS + 1_000, cpu = 95.0),
            quiet = false,
        )
        assertTrue(later.any { it.type == AlertType.CPU })
    }

    @Test
    fun `religar alertas nao dispara disco de imediato`() {
        val engine = AlertEngine(AlertConfig())
        assertTrue(
            engine.evaluate(sample(0, disk = 95.0), quiet = false)
                .any { it.type == AlertType.DISK },
        )
        engine.updateConfig(AlertConfig(enabled = false))
        engine.updateConfig(AlertConfig(enabled = true))
        assertTrue(
            engine.evaluate(sample(1_000, disk = 95.0), quiet = false)
                .none { it.type == AlertType.DISK },
        )
        assertTrue(
            engine.evaluate(
                sample(1_000 + AlertEngine.GRACE_MS + 1_000, disk = 95.0),
                quiet = false,
            ).any { it.type == AlertType.DISK },
        )
    }
}

class PhoneHistoryRollbackRound3Test {

    @Test
    fun `snapshot restaura listas exatas`() {
        val history = PhoneHistory()
        history.addPhone("primeiro texto", 1_000, "id-1")
        history.pin("fixado texto", 1_000, "pin-1")
        val before = history.snapshotLists()
        history.addPhone("segundo texto", 2_000, "id-2")
        history.clearPinned()
        history.restoreLists(before)
        assertEquals(
            listOf("primeiro texto"),
            history.phoneItems(2_000).map { it.text },
        )
        assertEquals(
            listOf("fixado texto"),
            history.pinnedItems().map { it.text },
        )
    }
}
