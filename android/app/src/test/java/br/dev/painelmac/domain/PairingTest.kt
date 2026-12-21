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
            "painelmac://pair?host=192.168.1.28&port=8765&code=K7P4-9QXM" +
                "&name=MacBook-Air-de-Sandro",
        )
        assertEquals("192.168.1.28", request?.host)
        assertEquals(8765, request?.port)
        assertEquals("K7P49QXM", request?.code)
        assertEquals("MacBook-Air-de-Sandro", request?.name)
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
        assertTrue(PairingParser.isValidHost("MacBook-Air-de-Sandro.local"))
        assertTrue(PairingParser.isValidHost("192.168.1.28"))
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
