package br.dev.painelmac.data.remote

import br.dev.painelmac.data.model.ClipboardItemDto
import br.dev.painelmac.data.model.MacDevice
import br.dev.painelmac.data.model.PainelJson
import br.dev.painelmac.data.model.StatsDto
import br.dev.painelmac.data.model.WsClipboardItemMessageDto
import br.dev.painelmac.data.model.WsClipboardRemovedMessageDto
import br.dev.painelmac.data.model.WsStatsMessageDto
import br.dev.painelmac.data.model.WsTypeMessageDto
import br.dev.painelmac.diagnostics.DiagLog
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

sealed interface SocketEvent {
    data object Connected : SocketEvent
    data class Stats(val data: StatsDto) : SocketEvent
    data class Closed(val code: Int, val reason: String) : SocketEvent
    data class Failure(val message: String) : SocketEvent
}

/**
 * WebSocket de estatísticas. Expõe eventos; reconexão e STALE ficam no
 * repositório, usando ReconnectPolicy e StaleThreshold do domínio.
 */
class StatsSocket(private val apiClient: ApiClient) {
    fun events(mac: MacDevice, intervalMs: Long): Flow<SocketEvent> = callbackFlow {
        val endpoint = MacEndpoint.from(mac)
        val url = apiClient.webSocketUrl(
            endpoint, "api/v1/ws/stats", mac.token,
            intervalMs.coerceIn(1_000, 60_000),
        )
        val request = Request.Builder().url(url).build()
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                trySend(SocketEvent.Connected)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val type = try {
                    PainelJson.decodeFromString<WsTypeMessageDto>(text).type
                } catch (error: Exception) {
                    return
                }
                if (type == "ping") return
                if (type == "stats") {
                    try {
                        val message = PainelJson
                            .decodeFromString<WsStatsMessageDto>(text)
                        message.data?.let { trySend(SocketEvent.Stats(it)) }
                    } catch (error: Exception) {
                        DiagLog.log("WS stats: mensagem inválida ignorada")
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                trySend(SocketEvent.Closed(code, reason))
                close()
            }

            override fun onFailure(
                webSocket: WebSocket,
                throwable: Throwable,
                response: Response?,
            ) {
                trySend(
                    SocketEvent.Failure(
                        throwable.message ?: "Falha no WebSocket",
                    ),
                )
                close()
            }
        }
        val webSocket = apiClient.okHttpClient(endpoint)
            .newWebSocket(request, listener)
        awaitClose {
            webSocket.close(1000, "cliente fechou")
            webSocket.cancel()
        }
    }
}

sealed interface ClipboardSocketEvent {
    data object Connected : ClipboardSocketEvent
    data class Item(val item: ClipboardItemDto) : ClipboardSocketEvent
    data class Removed(val id: Long) : ClipboardSocketEvent
    data object Cleared : ClipboardSocketEvent
    data class Closed(val code: Int, val reason: String) : ClipboardSocketEvent
    data class Failure(val message: String) : ClipboardSocketEvent
}

class ClipboardSocket(private val apiClient: ApiClient) {
    fun events(mac: MacDevice): Flow<ClipboardSocketEvent> = callbackFlow {
        val endpoint = MacEndpoint.from(mac)
        val url = apiClient.webSocketUrl(
            endpoint, "api/v1/ws/clipboard", mac.token,
        )
        val request = Request.Builder().url(url).build()
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                trySend(ClipboardSocketEvent.Connected)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val type = try {
                    PainelJson.decodeFromString<WsTypeMessageDto>(text).type
                } catch (error: Exception) {
                    return
                }
                when (type) {
                    "ping" -> Unit
                    "clipboard_item" -> try {
                        val message = PainelJson
                            .decodeFromString<WsClipboardItemMessageDto>(text)
                        message.data?.let {
                            trySend(ClipboardSocketEvent.Item(it))
                        }
                    } catch (error: Exception) {
                        DiagLog.log("WS clipboard: item inválido ignorado")
                    }
                    "clipboard_removed" -> try {
                        val message = PainelJson
                            .decodeFromString<WsClipboardRemovedMessageDto>(text)
                        message.data?.let {
                            trySend(ClipboardSocketEvent.Removed(it.id))
                        }
                    } catch (error: Exception) {
                        DiagLog.log("WS clipboard: remoção inválida ignorada")
                    }
                    "clipboard_cleared" -> trySend(ClipboardSocketEvent.Cleared)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                trySend(ClipboardSocketEvent.Closed(code, reason))
                close()
            }

            override fun onFailure(
                webSocket: WebSocket,
                throwable: Throwable,
                response: Response?,
            ) {
                trySend(
                    ClipboardSocketEvent.Failure(
                        throwable.message ?: "Falha no WebSocket",
                    ),
                )
                close()
            }
        }
        val webSocket = apiClient.okHttpClient(endpoint)
            .newWebSocket(request, listener)
        awaitClose {
            webSocket.close(1000, "cliente fechou")
            webSocket.cancel()
        }
    }
}
