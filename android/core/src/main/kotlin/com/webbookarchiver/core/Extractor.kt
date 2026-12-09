package com.webbookarchiver.core

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

/** (url absoluta, tipo "image" | "audio" | "video") -> ruta local relativa o null. */
typealias MediaDownloader = (String, String) -> String?

/**
 * Extracción semántica: convierte el HTML renderizado en bloques tipados.
 * Traducción de src/extractor.py. No usa la red: las descargas se delegan en [MediaDownloader].
 */
object Extractor {

    val CONTENT_TAGS = listOf(
        "h1", "h2", "h3", "h4", "h5", "h6",
        "p", "li", "blockquote", "pre", "dt", "dd",
        "table", "img", "audio", "video",
    )
    private val CONTENT_SELECTOR = CONTENT_TAGS.joinToString(",")
    private val HEADING_LEVEL = mapOf("h1" to "h1", "h2" to "h2", "h3" to "h3", "h4" to "h4", "h5" to "h4", "h6" to "h4")
    private val VIDEO_HINTS = listOf(".mp4", ".webm", ".mov", ".m4v", ".ogv", ".mkv")
    private const val LAZY_GIF_PREFIX = "data:image/gif;base64,R0lGOD"

    /** Contenedores cuyo texto "suelto" (sin <p>) se recupera como párrafos. */
    private val LOOSE_TEXT_PARENTS = setOf("div", "section", "article", "main", "body", "center")
    /** Si el texto está dentro de uno de estos, ya lo recoge su propio bloque. */
    private val OWNED_BY = CONTENT_TAGS.toSet() + setOf("figure", "figcaption", "a", "button", "label", "summary")
    private val MEDIA_TAGS = setOf("img", "audio", "video", "picture", "table", "pre")

    /** Elige la variante de mayor ancho (w) o densidad (x) de un srcset. */
    fun pickBestSrcset(srcset: String): String? {
        val candidates = mutableListOf<Pair<Double, String>>()
        for (entry in srcset.split(',')) {
            val parts = entry.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (parts.isEmpty()) continue
            var weight = 1.0
            if (parts.size > 1) {
                val desc = parts[1].lowercase()
                try {
                    if (desc.endsWith("w")) weight = desc.dropLast(1).toDouble()
                    else if (desc.endsWith("x")) weight = desc.dropLast(1).toDouble() * 1000
                } catch (_: NumberFormatException) {
                }
            }
            candidates += weight to parts[0]
        }
        // sortedByDescending es estable, igual que sort(reverse=True) en Python.
        return candidates.sortedByDescending { it.first }.firstOrNull()?.second
    }

    private fun Element.hasAncestor(vararg names: String): Boolean {
        var p = parent()
        while (p != null) {
            if (p.normalName() in names) return true
            p = p.parent()
        }
        return false
    }

    private fun Element.nearestAncestor(name: String): Element? {
        var p = parent()
        while (p != null) {
            if (p.normalName() == name) return p
            p = p.parent()
        }
        return null
    }

