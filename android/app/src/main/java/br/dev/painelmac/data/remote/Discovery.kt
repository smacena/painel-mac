package br.dev.painelmac.data.remote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import br.dev.painelmac.diagnostics.DiagLog
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

data class DiscoveredMac(
    val serviceName: String,
    val displayName: String,
    val host: String,
    val port: Int,
)

/**
 * Descoberta mDNS (_painelmac._tcp) com NsdManager. Segura um MulticastLock
 * só durante a busca e libera ao sair. Pode ser instável no Fire OS; a aba
 * Manual sempre fica disponível.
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

        val found = linkedMapOf<String, DiscoveredMac>()
        val resolving = mutableSetOf<String>()

        fun emit() {
            trySend(found.values.toList())
        }

        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                synchronized(resolving) { resolving.remove(serviceInfo.serviceName) }
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                synchronized(resolving) { resolving.remove(serviceInfo.serviceName) }
                val hostAddress = serviceInfo.host?.hostAddress ?: return
                val txtName = try {
                    serviceInfo.attributes["name"]?.let { String(it, Charsets.UTF_8) }
                } catch (error: Exception) {
                    null
                }
                val display = txtName?.takeIf { it.isNotBlank() }
                    ?: serviceInfo.serviceName
                        .removeSuffix(" (Painel Mac)")
                        .ifBlank { hostAddress }
                synchronized(found) {
                    found[serviceInfo.serviceName] = DiscoveredMac(
                        serviceName = serviceInfo.serviceName,
                        displayName = display,
                        host = hostAddress,
                        port = serviceInfo.port,
                    )
                }
                emit()
            }
        }

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val shouldResolve = synchronized(resolving) {
                    resolving.add(serviceInfo.serviceName)
                }
                if (shouldResolve) {
                    try {
                        nsdManager.resolveService(serviceInfo, resolveListener)
                    } catch (error: Exception) {
                        synchronized(resolving) {
                            resolving.remove(serviceInfo.serviceName)
                        }
                    }
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                synchronized(found) { found.remove(serviceInfo.serviceName) }
                emit()
            }

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                DiagLog.log("mDNS: descoberta falhou ($errorCode)")
                trySend(emptyList())
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }

        try {
            nsdManager.discoverServices(
                SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener,
            )
        } catch (error: Exception) {
            DiagLog.log("mDNS: erro ao iniciar (${error.javaClass.simpleName})")
            trySend(emptyList())
        }
        trySend(emptyList())

        awaitClose {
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
    }
}
