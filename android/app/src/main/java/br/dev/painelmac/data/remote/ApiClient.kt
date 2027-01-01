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
import br.dev.painelmac.domain.PairingParser
import br.dev.painelmac.domain.TlsFingerprint
import java.io.IOException
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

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
    data class NetworkError(
        val message: String,
        /** Host/TLS inválido: tentar de novo não resolve (terminal). */
        val configError: Boolean = false,
        /**
         * Fingerprint do certificado não confere com o fixado no
         * pareamento: o certificado do Mac mudou (regerado) e a saída é
         * parear de novo — não é "sem conexão".
         */
        val certificateChanged: Boolean = false,
    ) : ApiResult<Nothing>
}

/**
 * Certificado apresentado difere do fingerprint fixado. Tipo próprio
 * para a UI distinguir "certificado mudou, pareie de novo" de falha de
 * rede genérica, sem depender do texto da mensagem.
 */
class CertificateChangedException :
    java.security.cert.CertificateException(
        "Fingerprint do certificado não confere",
    )

/** true se a cadeia de causas contém o mismatch de fingerprint. */
internal fun isCertificateChangedFailure(error: Throwable): Boolean {
    var cause: Throwable? = error
    while (cause != null) {
        if (cause is CertificateChangedException) return true
        cause = cause.cause
    }
    return false
}

fun <T> ApiResult<T>.dataOrNull(): T? = (this as? ApiResult.Success)?.data

/**
 * Cliente HTTP do agente. Timeout de conexão 4 s e leitura 8 s.
 * Com HTTPS opcional, aceita somente o certificado com o fingerprint
 * fixado no pareamento (trust manager próprio, só para este host).
 */
class ApiClient(private val dns: okhttp3.Dns = okhttp3.Dns.SYSTEM) {
    /**
     * LRU com contagem de uso (HTTP e WebSocket separados): cliente em uso
     * nunca é fechado pela expulsão; só sai quando a última referência
     * libera e ele é o mais antigo além do limite.
     */
    private class ClientEntry(val client: OkHttpClient) {
        var refs: Int = 0
    }

    private val clients = LinkedHashMap<String, ClientEntry>(16, 0.75f, true)
    private val socketClients =
        LinkedHashMap<String, ClientEntry>(16, 0.75f, true)

    private fun clientKey(endpoint: MacEndpoint): String =
        "${endpoint.host.lowercase()}:${endpoint.port}:" +
            "${endpoint.tls}:${normalizeFingerprint(endpoint.tlsFingerprint.orEmpty())}"

    /**
     * TLS ligado exige fingerprint válido: vazio ou malformado recusa a
     * conexão em vez de degradar para a confiança padrão do sistema.
     */
    fun tlsConfigError(endpoint: MacEndpoint): String? =
        if (endpoint.tls && !TlsFingerprint.isValid(endpoint.tlsFingerprint)) {
            "HTTPS exige o fingerprint SHA-256 do certificado do Mac."
        } else {
            null
        }

    /** Host/porta/TLS inválidos: erro de configuração, terminal. */
    fun endpointConfigError(endpoint: MacEndpoint): String? = when {
        !PairingParser.isValidHost(endpoint.host) ->
            "Endereço do Mac inválido: ${endpoint.host}"
        endpoint.port !in 1..65535 ->
            "Porta do Mac inválida: ${endpoint.port}"
        else -> tlsConfigError(endpoint)
    }

    /** Adquire referência; pareie com [releaseClient]. */
    fun okHttpClient(endpoint: MacEndpoint): OkHttpClient {
        endpointConfigError(endpoint)?.let {
            throw IllegalArgumentException(it)
        }
        return acquire(clients, endpoint) { buildClient(endpoint) }
    }

    /**
     * Cliente do WebSocket: sem callTimeout (mataria o socket aberto).
     * Adquire referência; pareie com [releaseSocketClient] ao fechar.
     */
    fun webSocketClient(endpoint: MacEndpoint): OkHttpClient {
        endpointConfigError(endpoint)?.let {
            throw IllegalArgumentException(it)
        }
        return acquire(socketClients, endpoint) {
            buildClient(endpoint).newBuilder()
                .callTimeout(0, TimeUnit.MILLISECONDS)
                .build()
        }
    }

