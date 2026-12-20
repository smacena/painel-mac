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
