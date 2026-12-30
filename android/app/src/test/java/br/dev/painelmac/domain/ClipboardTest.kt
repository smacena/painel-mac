package br.dev.painelmac.domain

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardFilterTest {

    @Test
    fun `texto vazio e grande demais`() {
        assertEquals(
            ClipboardFilter.Decision.EMPTY, ClipboardFilter.evaluate("   "),
        )
        assertEquals(
            ClipboardFilter.Decision.EMPTY, ClipboardFilter.evaluate(null),
        )
        assertEquals(
            ClipboardFilter.Decision.TOO_LARGE,
            ClipboardFilter.evaluate("a".repeat(101 * 1024)),
        )
    }

    @Test
    fun `clipe sensivel e ignorado`() {
        assertEquals(
            ClipboardFilter.Decision.SENSITIVE,
            ClipboardFilter.evaluate("texto comum", isSensitive = true),
        )
    }

    @Test
    fun `segredos conhecidos sao ignorados`() {
        val secrets = listOf(
            "ghp_1234567890abcdefghij",
            "sk-1234567890abcdefghij",
            "AKIAIOSFODNN7EXAMPLE",
            "xoxb-1234567890-abcdefghij",
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.assinatura",
            "-----BEGIN PRIVATE KEY-----\nabc",
            "Ab3dEf6hIjKlMnOpQrStUv", // token aleatório
            "senhaGerada123!@#xyz",
        )
        for (secret in secrets) {
            assertEquals(
                secret,
                ClipboardFilter.Decision.SECRET_LIKE,
                ClipboardFilter.evaluate(secret),
            )
        }
    }

    @Test
    fun `frase url e email nao sao segredo`() {
        val normal = listOf(
            "Reunião amanhã às 14h, sala 3",
            "https://exemplo.com/artigo-com-nome-bem-longo-123456",
            "sandro@exemplo.com.br",
            "comprar leite e pão",
        )
        for (text in normal) {
            assertEquals(
                text,
                ClipboardFilter.Decision.STORE,
                ClipboardFilter.evaluate(text),
            )
        }
    }

    @Test
    fun `tipos de item`() {
        assertEquals("url", ClipboardFilter.kindOf("https://exemplo.com"))
        assertEquals("email", ClipboardFilter.kindOf("a@b.com"))
        assertEquals("text", ClipboardFilter.kindOf("qualquer texto"))
    }
}

class PasswordFieldDetectorTest {

    @Test
    fun `variacoes de senha bloqueiam`() {
        // TYPE_CLASS_TEXT | variações de senha
        assertTrue(PasswordFieldDetector.isPassword(0x01 or 0x80))
        assertTrue(PasswordFieldDetector.isPassword(0x01 or 0x90))
        assertTrue(PasswordFieldDetector.isPassword(0x01 or 0xe0))
        // TYPE_CLASS_NUMBER | variação de senha numérica
        assertTrue(PasswordFieldDetector.isPassword(0x02 or 0x10))
    }

    @Test
    fun `campos comuns nao bloqueiam`() {
        assertFalse(PasswordFieldDetector.isPassword(0x01)) // texto comum
        assertFalse(PasswordFieldDetector.isPassword(0x01 or 0x20)) // email
        assertFalse(PasswordFieldDetector.isPassword(0x02)) // número
        assertFalse(PasswordFieldDetector.isPassword(0))
    }
}

class PhoneHistoryStoreTest {

    /** Cifra falsa para testar ida e volta sem Android. */
    private class FakeCipher : TextCipher {
        override fun encrypt(plainText: String): String =
            "fake:" + plainText.reversed()

        override fun decrypt(cipherText: String): String? =
            if (cipherText.startsWith("fake:")) {
                cipherText.substring(5).reversed()
            } else {
                null
            }
    }

    @Test
    fun `cifra falsa faz ida e volta`() {
        val cipher = FakeCipher()
        val encrypted = cipher.encrypt("segredo do histórico")
        assertFalse(encrypted.contains("segredo"))
        assertEquals("segredo do histórico", cipher.decrypt(encrypted))
        assertNull(cipher.decrypt("sem prefixo"))
    }

