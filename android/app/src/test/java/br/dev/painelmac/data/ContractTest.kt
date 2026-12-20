package br.dev.painelmac.data

import br.dev.painelmac.data.model.ApiErrorDto
import br.dev.painelmac.data.model.ClipboardListDto
import br.dev.painelmac.data.model.HealthDto
import br.dev.painelmac.data.model.HistoryDto
import br.dev.painelmac.data.model.InfoDto
import br.dev.painelmac.data.model.PainelJson
import br.dev.painelmac.data.model.PairResponseDto
import br.dev.painelmac.data.model.ProcessesDto
import br.dev.painelmac.data.model.StatsDto
import br.dev.painelmac.data.model.WsClipboardItemMessageDto
import br.dev.painelmac.data.model.WsStatsMessageDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contratos JSON da seção 7 embutidos: se o agente mudar o formato,
 * estes testes quebram aqui também.
 */
class ContractTest {

    @Test
    fun `health`() {
        val health = PainelJson.decodeFromString<HealthDto>(
            """{"status":"ok","version":"1.0.0","name":"MacBook-do-Sandro"}""",
        )
        assertEquals("ok", health.status)
        assertEquals("MacBook-do-Sandro", health.name)
    }

    @Test
    fun `info com features`() {
        val info = PainelJson.decodeFromString<InfoDto>(
            """
            {"machine_name":"MacBook-Air","os":"macOS 14.5","arch":"arm64",
             "chip":"Apple M1","model":"MacBookAir10,1","cores_physical":8,
             "cores_logical":8,"memory_total":8589934592,
             "agent_version":"1.0.0","api_version":1,"interval_seconds":1.0,
             "features":{"temperature":false,"battery":true,
             "clipboard":"off","clipboard_images":"off"},
             "clipboard_access":"unknown"}
            """.trimIndent(),
        )
        assertEquals("Apple M1", info.chip)
        assertEquals(1, info.apiVersion)
        assertEquals("off", info.features.clipboard)
        assertEquals("off", info.features.clipboardImages)
    }

    @Test
    fun `stats completo com aggregate e nulos`() {
        val stats = PainelJson.decodeFromString<StatsDto>(
            """
            {"timestamp":"2026-12-20T15:04:05.123Z",
             "cpu":{"percent":23.4,"per_core":[30.1,12.0],
             "load_avg":[2.1,1.8,1.5],"freq_mhz":null},
             "memory":{"total":8589934592,"used":5368709120,
             "available":3221225472,"percent":62.5,"swap_total":2147483648,
             "swap_used":536870912,"swap_percent":25.0},
             "disks":[{"mount":"/System/Volumes/Data","label":"Macintosh HD",
             "total":250685575168,"used":180000000000,"free":70685575168,
             "percent":71.8,"primary":true}],
             "network":{"bytes_sent":123456789,"bytes_recv":987654321,
             "upload_bps":12345.0,"download_bps":543210.0},
             "battery":{"percent":87,"plugged":false,"secs_left":14400},
             "temperature":null,"uptime_seconds":345600,
             "aggregate":{"seconds":30,"samples":6,"cpu_avg":18.2,
             "cpu_max":71.5,"mem_max":63.1,"net_up_avg_bps":8123.0,
             "net_down_avg_bps":420551.0,"net_up_max_bps":91234.0,
             "net_down_max_bps":3405512.0}}
            """.trimIndent(),
        )
        assertEquals(23.4, stats.cpu.percent, 0.001)
        assertNull(stats.cpu.freqMhz)
        assertEquals("/System/Volumes/Data", stats.primaryDisk?.mount)
        assertEquals(87, stats.battery?.percent)
        assertNull(stats.temperature)
        assertEquals(18.2, stats.displayCpuPercent, 0.001)
        assertEquals(71.5, stats.aggregate?.cpuMax ?: 0.0, 0.001)
    }

