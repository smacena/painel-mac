package br.dev.painelmac

import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Smoke instrumentado mínimo (auditoria externa, item A4): a
 * MainActivity abre sem crash e, numa instalação nova (sem Mac
 * pareado), navega até a tela Adicionar Mac.
 *
 * Sem dependência de Compose UI test de propósito: a navegação é pela
 * árvore de acessibilidade (texto visível), que é o caminho robusto
 * disponível com androidx.test.ext:junit + runner. Se o aparelho já
 * tiver Mac padrão (app abre direto no dashboard), o passo de
 * navegação é pulado com assumeTrue em vez de falhar à toa.
 *
 * Rodada 7 (R7-1): com o argumento de instrumentação
 * `strictSmoke=true` (emulador limpo do CI, job android-smoke), essas
 * mesmas condições FALHAM o teste em vez de pulá-lo — teclado sem
 * cobertura não pode passar em silêncio. Sem o argumento (aparelho
 * real), o comportamento tolerante continua.
 */
@RunWith(AndroidJUnit4::class)
class SmokeTest {

    @Test
    fun mainActivityAbreSemCrash() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertFalse(activity.isFinishing)
            }
            assertNotNull(
                "nenhuma janela ativa após abrir",
                uiAutomation().rootInActiveWindow,
            )
        }
    }

    @Test
    fun navegaParaAdicionarMac() {
        wakeAndUnlock()
        ActivityScenario.launch(MainActivity::class.java).use {
            val add = waitForText("Adicionar Mac")
            requireOrAssume(
                "botão Adicionar Mac ausente; visível: " + visibleTexts(),
                add != null,
            )
            assertTrue(
                "não conseguiu clicar em Adicionar Mac",
                clickNodeOrParent(add!!),
            )
            // "Escanear QR" é aba exclusiva da tela Adicionar Mac.
            assertNotNull(
                "tela Adicionar Mac não abriu",
                waitForText("Escanear QR"),
            )
        }
    }
}

/**
 * Passo IME, separado e tolerante: habilita e seleciona o teclado de
 * colagem via shell (`ime enable`/`ime set`), abre um campo de texto
 * (aba Manual do Adicionar Mac) e verifica que nada crasha.
 *
 * O que isto prova: o serviço do IME é reconhecido pelo sistema, vira
 * o método padrão e a abertura do campo não derruba o app. O que NÃO
 * prova: colagem, backspace ou o painel em si — isso continua sendo
 * teste manual no aparelho. Se o ambiente não permitir `ime enable/set`
 * (permissão do emulador/aparelho) ou já houver Mac pareado, o teste é
 * pulado com assumeTrue, nunca fingido como verde — exceto com
 * `strictSmoke=true` (CI), onde cada uma dessas condições falha o
 * teste (R7-1). O IME anterior é restaurado no finally.
 */
@RunWith(AndroidJUnit4::class)
class ImeSmokeTest {

    @Test
    fun imeHabilitaSelecionaEAbreCampoSemExcecao() {
        val imeId = "br.dev.painelmac/.ime.PainelMacInputMethodService"
        val previous = try {
            shell("settings get secure default_input_method").trim()
        } catch (error: Exception) {
            requireOrAssume("shell indisponível: ${error.message}", false)
            return
        }
        var selected = false
        try {
            val enableOut = shell("ime enable $imeId")
            requireOrAssume(
                "ime enable recusado: $enableOut",
                !enableOut.contains("error", ignoreCase = true),
            )
            val setOut = shell("ime set $imeId")
            selected = true
            requireOrAssume(
                "ime set recusado: $setOut",
                !setOut.contains("error", ignoreCase = true),
            )
            assertEquals(
                imeId,
                shell("settings get secure default_input_method").trim(),
            )

            wakeAndUnlock()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val add = waitForText("Adicionar Mac")
                requireOrAssume(
                    "botão Adicionar Mac ausente; visível: " + visibleTexts(),
                    add != null,
                )
                assertTrue(clickNodeOrParent(add!!))
                val manual = waitForText("Manual")
                assertNotNull("aba Manual não apareceu", manual)
                assertTrue(clickNodeOrParent(manual!!))
                val field = waitForText("Endereço (IP ou nome .local)")
                requireOrAssume(
                    "campo de endereço não encontrado",
                    field != null,
                )
                // Foca o campo: é o que faz o sistema abrir o IME.
                clickNodeOrParent(field!!)
                // R8-4: o painel do teclado precisa aparecer de verdade.
                val space = waitForText("espaço")
                assertNotNull(
                    "painel do teclado não apareceu; visível: " +
                        visibleTexts(),
                    space,
                )
                assertTrue(clickNodeOrParent(space!!))
                Thread.sleep(500)
                // Campo focado recebe o espaço: algum nó com texto
                // terminando em espaço (visibleTexts descarta brancos).
                assertTrue(
                    "espaço não chegou ao campo",
                    hasNodeTextEndingWithSpace(),
                )
                scenario.onActivity { activity ->
                    assertFalse(activity.isFinishing)
                }
            }
        } finally {
            if (selected && previous.isNotBlank() && previous != "null") {
                runCatching { shell("ime set $previous") }
            }
        }
    }
}