    @Test
    fun `duplicata sobe para o topo`() {
        val history = PhoneHistory()
        history.addPhone("primeiro item", 1_000, "1")
        history.addPhone("segundo item", 2_000, "2")
        history.addPhone("primeiro item", 3_000, "3")
        val items = history.phoneItems(3_000)
        assertEquals(2, items.size)
        assertEquals("primeiro item", items.first().text)
        assertEquals("3", items.first().id)
    }

    @Test
    fun `limite de cem itens e expiracao de vinte e quatro horas`() {
        val history = PhoneHistory()
        for (index in 1..105) {
            history.addPhone("item numero $index", index * 1_000L, "$index")
        }
        assertEquals(100, history.phoneItems(200_000).size)

        val expiring = PhoneHistory()
        expiring.addPhone("item velho", 0, "old")
        expiring.addPhone("item novo", PhoneHistory.EXPIRE_MS + 1, "new")
        val items = expiring.phoneItems(PhoneHistory.EXPIRE_MS + 1)
        assertEquals(listOf("item novo"), items.map { it.text })
    }

    @Test
    fun `limite de vinte fixados`() {
        val history = PhoneHistory()
        for (index in 1..20) {
            assertTrue(history.pin("fixado $index", index * 1_000L, "$index"))
        }
        assertFalse(history.pin("fixado 21", 21_000, "21"))
        // Fixar de novo o mesmo texto só sobe para o topo.
        assertTrue(history.pin("fixado 1", 22_000, "again"))
        assertEquals("fixado 1", history.pinnedItems().first().text)
        assertEquals(20, history.pinnedItems().size)
    }

    @Test
    fun `segredo nao entra no historico do celular`() {
        val history = PhoneHistory()
        assertNull(history.addPhone("ghp_1234567890abcdefghij", 0, "1"))
        assertTrue(history.phoneItems(0).isEmpty())
    }
}

class ClipboardPanelLogicTest {

    private fun macItem(
        id: Long,
        preview: String,
        truncated: Boolean = false,
        kind: String = "text",
    ) = PanelItem(
        key = "mac:$id",
        macId = id,
        localId = null,
        kind = kind,
        preview = preview,
        fullText = null,
        truncated = truncated,
        sourceApp = "Safari",
        timestampMs = 0,
    )

    @Test
    fun `busca ignora maiusculas e imagens`() {
        val items = listOf(
            macItem(1, "Reunião amanhã"),
            macItem(2, "", kind = "image"),
            macItem(3, "outra coisa"),
        )
        assertEquals(
            listOf(1L),
            ClipboardPanelLogic.filter(items, "REUNIÃO").map { it.macId },
        )
        assertEquals(3, ClipboardPanelLogic.filter(items, "").size)
        assertTrue(ClipboardPanelLogic.filter(items, "image").isEmpty())
    }

    @Test
    fun `truncado busca completo e nunca cola previa se falhar`() {
        val item = macItem(7, "prévia curta", truncated = true)
        assertEquals(
            ClipboardPanelLogic.PasteDecision.FetchFull(7),
            ClipboardPanelLogic.decidePaste(item, passwordField = false),
        )
        assertEquals(
            ClipboardPanelLogic.PasteDecision.FailedNoPaste,
            ClipboardPanelLogic.decidePaste(
                item,
                passwordField = false,
                fetchedFullText = null,
                fetchAttempted = true,
            ),
        )
        assertEquals(
            ClipboardPanelLogic.PasteDecision.Paste("texto completo"),
            ClipboardPanelLogic.decidePaste(
                item,
                passwordField = false,
                fetchedFullText = "texto completo",
                fetchAttempted = true,
            ),
        )
    }

    @Test
    fun `item curto do mac sem truncar busca completo e nao cola previa`() {
        // Prévia achata quebras de linha: "linha 1 linha 2" não pode ser
        // colado no lugar do original de duas linhas, mesmo curto.
        val item = macItem(9, "linha 1 linha 2", truncated = false)
        assertEquals(
            ClipboardPanelLogic.PasteDecision.FetchFull(9),
            ClipboardPanelLogic.decidePaste(item, passwordField = false),
        )
        assertEquals(
            ClipboardPanelLogic.PasteDecision.FailedNoPaste,
            ClipboardPanelLogic.decidePaste(
                item,
                passwordField = false,
                fetchedFullText = null,
                fetchAttempted = true,
            ),
        )
        assertEquals(
            ClipboardPanelLogic.PasteDecision.Paste("linha 1\nlinha 2"),
            ClipboardPanelLogic.decidePaste(
                item,
                passwordField = false,
                fetchedFullText = "linha 1\nlinha 2",
                fetchAttempted = true,
            ),
        )
    }

