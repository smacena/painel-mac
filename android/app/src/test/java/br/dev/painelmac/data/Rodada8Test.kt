package br.dev.painelmac.data

import br.dev.painelmac.data.model.MacDevice
import br.dev.painelmac.data.remote.DiscoveredMac
import br.dev.painelmac.data.remote.LocalNameDns
import br.dev.painelmac.data.remote.MacEndpoint
import br.dev.painelmac.ui.devices.existingTokenFor
import java.net.UnknownHostException
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class Rodada8Test {
    private fun mac(host: String, tls: Boolean = false, fp: String? = null) =
        MacDevice("id", "Mac", host, 8765, "token-123", "dev", tls, fp)

    @Test
    fun tokenSoParaMesmoEndereco() {
        val macs = listOf(mac("192.168.1.10"))
        assertEquals(
            "token-123",
            existingTokenFor(MacEndpoint("192.168.1.10", 8765), macs),
        )
        assertNull(existingTokenFor(MacEndpoint("192.168.1.11", 8765), macs))
        assertNull(existingTokenFor(MacEndpoint("192.168.1.10", 9999), macs))
    }

    @Test
    fun tokenTlsExigeMesmoFingerprint() {
        val macs = listOf(mac("mac.local", tls = true, fp = "AA"))
        assertEquals(
            "token-123",
            existingTokenFor(MacEndpoint("mac.local", 8765, true, "aa"), macs),
        )
        assertNull(
            existingTokenFor(MacEndpoint("mac.local", 8765, true, "BB"), macs),
        )
    }

    @Test
    fun localResolvePeloAnuncio() {
        val dns = LocalNameDns(
            discover = {
                flowOf(
                    listOf(
                        DiscoveredMac(
                            "Mac (Painel Mac)", "Mac", "192.168.1.10",
                            8765, hostName = "mac.local",
                        ),
                    ),
                )
            },
            sdkInt = 28,
        )
        assertEquals("192.168.1.10", dns.lookup("mac.local")[0].hostAddress)
    }

    @Test
    fun localDesconhecidoErroExplicativo() {
        val dns = LocalNameDns(
            discover = { flowOf(emptyList()) },
            sdkInt = 28,
        )
        val error = assertThrows(UnknownHostException::class.java) {
            dns.lookup("outro.local")
        }
        assertEquals(
            "Este aparelho não resolve nomes .local; " +
                "use o IP ou a aba Na rede",
            error.message,
        )
    }
}
