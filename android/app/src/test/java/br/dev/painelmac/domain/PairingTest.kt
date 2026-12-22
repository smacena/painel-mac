package br.dev.painelmac.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingParserTest {

    @Test
    fun `url valida com codigo`() {
        val request = PairingParser.parse(
            "painelmac://pair?host=192.168.1.10&port=8765&code=K7P4-9QXM" +
                "&name=MacBook-de-Exemplo",
        )
        assertEquals("192.168.1.10", request?.host)
        assertEquals(8765, request?.port)
        assertEquals("K7P49QXM", request?.code)
        assertEquals("MacBook-de-Exemplo", request?.name)
        assertEquals(false, request?.tls)
    }

    @Test
    fun `url valida com tls e fingerprint`() {
        // Fingerprint precisa ser o SHA-256 completo (64 hex).
        val fingerprint = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val request = PairingParser.parse(
            "painelmac://pair?host=mac.local&port=8765&code=ABCD2345" +
                "&tls=1&fp=$fingerprint",
        )
        assertEquals(true, request?.tls)
        assertEquals(fingerprint, request?.tlsFingerprint)
    }

    @Test
    fun `urls invalidas`() {
        assertNull(PairingParser.parse("https://exemplo.com"))
        assertNull(PairingParser.parse("painelmac://pair?port=8765&code=ABCD2345"))
        assertNull(
            PairingParser.parse("painelmac://pair?host=&port=8765&code=ABCD2345"),
        )
        assertNull(
            PairingParser.parse(
                "painelmac://pair?host=mac.local&port=70000&code=ABCD2345",
            ),
        )
        assertNull(
            PairingParser.parse(
                "painelmac://pair?host=mac.local&port=0&code=ABCD2345",
            ),
        )
        assertNull(
            PairingParser.parse(
                "painelmac://pair?host=mac.local&port=8765&code=CURTO",
            ),
        )
        assertNull(
            PairingParser.parse(
                "painelmac://pair?host=mac.local&port=8765&code=ABCD2345&tls=1",
            ),
        )
        assertNull(
            PairingParser.parse(
                "painelmac://pair?host=mac local&port=8765&code=ABCD2345",
            ),
        )
    }

    @Test
    fun `host valido e invalido`() {
        assertTrue(PairingParser.isValidHost("MacBook-de-Exemplo.local"))
        assertTrue(PairingParser.isValidHost("192.168.1.10"))
        assertFalse(PairingParser.isValidHost(""))
        assertFalse(PairingParser.isValidHost("com espaco"))
        assertFalse(PairingParser.isValidHost("a/b"))
    }
}

class PairingCodeTest {

    @Test
    fun `aceita minusculas e hifen`() {
        assertTrue(PairingCode.isValid("k7p4-9qxm"))
        assertTrue(PairingCode.isValid("K7P49QXM"))
        assertEquals("K7P4-9QXM", PairingCode.format("k7p49qxm"))
        assertEquals("K7P49QXM", PairingCode.normalize("k7p4-9qxm"))
    }

    @Test
    fun `rejeita tamanho errado e caracteres confundiveis`() {
        assertFalse(PairingCode.isValid("ABC123"))
        assertFalse(PairingCode.isValid("ABCD23456"))
        assertFalse(PairingCode.isValid("ABCO2345")) // O não entra no alfabeto
        assertFalse(PairingCode.isValid("ABC12345")) // 1 não entra
        assertFalse(PairingCode.isValid(""))
    }

    @Test
    fun `classifica codigo token e invalido`() {
        assertEquals(
            PairingCode.CredentialKind.CODE,
            PairingCode.classify("K7P4-9QXM"),
        )
        assertEquals(
            PairingCode.CredentialKind.TOKEN,
            PairingCode.classify("a".repeat(43)),
        )
        assertEquals(
            PairingCode.CredentialKind.INVALID,
            PairingCode.classify("qualquer coisa"),
        )
    }
}

class TlsFingerprintTest {

    @Test
    fun `aceita 64 hex com ou sem separadores`() {
        val hex = "0123456789abcdef".repeat(4)
        assertTrue(TlsFingerprint.isValid(hex))
        assertTrue(TlsFingerprint.isValid(hex.uppercase()))
        assertTrue(
            TlsFingerprint.isValid(
                hex.chunked(2).joinToString(":"),
            ),
        )
    }

