package com.webbookarchiver.core.llm

import com.webbookarchiver.core.Page
import com.webbookarchiver.core.Triple
import org.json.JSONArray
import org.json.JSONObject

/**
 * Extrae con IA relaciones sujeto - relación - objeto de cada capítulo para el
 * grafo de conocimiento (perfil de lectura del enrutador: modelo local o nube).
 */
class GraphExtractor(
    private val router: Router,
    private val model: String = "auto:${RoutingProfiles.READING}",
    private val language: String = "español",
    private val maxInputChars: Int = 5000,
    private val maxTriples: Int = 12,
) {
    private val summarizer = Summarizer(router, model, language, maxInputChars)

    /** Relaciones del capítulo [chapter] (empezando en 1); lista vacía si no hay texto o falla. */
    fun extract(page: Page, chapter: Int): List<Triple> {
        val text = summarizer.pageText(page, maxInputChars)
        if (text.length < 200) return emptyList()
        val req = ChatRequest(
            model = model,
            messages = listOf(
                ChatMessage(
                    "system",
                    "Extraes conocimiento de textos para un grafo. Devuelve SOLO un array JSON de como mucho " +
                        "$maxTriples objetos {\"s\": sujeto, \"r\": relación, \"o\": objeto}. Sujeto y objeto son " +
                        "conceptos, personas, lugares u obras concretos (1 a 5 palabras, como aparecen en el texto); " +
                        "la relación es un verbo corto en $language (\"es un tipo de\", \"se usa para\", \"creó\"...). " +
                        "Usa solo lo que dice el texto. Sin explicaciones.",
                ),
                ChatMessage("user", "Texto del capítulo «${page.title}»:\n\n$text"),
            ),
            temperature = 0.1,
            maxTokens = 900,
            localThinking = false,
        )
        return parse(Reasoning.strip(router.chat(req, null).text), chapter).take(maxTriples)
    }

    companion object {
        /** Lee el array JSON de la respuesta aunque venga con texto o ``` alrededor. */
        fun parse(answer: String, chapter: Int): List<Triple> {
            val start = answer.indexOf('[')
            val end = answer.lastIndexOf(']')
            if (start < 0 || end <= start) return emptyList()
            val arr = try { JSONArray(answer.substring(start, end + 1)) } catch (_: Exception) { return emptyList() }
            val out = mutableListOf<Triple>()
            for (i in 0 until arr.length()) {
                val item = arr.opt(i)
                val (s, r, o) = when (item) {
                    is JSONObject -> Triple3(
                        item.optString("s", item.optString("sujeto", item.optString("subject"))),
                        item.optString("r", item.optString("relacion", item.optString("relation"))),
                        item.optString("o", item.optString("objeto", item.optString("object"))),
                    )
                    is JSONArray -> if (item.length() >= 3) Triple3(item.optString(0), item.optString(1), item.optString(2)) else continue
                    else -> continue
                }
                if (s.isBlank() || r.isBlank() || o.isBlank() || s.length > 80 || o.length > 80) continue
                out += Triple(s.trim(), r.trim(), o.trim(), chapter)
            }
            return out
        }

        private data class Triple3(val a: String, val b: String, val c: String)
    }
}
