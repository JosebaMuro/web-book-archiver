package com.webbookarchiver.core.llm

import com.webbookarchiver.core.Page
import java.io.File

/**
 * Lee las imágenes con el modelo local con visión (Gemma 4) y les pone un texto
 * alternativo cuando la web no lo traía: así el EPUB es accesible, el grafo y
 * los resúmenes saben qué muestra cada imagen y el texto que contengan (capturas,
 * diagramas, documentos escaneados) se puede buscar.
 */
class ImageDescriber(
    private val router: Router,
    private val siteDir: File,
    private val language: String = "español",
    /** Imágenes que se describen como máximo en todo el libro (cada una tarda unos segundos). */
    private val maxImages: Int = 40,
) {
    private val cache = HashMap<String, String?>()

    /** Describe una imagen en una o dos frases, o null si no se pudo. */
    fun describe(file: File, context: String): String? = cache.getOrPut(file.absolutePath) {
        val req = ChatRequest(
            model = "local",
            messages = listOf(
                ChatMessage(
                    "system",
                    "Describes imágenes para personas que no pueden verlas. Responde en $language, en una o dos frases, " +
                        "sin empezar por «La imagen muestra». Si la imagen contiene texto legible, transcríbelo entre comillas.",
                ),
                ChatMessage("user", "Imagen de la página «$context». Descríbela.", listOf(file.absolutePath)),
            ),
            temperature = 0.2,
            maxTokens = 160,
            localThinking = false,
        )
        Reasoning.strip(router.chat(req, null).text).replace(Regex("\\s+"), " ").trim().take(400).ifEmpty { null }
    }

    /**
     * Devuelve las páginas con texto alternativo en las imágenes que no lo tenían.
     * [onProgress] recibe (hechas, total).
     */
    fun describeAll(pages: List<Page>, onProgress: (Int, Int) -> Unit = { _, _ -> }, cancelled: () -> Boolean = { false }): List<Page> {
        val done = describePending(pages, onProgress, cancelled)
        if (done.isEmpty()) return pages
        return pages.map { apply(it, done) }
    }

    /**
     * Describe las imágenes sin texto alternativo (como mucho [maxImages]) y
     * devuelve ruta -> descripción. Recorre las páginas una sola vez, de una en una.
     */
    fun describePending(pages: List<Page>, onProgress: (Int, Int) -> Unit = { _, _ -> }, cancelled: () -> Boolean = { false }): Map<String, String> {
        val pending = LinkedHashMap<String, String>() // ruta -> título de su página
        for (p in pages) {
            for (b in p.blocks) if (needsAlt(b.type, b.alt, b.path) && b.path!! !in pending) pending[b.path] = p.title
            if (pending.size >= maxImages) break
        }
        val done = HashMap<String, String>()
        for ((i, entry) in pending.entries.take(maxImages).withIndex()) {
            if (cancelled()) break
            runCatching { describe(File(siteDir, entry.key), entry.value) }.getOrNull()?.let { done[entry.key] = it }
            onProgress(i + 1, minOf(pending.size, maxImages))
        }
        return done
    }

    /** La página con las descripciones de [done] puestas como texto alternativo. */
    fun apply(p: Page, done: Map<String, String>): Page =
        if (p.blocks.none { it.path in done }) p
        else p.copy(blocks = p.blocks.map { b -> if (b.type == "image" && b.alt.isNullOrBlank() && b.path in done) b.copy(alt = done[b.path]) else b })

    private fun needsAlt(type: String, alt: String?, path: String?): Boolean {
        if (type != "image" || !alt.isNullOrBlank() || path == null) return false
        val f = File(siteDir, path)
        return f.isFile && f.length() >= 6_000 && f.extension.lowercase() in Summarizer.VISION_EXT
    }
}
