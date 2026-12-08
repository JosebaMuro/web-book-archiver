package com.webbookarchiver.core.llm

import com.webbookarchiver.core.Block
import com.webbookarchiver.core.Page

/**
 * Paso opcional del archivado: añade al principio de cada capítulo un breve
 * resumen generado con el enrutador (modelo local o proveedores gratuitos).
 */
class Summarizer(
    private val router: Router,
    private val model: String = "auto:${RoutingProfiles.READING}",
    private val language: String = "español",
    /** Caracteres de la página que se envían como máximo (los modelos locales tienen poco contexto). */
    private val maxInputChars: Int = 6000,
    private val maxTokens: Int = 1024,
) {
    fun pageText(page: Page): String = buildString {
        for (b in page.blocks) {
            when (b.type) {
                "heading" -> b.text?.let { append("\n## ").append(it).append('\n') }
                "text" -> b.text?.let { append(it).append('\n') }
                "table" -> b.rows?.take(20)?.forEach { append(it.joinToString(" | ")).append('\n') }
                "code" -> b.text?.let { append(it.take(400)).append('\n') }
            }
            if (length > maxInputChars) break
        }
    }.take(maxInputChars).trim()

    /** Devuelve el resumen, o null si la página tiene muy poco texto. */
    fun summarize(page: Page): String? {
        val text = pageText(page)
        if (text.length < 300) return null
        val req = ChatRequest(
            model = model,
            messages = listOf(
                ChatMessage(
                    "system",
                    "Eres un asistente que resume documentación. Responde en $language, con 2 a 4 frases claras " +
                        "y sin inventar nada que no esté en el texto. No uses títulos ni listas.",
                ),
                ChatMessage("user", "Resume esta página titulada \"${page.title}\":\n\n$text"),
            ),
            temperature = 0.3,
            maxTokens = maxTokens,
            localThinking = false, // un resumen por capítulo: en el móvil prima la velocidad
        )
        return Reasoning.strip(router.chat(req, null).text).ifEmpty { null }
    }

    /** Copia de la página con el resumen como primer bloque. */
    fun withSummary(page: Page, summary: String): Page = page.copy(
        blocks = listOf(
            Block(type = "heading", text = "Resumen (IA)", level = "h4"),
            Block(type = "text", text = summary, tag = "blockquote"),
        ) + page.blocks,
    )
}