/**
 * Modo estrito do CI (R7-1): argumento de instrumentação
 * `strictSmoke=true`, passado pelo job android-smoke via
 * `-Pandroid.testInstrumentationRunnerArguments.strictSmoke=true`.
 * Argumentos de instrumentação chegam como String.
 */
private fun strictSmoke(): Boolean =
    InstrumentationRegistry.getArguments()
        .getString("strictSmoke")
        ?.equals("true", ignoreCase = true) == true

/**
 * Condição do ambiente: no modo estrito ela é requisito (falha o
 * teste); fora dele, é pressuposto (pula com assumeTrue, como antes).
 */
private fun requireOrAssume(message: String, condition: Boolean) {
    if (strictSmoke()) {
        assertTrue(message, condition)
    } else {
        assumeTrue(message, condition)
    }
}

private fun uiAutomation(): UiAutomation {
    val automation =
        InstrumentationRegistry.getInstrumentation().uiAutomation
    // Sem a flag, getWindows() volta vazio e a árvore some.
    runCatching {
        val info = automation.serviceInfo
        info.flags = info.flags or
            android.accessibilityservice.AccessibilityServiceInfo
                .FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = info
    }
    return automation
}

private fun findNodeByText(text: String): AccessibilityNodeInfo? {
    // Todas as janelas (diálogo pode ser a ativa e esconder a tela
    // atrás), por texto ou contentDescription.
    val roots = uiAutomation().windows.mapNotNull { it.root }
        .ifEmpty { listOfNotNull(uiAutomation().rootInActiveWindow) }
    for (root in roots) {
        findByTextWalk(root, text)?.let { return it }
    }
    return null
}

private fun findByTextWalk(
    node: AccessibilityNodeInfo,
    text: String,
): AccessibilityNodeInfo? {
    val nodeText = node.text?.toString().orEmpty()
    val description = node.contentDescription?.toString().orEmpty()
    if (nodeText.contains(text, ignoreCase = true) ||
        description.contains(text, ignoreCase = true)
    ) {
        return node
    }
    for (i in 0 until node.childCount) {
        node.getChild(i)?.let { child ->
            findByTextWalk(child, text)?.let { return it }
        }
    }
    return null
}

private fun findByDescription(
    node: AccessibilityNodeInfo,
    text: String,
): AccessibilityNodeInfo? {
    if (node.contentDescription?.toString() == text) return node
    for (i in 0 until node.childCount) {
        node.getChild(i)?.let { child ->
            findByDescription(child, text)?.let { return it }
        }
    }
    return null
}

private fun waitForText(
    text: String,
    timeoutMs: Long = 30_000,
): AccessibilityNodeInfo? {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        findNodeByText(text)?.let { return it }
        Thread.sleep(250)
    }
    return null
}

/** Clica no nó ou no ancestral clicável (texto dentro de botão/FAB). */
private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
    var current: AccessibilityNodeInfo? = node
    while (current != null) {
        if (current.isClickable &&
            current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        ) {
            return true
        }
        current = current.parent
    }
    return false
}

private fun shell(command: String): String {
    val descriptor = uiAutomation().executeShellCommand(command)
    return ParcelFileDescriptor.AutoCloseInputStream(descriptor)
        .bufferedReader()
        .readText()
}

/** Textos visíveis em todas as janelas, p/ diagnóstico de falha. */
private fun visibleTexts(): String {
    val texts = mutableListOf<String>()
    fun walk(node: AccessibilityNodeInfo) {
        node.text?.toString()?.takeIf { it.isNotBlank() }
            ?.let { texts += it }
        node.contentDescription?.toString()
            ?.takeIf { it.isNotBlank() }?.let { texts += "[$it]" }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { walk(it) }
        }
    }
    val roots = uiAutomation().windows.mapNotNull { it.root }
        .ifEmpty { listOfNotNull(uiAutomation().rootInActiveWindow) }
    roots.forEach { walk(it) }
    return texts.distinct().take(40).joinToString(" | ")
}

/** Emulador pode nascer com tela apagada/bloqueada: árvore vazia. */
private fun wakeAndUnlock() {
    runCatching { shell("input keyevent 224") } // WAKEUP
    runCatching { shell("wm dismiss-keyguard") }
    runCatching { shell("input keyevent 82") } // MENU (desbloqueio simples)
    Thread.sleep(1_000)
}

private fun hasNodeTextEndingWithSpace(): Boolean {
    var found = false
    fun walk(node: android.view.accessibility.AccessibilityNodeInfo) {
        val text = node.text?.toString().orEmpty()
        if (text.endsWith(" ") && text.isNotBlank()) found = true
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { walk(it) }
        }
    }
    val roots = uiAutomation().windows.mapNotNull { it.root }
        .ifEmpty { listOfNotNull(uiAutomation().rootInActiveWindow) }
    roots.forEach { walk(it) }
    return found
}