    @Test
    fun `campo de senha bloqueia e item local cola direto`() {
        val local = PanelItem(
            key = "phone:1", macId = null, localId = "1", kind = "text",
            preview = "oi", fullText = "oi", truncated = false,
            sourceApp = null, timestampMs = 0,
        )
        assertEquals(
            ClipboardPanelLogic.PasteDecision.BlockedPassword,
            ClipboardPanelLogic.decidePaste(local, passwordField = true),
        )
        assertEquals(
            ClipboardPanelLogic.PasteDecision.Paste("oi"),
            ClipboardPanelLogic.decidePaste(local, passwordField = false),
        )
    }

    @Test
    fun `blocos de oito mil caracteres`() {
        val chunks = ClipboardPanelLogic.chunkText("a".repeat(20_000))
        assertEquals(listOf(8_000, 8_000, 4_000), chunks.map { it.length })
        assertTrue(ClipboardPanelLogic.chunkText("").isEmpty())
    }

    @Test
    fun `estados do mac`() {
        assertEquals(
            MacClipboardState.DISABLED,
            MacClipboardState.valueOf("DISABLED"),
        )
        assertEquals(3, ClipboardTab.values().size)
    }
}

class ImageInsertTest {

    @Test
    fun `cola direto so se o campo aceita imagem`() {
        assertEquals(
            ImageInsert.Decision.COMMIT_CONTENT,
            ImageInsert.decide(arrayOf("image/png")),
        )
        assertEquals(
            ImageInsert.Decision.COMMIT_CONTENT,
            ImageInsert.decide(arrayOf("text/plain", "image/*")),
        )
        assertEquals(
            ImageInsert.Decision.ACTIONS,
            ImageInsert.decide(arrayOf("text/plain")),
        )
        assertEquals(
            ImageInsert.Decision.ACTIONS,
            ImageInsert.decide(null),
        )
        assertEquals(
            ImageInsert.Decision.ACTIONS,
            ImageInsert.decide(emptyArray()),
        )
    }
}

class TempFileCleanerTest {

    @Test
    fun `apaga temporarios velhos e mantem novos`() {
        val directory = Files.createTempDirectory("painelmac-test").toFile()
        try {
            val old = File(directory, "old.png").apply {
                writeText("x")
                setLastModified(0)
            }
            val fresh = File(directory, "fresh.png").apply {
                writeText("x")
                setLastModified(1_000_000)
            }
            val removed = TempFileCleaner.cleanOld(
                directory, nowMs = 1_000_000, maxAgeMs = 600_000,
            )
            assertEquals(1, removed)
            assertFalse(old.exists())
            assertTrue(fresh.exists())
            assertEquals(1, TempFileCleaner.cleanAll(directory))
            assertFalse(fresh.exists())
        } finally {
            directory.deleteRecursively()
        }
    }
}

class ClipboardSnapshotMergeTest {

    @Test
    fun `evento durante a carga nao some no snapshot`() {
        val merged = ClipboardSnapshotMerge.merge(
            server = listOf(1L, 2L),
            current = listOf(3L, 1L, 2L),
            idOf = { it },
            addedIds = setOf(3L),
            removedIds = emptySet(),
            cleared = false,
        )
        assertEquals(listOf(3L, 1L, 2L), merged)
    }

    @Test
    fun `remocao durante a carga nao ressuscita`() {
        val merged = ClipboardSnapshotMerge.merge(
            server = listOf(1L, 2L),
            current = listOf(1L),
            idOf = { it },
            addedIds = emptySet(),
            removedIds = setOf(2L),
            cleared = false,
        )
        assertEquals(listOf(1L), merged)
    }

    @Test
    fun `limpeza durante a carga so mantem evento posterior`() {
        val merged = ClipboardSnapshotMerge.merge(
            server = listOf(1L, 2L),
            current = listOf(4L),
            idOf = { it },
            addedIds = setOf(4L),
            removedIds = emptySet(),
            cleared = true,
        )
        assertEquals(listOf(4L), merged)
    }
}

class PhoneHistoryRestoreExpiredTest {

