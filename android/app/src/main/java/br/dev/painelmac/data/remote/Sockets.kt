package br.dev.painelmac.data.remote

import br.dev.painelmac.data.model.ClipboardItemDto
import br.dev.painelmac.data.model.MacDevice
import br.dev.painelmac.data.model.PainelJson
import br.dev.painelmac.data.model.StatsDto
import br.dev.painelmac.data.model.WsClipboardItemMessageDto
import br.dev.painelmac.data.model.WsClipboardRemovedMessageDto
import br.dev.painelmac.data.model.WsStatsMessageDto
import br.dev.painelmac.diagnostics.DiagLog
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

sealed interface SocketEvent {
    data object Connected : SocketEvent
    data class Stats(val data: StatsDto) : SocketEvent
    data class Closed(val code: Int, val reason: String) : SocketEvent
    data class Failure(
        val message: String,
        /** Host/TLS inválido: reconectar não resolve. */
        val configError: Boolean = false,
        /** Fingerprint não confere: certificado do Mac mudou. */
        val certificateChanged: Boolean = false,
    ) : SocketEvent
}

/** Tipo da mensagem sem decodificar o corpo duas vezes. */
private fun messageType(element: JsonObject): String? = try {
    element["type"]?.jsonPrimitive?.content
} catch (error: Exception) {
    null
}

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

/** Responde ao fechamento iniciado pelo servidor ecoando código/motivo. */
private fun respondToClosing(webSocket: WebSocket, code: Int, reason: String) {
    try {
        webSocket.close(code, reason)
    } catch (error: IllegalArgumentException) {
        // Motivo longo demais para o frame de resposta: fecha normal.
        webSocket.close(1000, null)
    }
}

