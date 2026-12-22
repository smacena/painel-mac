package br.dev.painelmac.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertEngineTest {

    private fun sample(
        atMs: Long,
        cpu: Double = 10.0,
        memory: Double = 10.0,
        swap: Double = 0.0,
        disk: Double = 10.0,
        battery: Int? = 90,
        plugged: Boolean = false,
        connected: Boolean = true,
    ) = AlertSample(
        timestampMs = atMs,
        cpuPercent = cpu,
        memoryPercent = memory,
        swapPercent = swap,
        diskPercent = disk,
        batteryPercent = battery,
        batteryPlugged = plugged,
        connected = connected,
    )

    @Test
    fun `cpu exige duracao minima medida por timestamp`() {
        val engine = AlertEngine()
        assertTrue(engine.evaluate(sample(0, cpu = 95.0), false).isEmpty())
        assertTrue(engine.evaluate(sample(59_000, cpu = 95.0), false).isEmpty())
        val events = engine.evaluate(sample(60_000, cpu = 95.0), false)
        assertEquals(listOf(AlertType.CPU), events.map { it.type })
    }

    @Test
    fun `contador zera se a metrica sair da condicao`() {
        val engine = AlertEngine()
        engine.evaluate(sample(0, cpu = 95.0), false)
        engine.evaluate(sample(30_000, cpu = 50.0), false)
        assertTrue(engine.evaluate(sample(61_000, cpu = 95.0), false).isEmpty())
        val events = engine.evaluate(sample(121_000, cpu = 95.0), false)
        assertEquals(1, events.size)
    }

    @Test
    fun `histerese e cooldown evitam repeticao`() {
        val engine = AlertEngine()
        engine.evaluate(sample(0, cpu = 95.0), false)
        assertEquals(1, engine.evaluate(sample(60_000, cpu = 95.0), false).size)
        // Cai para 87 (acima de 85): não rearma.
        engine.evaluate(sample(70_000, cpu = 87.0), false)
        engine.evaluate(sample(80_000, cpu = 95.0), false)
        assertTrue(engine.evaluate(sample(200_000, cpu = 95.0), false).isEmpty())
        // Cai abaixo de 85: rearma, mas o cooldown de 10 min segura.
        engine.evaluate(sample(210_000, cpu = 80.0), false)
        engine.evaluate(sample(220_000, cpu = 95.0), false)
        assertTrue(engine.evaluate(sample(300_000, cpu = 95.0), false).isEmpty())
        // Depois do cooldown e da duração mínima, dispara de novo.
        val events = engine.evaluate(sample(700_000, cpu = 95.0), false)
        assertEquals(listOf(AlertType.CPU), events.map { it.type })
    }

    @Test
    fun `swap exige dois minutos`() {
        val engine = AlertEngine()
        engine.evaluate(sample(0, swap = 85.0), false)
        assertTrue(engine.evaluate(sample(119_000, swap = 85.0), false).isEmpty())
        assertEquals(
            1, engine.evaluate(sample(120_000, swap = 85.0), false).size,
        )
    }

    @Test
    fun `bateria so alerta desplugada`() {
        val engine = AlertEngine()
        assertTrue(
            engine.evaluate(sample(0, battery = 15, plugged = true), false)
                .isEmpty(),
        )
        val events = engine.evaluate(
            sample(1_000, battery = 15, plugged = false), false,
        )
        assertEquals(listOf(AlertType.BATTERY), events.map { it.type })
    }

    @Test
    fun `offline so apos conectar e desligado por padrao`() {
        val defaultEngine = AlertEngine()
        defaultEngine.evaluate(sample(0), false)
        assertTrue(
            defaultEngine.evaluate(
                sample(600_000, connected = false), false,
            ).isEmpty(),
        )

        val engine = AlertEngine(AlertConfig(offlineEnabled = true))
        // Nunca conectou nesta sessão: não alerta.
        assertTrue(
            engine.evaluate(sample(0, connected = false), false).isEmpty(),
        )
        assertTrue(
            engine.evaluate(sample(600_000, connected = false), false).isEmpty(),
        )
        engine.evaluate(sample(601_000), false)
        engine.evaluate(sample(602_000, connected = false), false)
        assertTrue(
            engine.evaluate(sample(800_000, connected = false), false).isEmpty(),
        )
        val offline = engine.evaluate(
            sample(902_000, connected = false), false,
        )
        assertEquals(listOf(AlertType.OFFLINE), offline.map { it.type })
        val back = engine.evaluate(sample(903_000), false)
        assertEquals(listOf(AlertType.BACK_ONLINE), back.map { it.type })
    }

    @Test
    fun `horario silencioso exceto bateria abaixo de dez`() {
        val engine = AlertEngine()
        engine.evaluate(sample(0, cpu = 95.0), quiet = true)
        assertTrue(
            engine.evaluate(sample(60_000, cpu = 95.0), quiet = true).isEmpty(),
        )
        assertTrue(
            engine.evaluate(sample(61_000, battery = 15), quiet = true)
                .isEmpty(),
        )
        val events = engine.evaluate(sample(62_000, battery = 9), quiet = true)
        assertEquals(listOf(AlertType.BATTERY), events.map { it.type })
    }

    @Test
    fun `disco verificado no maximo a cada sessenta segundos`() {
        val engine = AlertEngine()
        assertEquals(
            1, engine.evaluate(sample(0, disk = 95.0), false).size,
        )
        engine.evaluate(sample(10_000, disk = 50.0), false)
        // Rearmou, mas a verificação de disco ainda está no intervalo.
        assertTrue(engine.evaluate(sample(20_000, disk = 95.0), false).isEmpty())
    }

    @Test
    fun `alertas desligados nao disparam`() {
        val engine = AlertEngine(AlertConfig(enabled = false))
        engine.evaluate(sample(0, cpu = 99.0, battery = 5), false)
        assertTrue(
            engine.evaluate(sample(120_000, cpu = 99.0, battery = 5), false)
                .isEmpty(),
        )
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

class AlertThresholdsTest {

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

class AlertGraceTest {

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