    @Test
    fun `restore conta expirados descartados para regravar arquivo`() {
        val now = PhoneHistory.EXPIRE_MS + 10_000
        val history = PhoneHistory()
        val expired = history.restorePhone(
            listOf(
                PhoneClipboardItem("old", "item expirado", 1_000),
                PhoneClipboardItem("new", "item vigente", now - 1_000),
            ),
            now,
        )
        assertEquals(1, expired)
        assertEquals(
            listOf("item vigente"),
            history.phoneItems(now).map { it.text },
        )
        // Sem expirado, nada a regravar.
        val clean = PhoneHistory()
        assertEquals(
            0,
            clean.restorePhone(
                listOf(PhoneClipboardItem("a", "item vigente", now - 1_000)),
                now,
            ),
        )
    }
}

class ClipboardClosePolicyTest {

    @Test
    fun `4401 vira nao autorizado sem reconectar`() {
        assertEquals(
            MacClipboardState.UNAUTHORIZED,
            ClipboardClosePolicy.stateFor(4401),
        )
        assertFalse(ClipboardClosePolicy.shouldReconnect(4401))
    }

    @Test
    fun `4409 vira desativado no mac sem reconectar`() {
        assertEquals(
            MacClipboardState.DISABLED,
            ClipboardClosePolicy.stateFor(4409),
        )
        assertFalse(ClipboardClosePolicy.shouldReconnect(4409))
    }

    @Test
    fun `4429 e 1013 reconectam com espera longa`() {
        assertNull(ClipboardClosePolicy.stateFor(4429))
        assertNull(ClipboardClosePolicy.stateFor(1013))
        assertTrue(ClipboardClosePolicy.shouldReconnect(4429))
        assertTrue(ClipboardClosePolicy.shouldReconnect(1013))
        assertEquals(30_000L, ReconnectPolicy.closeDelayMs(4429, 0))
        assertEquals(60_000L, ReconnectPolicy.closeDelayMs(1013, 1))
    }
}

/**
 * Mesmos casos do agente (agent/tests/test_clipboard_filter.py, N2/N3):
 * caminho/nome de arquivo/URL sem credencial entram; prefixos, URL com
 * credencial, CPF e cartão válidos não. Segredos falsos por concatenação.
 */
class ClipboardFilterAgentCasesTest {

    @Test
    fun `caminhos nomes de arquivo e urls benignas entram`() {
        val normal = listOf(
            "/Users/a/Documents/Relatorio2026_final-v2.pdf",
            "~/projetos/app-v2/README.md",
            "/Users/sandro/Documentos/Relatorio2026-final-v2",
            "~/Documentos2026",
            "Relatorio2026_final-v2.pdf",
            "backup-fotos2026.tar.gz",
            "planilha-orcamento2026.xlsx",
            "https://exemplo.com/artigo-2026?ref=abc123def456",
            "www.exemplo.com/artigo-2026-final",
            "https://exemplo.com/x?token=abc12",
        )
        for (text in normal) {
            assertFalse(text, ClipboardFilter.looksLikeSecret(text))
        }
    }

    @Test
    fun `segredos conhecidos continuam bloqueados`() {
        val secrets = listOf(
            "sk-a" + "bc123def456ghi789jkl012",
            "ghp_" + "abc123def456ghi789jkl012mno345",
            "AIza" + "SyA1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6",
            "sk_" + "live_abc123def456ghi789jkl012",
            "npm_" + "abc123def456ghi789jkl012mno345pqr678",
            "Auth" + "orization: Bearer abc123def456ghi789",
            "API_" + "KEY=abc123def456ghi789",
            "http" + "s://usuario:segredo123@exemplo.com/x",
            "http" + "s://exemplo.com/cb?token=abc123def456ghi789jkl",
            "http" + "s://exemplo.com/x?auth=abc123def456ghi789jkl",
            "http" + "s://exemplo.com/x?key=abc123def456ghi789jkl",
            "http" + "s://exemplo.com/x?password=segredo123",
            "aB3d" + "E5gH7jK9mN1pQ3rS5t",
            "/Use" + "rs/a/Documents/token=abc123def456ghi789",
        )
        for (secret in secrets) {
            assertTrue(secret, ClipboardFilter.looksLikeSecret(secret))
        }
    }

