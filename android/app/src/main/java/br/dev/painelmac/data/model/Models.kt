package br.dev.painelmac.data.model

import br.dev.painelmac.domain.Formatters
import br.dev.painelmac.domain.StreamConnectionKey

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** JSON do contrato: campos novos do agente não quebram o app. */
val PainelJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    encodeDefaults = true
}

const val KNOWN_API_VERSION = 1
const val MIN_API_VERSION = 1

@Serializable
data class HealthDto(
    val status: String = "",
    val version: String = "",
    val name: String = "",
)

@Serializable
data class FeaturesDto(
    val temperature: Boolean = false,
    val battery: Boolean = false,
    val clipboard: String = "off",
    @SerialName("clipboard_images") val clipboardImages: String = "off",
)

@Serializable
data class InfoDto(
    @SerialName("machine_name") val machineName: String = "",
    val os: String = "",
    val arch: String = "",
    val chip: String? = null,
    val model: String? = null,
    @SerialName("cores_physical") val coresPhysical: Int = 0,
    @SerialName("cores_logical") val coresLogical: Int = 0,
    @SerialName("memory_total") val memoryTotal: Long = 0,
    @SerialName("agent_version") val agentVersion: String = "",
    @SerialName("api_version") val apiVersion: Int = 1,
    @SerialName("interval_seconds") val intervalSeconds: Double = 1.0,
    val features: FeaturesDto = FeaturesDto(),
    @SerialName("clipboard_access") val clipboardAccess: String = "unknown",
)

@Serializable
data class CpuDto(
    val percent: Double = 0.0,
    @SerialName("per_core") val perCore: List<Double> = emptyList(),
    @SerialName("load_avg") val loadAvg: List<Double> = emptyList(),
    @SerialName("freq_mhz") val freqMhz: Double? = null,
)

@Serializable
data class MemoryDto(
    val total: Long = 0,
    val used: Long = 0,
    val available: Long = 0,
    val percent: Double = 0.0,
    @SerialName("swap_total") val swapTotal: Long = 0,
    @SerialName("swap_used") val swapUsed: Long = 0,
    @SerialName("swap_percent") val swapPercent: Double = 0.0,
)

@Serializable
data class DiskDto(
    val mount: String = "",
    val label: String = "",
    val total: Long = 0,
    val used: Long = 0,
    val free: Long = 0,
    val percent: Double = 0.0,
    val primary: Boolean = false,
)

@Serializable
data class NetworkDto(
    @SerialName("bytes_sent") val bytesSent: Long = 0,
    @SerialName("bytes_recv") val bytesRecv: Long = 0,
    @SerialName("upload_bps") val uploadBps: Double = 0.0,
    @SerialName("download_bps") val downloadBps: Double = 0.0,
)

@Serializable
data class BatteryDto(
    val percent: Int = 0,
    val plugged: Boolean = false,
    @SerialName("secs_left") val secsLeft: Long? = null,
)

@Serializable
data class AggregateDto(
    /** Janela real em segundos: o agente envia float (ex.: 2.0), não inteiro. */
    val seconds: Double = 0.0,
    val samples: Int = 0,
    @SerialName("cpu_avg") val cpuAvg: Double = 0.0,
    @SerialName("cpu_max") val cpuMax: Double = 0.0,
    @SerialName("mem_max") val memMax: Double = 0.0,
    @SerialName("net_up_avg_bps") val netUpAvgBps: Double = 0.0,
    @SerialName("net_down_avg_bps") val netDownAvgBps: Double = 0.0,
    @SerialName("net_up_max_bps") val netUpMaxBps: Double = 0.0,
    @SerialName("net_down_max_bps") val netDownMaxBps: Double = 0.0,
)

@Serializable
data class StatsDto(
    val timestamp: String = "",
    val cpu: CpuDto = CpuDto(),
    val memory: MemoryDto = MemoryDto(),
    val disks: List<DiskDto> = emptyList(),
    val network: NetworkDto = NetworkDto(),
    val battery: BatteryDto? = null,
    val temperature: Double? = null,
    @SerialName("uptime_seconds") val uptimeSeconds: Long = 0,
    val aggregate: AggregateDto? = null,
) {
    val primaryDisk: DiskDto?
        get() = disks.firstOrNull { it.primary } ?: disks.firstOrNull()

    /** Com janela agregada o medidor mostra a média; o pico vai de marcador. */
    val displayCpuPercent: Double
        get() = Formatters.sanitizePercent(aggregate?.cpuAvg ?: cpu.percent)

    val displayUploadBps: Double
        get() = sanitizeRate(aggregate?.netUpAvgBps ?: network.uploadBps)

    val displayDownloadBps: Double
        get() = sanitizeRate(aggregate?.netDownAvgBps ?: network.downloadBps)

    private fun sanitizeRate(value: Double): Double =
        if (value.isFinite()) value.coerceIn(0.0, 1.0e15) else 0.0
}

