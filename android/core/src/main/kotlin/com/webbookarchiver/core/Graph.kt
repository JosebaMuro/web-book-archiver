package com.webbookarchiver.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.ln

data class GraphNode(
    val id: String,
    val type: String, // page | section | concept | media
    val label: String,
    val url: String? = null,
    val path: String? = null,
    val kind: String? = null,
    val chapter: Int? = null,
    val weight: Double? = null,
    val pages: Int? = null,
)

data class GraphEdge(
    val source: String,
    val target: String,
    val type: String, // links | contains | includes | mentions | related | relation
    val weight: Double = 1.0,
    val label: String? = null,
)

data class KnowledgeGraph(val title: String, val nodes: List<GraphNode>, val edges: List<GraphEdge>)

/** Relación sujeto - relación - objeto (p. ej. extraída con IA) encontrada en un capítulo. */
data class Triple(val subject: String, val relation: String, val obj: String, val chapter: Int)

/**
 * Grafo de conocimiento del sitio archivado. Traducción de src/graph.py:
 * páginas, secciones, conceptos y archivos multimedia, con sus relaciones.
 * [withRelations] añade relaciones sujeto-relación-objeto (las de la IA).
 */
object Graph {
    const val FORMAT_ID = "web-book-archiver-graph/1"
    private const val MAX_CONCEPTS = 80
    private const val CONCEPTS_PER_PAGE = 10
    private const val MAX_SECTIONS_PER_PAGE = 15
    private const val SUMMARY_HEADING = "Resumen (IA)"

    private val STOPWORDS = """
a al algo algunas algunos ante antes aquel aquella aquellas aquellos aqui asi aun bajo bien cada casi
como con contra cual cuales cuando cuanto de del desde donde dos durante e el ella ellas ellos en entre
era eran es esa esas ese eso esos esta estaba estado estan estar estas este esto estos fue fueron gran
ha haber habia han hasta hay hace hacer la las le les lo los mas me mi mientras mismo mucho muy nada ni
no nos nosotros nuestra nuestro o otra otras otro otros para pero poco por porque puede pueden que quien
se sea segun ser si sido siempre sin sino sobre solo son su sus tal tambien tan tanto te tiene tienen
todo todos tras tu un una uno unos unas usted ya yo vez veces cosa cosas parte forma tipo
the of and to in is it that for on with as are this be by or an at from was were which their there these
those have has had not but can will would should could may also more most other some such than then into
its our your they them what when where who how all any each about over only very you we he she his her
""".split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()
    private val GENERIC = """
pagina paginas inicio menu buscar leer mas ver siguiente anterior volver aqui click clic enlace enlaces
web sitio cookies cookie politica privacidad terminos condiciones contacto copyright derechos reservados
page pages home search read next previous back here link links site privacy terms conditions contact
""".split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()
    private val WORD_RE = Regex("[\\p{L}][\\p{L}\\p{N}_'’-]*")
    private val CONNECTORS = setOf("de", "del", "la", "las", "los", "el", "y", "e", "of", "the", "and", "for", "en", "da", "do")

    private fun plain(word: String): String =
        Normalizer.normalize(word.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

    private fun stem(w: String): String {
        if (w.any { it.isDigit() }) return w
        return when {
            w.length > 4 && w.endsWith("es") -> w.dropLast(2)
            w.length > 3 && w.endsWith("s") -> w.dropLast(1)
            else -> w
        }
    }

    /** Clave para agrupar variantes: minúsculas, sin acentos, singular aproximado. */
    fun normKey(text: String): String =
        plain(text).split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }.joinToString(" ") { stem(it) }

    /** Texto de la página por párrafos (títulos, texto, celdas y pies de imagen). */
    fun pageParagraphs(page: Page): List<String> {
        val out = mutableListOf<String>()
        var skipSummary = false
        for (b in page.blocks) {
            if (b.type == "heading" && b.text == SUMMARY_HEADING) { skipSummary = true; continue }
            if (skipSummary) {
                skipSummary = false
                if (b.type == "text" && b.tag == "blockquote") continue
            }
            when (b.type) {
                "heading", "text" -> out += TextClean.clean(b.text)
                "table" -> b.rows?.take(40)?.forEach { row -> out += row.joinToString(" · ") { TextClean.clean(it) } }
                "image" -> if (!b.alt.isNullOrEmpty()) out += TextClean.clean(b.alt)
            }
        }
        return out.filter { it.isNotEmpty() }
    }

