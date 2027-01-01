package br.dev.painelmac.data.remote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import br.dev.painelmac.diagnostics.DiagLog
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch

data class DiscoveredMac(
    val serviceName: String,
    val displayName: String,
    val host: String,
    val port: Int,
    val hostName: String? = null,
)

/**
 * Descoberta mDNS (_painelmac._tcp) com NsdManager. Segura um MulticastLock
 * só durante a busca e libera ao sair. Pode ser instável no Fire OS; a aba
 * Manual sempre fica disponível.
 *
 * Resoluções passam por uma fila serializada (o NsdManager antigo recusa
 * resolve concorrente) com até 3 tentativas por serviço e timeout por
 * tentativa. Cada tentativa tem geração própria (listener novo): callback
 * atrasado de tentativa vencida/perdida é ignorado e nunca limpa o
 * in-flight da tentativa atual nem ressuscita serviço perdido.
 */
class MacDiscovery(private val context: Context) {

    fun discover(): Flow<List<DiscoveredMac>> = callbackFlow {
        val nsdManager = context.getSystemService(Context.NSD_SERVICE)
            as? NsdManager
        if (nsdManager == null) {
            trySend(emptyList())
            close()
            return@callbackFlow
        }
        val wifiManager = context.applicationContext
            .getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val multicastLock = wifiManager?.createMulticastLock("painelmac-mdns")
        try {
            multicastLock?.setReferenceCounted(false)
            multicastLock?.acquire()
        } catch (error: Exception) {
            DiagLog.log("mDNS: sem MulticastLock (${error.javaClass.simpleName})")
        }

        val lock = Any()
        val found = linkedMapOf<String, DiscoveredMac>()
        val resolving = mutableSetOf<String>()
        val retryWaiting = mutableSetOf<String>()
        val queue = ArrayDeque<NsdServiceInfo>()
        val attempts = mutableMapOf<String, Int>()
        // Época por serviço: "lost" invalida retries agendados antes dele.
        val epochs = mutableMapOf<String, Long>()
        var resolveInFlight: String? = null
        var resolveInFlightGeneration = 0L
        var nextGeneration = 0L
        var timeoutJob: Job? = null
        var closed = false

        // Chamado sempre com o lock segurado.
        fun emitLocked() {
            trySend(found.values.toList())
        }

        lateinit var pumpQueue: () -> Unit

        fun scheduleRetry(serviceInfo: NsdServiceInfo) {
            val name = serviceInfo.serviceName
            val (attempt, epoch) = synchronized(lock) {
                if (closed) return
                resolving.remove(name)
                val next = (attempts[name] ?: 0) + 1
                attempts[name] = next
                if (next < MAX_RESOLVE_ATTEMPTS) retryWaiting += name
                next to (epochs[name] ?: 0L)
            }
            if (attempt >= MAX_RESOLVE_ATTEMPTS) {
                synchronized(lock) { attempts.remove(name) }
                pumpQueue()
                return
            }
            launch {
                delay(RETRY_DELAY_MS * attempt)
                synchronized(lock) {
                    retryWaiting.remove(name)
                    if (!closed && (epochs[name] ?: 0L) == epoch &&
                        name !in found && resolving.add(name)
                    ) {
                        queue.addLast(serviceInfo)
                    }
                }
                pumpQueue()
            }
            pumpQueue()
        }

        // Listener por tentativa, capturando a geração: callback velho
        // (timeout/lost já passaram) não mexe no estado atual.
        fun resolveListener(
            generation: Long,
            serviceName: String,
        ): NsdManager.ResolveListener = object : NsdManager.ResolveListener {
            /** true se esta tentativa ainda é a vigente; limpa o in-flight. */
            fun claimCompletion(): Boolean = synchronized(lock) {
                if (closed || resolveInFlightGeneration != generation ||
                    resolveInFlight != serviceName
                ) {
                    false
                } else {
                    resolveInFlight = null
                    resolveInFlightGeneration = 0L
                    timeoutJob?.cancel()
                    timeoutJob = null
                    true
                }
            }

            override fun onResolveFailed(
                serviceInfo: NsdServiceInfo,
                errorCode: Int,
            ) {
                if (claimCompletion()) scheduleRetry(serviceInfo)
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                val hostAddress = serviceInfo.host?.hostAddress
                if (hostAddress == null) {
                    if (claimCompletion()) scheduleRetry(serviceInfo)
                    return
                }
                val txtName = try {
                    serviceInfo.attributes["name"]
                        ?.let { String(it, Charsets.UTF_8) }
                } catch (error: Exception) {
                    null
                }
                val txtHost = try {
                    serviceInfo.attributes["host"]
                        ?.let { String(it, Charsets.UTF_8) }
                } catch (error: Exception) {
                    null
                }
                val display = txtName?.takeIf { it.isNotBlank() }
                    ?: serviceInfo.serviceName
                        .removeSuffix(" (Painel Mac)")
                        .ifBlank { hostAddress }
                val claimed = synchronized(lock) {
                    if (closed ||
                        resolveInFlightGeneration != generation ||
                        resolveInFlight != serviceName
                    ) {
                        false
                    } else {
                        resolveInFlight = null
                        resolveInFlightGeneration = 0L
                        timeoutJob?.cancel()
                        timeoutJob = null
                        resolving.remove(serviceName)
                        attempts.remove(serviceName)
                        found[serviceName] = DiscoveredMac(
                            serviceName = serviceName,
                            displayName = display,
                            host = hostAddress,
                            port = serviceInfo.port,
                            hostName = txtHost,
                        )
                        emitLocked()
                        true
                    }
                }
                if (claimed) pumpQueue()
            }
        }

        pumpQueue = {
            val next = synchronized(lock) {
                if (closed || resolveInFlight != null) {
                    null
                } else {
                    val candidate = queue.removeFirstOrNull()
                    if (candidate == null) {
                        null
                    } else {
                        val generation = ++nextGeneration
                        resolveInFlight = candidate.serviceName
                        resolveInFlightGeneration = generation
                        candidate to generation
                    }
                }
            }
            if (next != null) {
                val (candidate, generation) = next
                // Timeout da tentativa: sem callback em RESOLVE_TIMEOUT_MS,
                // libera o in-flight e agenda retry como uma falha.
                val job = launch {
                    delay(RESOLVE_TIMEOUT_MS)
                    val timedOut = synchronized(lock) {
                        if (!closed &&
                            resolveInFlightGeneration == generation &&
                            resolveInFlight == candidate.serviceName
                        ) {
                            resolveInFlight = null
                            resolveInFlightGeneration = 0L
                            timeoutJob = null
                            true
                        } else {
                            false
                        }
                    }
                    if (timedOut) {
                        DiagLog.log("mDNS: resolve expirou, tentando de novo")
                        scheduleRetry(candidate)
                    }
                }
                synchronized(lock) {
                    if (resolveInFlightGeneration == generation) {
                        timeoutJob = job
                    } else {
                        job.cancel()
                    }
                }
                try {
                    nsdManager.resolveService(
                        candidate,
                        resolveListener(generation, candidate.serviceName),
                    )
                } catch (error: Exception) {
                    val claimed = synchronized(lock) {
                        if (resolveInFlightGeneration == generation) {
                            resolveInFlight = null
                            resolveInFlightGeneration = 0L
                            timeoutJob?.cancel()
                            timeoutJob = null
                            true
                        } else {
                            false
                        }
                    }
                    if (claimed) scheduleRetry(candidate)
                }
            }
        }

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                synchronized(lock) {
                    if (!closed &&
                        serviceInfo.serviceName !in retryWaiting &&
                        resolving.add(serviceInfo.serviceName)
                    ) {
                        queue.addLast(serviceInfo)
                    }
                }
                pumpQueue()
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                synchronized(lock) {
                    val name = serviceInfo.serviceName
                    found.remove(name)
                    resolving.remove(name)
                    retryWaiting.remove(name)
                    attempts.remove(name)
                    epochs[name] = (epochs[name] ?: 0L) + 1
                    queue.removeAll { it.serviceName == name }
                    // Limpa o in-flight deste serviço e invalida a geração:
                    // o callback atrasado dele vira no-op.
                    if (resolveInFlight == name) {
                        resolveInFlight = null
                        resolveInFlightGeneration = 0L
                        timeoutJob?.cancel()
                        timeoutJob = null
                    }
                    if (!closed) emitLocked()
                }
                pumpQueue()
            }

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(
                serviceType: String,
                errorCode: Int,
            ) {
                DiagLog.log("mDNS: descoberta falhou ($errorCode)")
                synchronized(lock) { if (!closed) emitLocked() }
            }

            override fun onStopDiscoveryFailed(
                serviceType: String,
                errorCode: Int,
            ) = Unit
        }

        try {
            nsdManager.discoverServices(
                SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener,
            )
        } catch (error: Exception) {
            DiagLog.log("mDNS: erro ao iniciar (${error.javaClass.simpleName})")
        }
        synchronized(lock) { emitLocked() }

        awaitClose {
            synchronized(lock) {
                closed = true
                found.clear()
                resolving.clear()
                retryWaiting.clear()
                queue.clear()
                attempts.clear()
                epochs.clear()
                resolveInFlight = null
                resolveInFlightGeneration = 0L
                timeoutJob?.cancel()
                timeoutJob = null
            }
            try {
                nsdManager.stopServiceDiscovery(discoveryListener)
            } catch (error: Exception) {
                // Já parado; nada a fazer.
            }
            try {
                if (multicastLock?.isHeld == true) multicastLock.release()
            } catch (error: Exception) {
                // Lock já liberado.
            }
        }
    }

    companion object {
        const val SERVICE_TYPE = "_painelmac._tcp"
        private const val MAX_RESOLVE_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 1_000L
        private const val RESOLVE_TIMEOUT_MS = 5_000L
    }
}