@Serializable
data class HistoryPointDto(
    val ts: String = "",
    val cpu: Double = 0.0,
    val mem: Double = 0.0,
    val swap: Double = 0.0,
    val disk: Double = 0.0,
    @SerialName("net_up") val netUp: Double = 0.0,
    @SerialName("net_down") val netDown: Double = 0.0,
    val battery: Int? = null,
)

@Serializable
data class HistoryDto(
    @SerialName("interval_seconds") val intervalSeconds: Double = 0.0,
    val points: List<HistoryPointDto> = emptyList(),
)

@Serializable
data class ProcessDto(
    val pid: Int = 0,
    val name: String = "",
    @SerialName("cpu_percent") val cpuPercent: Double = 0.0,
    @SerialName("memory_bytes") val memoryBytes: Long = 0,
    @SerialName("memory_percent") val memoryPercent: Double = 0.0,
    /** O agente envia `null` quando o psutil não sabe o dono do processo. */
    val user: String? = null,
)

@Serializable
data class ProcessesDto(
    val timestamp: String = "",
    val processes: List<ProcessDto> = emptyList(),
)

@Serializable
data class PairRequestDto(
    val code: String,
    @SerialName("device_name") val deviceName: String,
)

@Serializable
data class PairResponseDto(
    val token: String = "",
    @SerialName("device_id") val deviceId: String = "",
    @SerialName("machine_name") val machineName: String = "",
    @SerialName("api_version") val apiVersion: Int = 1,
)

@Serializable
data class PairedDeviceDto(
    @SerialName("device_id") val deviceId: String = "",
    val name: String = "",
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("last_seen") val lastSeen: String? = null,
    @SerialName("is_current") val isCurrent: Boolean = false,
)

@Serializable
data class ClipboardImageDto(
    val width: Int = 0,
    val height: Int = 0,
    val mime: String = "image/png",
    @SerialName("thumb_bytes") val thumbBytes: Long = 0,
)

@Serializable
data class ClipboardItemDto(
    val id: Long = 0,
    val ts: String = "",
    val kind: String = "text",
    val preview: String = "",
    val size: Long = 0,
    val truncated: Boolean = false,
    @SerialName("source_app") val sourceApp: String? = null,
    val image: ClipboardImageDto? = null,
)

@Serializable
data class ClipboardListDto(
    val enabled: Boolean = false,
    val items: List<ClipboardItemDto> = emptyList(),
)

@Serializable
data class ClipboardFullItemDto(
    val id: Long = 0,
    val ts: String = "",
    val kind: String = "text",
    val text: String = "",
    val size: Long = 0,
    @SerialName("source_app") val sourceApp: String? = null,
    /** Metadados da imagem; `null` em itens de texto (igual ao agente). */
    val image: ClipboardImageDto? = null,
)

@Serializable
data class ApiErrorBodyDto(
    val code: String = "",
    val message: String = "",
)

@Serializable
data class ApiErrorDto(
    val error: ApiErrorBodyDto = ApiErrorBodyDto(),
)

@Serializable
data class WsStatsMessageDto(
    val type: String = "",
    val data: StatsDto? = null,
)

@Serializable
data class WsClipboardItemMessageDto(
    val type: String = "",
    val data: ClipboardItemDto? = null,
)

@Serializable
data class WsClipboardRemovedDataDto(
    val id: Long = 0,
)

@Serializable
data class WsClipboardRemovedMessageDto(
    val type: String = "",
    val data: WsClipboardRemovedDataDto? = null,
)

@Serializable
data class WsTypeMessageDto(
    val type: String = "",
)

/** Mac pareado como vive em memória (token já decifrado). */
data class MacDevice(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val token: String,
    val deviceId: String? = null,
    val tls: Boolean = false,
    val tlsFingerprint: String? = null,
) {
    val endpointKey: String get() = "${host.lowercase()}:$port"

    /** Chave completa do transporte (host/token/TLS/intervalo). */
    fun connectionKey(intervalSeconds: Int): StreamConnectionKey =
        StreamConnectionKey.of(
            macId = id,
            host = host,
            port = port,
            token = token,
            tls = tls,
            tlsFingerprint = tlsFingerprint,
            intervalSeconds = intervalSeconds,
        )

    /** Chave do socket do teclado: endpoint + token + TLS. */
    val socketKey: String
        get() = listOf(
            id, host.lowercase(), port.toString(), token,
            tls.toString(),
            tlsFingerprint.orEmpty().lowercase()
                .filter { it.isLetterOrDigit() },
        ).joinToString("|")
}