    private fun candidates(paragraph: String): List<Pair<String, String>> {
        val words = WORD_RE.findAll(paragraph).map { it.value }.toList()
        val out = mutableListOf<Pair<String, String>>()
        fun cap(w: String) = w.length > 1 && w[0].isUpperCase()
        // 1) Nombres propios de varias palabras.
        var i = 0
        while (i < words.size) {
            if (cap(words[i])) {
                var j = i + 1
                var lastCap = i
                while (j < words.size && (words[j][0].isUpperCase() ||
                        (words[j].lowercase() in CONNECTORS && j + 1 < words.size && words[j + 1][0].isUpperCase()))
                ) {
                    if (words[j][0].isUpperCase()) lastCap = j
                    j++
                }
                var start = i
                // "La Royal School…": el artículo o la palabra vacía inicial no cuentan.
                while (start < lastCap && plain(words[start]) in STOPWORDS) start++
                if (lastCap > start && lastCap - start < 6) {
                    val phrase = words.subList(start, lastCap + 1).joinToString(" ")
                    out += normKey(phrase) to phrase
                }
                i = maxOf(j, i + 1)
            } else {
                i++
            }
        }
        // 2) Unigramas y bigramas de palabras con contenido.
        for ((k, w) in words.withIndex()) {
            val p = plain(w)
            if (p.length < 4 || p in STOPWORDS || p in GENERIC) continue
            out += normKey(w) to (if (w.all { !it.isLetter() || it.isUpperCase() }) w else w.lowercase())
            if (k + 1 < words.size) {
                val w2 = words[k + 1]
                val p2 = plain(w2)
                if (p2.length >= 3 && p2 !in STOPWORDS && p2 !in GENERIC) {
                    val bi = "$w $w2"
                    out += normKey(bi) to bi.lowercase()
                } else if ((p2 == "de" || p2 == "del") && k + 2 < words.size) {
                    // "punto de cadeneta", "historia del arte"
                    val w3 = words[k + 2]
                    val p3 = plain(w3)
                    if (p3.length >= 4 && p3 !in STOPWORDS && p3 !in GENERIC) {
                        val tri = "$w $w2 $w3"
                        out += normKey(tri) to tri.lowercase()
                    }
                }
            }
        }
        return out
    }

