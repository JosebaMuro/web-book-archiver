package com.webbookarchiver.core.llm

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Ejecuta llama.cpp de verdad (biblioteca nativa + modelo GGUF). Con el modelo
 * diminuto de make_tiny_model.py el texto es aleatorio: se comprueba la mecánica.
 */
class LocalModelTest {
    private fun model(): LocalModel {
        val lib = System.getProperty("wba.llama.lib")
        val path = System.getProperty("wba.llama.model")
        assumeTrue(lib != null && path != null, "sin -Pwba.llama.lib / -Pwba.llama.model")
        return LocalModel.load(File(path!!), contextSize = 512, threads = 2)
    }

    @Test
    fun loadsTemplatesAndGenerates() {
        model().use { m ->
            assertTrue(LlamaNative.nativeSystemInfo().contains("CPU"))
            val prompt = m.formatPrompt(listOf(ChatMessage("system", "Eres útil."), ChatMessage("user", "Hola ñandú 🙂")))
            assertTrue("<|im_start|>user\nHola ñandú 🙂<|im_end|>" in prompt, prompt)
            assertTrue(prompt.endsWith("<|im_start|>assistant\n"), prompt)
            assertTrue(m.countTokens("Hola mundo") in 2..6)

            val pieces = mutableListOf<String>()
            val r = m.chat(ChatRequest(messages = listOf(ChatMessage("user", "Hola")), maxTokens = 24, temperature = 0.0, seed = 1)) {
                pieces += it; true
            }
            assertEquals(r.text, pieces.joinToString(""))
            assertTrue(r.completionTokens in 1..24)
            assertTrue(r.promptTokens > 3)
            // Determinista con temperatura 0.
            val r2 = m.chat(ChatRequest(messages = listOf(ChatMessage("user", "Hola")), maxTokens = 24, temperature = 0.0))
            assertEquals(r.text, r2.text)
            // Cancelar desde el sink.
            var n = 0
            val r3 = m.chat(ChatRequest(messages = listOf(ChatMessage("user", "Hola")), maxTokens = 200, temperature = 0.8)) { n++; n < 3 }
            assertTrue(r3.completionTokens <= 4, "tokens: ${r3.completionTokens}")
        }
    }

    @Test
    fun stopSequenceCutsOutput() {
        model().use { m ->
            val base = m.chat(ChatRequest(messages = listOf(ChatMessage("user", "x")), maxTokens = 30, temperature = 0.0)).text
            assumeTrue(base.length > 6)
            val stop = base.substring(3, 6)
            val cut = m.chat(ChatRequest(messages = listOf(ChatMessage("user", "x")), maxTokens = 30, temperature = 0.0, stop = listOf(stop)))
            assertEquals(base.substring(0, base.indexOf(stop)), cut.text)
        }
    }
}
