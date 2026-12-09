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
    /** Carpeta del sitio: las imágenes de los bloques están en media/ dentro de ella. */
    private val siteDir: java.io.File? = null,
    /** true si el modelo local entiende imágenes: se le enseñan las de la página. */
    private val vision: Boolean = false,
    /** Imágenes que se envían como máximo por página. */
    private val maxImages: Int = 2,
) {
    /**
     * Imágenes de la página que merece la pena enseñar al modelo: archivos locales
     * de formatos que entiende, sin iconos ni adornos (menos de 6 KB).
     */
    fun imagesOf(page: Page): List<String> {
        if (!vision || siteDir == null) return emptyList()
        return page.blocks.asSequence()
            .filter { it.type == "image" && it.path != null }
            .map { java.io.File(siteDir, it.path!!) }
            .filter { f -> f.isFile && f.length() >= 6_000 && f.extension.lowercase() in VISION_EXT }
            .map { it.absolutePath }.distinct().take(maxImages).toList()
    }

    /** Frase que acompaña a las imágenes en la petición. */
    fun imageNote(page: Page): String =
        if (imagesOf(page).isEmpty()) "" else "\n\nSe adjuntan imágenes de la página: tenlas en cuenta (texto que contengan, diagramas, ejemplos)."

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
        val images = imagesOf(page)
        // Con visión, una página casi sin texto pero con imágenes también se resume.
        if (text.length < 300 && (images.isEmpty() || text.length + 300 * images.size < 300)) return null
        val req = ChatRequest(
            model = model,
            messages = listOf(
                ChatMessage(
                    "system",
                    "Eres un asistente que resume documentación. Responde en $language, con 2 a 4 frases claras " +
                        "y sin inventar nada que no esté en el texto. No uses títulos ni listas.",
                ),
                ChatMessage("user", "Resume esta página titulada \"${page.title}\":\n\n$text" + imageNote(page), images),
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

        /** Formatos de imagen que admite el codificador de visión. */
        val VISION_EXT = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")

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