    fun releaseClient(endpoint: MacEndpoint) =
        release(clients, endpoint)

    fun releaseSocketClient(endpoint: MacEndpoint) =
        release(socketClients, endpoint)

    private fun acquire(
        map: LinkedHashMap<String, ClientEntry>,
        endpoint: MacEndpoint,
        build: () -> OkHttpClient,
    ): OkHttpClient = synchronized(map) {
        val entry = map.getOrPut(clientKey(endpoint)) {
            ClientEntry(build())
        }
        entry.refs++
        evictOverflow(map)
        entry.client
    }

    private fun release(
        map: LinkedHashMap<String, ClientEntry>,
        endpoint: MacEndpoint,
    ) {
        synchronized(map) {
            val entry = map[clientKey(endpoint)] ?: return
            if (entry.refs > 0) entry.refs--
            evictOverflow(map)
        }
    }

    /** Só expulsa quem está sem uso; em uso, o limite espera. */
    private fun evictOverflow(map: LinkedHashMap<String, ClientEntry>) {
        while (map.size > MAX_CLIENTS) {
            val eldestIdle = map.entries.firstOrNull { it.value.refs == 0 }
                ?: return
            map.remove(eldestIdle.key)
            eldestIdle.value.client.dispatcher.executorService.shutdown()
            eldestIdle.value.client.connectionPool.evictAll()
        }
    }

