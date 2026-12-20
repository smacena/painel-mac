package br.dev.painelmac.data.remote

import br.dev.painelmac.data.model.ApiErrorDto
import br.dev.painelmac.data.model.ClipboardFullItemDto
import br.dev.painelmac.data.model.ClipboardListDto
import br.dev.painelmac.data.model.HealthDto
import br.dev.painelmac.data.model.HistoryDto
import br.dev.painelmac.data.model.InfoDto
import br.dev.painelmac.data.model.MacDevice
import br.dev.painelmac.data.model.PainelJson
import br.dev.painelmac.data.model.PairRequestDto
import br.dev.painelmac.data.model.PairResponseDto
import br.dev.painelmac.data.model.PairedDeviceDto
import br.dev.painelmac.data.model.ProcessesDto
import br.dev.painelmac.data.model.StatsDto
import br.dev.painelmac.diagnostics.DiagLog
import java.io.IOException
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class MacEndpoint(
    val host: String,
    val port: Int,
    val tls: Boolean = false,
    val tlsFingerprint: String? = null,
) {
    companion object {
        fun from(mac: MacDevice): MacEndpoint =
            MacEndpoint(mac.host, mac.port, mac.tls, mac.tlsFingerprint)
    }
}

sealed interface ApiResult<out T> {
    data class Success<T>(val data: T) : ApiResult<T>
    data object Unauthorized : ApiResult<Nothing>
    data class Disabled(val code: String, val message: String) : ApiResult<Nothing>
    data object NotFound : ApiResult<Nothing>
    data object RateLimited : ApiResult<Nothing>
    data class ServerError(
        val httpCode: Int,
        val code: String,
        val message: String,
    ) : ApiResult<Nothing>
    data class NetworkError(val message: String) : ApiResult<Nothing>
}

fun <T> ApiResult<T>.dataOrNull(): T? = (this as? ApiResult.Success)?.data

/**
 * Cliente HTTP do agente. Timeout de conexão 4 s e leitura 8 s.
 * Com HTTPS opcional, aceita somente o certificado com o fingerprint
 * fixado no pareamento (trust manager próprio, só para este host).
 */
class ApiClient {
    private val clients = mutableMapOf<String, OkHttpClient>()

    fun okHttpClient(endpoint: MacEndpoint): OkHttpClient {
        val key = "${endpoint.host.lowercase()}:${endpoint.port}:" +
            "${endpoint.tls}:${endpoint.tlsFingerprint.orEmpty()}"
        return synchronized(clients) {
            clients.getOrPut(key) { buildClient(endpoint) }
        }
    }