    fun extractTable(table: Element): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        for (tr in table.select("tr")) {
            if (tr.nearestAncestor("table") !== table) continue // fila de una tabla anidada
            val cells = tr.children().filter { it.normalName() == "th" || it.normalName() == "td" }.map { TextClean.text(it) }
            if (cells.any { it.isNotEmpty() }) rows += cells
        }
        return rows
    }

    /** Texto de un <li> sin el de sus sublistas (que generan bloques propios). */
    private fun ownListItemText(li: Element): String {
        return TextClean.text(li) { it.normalName() == "li" || it.normalName() == "ul" || it.normalName() == "ol" }
    }

    /** Conserva la indentación del código; solo recorta líneas vacías extremas. */
    private fun codeText(pre: Element): String {
        val lines = pre.wholeText().replace("\r\n", "\n").split("\n").toMutableList()
        while (lines.isNotEmpty() && lines.first().isBlank()) lines.removeAt(0)
        return TextClean.cleanCode(lines.joinToString("\n"))
    }

    private fun Element.hasBlockDescendant(): Boolean =
        getAllElements().any { it !== this && it.normalName() in TextClean.BLOCK_LEVEL }

    /** Nodo que forma parte de una línea de texto (no abre un bloque nuevo). */
    private fun isInline(node: Node): Boolean = when (node) {
        is TextNode -> true
        is Element -> {
            val n = node.normalName()
            n !in TextClean.BLOCK_LEVEL && n !in MEDIA_TAGS && n != "audio" && n != "video" &&
                !node.hasBlockDescendant() // un <a>/<span> que envuelve tarjetas cuenta como bloque
        }
        else -> false
    }

    private fun worthWrapping(run: List<Node>): Boolean {
        val texts = mutableListOf<String>()
        var linkChars = 0
        for (n in run) {
            when (n) {
                is Element -> {
                    texts += TextClean.text(n)
                    val anchors = if (n.normalName() == "a") listOf(n) else n.select("a")
                    linkChars += anchors.sumOf { TextClean.text(it).length }
                }
                is TextNode -> texts += n.wholeText
            }
        }
        val txt = TextClean.clean(texts.joinToString(" "))
        if (!TextClean.isMeaningful(txt)) return false
        if (linkChars >= txt.length * 0.8) return false // menús, migas de pan, "leer más"...
        return txt.length >= 20 || txt.last() in ".!?:…»\")"
    }

    /**
     * Envuelve en <p> el texto que cuelga directamente de <div>/<section>... Muchas
     * webs escriben párrafos sin <p>, separados con <br>; antes ese texto se perdía.
     */
    fun wrapLooseText(container: Element) {
        val parents = listOf(container) + container.select(LOOSE_TEXT_PARENTS.joinToString(",")).filter { it !== container }
        for (parent in parents) {
            if (parent !== container && parent.normalName() !in LOOSE_TEXT_PARENTS) continue
            if (parent.parents().any { it.normalName() in OWNED_BY }) continue
            val run = mutableListOf<Node>()
            fun flush() {
                if (run.isNotEmpty() && worthWrapping(run)) {
                    val p = Element("p")
                    run[0].before(p)
                    for (n in run) p.appendChild(n) // appendChild lo saca de su sitio anterior
                }
                run.clear()
            }
            for (child in parent.childNodes().toList()) {
                if (isInline(child) || (child is Element && (child.normalName() == "img" || child.normalName() == "picture"))) {
                    run += child
                } else if (child is TextNode || child is Element) {
                    flush()
                }
            }
            flush()
        }
    }

    private fun imgSrc(el: Element): String? {
        for (attr in listOf("src", "data-src", "data-lazy-src", "data-original")) {
            val v = el.attr(attr)
            // Los GIF transparentes 1x1 en base64 son marcadores de lazy-loading.
            if (v.isNotEmpty() && !v.startsWith(LAZY_GIF_PREFIX)) return v.trim()
        }
        for (attr in listOf("srcset", "data-srcset")) {
            val v = el.attr(attr)
            if (v.isNotEmpty()) pickBestSrcset(v)?.let { return it }
        }
        el.nearestAncestor("picture")?.let { picture ->
            for (source in picture.select("source")) {
                val v = source.attr("srcset")
                if (v.isNotEmpty()) pickBestSrcset(v)?.let { return it }
            }
        }
        return null
    }

    /** Clases de imágenes decorativas (iconos de lista, avatares, emojis). */
    private val ICON_IMG_CLASS_RE = Regex("(?:^|[\\s_-])(icon|icons|sideicon|favicon|emoji|avatar|bullet)(?:[\\s_-]|$)", RegexOption.IGNORE_CASE)

    private fun dim(el: Element, attr: String): Double? =
        if (!el.hasAttr(attr)) null else el.attr(attr).trim().removeSuffix("px").toDoubleOrNull()

    /**
     * Papel de una imagen: "icon" se descarta; "thumb" (con su pie) es la miniatura
     * de una tarjeta o galería enlazada y se pinta pequeña; "content" es normal.
     */
    private fun imageRole(el: Element): Pair<String, String> {
        if (ICON_IMG_CLASS_RE.containsMatchIn(el.className()) || ICON_IMG_CLASS_RE.containsMatchIn(el.id())) return "icon" to ""
        val w = dim(el, "width")
        val h = dim(el, "height")
        if ((w != null && w <= 24) || (h != null && h <= 24)) return "icon" to ""
        val link = el.nearestAncestor("a")
        if (link != null) {
            val caption = TextClean.text(link)
            if (TextClean.isMeaningful(caption)) {
                // Icono al lado del texto de un elemento de lista o menú: decorativo.
                if (link.hasAncestor("li", "nav", "td")) return "icon" to ""
                return "thumb" to caption
            }
        }
        return "content" to ""
    }

    private fun isTrackingPixel(el: Element): Boolean {
        for (attr in listOf("width", "height")) {
            if (!el.hasAttr(attr)) continue
            val v = el.attr(attr).trim().removeSuffix("px").toDoubleOrNull() ?: continue
            if (v <= 3) return true
        }
        return false
    }

    fun extract(
        html: String,
        pageUrl: String,
        download: MediaDownloader,
        isAllowedLink: (String) -> Boolean,
        sniffedMedia: List<String> = emptyList(),
        cleaner: AdCleaner = AdCleaner(),
    ): ExtractedPage {
        val doc = Jsoup.parse(html, pageUrl)

        val baseHref = doc.selectFirst("base[href]")?.attr("href")
        val baseUrl = baseHref?.let { Urls.join(pageUrl, it) } ?: pageUrl

        // 1) Enlaces: se recogen ANTES de limpiar para no perder los del menú.
        val rawLinks = LinkedHashSet<String>()
        for (a in doc.select("a[href]")) {
            val href = a.attr("href").trim()
            if (href.isEmpty() || href.startsWith("javascript:") || href.startsWith("mailto:") ||
                href.startsWith("tel:") || href.startsWith("#")
            ) continue
            if (cleaner.isAdOrNoise(a)) continue
            val abs = Urls.join(baseUrl, href) ?: continue
            val normalized = Urls.normalize(abs)
            if (isAllowedLink(normalized)) rawLinks += normalized
        }

        // 2) Título: <title> se lee antes de limpiar (vive en <head>).
        val headTitle = TextClean.clean(doc.selectFirst("title")?.text())

        cleaner.clean(doc)

        val h1Text = doc.selectFirst("h1")?.let { TextClean.text(it) }.orEmpty()
        val title = h1Text.ifEmpty { headTitle.ifEmpty { pageUrl } }

        val container: Element = doc.selectFirst("main") ?: doc.selectFirst("article") ?: doc.body() ?: doc
        wrapLooseText(container)
        val blocks = mutableListOf<Block>()
        // <a> que contiene cada bloque de texto (para unir tarjeta y miniatura).
        val blockLink = HashMap<Int, Element>()
        val seenMedia = mutableSetOf<String>()
        var titleHeadingSkipped = false

        for (el in container.select(CONTENT_SELECTOR)) {
            if (el === container) continue
            val name = el.normalName()
            if (name != "table" && el.hasAncestor("table")) continue
            if ((name == "p" || name == "pre") && el.hasAncestor("li", "blockquote")) continue
            if (name !in setOf("img", "audio", "video") && el.hasAncestor("pre")) continue

            when {
                name in HEADING_LEVEL -> {
                    val txt = TextClean.text(el)
                    if (txt.isEmpty()) continue
                    // El título de la página ya se pinta como <h1>: no lo repetimos.
                    if (!titleHeadingSkipped && name == "h1" && txt == title) {
                        titleHeadingSkipped = true
                        continue
                    }
                    blocks += Block(type = "heading", level = HEADING_LEVEL.getValue(name), text = txt)
                    el.nearestAncestor("a")?.let { blockLink[blocks.size - 1] = it }
                }
                name == "li" -> {
                    val txt = ownListItemText(el)
                    if (txt.length > 1) {
                        val depth = el.parents().count { it.normalName() == "ul" || it.normalName() == "ol" } - 1
                        blocks += Block(type = "text", tag = "li", text = txt, depth = maxOf(depth, 0))
                    }
                }
                name == "p" || name == "blockquote" || name == "dt" || name == "dd" -> {
                    // Dos <br> seguidos dentro de un párrafo separan párrafos de verdad.
                    for (txt in TextClean.paragraphs(el)) {
                        if (txt.length > 1) {
                            blocks += Block(type = "text", tag = name, text = txt)
                            el.nearestAncestor("a")?.let { blockLink[blocks.size - 1] = it }
                        }
                    }
                }
                name == "pre" -> {
                    val code = codeText(el)
                    if (code.isNotBlank()) blocks += Block(type = "code", text = code)
                }
                name == "table" -> {
                    val rows = extractTable(el)
                    if (rows.isNotEmpty()) blocks += Block(type = "table", rows = rows)
                }
                name == "img" -> {
                    if (isTrackingPixel(el)) continue
                    val (role, caption) = imageRole(el)
                    if (role == "icon") continue
                    val src = imgSrc(el) ?: continue
                    val abs = if (src.startsWith("data:")) src else (Urls.join(baseUrl, src) ?: continue)
                    if (abs in seenMedia || cleaner.isAdUrl(abs)) continue
                    seenMedia += abs
                    val local = download(abs, "image")
                    if (local != null) {
                        val thumb = role == "thumb"
                        if (thumb) {
                            // El texto de la tarjeta pasa a ser el pie: se quita el bloque que lo repetía.
                            val link = el.nearestAncestor("a")
                            while (blocks.isNotEmpty() && blockLink[blocks.size - 1] === link) {
                                blockLink.remove(blocks.size - 1)
                                blocks.removeAt(blocks.size - 1)
                            }
                        }
                        blocks += Block(
                            type = "image", path = local,
                            alt = if (thumb) caption else TextClean.clean(el.attr("alt")),
                            url = if (abs.startsWith("data:")) "" else abs,
                            thumb = thumb,
                        )
                    }
                }
                name == "audio" || name == "video" -> {
                    val src = el.attr("src").ifEmpty { el.selectFirst("source[src]")?.attr("src").orEmpty() }
                    if (src.isEmpty()) continue
                    val abs = Urls.join(baseUrl, src) ?: continue
                    if (abs in seenMedia || cleaner.isAdUrl(abs)) continue
                    seenMedia += abs
                    blocks += Block(type = name, path = download(abs, name), url = abs)
                }
            }
        }

        for (m in sniffedMedia) {
            if (m in seenMedia || cleaner.isAdUrl(m)) continue
            seenMedia += m
            val type = if (VIDEO_HINTS.any { it in m.lowercase() }) "video" else "audio"
            blocks += Block(type = type, path = download(m, type), url = m)
        }

        return ExtractedPage(title = title, blocks = TextClean.tidy(blocks), links = rawLinks.toList())
    }
}
