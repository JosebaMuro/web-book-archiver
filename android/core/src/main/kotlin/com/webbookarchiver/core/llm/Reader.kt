package com.webbookarchiver.core.llm

import com.webbookarchiver.core.Page
import com.webbookarchiver.core.TextClean
import org.json.JSONObject
import java.io.File
import java.text.Normalizer
import kotlin.math.ln

/**
 * Lectura y comprensión de un sitio archivado con IA (perfil "auto:lectura" del
 * enrutador FreeLLMAPI integrado):
 *  - [ask]: responde a una pregunta usando solo los fragmentos del libro más
 *    relacionados (búsqueda BM25 local) y cita los capítulos.
 *  - [summarizeBook]: resumen general y conceptos clave.
 *  - [explain]: explica un capítulo con palabras sencillas.
 */
class Reader(
    private val router: Router,
    private val pages: List<Page>,
    private val model: String = "auto:${RoutingProfiles.READING}",
    private val language: String = "español",
    /** Caracteres de contexto que se envían por petición (los modelos locales tienen poco). */
    private val maxContextChars: Int = 7000,
    /** Tokens máximos de razonamiento del modelo local antes de responder. */
    private val thinkingBudget: Int = 1024,
    /** Carpeta del sitio (para leer las imágenes de media/ si el modelo local tiene visión). */
    private val siteDir: File? = null,
    private val vision: Boolean = false,
) {
    data class Chunk(val chapter: Int, val title: String, val text: String)

    data class Answer(val text: String, val model: String, val sources: List<Chunk>)

    companion object {
        /** Páginas guardadas por el rastreador en crawl_state.json (carpeta de la web). */
        fun loadPages(siteDir: File): List<Page> {
            val f = File(siteDir, "crawl_state.json")
            if (!f.isFile) return emptyList()
            // Desde la 1.7.4 las páginas están en pages.jsonl y se leen del disco según hacen falta.
            var count = -1
            val inline = mutableListOf<Page>()
            com.webbookarchiver.core.JsonStream(f.bufferedReader(Charsets.UTF_8)).use { js ->
                js.beginObject()
                while (true) {
                    when (js.nextKey() ?: break) {
                        "pages" -> { js.beginArray(); while (js.hasNextElement()) inline += Page.fromJson(js.readValue() as JSONObject) }
                        "pages_count" -> count = (js.readValue() as Number).toInt()
                        else -> js.readValue()
                    }
                }
            }
            val store = File(siteDir, com.webbookarchiver.core.PageStore.FILE)
            if (inline.isEmpty() && store.isFile) {
                val pages = com.webbookarchiver.core.PageStore(store)
                return if (count in 0 until pages.size) pages.subList(0, count) else pages
            }
            return inline
        }

        private val STOP = setOf(
            "de", "la", "que", "el", "en", "y", "a", "los", "del", "se", "las", "por", "un", "para", "con", "no",
            "una", "su", "al", "lo", "como", "mas", "pero", "sus", "le", "ya", "o", "este", "si", "porque", "esta",
            "entre", "cuando", "muy", "sin", "sobre", "tambien", "me", "hasta", "hay", "donde", "quien", "desde",
            "todo", "nos", "durante", "todos", "uno", "les", "ni", "contra", "otros", "ese", "eso", "ante", "ellos",
            "e", "esto", "mi", "antes", "algunos", "que", "unos", "yo", "otro", "otras", "otra", "el", "tanto", "esa",
            "estos", "mucho", "quienes", "nada", "muchos", "cual", "poco", "ella", "estar", "estas", "algunas", "algo",
            "nosotros", "es", "son", "fue", "ser", "como", "cómo", "qué", "cuál", "the", "of", "and", "to", "in", "is",
            "it", "that", "for", "on", "with", "as", "are", "this", "be", "by", "or", "an", "what", "how", "which",
        )

        fun tokens(text: String): List<String> {
            val plain = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            return Regex("[a-z0-9]{2,}").findAll(plain).map { it.value }.filter { it !in STOP }.map { stem(it) }.toList()
        }

        /**
         * Raíz aproximada para que la búsqueda encuentre singular y plural, masculino
         * y femenino ("clases" y "clase", "datos" y "dato").
         */
        fun stem(word: String): String {
            if (word.any { it.isDigit() }) return word
            var w = word
            if (w.length > 4 && w.endsWith("es")) w = w.dropLast(2)
            else if (w.length > 3 && w.endsWith("s")) w = w.dropLast(1)
            if (w.length > 4 && w.last() in "aeo") w = w.dropLast(1)
            return w
        }
    }

    private val summarizer = Summarizer(router, model, language, siteDir = siteDir, vision = vision)

    /**
     * Texto del libro troceado en fragmentos de ~1200 caracteres por capítulo.
     * Se corta por párrafos y cada fragmento lleva delante la sección a la que
     * pertenece, para que la IA (y la búsqueda) sepan de qué parte hablan.
     */
    val chunks: List<Chunk> by lazy {
        val out = mutableListOf<Chunk>()
        // Texto + índice de búsqueda ocupan ~8 bytes por carácter: si el libro no cabe
        // en el presupuesto de memoria, se indexan los primeros capítulos que quepan.
        val budget = com.webbookarchiver.core.MemoryBudget.bytes
        var used = 0L
        for ((i, p) in pages.withIndex()) {
            if (used * 8 > budget) {
                indexedChapters = i
                break
            }
            val title = TextClean.clean(p.title).ifEmpty { p.url }
            var section: String? = null
            val buf = StringBuilder()
            var bufSection: String? = null
            fun flush() {
                val body = buf.toString().trim()
                if (body.length > 40) {
                    val head = bufSection?.takeIf { !body.startsWith("#") }?.let { "($it)\n" } ?: ""
                    out += Chunk(i + 1, title, head + body)
                    used += head.length + body.length + title.length
                }
                buf.setLength(0)
            }
            for (raw in summarizer.pageText(p, Int.MAX_VALUE).split('\n')) {
                val line = raw.trimEnd()
                if (line.isBlank()) continue
                if (line.startsWith("#")) {
                    // Un título nuevo empieza fragmento si el actual ya tiene algo de texto.
                    if (buf.length > 400) flush()
                    section = line.trimStart('#', ' ')
                }
                for (piece in splitLong(line, 1200)) {
                    if (buf.isNotEmpty() && buf.length + piece.length > 1200) flush()
                    if (buf.isEmpty()) bufSection = section
                    buf.append(piece).append('\n')
                }
            }
            flush()
        }
        out
    }

    /** Capítulos que entraron en el índice de búsqueda, o null si entraron todos. */
    @Volatile var indexedChapters: Int? = null
        private set

    /** Parte una línea demasiado larga en trozos que acaban en fin de frase o espacio. */
    private fun splitLong(line: String, max: Int): List<String> {
        if (line.length <= max) return listOf(line)
        val parts = mutableListOf<String>()
        var rest = line
        while (rest.length > max) {
            val window = rest.substring(0, max)
            val cut = maxOf(window.lastIndexOf(". "), window.lastIndexOf("? "), window.lastIndexOf("! "))
                .takeIf { it > max / 2 }?.plus(1) ?: window.lastIndexOf(' ').takeIf { it > max / 2 } ?: max
            parts += rest.substring(0, cut).trim()
            rest = rest.substring(cut).trim()
        }
        if (rest.isNotEmpty()) parts += rest
        return parts
    }

    private val chunkTokens by lazy { chunks.map { tokens(it.title + " " + it.text) } }

    /** Los fragmentos más relacionados con [query] (BM25, k1 = 1.2, b = 0.75). */
    fun search(query: String, limit: Int = 6): List<Chunk> {
        val q = tokens(query).distinct()
        if (q.isEmpty() || chunks.isEmpty()) return chunks.take(limit)
        val n = chunks.size.toDouble()
        val avg = chunkTokens.sumOf { it.size }.toDouble() / n
        val df = q.associateWith { t -> chunkTokens.count { t in it }.toDouble() }
        val scores = chunkTokens.mapIndexed { i, toks ->
            val tf = toks.groupingBy { it }.eachCount()
            val s = q.sumOf { t ->
                val f = tf[t]?.toDouble() ?: 0.0
                if (f == 0.0) 0.0 else {
                    val idf = ln(1 + (n - df[t]!! + 0.5) / (df[t]!! + 0.5))
                    idf * f * 2.2 / (f + 1.2 * (0.25 + 0.75 * toks.size / avg))
                }
            }
            i to s
        }
        return scores.filter { it.second > 0 }.sortedByDescending { it.second }.take(limit).map { chunks[it.first] }
            .ifEmpty { chunks.take(limit) }
    }

    private fun system(task: String) = ChatMessage(
        "system",
        "Eres un asistente de lectura y comprensión. Responde siempre en $language, con claridad. $task " +
            "Usa solo la información del texto que se te da; si no está, dilo. No inventes.",
    )

    /**
     * Pide la respuesta dejando pensar al modelo, pero con un tope de razonamiento
     * ([thinkingBudget]) para que no gaste todo el límite en pensar. Si aun así se
     * queda sin respuesta (cortada a mitad del razonamiento), repite sin pensar.
     */
    private fun run(messages: List<ChatMessage>, sink: TokenSink?, maxTokens: Int): ChatResult {
        fun once(think: Boolean): ChatResult {
            val filter = sink?.let { Reasoning.StreamFilter(it) }
            val r = router.chat(
                ChatRequest(
                    model = model, messages = messages, stream = sink != null, temperature = 0.3,
                    maxTokens = maxTokens, localThinking = think, thinkingBudget = if (think) thinkingBudget else null,
                ),
                filter,
            )
            filter?.finish()
            val (thought, answer) = Reasoning.split(r.text)
            return r.copy(text = answer, reasoning = r.reasoning ?: thought)
        }
        val r = once(true)
        return if (r.text.isBlank()) once(false) else r
    }

    /** Responde a una pregunta sobre el libro, citando los capítulos usados. */
    fun ask(question: String, sink: TokenSink? = null): Answer {
        val found = mutableListOf<Chunk>()
        var used = 0
        for (c in search(question, 10)) {
            if (used + c.text.length > maxContextChars && found.isNotEmpty()) break
            found += c
            used += c.text.length
        }
        val context = found.joinToString("\n\n") { "[Capítulo ${it.chapter}: ${it.title}]\n${it.text}" }
        val r = run(
            listOf(
                system("Al final indica entre corchetes los capítulos en los que te basas, por ejemplo [Capítulo 3]."),
                ChatMessage("user", "Fragmentos del libro:\n\n$context\n\nPregunta: $question"),
            ),
            sink, 1500,
        )
        return Answer(r.text, r.model, found)
    }

    /**
     * Resumen general del libro: usa los resúmenes por capítulo que ya tenga (los
     * del archivado con IA) o el principio de cada capítulo.
     */
    fun summarizeBook(sink: TokenSink? = null): Answer {
        val perChapter = maxOf(200, maxContextChars / maxOf(1, pages.size))
        val digest = StringBuilder()
        for ((i, p) in pages.withIndex()) {
            val existing = p.blocks.indexOfFirst { it.type == "heading" && it.text == Summarizer.SUMMARY_HEADING }
                .takeIf { it >= 0 }?.let { p.blocks.getOrNull(it + 1)?.text }
            val text = existing ?: summarizer.pageText(p, perChapter)
            val line = "[${i + 1}] ${TextClean.clean(p.title)}: ${Summarizer.cut(TextClean.clean(text), perChapter)}\n"
            if (digest.length + line.length > maxContextChars) break
            digest.append(line)
        }
        val r = run(
            listOf(
                system("Haz un resumen general del libro en 2-3 párrafos y después una lista de 5 a 8 ideas o conceptos clave."),
                ChatMessage("user", "Capítulos del libro (con su resumen o su comienzo):\n\n$digest"),
            ),
            sink, 1800,
        )
        return Answer(r.text, r.model, emptyList())
    }

    /** Explica un capítulo con palabras sencillas y define los términos difíciles. */
    fun explain(chapter: Int, sink: TokenSink? = null): Answer {
        val p = pages.getOrNull(chapter - 1) ?: throw IllegalArgumentException("no existe el capítulo $chapter")
        val text = summarizer.pageText(p).take(maxContextChars)
        val r = run(
            listOf(
                system("Explica el texto como a alguien que empieza en el tema: idea principal, puntos importantes y un pequeño glosario de los términos difíciles."),
                ChatMessage("user", "Capítulo \"${p.title}\":\n\n$text" + summarizer.imageNote(p), summarizer.imagesOf(p)),
            ),
            sink, 1800,
        )
        return Answer(r.text, r.model, listOf(Chunk(chapter, p.title, text.take(300))))
    }
}
