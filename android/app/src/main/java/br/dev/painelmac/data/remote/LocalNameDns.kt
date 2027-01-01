package br.dev.painelmac.data.remote

import android.os.Build
import java.net.InetAddress
import java.net.UnknownHostException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns

/**
 * R8-3: Android < 12 (Fire OS 7) não resolve `.local` pelo sistema.
 * Resolve pelo anúncio mDNS do agente (TXT `host`), mantendo o nome
 * salvo. Sem anúncio correspondente, erro explicativo.
 */
class LocalNameDns(
    private val discover: () -> kotlinx.coroutines.flow.Flow<List<DiscoveredMac>>,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    private val systemDns: Dns = Dns.SYSTEM,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        if (sdkInt >= 31 || !hostname.endsWith(".local", ignoreCase = true)) {
            return systemDns.lookup(hostname)
        }
        val found = runBlocking {
            withTimeoutOrNull(TIMEOUT_MS) {
                runCatching {
                    discover().first { list ->
                        list.any {
                            it.hostName.equals(hostname, ignoreCase = true)
                        }
                    }
                }.getOrNull()
            }
        }
        val mac = found?.firstOrNull {
            it.hostName.equals(hostname, ignoreCase = true)
        } ?: throw UnknownHostException(
            "Este aparelho não resolve nomes .local; use o IP ou a aba Na rede",
        )
        return listOf(InetAddress.getByName(mac.host))
    }

    companion object {
        const val TIMEOUT_MS = 5_000L
    }
}