    @Test
    fun `stats sem bateria e sem aggregate`() {
        val stats = PainelJson.decodeFromString<StatsDto>(
            """
            {"timestamp":"2026-12-20T15:04:05Z",
             "cpu":{"percent":1.0,"per_core":[],"load_avg":[],"freq_mhz":3200.0},
             "memory":{"total":1,"used":1,"available":0,"percent":100.0,
             "swap_total":0,"swap_used":0,"swap_percent":0.0},
             "disks":[],"network":{"bytes_sent":0,"bytes_recv":0,
             "upload_bps":0.0,"download_bps":0.0},
             "battery":null,"temperature":null,"uptime_seconds":10,
             "aggregate":null,"campo_novo_do_agente":123}
            """.trimIndent(),
        )
        assertNull(stats.battery)
        assertNull(stats.aggregate)
        assertEquals(1.0, stats.displayCpuPercent, 0.001)
    }

    @Test
    fun `history e processes`() {
        val history = PainelJson.decodeFromString<HistoryDto>(
            """
            {"interval_seconds":2.5,"points":[
             {"ts":"2026-12-20T15:00:00Z","cpu":20.1,"mem":61.0,"swap":25.0,
             "disk":71.8,"net_up":1200.0,"net_down":50000.0,"battery":87}]}
            """.trimIndent(),
        )
        assertEquals(1, history.points.size)
        assertEquals(87, history.points.first().battery)

        val processes = PainelJson.decodeFromString<ProcessesDto>(
            """
            {"timestamp":"2026-12-20T15:04:05Z","processes":[
             {"pid":412,"name":"Google Chrome Helper","cpu_percent":14.2,
             "memory_bytes":612368384,"memory_percent":7.1,"user":"sandro"}]}
            """.trimIndent(),
        )
        assertEquals(412, processes.processes.first().pid)
    }

    @Test
    fun `pair e erro`() {
        val pair = PainelJson.decodeFromString<PairResponseDto>(
            """{"token":"abc","device_id":"d_3f9a1c",
               "machine_name":"MacBook-Air-de-Sandro","api_version":1}""",
        )
        assertEquals("d_3f9a1c", pair.deviceId)

        val error = PainelJson.decodeFromString<ApiErrorDto>(
            """{"error":{"code":"unauthorized",
               "message":"Token inválido ou ausente."}}""",
        )
        assertEquals("unauthorized", error.error.code)
    }

    @Test
    fun `clipboard lista com texto e imagem`() {
        val list = PainelJson.decodeFromString<ClipboardListDto>(
            """
            {"enabled":true,"items":[
             {"id":128,"ts":"2026-12-20T15:04:05Z","kind":"url",
              "preview":"https://exemplo.com/artigo","size":26,
              "truncated":false,"source_app":"Safari"},
             {"id":129,"ts":"2026-12-20T15:05:05Z","kind":"image",
              "preview":"","size":123456,"truncated":false,
              "source_app":"Captura de Tela",
              "image":{"width":1170,"height":2532,"mime":"image/png",
              "thumb_bytes":8123}}]}
            """.trimIndent(),
        )
        assertTrue(list.enabled)
        assertEquals(2, list.items.size)
        assertEquals(1170, list.items[1].image?.width)
        assertEquals("image/png", list.items[1].image?.mime)
    }

    @Test
    fun `mensagens websocket`() {
        val statsMessage = PainelJson.decodeFromString<WsStatsMessageDto>(
            """{"type":"stats","data":{"timestamp":"2026-12-20T15:04:05Z",
               "cpu":{"percent":10.0,"per_core":[],"load_avg":[],
               "freq_mhz":null},
               "memory":{"total":1,"used":0,"available":1,"percent":0.0,
               "swap_total":0,"swap_used":0,"swap_percent":0.0},
               "disks":[],"network":{"bytes_sent":0,"bytes_recv":0,
               "upload_bps":0.0,"download_bps":0.0},"battery":null,
               "temperature":null,"uptime_seconds":5}}""",
        )
        assertEquals("stats", statsMessage.type)
        assertEquals(10.0, statsMessage.data?.cpu?.percent ?: 0.0, 0.001)

        val itemMessage =
            PainelJson.decodeFromString<WsClipboardItemMessageDto>(
                """{"type":"clipboard_item","data":{"id":1,
                   "ts":"2026-12-20T15:04:05Z","kind":"text",
                   "preview":"oi","size":2,"truncated":false,
                   "source_app":null}}""",
            )
        assertEquals(1L, itemMessage.data?.id)
    }
}