    private fun buildClient(endpoint: MacEndpoint): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
        val fingerprint = endpoint.tlsFingerprint?.let { normalizeFingerprint(it) }
        if (endpoint.tls && fingerprint != null) {
            val trustManager = FingerprintTrustManager(fingerprint)
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, arrayOf<TrustManager>(trustManager), null)
            builder.sslSocketFactory(sslContext.socketFactory, trustManager)
            // O certificado é autoassinado e já foi fixado pelo fingerprint;
            // o nome do host não é a fonte de confiança aqui.
            builder.hostnameVerifier { _, _ -> true }
        }
        return builder.build()
    }

    fun baseUrl(endpoint: MacEndpoint): HttpUrl.Builder = HttpUrl.Builder()
        .scheme(if (endpoint.tls) "https" else "http")
        .host(endpoint.host.removeSurrounding("[", "]"))
        .port(endpoint.port)

    fun webSocketUrl(
        endpoint: MacEndpoint,
        path: String,
        token: String,
        intervalMs: Long? = null,
    ): String {
        val builder = baseUrl(endpoint)
            .addPathSegments(path.trimStart('/'))
            .addQueryParameter("token", token)
        if (intervalMs != null) {
            builder.addQueryParameter("interval_ms", intervalMs.toString())
        }
        val url = builder.build().toString()
        return if (endpoint.tls) {
            url.replaceFirst("https://", "wss://")
        } else {
            url.replaceFirst("http://", "ws://")
        }
    }

    suspend fun health(endpoint: MacEndpoint): ApiResult<HealthDto> =
        get(endpoint, "api/v1/health", token = null) {
            PainelJson.decodeFromString<HealthDto>(it)
        }

    suspend fun info(mac: MacDevice): ApiResult<InfoDto> =
        get(MacEndpoint.from(mac), "api/v1/info", mac.token) {
            PainelJson.decodeFromString<InfoDto>(it)
        }

    suspend fun info(endpoint: MacEndpoint, token: String): ApiResult<InfoDto> =
        get(endpoint, "api/v1/info", token) {
            PainelJson.decodeFromString<InfoDto>(it)
        }

    suspend fun stats(
        mac: MacDevice,
        aggregateSeconds: Int? = null,
    ): ApiResult<StatsDto> {
        val query = aggregateSeconds?.let {
            mapOf("aggregate_seconds" to it.coerceIn(5, 300).toString())
        } ?: emptyMap()
        return get(MacEndpoint.from(mac), "api/v1/stats", mac.token, query) {
            PainelJson.decodeFromString<StatsDto>(it)
        }
    }

    suspend fun history(
        mac: MacDevice,
        seconds: Int,
        maxPoints: Int = 120,
    ): ApiResult<HistoryDto> = get(
        MacEndpoint.from(mac), "api/v1/history", mac.token,
        mapOf(
            "seconds" to seconds.coerceIn(10, 3600).toString(),
            "max_points" to maxPoints.coerceIn(10, 600).toString(),
        ),
    ) { PainelJson.decodeFromString<HistoryDto>(it) }

    suspend fun processes(
        mac: MacDevice,
        sort: String,
        limit: Int = 15,
    ): ApiResult<ProcessesDto> = get(
        MacEndpoint.from(mac), "api/v1/processes", mac.token,
        mapOf(
            "sort" to if (sort == "memory") "memory" else "cpu",
            "limit" to limit.coerceIn(1, 50).toString(),
        ),
    ) { PainelJson.decodeFromString<ProcessesDto>(it) }

    suspend fun pair(
        endpoint: MacEndpoint,
        code: String,
        deviceName: String,
    ): ApiResult<PairResponseDto> {
        val body = PainelJson.encodeToString(
            PairRequestDto(code = code, deviceName = deviceName.take(40)),
        )
        return request(endpoint, "api/v1/pair", token = null, method = "POST", jsonBody = body) {
            PainelJson.decodeFromString<PairResponseDto>(it)
        }
    }

    suspend fun devices(mac: MacDevice): ApiResult<List<PairedDeviceDto>> =
        get(MacEndpoint.from(mac), "api/v1/devices", mac.token) {
            PainelJson.decodeFromString<List<PairedDeviceDto>>(it)
        }

    suspend fun revokeDevice(mac: MacDevice, deviceId: String): ApiResult<Unit> =
        request(
            MacEndpoint.from(mac), "api/v1/devices/$deviceId", mac.token,
            method = "DELETE",
        ) { Unit }

    suspend fun clipboardList(
        mac: MacDevice,
        limit: Int = 50,
        sinceId: Long = 0,
    ): ApiResult<ClipboardListDto> = get(
        MacEndpoint.from(mac), "api/v1/clipboard", mac.token,
        mapOf(
            "limit" to limit.coerceIn(1, 200).toString(),
            "since_id" to sinceId.toString(),
        ),
    ) { PainelJson.decodeFromString<ClipboardListDto>(it) }

    suspend fun clipboardItem(
        mac: MacDevice,
        id: Long,
    ): ApiResult<ClipboardFullItemDto> =
        get(MacEndpoint.from(mac), "api/v1/clipboard/$id", mac.token) {
            PainelJson.decodeFromString<ClipboardFullItemDto>(it)
        }

    suspend fun clipboardDelete(mac: MacDevice, id: Long): ApiResult<Unit> =
        request(
            MacEndpoint.from(mac), "api/v1/clipboard/$id", mac.token,
            method = "DELETE",
        ) { Unit }

    suspend fun clipboardClear(mac: MacDevice): ApiResult<Unit> =
        request(
            MacEndpoint.from(mac), "api/v1/clipboard", mac.token,
            method = "DELETE",
        ) { Unit }

    suspend fun clipboardThumbnail(mac: MacDevice, id: Long): ApiResult<ByteArray> =
        getBytes(MacEndpoint.from(mac), "api/v1/clipboard/$id/thumbnail", mac.token)

    suspend fun clipboardImage(mac: MacDevice, id: Long): ApiResult<ByteArray> =
        getBytes(MacEndpoint.from(mac), "api/v1/clipboard/$id/image", mac.token)

    private suspend fun <T> get(
        endpoint: MacEndpoint,
        path: String,
        token: String?,
        query: Map<String, String> = emptyMap(),
        decode: (String) -> T,
    ): ApiResult<T> = request(endpoint, path, token, "GET", query = query, decode = decode)

    private suspend fun <T> request(
        endpoint: MacEndpoint,
        path: String,
        token: String?,
        method: String,
        query: Map<String, String> = emptyMap(),
        jsonBody: String? = null,
        decode: (String) -> T,
    ): ApiResult<T> = withContext(Dispatchers.IO) {
        try {
            val urlBuilder = baseUrl(endpoint).addPathSegments(path)
            query.forEach { (key, value) -> urlBuilder.addQueryParameter(key, value) }
            val requestBuilder = Request.Builder().url(urlBuilder.build())
            if (token != null) {
                requestBuilder.header("Authorization", "Bearer $token")
            }
            when (method) {
                "POST" -> requestBuilder.post(
                    (jsonBody ?: "{}").toRequestBody(JSON_MEDIA_TYPE),
                )
                "DELETE" -> requestBuilder.delete()
                else -> requestBuilder.get()
            }
            okHttpClient(endpoint).newCall(requestBuilder.build()).execute()
                .use { response ->
                    val bodyText = response.body?.string().orEmpty()
                    mapResponse(response.code, bodyText, decode)
                }
        } catch (error: IOException) {
            DiagLog.log("Rede: falha em $path (${error.javaClass.simpleName})")
            ApiResult.NetworkError(error.message ?: "Falha de rede")
        } catch (error: IllegalArgumentException) {
            ApiResult.NetworkError(error.message ?: "Endereço inválido")
        }
    }

    private suspend fun getBytes(
        endpoint: MacEndpoint,
        path: String,
        token: String,
    ): ApiResult<ByteArray> = withContext(Dispatchers.IO) {
        try {
            val url = baseUrl(endpoint).addPathSegments(path).build()
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .get()
                .build()
            okHttpClient(endpoint).newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    ApiResult.Success(response.body?.bytes() ?: ByteArray(0))
                } else {
                    val bodyText = response.body?.string().orEmpty()
                    mapResponse<ByteArray>(response.code, bodyText) { ByteArray(0) }
                }
            }
        } catch (error: IOException) {
            ApiResult.NetworkError(error.message ?: "Falha de rede")
        } catch (error: IllegalArgumentException) {
            ApiResult.NetworkError(error.message ?: "Endereço inválido")
        }
    }

    private fun <T> mapResponse(
        httpCode: Int,
        bodyText: String,
        decode: (String) -> T,
    ): ApiResult<T> {
        if (httpCode in 200..299) {
            if (httpCode == 204 || bodyText.isBlank()) {
                @Suppress("UNCHECKED_CAST")
                val unit = Unit as T
                return ApiResult.Success(unit)
            }
            return try {
                ApiResult.Success(decode(bodyText))
            } catch (error: Exception) {
                ApiResult.ServerError(httpCode, "decode_error", "Resposta inválida do agente.")
            }
        }
        val parsed = try {
            PainelJson.decodeFromString<ApiErrorDto>(bodyText).error
        } catch (error: Exception) {
            null
        }
        val code = parsed?.code.orEmpty()
        val message = parsed?.message.orEmpty()
        return when {
            httpCode == 401 -> ApiResult.Unauthorized
            httpCode == 404 -> ApiResult.NotFound
            httpCode == 409 -> ApiResult.Disabled(code, message)
            httpCode == 429 -> ApiResult.RateLimited
            else -> ApiResult.ServerError(httpCode, code, message)
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun normalizeFingerprint(value: String): String =
            value.lowercase().filter { it.isLetterOrDigit() }

        fun fingerprintOf(certificate: X509Certificate): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(certificate.encoded)
            return digest.joinToString("") { byte ->
                "%02x".format(byte.toInt() and 0xff)
            }
        }
    }
}

/** Aceita somente o certificado cujo SHA-256 é o fingerprint fixado. */
class FingerprintTrustManager(
    private val expectedFingerprint: String,
) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw java.security.cert.CertificateException("Cliente não esperado")
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val certificate = chain?.firstOrNull()
            ?: throw java.security.cert.CertificateException("Sem certificado")
        val actual = ApiClient.fingerprintOf(certificate)
        if (!MessageDigest.isEqual(
                actual.toByteArray(Charsets.UTF_8),
                expectedFingerprint.toByteArray(Charsets.UTF_8),
            )
        ) {
            throw java.security.cert.CertificateException(
                "Fingerprint do certificado não confere",
            )
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