/**
 * WebSocket de estatísticas. Expõe eventos; reconexão e STALE ficam no
 * repositório, usando ReconnectPolicy e StaleThreshold do domínio.
 *
 * O evento terminal (Closed/Failure) é garantido: vai com
 * trySendBlocking, nunca descartado porque o buffer encheu de amostras.
 * Host/TLS inválido é falha terminal de configuração, sem retry infinito.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class StatsSocket(private val apiClient: ApiClient) {
    fun events(mac: MacDevice, intervalMs: Long): Flow<SocketEvent> =
        callbackFlow {
            val endpoint = MacEndpoint.from(mac)
            apiClient.endpointConfigError(endpoint)?.let { error ->
                trySendBlocking(
                    SocketEvent.Failure(error, configError = true),
                )
                close()
                return@callbackFlow
            }
            val terminalSent = AtomicBoolean(false)
            fun sendTerminal(event: SocketEvent) {
                if (terminalSent.compareAndSet(false, true)) {
                    trySendBlocking(event)
                    close()
                }
            }
            val listener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    trySend(SocketEvent.Connected)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.length > ApiClient.MAX_JSON_BYTES) return
                    // Um parse só: tipo e corpo saem do mesmo JsonElement.
                    val element = try {
                        PainelJson.parseToJsonElement(text) as? JsonObject
                    } catch (error: Exception) {
                        null
                    } ?: return
                    when (messageType(element)) {
                        "ping" -> Unit
                        "stats" -> try {
                            val message = PainelJson
                                .decodeFromJsonElement<WsStatsMessageDto>(
                                    element,
                                )
                            message.data?.let {
                                trySend(SocketEvent.Stats(it))
                            }
                        } catch (error: Exception) {
                            DiagLog.log("WS stats: mensagem inválida ignorada")
                        }
                    }
                }

                override fun onClosing(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    // Fechamento iniciado pelo servidor (4401 revogado,
                    // 4429/1013 limite): sem onClosing o OkHttp entrega
                    // falha de rede e o código se perde — reconexão sem
                    // fim com "Sem conexão". Responde e entrega o
                    // código/motivo uma única vez (terminalSent); o
                    // onClosed seguinte é deduplicado.
                    respondToClosing(webSocket, code, reason)
                    sendTerminal(SocketEvent.Closed(code, reason))
                }

                override fun onClosed(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    sendTerminal(SocketEvent.Closed(code, reason))
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    throwable: Throwable,
                    response: Response?,
                ) {
                    sendTerminal(
                        SocketEvent.Failure(
                            throwable.message ?: "Falha no WebSocket",
                            configError = isTlsConfigFailure(throwable),
                            certificateChanged =
                                isCertificateChangedFailure(throwable),
                        ),
                    )
                }
            }
            var clientAcquired = false
            val webSocket = try {
                val url = apiClient.webSocketUrl(
                    endpoint, "api/v1/ws/stats", mac.token,
                    intervalMs.coerceIn(1_000, 60_000),
                )
                val request = Request.Builder().url(url).build()
                val client = apiClient.webSocketClient(endpoint)
                clientAcquired = true
                client.newWebSocket(request, listener)
            } catch (error: IllegalArgumentException) {
                if (clientAcquired) apiClient.releaseSocketClient(endpoint)
                trySendBlocking(
                    SocketEvent.Failure(
                        error.message ?: "Endereço/TLS inválido",
                        configError = true,
                    ),
                )
                close()
                return@callbackFlow
            }
            awaitClose {
                webSocket.close(1000, "cliente fechou")
                webSocket.cancel()
                apiClient.releaseSocketClient(endpoint)
            }
        }
}

sealed interface ClipboardSocketEvent {
    data object Connected : ClipboardSocketEvent
    data class Item(val item: ClipboardItemDto) : ClipboardSocketEvent
    data class Removed(val id: Long) : ClipboardSocketEvent
    data object Cleared : ClipboardSocketEvent
    data class Closed(val code: Int, val reason: String) : ClipboardSocketEvent
    data class Failure(
        val message: String,
        val configError: Boolean = false,
        /** Fingerprint não confere: certificado do Mac mudou. */
        val certificateChanged: Boolean = false,
    ) : ClipboardSocketEvent
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ClipboardSocket(private val apiClient: ApiClient) {
    fun events(mac: MacDevice): Flow<ClipboardSocketEvent> = callbackFlow {
        val endpoint = MacEndpoint.from(mac)
        apiClient.endpointConfigError(endpoint)?.let { error ->
            trySendBlocking(
                ClipboardSocketEvent.Failure(error, configError = true),
            )
            close()
            return@callbackFlow
        }
        val terminalSent = AtomicBoolean(false)
        fun sendTerminal(event: ClipboardSocketEvent) {
            if (terminalSent.compareAndSet(false, true)) {
                trySendBlocking(event)
                close()
            }
        }
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                trySend(ClipboardSocketEvent.Connected)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.length > ApiClient.MAX_JSON_BYTES) return
                val element = try {
                    PainelJson.parseToJsonElement(text) as? JsonObject
                } catch (error: Exception) {
                    null
                } ?: return
                when (messageType(element)) {
                    "ping" -> Unit
                    "clipboard_item" -> try {
                        val message = PainelJson
                            .decodeFromJsonElement<WsClipboardItemMessageDto>(
                                element,
                            )
                        message.data?.let {
                            trySend(ClipboardSocketEvent.Item(it))
                        }
                    } catch (error: Exception) {
                        DiagLog.log("WS clipboard: item inválido ignorado")
                    }
                    "clipboard_removed" -> try {
                        val message = PainelJson
                            .decodeFromJsonElement<WsClipboardRemovedMessageDto>(
                                element,
                            )
                        message.data?.let {
                            trySend(ClipboardSocketEvent.Removed(it.id))
                        }
                    } catch (error: Exception) {
                        DiagLog.log("WS clipboard: remoção inválida ignorada")
                    }
                    "clipboard_cleared" ->
                        trySend(ClipboardSocketEvent.Cleared)
                }
            }

            override fun onClosing(
                webSocket: WebSocket,
                code: Int,
                reason: String,
            ) {
                // Idem socket de estatísticas: 4401 (revogado) e 4409
                // (histórico desativado no Mac) chegam por onClosing;
                // sem isto viram falha de rede e reconexão sem fim.
                respondToClosing(webSocket, code, reason)
                sendTerminal(ClipboardSocketEvent.Closed(code, reason))
            }

            override fun onClosed(
                webSocket: WebSocket,
                code: Int,
                reason: String,
            ) {
                sendTerminal(ClipboardSocketEvent.Closed(code, reason))
            }

            override fun onFailure(
                webSocket: WebSocket,
                throwable: Throwable,
                response: Response?,
            ) {
                sendTerminal(
                    ClipboardSocketEvent.Failure(
                        throwable.message ?: "Falha no WebSocket",
                        configError = isTlsConfigFailure(throwable),
                        certificateChanged =
                            isCertificateChangedFailure(throwable),
                    ),
                )
            }
        }
        var clientAcquired = false
        val webSocket = try {
            val url = apiClient.webSocketUrl(
                endpoint, "api/v1/ws/clipboard", mac.token,
            )
            val request = Request.Builder().url(url).build()
            val client = apiClient.webSocketClient(endpoint)
            clientAcquired = true
            client.newWebSocket(request, listener)
        } catch (error: IllegalArgumentException) {
            if (clientAcquired) apiClient.releaseSocketClient(endpoint)
            trySendBlocking(
                ClipboardSocketEvent.Failure(
                    error.message ?: "Endereço/TLS inválido",
                    configError = true,
                ),
            )
            close()
            return@callbackFlow
        }
        awaitClose {
            webSocket.close(1000, "cliente fechou")
            webSocket.cancel()
            apiClient.releaseSocketClient(endpoint)
        }
    }
}