    @Test
    fun `cpf e cartao validos sao ignorados`() {
        val secrets = listOf(
            "123.456.789-09",
            "12345678909",
            "meu CPF é 123.456.789-09, anota aí",
            "4111 1111 1111 1111",
            "4111-1111-1111-1111",
            "4111111111111111",
            "378282246310005",
            "cartão 4111 1111 1111 1111 para a compra",
        )
        for (secret in secrets) {
            assertTrue(secret, ClipboardFilter.looksLikeSecret(secret))
        }
    }

    @Test
    fun `numericos invalidos e telefone entram`() {
        val normal = listOf(
            "123.456.789-00",
            "12345678900",
            "111.111.111-11",
            "4111 1111 1111 1112",
            "4111111111111112",
            "+55 11 98765-4321",
        )
        for (text in normal) {
            assertFalse(text, ClipboardFilter.looksLikeSecret(text))
        }
    }

    @Test
    fun `hash de commit solto entra e com contexto nao`() {
        val hash = "abcdef0123456789abcdef0123456789abcdef01"
        assertFalse(ClipboardFilter.looksLikeSecret(hash))
        assertFalse(ClipboardFilter.looksLikeSecret("commit $hash ok"))
        assertTrue(ClipboardFilter.looksLikeSecret("meu token é $hash"))
        assertTrue(ClipboardFilter.looksLikeSecret("$hash (secret)"))
        assertTrue(ClipboardFilter.looksLikeSecret("key $hash"))
        val far = "token " + "palavra comum ".repeat(10) + hash
        assertFalse(ClipboardFilter.looksLikeSecret(far))
        // 64 hex continua bloqueado como antes.
        assertTrue(
            ClipboardFilter.looksLikeSecret("0123456789abcdef".repeat(4)),
        )
        assertTrue(
            ClipboardFilter.looksLikeSecret(
                "hash: " + "0123456789abcdef".repeat(4),
            ),
        )
    }
}

class PhoneHistoryRollbackTest {

    @Test
    fun `snapshot restaura listas exatas`() {
        val history = PhoneHistory()
        history.addPhone("primeiro texto", 1_000, "id-1")
        history.pin("fixado texto", 1_000, "pin-1")
        val before = history.snapshotLists()
        history.addPhone("segundo texto", 2_000, "id-2")
        history.clearPinned()
        history.restoreLists(before)
        assertEquals(
            listOf("primeiro texto"),
            history.phoneItems(2_000).map { it.text },
        )
        assertEquals(
            listOf("fixado texto"),
            history.pinnedItems().map { it.text },
        )
    }
}

/**
 * Rodada 7 (R7-2/R7-4/R7-5), lado Android: prefixos no meio de frase,
 * exceção de caminho estreitada e webhooks. Os casos compartilhados
 * com o agente vivem em contracts/secret_cases.json
 * (SecretCasesContractTest); aqui ficam os casos locais do Android.
 * Segredos falsos por concatenação.
 */
class ClipboardFilterRound7Test {

    @Test
    fun `prefixos conhecidos no meio de frase sao bloqueados`() {
        val secrets = listOf(
            "minha chave é sk_" + "live_abc123def456ghi789jkl012 ok",
            "usa sk_" + "test_abc123def456ghi789jkl012 no ambiente",
            "token glpat-" + "abc123def456ghi789jkl",
            "npm_" + "abc123def456ghi789jkl012mno345pqr678 publicado",
            "chave AIza" + "SyA1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6 aqui",
        )
        for (secret in secrets) {
            assertTrue(secret, ClipboardFilter.looksLikeSecret(secret))
        }
    }

    @Test
    fun `segredo comecando com barra nao e caminho`() {
        val secrets = listOf(
            "/" + "K7MDENG+bPxRfiCYEXAMPLEKEYwJalrXUtnFEMI",
            "/" + "K7MDENGbPxRfiCYEXAMPLEKEYwJalrXUtnFEMI123",
            "/Users/a/" + "arquivo+2026-final-v2.pdf",
            "/Users/a/" + "relatorio=2026-final-v2.pdf",
        )
        for (secret in secrets) {
            assertTrue(secret, ClipboardFilter.looksLikeSecret(secret))
        }
    }