    fun build(pages: List<Page>, title: String = ""): KnowledgeGraph {
        val nodes = mutableListOf<GraphNode>()
        val edges = mutableListOf<GraphEdge>()
        val urlToPage = HashMap<String, String>()

        pages.forEachIndexed { idx, page ->
            val i = idx + 1
            urlToPage[page.url] = "p$i"
            nodes += GraphNode("p$i", "page", TextClean.clean(page.title).ifEmpty { page.url }, url = page.url, chapter = i)
        }

        // Secciones (h2/h3).
        pages.forEachIndexed { idx, page ->
            val i = idx + 1
            var n = 0
            for (b in page.blocks) {
                if (b.type != "heading" || (b.level != "h2" && b.level != "h3")) continue
                val label = TextClean.clean(b.text)
                if (label.isEmpty() || label == SUMMARY_HEADING) continue
                n++
                if (n > MAX_SECTIONS_PER_PAGE) break
                nodes += GraphNode("s${i}_$n", "section", label, chapter = i)
                edges += GraphEdge("p$i", "s${i}_$n", "contains")
            }
        }

        // Archivos multimedia: un nodo por fichero.
        val mediaIds = LinkedHashMap<String, String>()
        pages.forEachIndexed { idx, page ->
            val i = idx + 1
            for (b in page.blocks) {
                if (b.type != "image" && b.type != "audio" && b.type != "video") continue
                val ref = b.path?.let { "media/" + it.substringAfterLast('/') } ?: ""
                val key = ref.ifEmpty { b.url ?: "" }
                if (key.isEmpty()) continue
                var mid = mediaIds[key]
                if (mid == null) {
                    mid = "m${mediaIds.size + 1}"
                    mediaIds[key] = mid
                    val label = TextClean.clean(b.alt).ifEmpty {
                        if (b.path != null) b.path.substringAfterLast('/') else key.substringAfterLast('/').take(60)
                    }
                    nodes += GraphNode(mid, "media", label, url = b.url?.ifEmpty { null },
                        path = ref.ifEmpty { null }, kind = b.type, chapter = i)
                }
                edges += GraphEdge("p$i", mid, "includes")
            }
        }

        // Enlaces entre páginas archivadas.
        val seenLinks = HashSet<Pair<String, String>>()
        pages.forEachIndexed { idx, page ->
            val src = "p${idx + 1}"
            for (link in page.links) {
                val target = urlToPage[link] ?: continue
                if (target != src && seenLinks.add(src to target)) edges += GraphEdge(src, target, "links")
            }
        }

        // Conceptos: TF-IDF por página con bonificación por aparecer en títulos.
        val tfPerPage = mutableListOf<HashMap<String, Int>>()
        val surface = HashMap<String, HashMap<String, Int>>()
        val paraTerms = mutableListOf<Set<String>>()
        for (page in pages) {
            val tf = HashMap<String, Int>()
            val heads = page.blocks.filter { it.type == "heading" && it.text != SUMMARY_HEADING }
                .joinToString(" ") { TextClean.clean(it.text) }
            val headKeys = if (heads.isNotBlank()) candidates(heads).map { it.first }.toSet() else emptySet()
            for (para in pageParagraphs(page)) {
                val keys = HashSet<String>()
                for ((key, form) in candidates(para)) {
                    if (key.isEmpty()) continue
                    tf[key] = (tf[key] ?: 0) + 1
                    val sf = surface.getOrPut(key) { HashMap() }
                    sf[form] = (sf[form] ?: 0) + 1
                    keys += key
                }
                paraTerms += keys
            }
            for (k in headKeys) tf[k] = (tf[k] ?: 0) + 2
            tfPerPage += tf
        }
        fun bestForm(key: String): String =
            surface[key]!!.entries.sortedWith(compareBy({ -it.value }, { it.key })).first().key
        val nPages = maxOf(1, pages.size)
        val df = HashMap<String, Int>()
        tfPerPage.forEach { tf -> tf.keys.forEach { df[it] = (df[it] ?: 0) + 1 } }
        fun isProper(key: String): Boolean {
            val form = bestForm(key)
            return ' ' in form && form.split(' ').count { it.isNotEmpty() && it[0].isUpperCase() } >= 2
        }

        val globalScore = HashMap<String, Double>()
        val pageTop = mutableListOf<List<Pair<String, Double>>>()
        for (tf in tfPerPage) {
            val scored = tf.entries.filter { it.value >= 2 || isProper(it.key) }.map { (key, f) ->
                val idf = ln(1.0 + nPages.toDouble() / df.getValue(key))
                key to f * idf * (if (' ' in key) 1.6 else 1.0)
            }.sortedWith(compareBy({ -it.second }, { it.first })).take(CONCEPTS_PER_PAGE * 2)
            pageTop += scored
            scored.forEach { (k, s) -> globalScore[k] = (globalScore[k] ?: 0.0) + s }
        }
        val totalTf = HashMap<String, Int>()
        tfPerPage.forEach { tf -> tf.forEach { (k, v) -> totalTf[k] = (totalTf[k] ?: 0) + v } }
        val pool = globalScore.entries.sortedWith(compareBy({ -it.value }, { it.key })).map { it.key }.take(MAX_CONCEPTS * 2)
        fun absorbed(key: String): Boolean {
            val parts = key.split(' ')
            return pool.any { f ->
                f != key && f.split(' ').size > parts.size && f.split(' ').containsAll(parts) &&
                    totalTf.getValue(f) >= 0.6 * totalTf.getValue(key)
            }
        }
        val final = mutableListOf<String>()
        for (key in pool) {
            if (final.size >= MAX_CONCEPTS) break
            if (!absorbed(key)) final += key
        }
        val conceptSet = final.toSet()
        for (key in final) {
            nodes += GraphNode("c:$key", "concept", bestForm(key),
                weight = Math.round(globalScore.getValue(key) * 100) / 100.0, pages = df[key])
        }
        pageTop.forEachIndexed { idx, scored ->
            var added = 0
            for ((key, _) in scored) {
                if (key in conceptSet && added < CONCEPTS_PER_PAGE) {
                    edges += GraphEdge("p${idx + 1}", "c:$key", "mentions", tfPerPage[idx].getValue(key).toDouble())
                    added++
                }
            }
        }

        // Conceptos que aparecen juntos en el mismo párrafo (al menos 2 veces).
        val co = HashMap<Pair<String, String>, Int>()
        for (keys in paraTerms) {
            val ks = keys.filter { it in conceptSet }.sorted()
            for (a in ks.indices) for (b in a + 1 until ks.size) {
                val x = ks[a]
                val y = ks[b]
                if (x in y.split(' ') || y in x.split(' ')) continue
                co[x to y] = (co[x to y] ?: 0) + 1
            }
        }
        val perConcept = HashMap<String, Int>()
        for ((pair, c) in co.entries.sortedWith(compareBy({ -it.value }, { it.key.first }, { it.key.second }))) {
            val (a, b) = pair
            if (c < 2 || (perConcept[a] ?: 0) >= 4 || (perConcept[b] ?: 0) >= 4) continue
            perConcept[a] = (perConcept[a] ?: 0) + 1
            perConcept[b] = (perConcept[b] ?: 0) + 1
            edges += GraphEdge("c:$a", "c:$b", "related", c.toDouble())
        }
        return KnowledgeGraph(title, nodes, edges)
    }

