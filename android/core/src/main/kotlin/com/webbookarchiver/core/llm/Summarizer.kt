package com.webbookarchiver.core.llm

import com.webbookarchiver.core.Block
import com.webbookarchiver.core.Page
import com.webbookarchiver.core.TextClean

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
    /**
     * Texto limpio y estructurado de una página para la IA: títulos con #, listas
     * con guiones, citas con >, tablas fila a fila y el texto alternativo de las
     * imágenes. Se salta el resumen de IA ya insertado y corta en un final de
     * frase o párrafo, nunca a mitad de palabra.
     */
    fun pageText(page: Page, maxChars: Int = maxInputChars): String {
        val sb = StringBuilder()
        var skipSummary = false
        for (b in TextClean.tidy(page.blocks)) {
            if (b.type == "heading" && b.text == SUMMARY_HEADING) { skipSummary = true; continue }
            if (skipSummary) {
                skipSummary = false
                if (b.type == "text" && b.tag == "blockquote") continue
            }
            val line = when (b.type) {
                "heading" -> {
                    val hashes = "#".repeat((b.level?.removePrefix("h")?.toIntOrNull() ?: 2).coerceIn(2, 4))
                    "\n$hashes ${b.text}"
                }
                "text" -> when (b.tag) {
                    "li" -> "  ".repeat(b.depth) + "- " + b.text
                    "blockquote" -> "> " + b.text
                    "dt" -> b.text + ":"
                    else -> b.text
                }
                "table" -> tableText(b.rows ?: emptyList())
                "code" -> b.text?.let { "```\n" + it.take(400) + "\n```" }
                "image" -> b.alt?.takeIf { it.length >= 3 }?.let { "[Imagen: $it]" }
                else -> null
            } ?: continue
            sb.append(line).append('\n')
            if (sb.length > maxChars) break
        }
        return cut(sb.toString().trim(), maxChars)
    }

    private fun tableText(rows: List<List<String>>): String? {
        if (rows.isEmpty()) return null
        val shown = rows.take(20).joinToString("\n") { it.joinToString(" | ") }
        return if (rows.size > 20) "$shown\n(… ${rows.size - 20} filas más)" else shown
    }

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
            Block(type = "heading", text = SUMMARY_HEADING, level = "h4"),
            Block(type = "text", text = summary, tag = "blockquote"),
        ) + page.blocks,
    )

    companion object {
        const val SUMMARY_HEADING = "Resumen (IA)"

        /** Recorta [text] a [max] caracteres en un final de párrafo o de frase. */
        fun cut(text: String, max: Int): String {
            if (text.length <= max) return text
            val window = text.substring(0, max)
            val floor = (max * 0.6).toInt()
            val para = window.lastIndexOf('\n')
            val sentence = maxOf(window.lastIndexOf(". "), window.lastIndexOf("? "), window.lastIndexOf("! "))
            val at = when {
                para >= floor -> para
                sentence >= floor -> sentence + 1
                else -> window.lastIndexOf(' ').takeIf { it >= floor } ?: max
            }
            return window.substring(0, at).trimEnd() + " […]"
        }
    }
}