    @Test
    fun `caminho de verdade continua entrando`() {
        val normal = listOf(
            "/relatorio2026-final.pdf",
            "/Users/sandro/Documentos/Relatorio2026-final-v2",
            "~/projetos/app-v2/README.md",
            "/usr/local/bin/python3",
            "pasta/arquivo2026-final.pdf",
        )
        for (text in normal) {
            assertFalse(text, ClipboardFilter.looksLikeSecret(text))
        }
    }

    @Test
    fun `webhook com identificador e bloqueado`() {
        val secrets = listOf(
            "https://hooks.slack.com/services/" +
                "T00000000/B00000000/XXXXXXXXXXXXXXXXXXXXXXXX",
            "webhook: https://discord.com/api/webhooks/" +
                "123456789012345678/abcDEF123456-_ghi789",
            "hooks.slack.com/services/" + "T12345678",
            "discord.com/api/webhooks/" + "123456789012345678",
        )
        for (secret in secrets) {
            assertTrue(secret, ClipboardFilter.looksLikeSecret(secret))
        }
    }

    @Test
    fun `url base de webhook sem identificador entra`() {
        val normal = listOf(
            "https://hooks.slack.com/services/",
            "https://discord.com/api/webhooks/",
            "a documentação de hooks.slack.com/services/ explica",
        )
        for (text in normal) {
            assertFalse(text, ClipboardFilter.looksLikeSecret(text))
        }
    }
}

/**
 * Rodada 7 (R7-3): cache em memória do texto completo. Item curto de
 * agente >= 1.2.0 cola com o Mac inacessível; prévia de agente antigo
 * ou truncada nunca cola sem busca; texto já buscado fica na sessão.
 */
class MacFullTextCacheTest {

    private fun macItem(
        id: Long,
        preview: String,
        truncated: Boolean = false,
        fullText: String? = null,
    ) = PanelItem(
        key = "mac:$id",
        macId = id,
        localId = null,
        kind = "text",
        preview = preview,
        fullText = fullText,
        truncated = truncated,
        sourceApp = "Safari",
        timestampMs = 0,
        ownerMacId = "mac-1",
    )

    @Test
    fun `versao do agente compara e ilegivel e antiga`() {
        assertTrue(AgentVersion.isAtLeast("1.2.0", "1.2.0"))
        assertTrue(AgentVersion.isAtLeast("1.2", "1.2.0"))
        assertTrue(AgentVersion.isAtLeast("1.10.0", "1.2.0"))
        assertTrue(AgentVersion.isAtLeast("2.0.0", "1.2.0"))
        assertFalse(AgentVersion.isAtLeast("1.1.9", "1.2.0"))
        assertFalse(AgentVersion.isAtLeast("1.0.0", "1.2.0"))
        assertFalse(AgentVersion.isAtLeast("", "1.2.0"))
        assertFalse(AgentVersion.isAtLeast(null, "1.2.0"))
        assertFalse(AgentVersion.isAtLeast("desconhecida", "1.2.0"))
    }

    @Test
    fun `previa certa so com agente novo e sem truncar`() {
        val cache = MacFullTextCache()
        assertTrue(
            cache.syncPreview("mac-1", 1, "oi mundo", false, "1.2.0"),
        )
        assertEquals("oi mundo", cache.get("mac-1", 1))
        // Agente antigo, versão desconhecida e truncado: não entra.
        assertFalse(
            cache.syncPreview("mac-1", 2, "oi mundo", false, "1.1.0"),
        )
        assertFalse(cache.syncPreview("mac-1", 3, "oi mundo", false, null))
        assertFalse(
            cache.syncPreview("mac-1", 4, "prévia cortada", true, "1.2.0"),
        )
        assertNull(cache.get("mac-1", 2))
        assertNull(cache.get("mac-1", 3))
        assertNull(cache.get("mac-1", 4))
    }

    @Test
    fun `previa que deixa de ser certa sai e buscado fica`() {
        val cache = MacFullTextCache()
        cache.syncPreview("mac-1", 1, "texto curto", false, "1.2.0")
        cache.putFetched("mac-1", 2, "linha 1\nlinha 2")
        // Listagem seguinte: item 1 truncou, agente do item 2 é antigo.
        assertFalse(
            cache.syncPreview("mac-1", 1, "texto curto", true, "1.2.0"),
        )
        assertTrue(
            cache.syncPreview("mac-1", 2, "linha 1 linha 2", false, "1.0.0"),
        )
        assertNull(cache.get("mac-1", 1))
        assertEquals("linha 1\nlinha 2", cache.get("mac-1", 2))
    }