    /**
     * Añade relaciones sujeto-relación-objeto: los extremos se unen a conceptos ya
     * existentes con la misma clave o se crean como conceptos nuevos; cada uno
     * queda además enlazado al capítulo donde aparece.
     */
    fun withRelations(graph: KnowledgeGraph, triples: List<Triple>): KnowledgeGraph {
        if (triples.isEmpty()) return graph
        val nodes = graph.nodes.toMutableList()
        val edges = graph.edges.toMutableList()
        val byKey = HashMap<String, String>()
        nodes.filter { it.type == "concept" }.forEach { byKey[normKey(it.label)] = it.id }
        val mentioned = edges.filter { it.type == "mentions" }.map { it.source to it.target }.toMutableSet()
        val seen = HashSet<String>()
        fun conceptFor(label: String, chapter: Int): String? {
            val clean = TextClean.clean(label).take(80)
            val key = normKey(clean)
            if (key.isEmpty()) return null
            val id = byKey.getOrPut(key) {
                val nid = "c:$key"
                nodes += GraphNode(nid, "concept", clean, pages = 1)
                nid
            }
            if (mentioned.add("p$chapter" to id)) edges += GraphEdge("p$chapter", id, "mentions")
            return id
        }
        for (t in triples) {
            if (nodes.none { it.id == "p${t.chapter}" }) continue
            val a = conceptFor(t.subject, t.chapter) ?: continue
            val b = conceptFor(t.obj, t.chapter) ?: continue
            val rel = TextClean.clean(t.relation).take(60)
            if (a == b || rel.isEmpty() || !seen.add("$a|$rel|$b")) continue
            edges += GraphEdge(a, b, "relation", label = rel)
        }
        return KnowledgeGraph(graph.title, nodes, edges)
    }

    fun toJson(graph: KnowledgeGraph): JSONObject {
        val created = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
        val nodes = JSONArray()
        for (n in graph.nodes) {
            val o = JSONObject().put("id", n.id).put("type", n.type).put("label", n.label)
            n.url?.let { o.put("url", it) }
            n.path?.let { o.put("path", it) }
            n.kind?.let { o.put("kind", it) }
            n.chapter?.let { o.put("chapter", it) }
            n.weight?.let { o.put("weight", it) }
            n.pages?.let { o.put("pages", it) }
            nodes.put(o)
        }
        val edges = JSONArray()
        for (e in graph.edges) {
            val o = JSONObject().put("source", e.source).put("target", e.target).put("type", e.type)
                .put("weight", if (e.weight == Math.floor(e.weight)) e.weight.toLong() else e.weight)
            e.label?.let { o.put("label", it) }
            edges.put(o)
        }
        return JSONObject().put("format", FORMAT_ID).put("title", graph.title).put("created", created)
            .put("nodes", nodes).put("edges", edges)
    }

    private val EDGE_LABELS = mapOf("links" to "enlaza a", "contains" to "contiene", "includes" to "incluye",
        "mentions" to "menciona", "related" to "relacionado con", "relation" to "relación")

    private fun x(s: String) = Books.escape(s)