    private fun buildClient(endpoint: MacEndpoint): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .dns(dns)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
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
        existingToken: String? = null,
    ): ApiResult<PairResponseDto> {
        val body = PainelJson.encodeToString(
            PairRequestDto(code = code, deviceName = deviceName.take(40)),
        )
        return request(endpoint, "api/v1/pair", token = existingToken, method = "POST", jsonBody = body) {
            PainelJson.decodeFromString<PairResponseDto>(it)
        }
    }

    suspend fun devices(mac: MacDevice): ApiResult<List<PairedDeviceDto>> =
        get(MacEndpoint.from(mac), "api/v1/devices", mac.token) {
            PainelJson.decodeFromString<List<PairedDeviceDto>>(it)
        }

    suspend fun revokeDevice(
        mac: MacDevice,
        deviceId: String,
    ): ApiResult<Unit> {
        // deviceId validado e codificado como segmento (nunca interpolado
        // cru no caminho: "../" ou "?" não mudam a rota).
        if (!DEVICE_ID_PATTERN.matches(deviceId)) {
            return ApiResult.NetworkError(
                "Identificador do dispositivo inválido.",
                configError = true,
            )
        }
        return requestSegments(
            MacEndpoint.from(mac),
            listOf("api", "v1", "devices", deviceId),
            mac.token,
            method = "DELETE",
            allowEmptyBody = true,
        ) { Unit }
    }

    suspend fun clipboardList(
        mac: MacDevice,
        limit: Int = 50,
        sinceId: Long = 0,
    ): ApiResult<ClipboardListDto> = get(
        MacEndpoint.from(mac), "api/v1/clipboard", mac.token,
        mapOf(
            "limit" to limit.coerceIn(1, 200).toString(),
            "since_id" to sinceId.coerceAtLeast(0).toString(),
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
            allowEmptyBody = true,
        ) { Unit }

    suspend fun clipboardClear(mac: MacDevice): ApiResult<Unit> =
        request(
            MacEndpoint.from(mac), "api/v1/clipboard", mac.token,
            method = "DELETE",
            allowEmptyBody = true,
        ) { Unit }

    suspend fun clipboardThumbnail(mac: MacDevice, id: Long): ApiResult<ByteArray> =
        getBytes(
            MacEndpoint.from(mac), "api/v1/clipboard/$id/thumbnail", mac.token,
            MAX_THUMBNAIL_BYTES,
        )

    suspend fun clipboardImage(mac: MacDevice, id: Long): ApiResult<ByteArray> =
        getBytes(
            MacEndpoint.from(mac), "api/v1/clipboard/$id/image", mac.token,
            MAX_IMAGE_BYTES,
        )

    private suspend fun <T> get(
        endpoint: MacEndpoint,
        path: String,
        token: String?,
        query: Map<String, String> = emptyMap(),
        decode: (String) -> T,
    ): ApiResult<T> = request(
        endpoint, path, token, "GET", query = query, decode = decode,
    )

    private suspend fun <T> request(
        endpoint: MacEndpoint,
        path: String,
        token: String?,
        method: String,
        query: Map<String, String> = emptyMap(),
        jsonBody: String? = null,
        allowEmptyBody: Boolean = false,
        decode: (String) -> T,
    ): ApiResult<T> = requestSegments(
        endpoint, path.split('/').filter { it.isNotEmpty() }, token, method,
        query, jsonBody, allowEmptyBody, decode,
    )

    /**
     * Leitura do corpo e decode fora da main (IO), com cancelamento real:
     * cancelar a coroutine cancela a Call mesmo durante a leitura
     * bloqueante do corpo. A referência do cliente é liberada ao fim.
     */
    private suspend fun <T> requestSegments(
        endpoint: MacEndpoint,
        segments: List<String>,
        token: String?,
        method: String,
        query: Map<String, String> = emptyMap(),
        jsonBody: String? = null,
        allowEmptyBody: Boolean = false,
        decode: (String) -> T,
    ): ApiResult<T> {
        endpointConfigError(endpoint)?.let {
            return ApiResult.NetworkError(it, configError = true)
        }
        val pathLabel = segments.joinToString("/")
        var clientAcquired = false
        return try {
            val urlBuilder = baseUrl(endpoint)
            segments.forEach { urlBuilder.addPathSegment(it) }
            query.forEach { (key, value) ->
                urlBuilder.addQueryParameter(key, value)
            }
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
            val client = okHttpClient(endpoint)
            clientAcquired = true
            val call = client.newCall(requestBuilder.build())
            val cancelHandle = currentCoroutineContext()[Job]
                ?.invokeOnCompletion { cause ->
                    if (cause is CancellationException) call.cancel()
                }
            try {
                withContext(Dispatchers.IO) {
                    executeCancellable(call).use { response ->
                        val bodyText = readBodyLimited(
                            response, MAX_JSON_BYTES,
                        ).toString(Charsets.UTF_8)
                        ensureActive()
                        mapResponse(
                            response.code, bodyText, allowEmptyBody, decode,
                        )
                    }
                }
            } finally {
                cancelHandle?.dispose()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: IOException) {
            if (!currentCoroutineContext().isActive) {
                throw CancellationException("Requisição cancelada")
            }
            DiagLog.log(
                "Rede: falha em $pathLabel (${error.javaClass.simpleName})",
            )
            ApiResult.NetworkError(
                error.message ?: "Falha de rede",
                configError = isTlsConfigFailure(error),
                certificateChanged = isCertificateChangedFailure(error),
            )
        } catch (error: IllegalArgumentException) {
            ApiResult.NetworkError(
                error.message ?: "Endereço inválido",
                configError = true,
            )
        } finally {
            if (clientAcquired) releaseClient(endpoint)
        }
    }

    private suspend fun getBytes(
        endpoint: MacEndpoint,
        path: String,
        token: String,
        maxBytes: Long,
    ): ApiResult<ByteArray> {
        endpointConfigError(endpoint)?.let {
            return ApiResult.NetworkError(it, configError = true)
        }
        var clientAcquired = false
        return try {
            val url = baseUrl(endpoint).addPathSegments(path).build()
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .get()
                .build()
            val client = okHttpClient(endpoint)
            clientAcquired = true
            val call = client.newCall(request)
            val cancelHandle = currentCoroutineContext()[Job]
                ?.invokeOnCompletion { cause ->
                    if (cause is CancellationException) call.cancel()
                }
            try {
                withContext(Dispatchers.IO) {
                    executeCancellable(call).use { response ->
                        if (response.isSuccessful) {
                            val bytes = readBodyLimited(response, maxBytes)
                            ensureActive()
                            ApiResult.Success(bytes)
                        } else {
                            val bodyText = readBodyLimited(
                                response, MAX_JSON_BYTES,
                            ).toString(Charsets.UTF_8)
                            mapResponse<ByteArray>(
                                response.code, bodyText,
                                allowEmptyBody = false,
                            ) { ByteArray(0) }
                        }
                    }
                }
            } finally {
                cancelHandle?.dispose()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: IOException) {
            if (!currentCoroutineContext().isActive) {
                throw CancellationException("Requisição cancelada")
            }
            ApiResult.NetworkError(
                error.message ?: "Falha de rede",
                configError = isTlsConfigFailure(error),
                certificateChanged = isCertificateChangedFailure(error),
            )
        } catch (error: IllegalArgumentException) {
            ApiResult.NetworkError(
                error.message ?: "Endereço inválido",
                configError = true,
            )
        } finally {
            if (clientAcquired) releaseClient(endpoint)
        }
    }

    /** Certificado/fingerprint errado não se resolve tentando de novo. */
    private fun isTlsConfigFailure(error: Throwable): Boolean {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is java.security.cert.CertificateException ||
                cause is javax.net.ssl.SSLPeerUnverifiedException
            ) {
                return true
            }
            cause = cause.cause
        }
        return false
    }

    /**
     * Executa de forma cancelável: cancelar a coroutine cancela a chamada
     * HTTP em voo (nada de thread presa em execute() após pause/troca).
     */
    private suspend fun executeCancellable(call: Call): Response =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            if (!continuation.isActive) {
                call.cancel()
                return@suspendCancellableCoroutine
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    // Corrida de cancelamento: se a coroutine cancelou
                    // entre o isActive e o resume, o onCancellation
                    // fecha a Response em vez de vazá-la aberta.
                    continuation.resume(response) { response.close() }
                }
            })
        }

    /** Lê no máximo [maxBytes]; corpo maior é erro, nunca alocação livre. */
    private fun readBodyLimited(response: Response, maxBytes: Long): ByteArray {
        // OkHttp 5: Response.body é não-nulo.
        val body = response.body
        val declared = body.contentLength()
        if (declared > maxBytes) {
            throw IOException("Resposta do agente maior que o limite")
        }
        val source = body.source()
        // Pede um byte além do limite para detectar excesso sem ler tudo.
        source.request(maxBytes + 1)
        val buffer = source.buffer
        if (buffer.size > maxBytes) {
            throw IOException("Resposta do agente maior que o limite")
        }
        return buffer.readByteArray()
    }

    private fun <T> mapResponse(
        httpCode: Int,
        bodyText: String,
        allowEmptyBody: Boolean,
        decode: (String) -> T,
    ): ApiResult<T> {
        if (httpCode in 200..299) {
            if (bodyText.isBlank()) {
                // Corpo vazio só é sucesso onde o contrato espera Unit;
                // nos demais é resposta inválida, sem cast cego.
                return if (allowEmptyBody) {
                    ApiResult.Success(decode(""))
                } else {
                    ApiResult.ServerError(
                        httpCode, "decode_error",
                        "Resposta vazia do agente.",
                    )
                }
            }
            return try {
                ApiResult.Success(decode(bodyText))
            } catch (error: Exception) {
                ApiResult.ServerError(
                    httpCode, "decode_error", "Resposta inválida do agente.",
                )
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
        private const val MAX_CLIENTS = 8
        private val DEVICE_ID_PATTERN = Regex("[A-Za-z0-9._~-]{1,128}")
        const val MAX_JSON_BYTES = 2L * 1024 * 1024
        const val MAX_THUMBNAIL_BYTES = 1L * 1024 * 1024
        const val MAX_IMAGE_BYTES = 6L * 1024 * 1024

        fun normalizeFingerprint(value: String): String =
            value.lowercase().filter { it.isLetterOrDigit() }

        fun fingerprintOf(certificate: X509Certificate): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(certificate.encoded)
            return digest.joinToString("") { byte ->
                "%02x".format(java.util.Locale.US, byte.toInt() and 0xff)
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
            throw CertificateChangedException()
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
