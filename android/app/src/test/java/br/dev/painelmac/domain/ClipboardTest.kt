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