    @Test
    fun `recusa vazio curto e nao hex`() {
        assertFalse(TlsFingerprint.isValid(null))
        assertFalse(TlsFingerprint.isValid(""))
        assertFalse(TlsFingerprint.isValid("abcd"))
        assertFalse(TlsFingerprint.isValid("g".repeat(64)))
    }

    @Test
    fun `qr tls sem fingerprint valido e recusado`() {
        val base = "painelmac://pair?host=mac.local&port=8765&code=ABCD2345"
        assertNull(PairingParser.parse("$base&tls=1"))
        assertNull(PairingParser.parse("$base&tls=1&fp=abcd"))
        val hex = "0123456789abcdef".repeat(4)
        val parsed = PairingParser.parse("$base&tls=1&fp=$hex")
        assertEquals(true, parsed?.tls)
        assertEquals(hex, parsed?.tlsFingerprint)
    }
}

class PairingParserHardeningTest {

    @Test
    fun `parametro duplicado e recusado`() {
        val raw = "painelmac://pair?host=mac.local&host=outro.local" +
            "&port=8765&code=ABCD2345"
        assertNull(PairingParser.parse(raw))
    }
}

class HostValidationTest {

    @Test
    fun `hosts validos`() {
        assertTrue(PairingParser.isValidHost("macbook.local"))
        assertTrue(PairingParser.isValidHost("192.168.0.10"))
        assertTrue(PairingParser.isValidHost("10.0.0.1"))
        assertTrue(PairingParser.isValidHost("::1"))
        assertTrue(PairingParser.isValidHost("[fe80::1]"))
        assertTrue(PairingParser.isValidHost("2001:db8::ffff:192.168.0.1"))
        assertTrue(PairingParser.isValidHost("mac-1.casa.local."))
    }

    @Test
    fun `hosts que o okhttp rejeita ou interpreta diferente`() {
        assertFalse(PairingParser.isValidHost("mac_book.local"))
        assertFalse(PairingParser.isValidHost("mac book.local"))
        assertFalse(PairingParser.isValidHost("mac.local:8765"))
        assertFalse(PairingParser.isValidHost("192.168.001.1"))
        assertFalse(PairingParser.isValidHost("999.168.0.1"))
        assertFalse(PairingParser.isValidHost("2130706433"))
        assertFalse(PairingParser.isValidHost("0x7f.0.0.1"))
        assertFalse(PairingParser.isValidHost("-mac.local"))
        assertFalse(PairingParser.isValidHost("mac-.local"))
        assertFalse(PairingParser.isValidHost("mac..local"))
        assertFalse(PairingParser.isValidHost("fe80::1%eth0"))
        assertFalse(PairingParser.isValidHost("[::1"))
        assertFalse(PairingParser.isValidHost("::1::2"))
        assertFalse(PairingParser.isValidHost("a/b"))
        assertFalse(PairingParser.isValidHost("a?b"))
        assertFalse(PairingParser.isValidHost(""))
    }
}

class PairingTlsTest {

    private val fingerprint = "a".repeat(64)
    private val base =
        "painelmac://pair?host=mac.local&port=8765&code=ABCD2345"

    @Test
    fun `tls valido com fingerprint valido`() {
        val parsed = PairingParser.parse("$base&tls=1&fp=$fingerprint")
        assertTrue(parsed?.tls == true)
        assertEquals(fingerprint, parsed?.tlsFingerprint)
    }

    @Test
    fun `tls invalido nao degrada para http`() {
        assertNull(PairingParser.parse("$base&tls=2&fp=$fingerprint"))
        assertNull(PairingParser.parse("$base&tls=sim&fp=$fingerprint"))
        assertNull(PairingParser.parse("$base&tls=1&fp=xyz"))
        assertNull(PairingParser.parse("$base&tls=1"))
        // Fingerprint sem TLS ligado é ambíguo: recusa.
        assertNull(PairingParser.parse("$base&fp=$fingerprint"))
        assertNull(PairingParser.parse("$base&tls=0&fp=$fingerprint"))
    }

    @Test
    fun `sem tls e sem fingerprint continua http`() {
        val parsed = PairingParser.parse(base)
        assertTrue(parsed?.tls == false)
        assertNull(parsed?.tlsFingerprint)
    }
}
