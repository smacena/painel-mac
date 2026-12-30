package br.dev.painelmac.domain

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Casos compartilhados do filtro de segredos (R7-2):
 * `contracts/secret_cases.json` na raiz do repo é a fonte única que
 * agente e Android executam, para os dois filtros não divergirem.
 *
 * Formato (version 1): `{"cases":[{"id":...,"text":...}` ou
 * `{"id":...,"parts":[...],"secret":true/false}]}` — o texto do caso
 * é `text` ou `parts` concatenadas sem separador (segredo falso
 * nunca aparece inteiro no arquivo). Caso com
 * `source_dependent=true` depende do app de origem da cópia (ex.:
 * hex vindo de terminal no agente); o Android não conhece a origem,
 * então esses casos são pulados aqui — e só aqui. (`origin_dependent`
 * é aceito como sinônimo, se o formato um dia trocar o nome.)
 *
 * O caminho chega pela systemProperty `painelmac.contractsDir`
 * (configurada em app/build.gradle.kts, apontando para ../contracts).
 * Arquivo ausente FALHA o teste: contrato que some em silêncio é o
 * problema que este teste existe para evitar.
 */
class SecretCasesContractTest {

    @Test
    fun `android e agente concordam nos casos compartilhados`() {
        val file = secretCasesFile()
        assertTrue(
            "contracts/secret_cases.json não encontrado em ${file.path}",
            file.isFile,
        )
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        val cases = root["cases"]?.jsonArray
            ?: error("secret_cases.json sem campo \"cases\"")
        assertTrue("secret_cases.json sem casos", cases.isNotEmpty())

        var executed = 0
        var skippedOrigin = 0
        for ((index, element) in cases.withIndex()) {
            val case = element.jsonObject
            val originDependent =
                case["source_dependent"]?.jsonPrimitive?.boolean
                    ?: case["origin_dependent"]?.jsonPrimitive?.boolean
                    ?: false
            if (originDependent) {
                skippedOrigin++
                continue
            }
            val text = caseText(case, index)
            val expectedSecret = case["secret"]?.jsonPrimitive?.boolean
                ?: error("caso $index sem campo \"secret\"")
            // Mensagem só com id/índice: o texto do caso não vai ao log.
            val label = case["id"]?.jsonPrimitive?.contentOrNull
                ?: "caso $index"
            assertEquals(
                "secret_cases.json: $label",
                expectedSecret,
                ClipboardFilter.looksLikeSecret(text),
            )
            executed++
        }
        assertTrue(
            "nenhum caso executado (todos source_dependent?)",
            executed > 0,
        )
        // Todo caso foi executado ou pulado por origem, nenhum sumiu.
        assertEquals(cases.size, executed + skippedOrigin)
    }

    private fun caseText(case: JsonObject, index: Int): String {
        case["text"]?.jsonPrimitive?.contentOrNull?.let { return it }
        val parts = case["parts"]?.jsonArray
            ?: error("caso $index sem \"text\" nem \"parts\"")
        return parts.joinToString(separator = "") { part ->
            part.jsonPrimitive.contentOrNull
                ?: error("caso $index com parte não textual")
        }
    }

    private fun secretCasesFile(): File {
        val contractsDir = System.getProperty("painelmac.contractsDir")
        if (!contractsDir.isNullOrBlank()) {
            return File(contractsDir, "secret_cases.json")
        }
        // Sem a systemProperty (ex.: execução fora do Gradle), procura
        // a partir do diretório de trabalho: raiz do repo, android/ ou
        // android/app/.
        val candidates = listOf(
            File("contracts/secret_cases.json"),
            File("../contracts/secret_cases.json"),
            File("../../contracts/secret_cases.json"),
        )
        return candidates.firstOrNull { it.isFile } ?: candidates.first()
    }
}