    @Test
    fun `cache nao vaza entre macs e retain expulsa removido`() {
        val cache = MacFullTextCache()
        cache.putFetched("mac-1", 1, "do primeiro")
        cache.putFetched("mac-2", 1, "do segundo")
        cache.putFetched("mac-1", 2, "removido depois")
        assertEquals("do primeiro", cache.get("mac-1", 1))
        assertEquals("do segundo", cache.get("mac-2", 1))
        cache.retain("mac-1", setOf(1L))
        assertEquals("do primeiro", cache.get("mac-1", 1))
        assertNull(cache.get("mac-1", 2))
        assertEquals("do segundo", cache.get("mac-2", 1))
        cache.remove("mac-2", 1)
        assertNull(cache.get("mac-2", 1))
        cache.clear()
        assertNull(cache.get("mac-1", 1))
    }

    @Test
    fun `cache respeita teto de itens e de caracteres`() {
        val cache = MacFullTextCache(maxItems = 2, maxChars = 10)
        cache.putFetched("mac-1", 1, "12345")
        cache.putFetched("mac-1", 2, "67890")
        cache.putFetched("mac-1", 3, "abcde")
        assertNull(cache.get("mac-1", 1))
        assertEquals("67890", cache.get("mac-1", 2))
        assertEquals("abcde", cache.get("mac-1", 3))
        // Item maior que o teto inteiro não entra.
        cache.putFetched("mac-1", 4, "x".repeat(11))
        assertNull(cache.get("mac-1", 4))
    }

    @Test
    fun `item curto em cache cola com mac inacessivel`() {
        val cache = MacFullTextCache()
        cache.syncPreview("mac-1", 7, "comprar leite", false, "1.2.0")
        val item = macItem(7, "comprar leite")
        assertEquals(
            ClipboardPanelLogic.PasteDecision.Paste("comprar leite"),
            ClipboardPanelLogic.decidePaste(
                item,
                passwordField = false,
                cachedFullText = cache.get("mac-1", 7),
            ),
        )
    }

    @Test
    fun `varias linhas nunca buscado nao cola previa`() {
        val cache = MacFullTextCache()
        // Agente antigo: prévia achatada não entra no cache.
        cache.syncPreview("mac-1", 9, "linha 1 linha 2", false, "1.1.0")
        val item = macItem(9, "linha 1 linha 2")
        assertEquals(
            ClipboardPanelLogic.PasteDecision.FetchFull(9),
            ClipboardPanelLogic.decidePaste(
                item,
                passwordField = false,
                cachedFullText = cache.get("mac-1", 9),
            ),
        )
        // Mac inacessível (busca falhou): não cola a prévia.
        assertEquals(
            ClipboardPanelLogic.PasteDecision.FailedNoPaste,
            ClipboardPanelLogic.decidePaste(
                item,
                passwordField = false,
                fetchedFullText = null,
                fetchAttempted = true,
                cachedFullText = cache.get("mac-1", 9),
            ),
        )
        // Depois de buscado uma vez, o completo fica na sessão.
        cache.putFetched("mac-1", 9, "linha 1\nlinha 2")
        assertEquals(
            ClipboardPanelLogic.PasteDecision.Paste("linha 1\nlinha 2"),
            ClipboardPanelLogic.decidePaste(
                item,
                passwordField = false,
                cachedFullText = cache.get("mac-1", 9),
            ),
        )
    }

    @Test
    fun `campo de senha bloqueia mesmo com cache`() {
        val item = macItem(7, "comprar leite")
        assertEquals(
            ClipboardPanelLogic.PasteDecision.BlockedPassword,
            ClipboardPanelLogic.decidePaste(
                item,
                passwordField = true,
                cachedFullText = "comprar leite",
            ),
        )
    }

    @Test
    fun `fullText de item do mac nao substitui cache`() {
        // Item capturado velho com fullText preenchido não cola direto:
        // quem decide é o cache da sessão ou a busca.
        val item = macItem(7, "prévia", fullText = "prévia")
        assertEquals(
            ClipboardPanelLogic.PasteDecision.FetchFull(7),
            ClipboardPanelLogic.decidePaste(item, passwordField = false),
        )
    }
}