    fun toGraphml(graph: KnowledgeGraph): String {
        val sb = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<graphml xmlns=\"http://graphml.graphdrawing.org/xmlns\">\n")
        listOf(
            Triple3("label", "node", "string"), Triple3("type", "node", "string"), Triple3("url", "node", "string"),
            Triple3("path", "node", "string"), Triple3("kind", "node", "string"), Triple3("chapter", "node", "int"),
            Triple3("weight", "node", "double"), Triple3("etype", "edge", "string"), Triple3("elabel", "edge", "string"),
            Triple3("eweight", "edge", "double"),
        ).forEach { (k, dom, typ) ->
            val name = if (dom == "edge" && k.startsWith("e")) k.drop(1) else k
            sb.append("<key id=\"$k\" for=\"$dom\" attr.name=\"$name\" attr.type=\"$typ\"/>\n")
        }
        sb.append("<graph id=\"G\" edgedefault=\"directed\">\n")
        for (n in graph.nodes) {
            sb.append("<node id=\"${x(n.id)}\">\n<data key=\"label\">${x(n.label)}</data>\n<data key=\"type\">${n.type}</data>\n")
            n.url?.let { sb.append("<data key=\"url\">${x(it)}</data>\n") }
            n.path?.let { sb.append("<data key=\"path\">${x(it)}</data>\n") }
            n.kind?.let { sb.append("<data key=\"kind\">${x(it)}</data>\n") }
            n.chapter?.let { sb.append("<data key=\"chapter\">$it</data>\n") }
            n.weight?.let { sb.append("<data key=\"weight\">$it</data>\n") }
            sb.append("</node>\n")
        }
        graph.edges.forEachIndexed { i, e ->
            sb.append("<edge id=\"e$i\" source=\"${x(e.source)}\" target=\"${x(e.target)}\">\n")
            sb.append("<data key=\"etype\">${e.type}</data>\n")
            sb.append("<data key=\"elabel\">${x(e.label ?: EDGE_LABELS[e.type] ?: e.type)}</data>\n")
            sb.append("<data key=\"eweight\">${e.weight}</data>\n</edge>\n")
        }
        return sb.append("</graph></graphml>\n").toString()
    }

    private data class Triple3(val a: String, val b: String, val c: String)

    fun toHtml(graph: KnowledgeGraph): String {
        val data = toJson(graph).toString().replace("</", "<\\/")
        val title = x(graph.title.ifEmpty { "Grafo de conocimiento" })
        return GraphViewer.TEMPLATE.replace("/*GRAPH_DATA*/null", data).replace("{{TITLE}}", title)
    }

    /**
     * Escribe base.grafo.html, base.grafo.json, base.graphml y base.grafo.zip (los
     * tres anteriores más los archivos multimedia en media/).
     */
    fun writeFiles(
        graph: KnowledgeGraph, outDir: File, base: String, mediaDir: File = File(outDir, "media"),
        /** false: el .zip lleva solo el visor y los datos (sin copiar media/, para ahorrar espacio). */
        includeMedia: Boolean = true,
    ): List<File> {
        outDir.mkdirs()
        val html = File(outDir, "$base.grafo.html")
        val json = File(outDir, "$base.grafo.json")
        val gml = File(outDir, "$base.graphml")
        val zip = File(outDir, "$base.grafo.zip")
        html.writeText(toHtml(graph), Charsets.UTF_8)
        json.writeText(toJson(graph).toString(1), Charsets.UTF_8)
        gml.writeText(toGraphml(graph), Charsets.UTF_8)
        val tmp = File(outDir, "$base.grafo.zip.tmp")
        ZipOutputStream(FileOutputStream(tmp).buffered(256 * 1024)).use { z ->
            for (f in listOf(html, json, gml)) {
                z.putNextEntry(ZipEntry("$base/${f.name}")); f.inputStream().use { it.copyTo(z) }; z.closeEntry()
            }
            val added = HashSet<String>()
            for (n in if (includeMedia) graph.nodes else emptyList()) {
                val ref = n.path ?: continue
                if (n.type != "media" || !added.add(ref)) continue
                val src = File(mediaDir, ref.substringAfterLast('/'))
                if (!src.isFile) continue
                // Imágenes y audio ya van comprimidos: se guardan tal cual.
                // Se leen a trozos (primero para la suma CRC y luego para copiarlos): un vídeo
                // grande no pasa entero por la memoria.
                val crc = CRC32()
                src.inputStream().use { input ->
                    val buf = ByteArray(256 * 1024)
                    while (true) { val n = input.read(buf); if (n < 0) break; crc.update(buf, 0, n) }
                }
                val e = ZipEntry("$base/$ref").apply {
                    method = ZipEntry.STORED; size = src.length(); compressedSize = size; this.crc = crc.value
                }
                z.putNextEntry(e); src.inputStream().use { it.copyTo(z, 256 * 1024) }; z.closeEntry()
            }
        }
        if (zip.exists()) zip.delete()
        if (!tmp.renameTo(zip)) throw java.io.IOException("No se pudo escribir ${zip.path}")
        return listOf(html, json, gml, zip)
    }
}
