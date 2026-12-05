package com.webbookarchiver.core

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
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
            val cells = tr.children().filter { it.normalName() == "th" || it.normalName() == "td" }.map { it.text() }
            if (cells.any { it.isNotEmpty() }) rows += cells
        }
        return rows
    }

    /** Texto de un <li> sin el de sus sublistas (que generan bloques propios). */
    private fun ownListItemText(li: Element): String {
        val pieces = mutableListOf<String>()
        fun walk(el: Element) {
            for (node in el.childNodes()) {
                when (node) {
                    is TextNode -> pieces += node.wholeText
                    is Element -> if (node.normalName() != "li") walk(node)
                }
            }
        }
        walk(li)
        return pieces.joinToString(" ").split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
    }

    /** Conserva la indentación del código; solo recorta líneas vacías extremas. */
    private fun codeText(pre: Element): String {
        val lines = pre.wholeText().replace("\r\n", "\n").split("\n").toMutableList()
        while (lines.isNotEmpty() && lines.first().isBlank()) lines.removeAt(0)
        while (lines.isNotEmpty() && lines.last().isBlank()) lines.removeAt(lines.size - 1)
        return lines.joinToString("\n") { it.trimEnd() }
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
        val headTitle = doc.selectFirst("title")?.text().orEmpty()

        cleaner.clean(doc)

        val h1Text = doc.selectFirst("h1")?.text().orEmpty()
        val title = h1Text.ifEmpty { headTitle.ifEmpty { pageUrl } }

        val container: Element = doc.selectFirst("main") ?: doc.selectFirst("article") ?: doc.body() ?: doc
        val blocks = mutableListOf<Block>()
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
                    val txt = el.text()
                    if (txt.isEmpty()) continue
                    // El título de la página ya se pinta como <h1>: no lo repetimos.
                    if (!titleHeadingSkipped && name == "h1" && txt == title) {
                        titleHeadingSkipped = true
                        continue
                    }
                    blocks += Block(type = "heading", level = HEADING_LEVEL.getValue(name), text = txt)
                }
                name == "li" -> {
                    val txt = ownListItemText(el)
                    if (txt.length > 1) {
                        val depth = el.parents().count { it.normalName() == "ul" || it.normalName() == "ol" } - 1
                        blocks += Block(type = "text", tag = "li", text = txt, depth = maxOf(depth, 0))
                    }
                }
                name == "p" || name == "blockquote" || name == "dt" || name == "dd" -> {
                    val txt = el.text()
                    if (txt.length > 1) blocks += Block(type = "text", tag = name, text = txt)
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
                    val src = imgSrc(el) ?: continue
                    val abs = if (src.startsWith("data:")) src else (Urls.join(baseUrl, src) ?: continue)
                    if (abs in seenMedia || cleaner.isAdUrl(abs)) continue
                    seenMedia += abs
                    val local = download(abs, "image")
                    if (local != null) {
                        blocks += Block(
                            type = "image", path = local, alt = el.attr("alt").trim(),
                            url = if (abs.startsWith("data:")) "" else abs,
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

        return ExtractedPage(title = title, blocks = blocks, links = rawLinks.toList())
    }
}
