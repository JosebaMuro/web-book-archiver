package com.webbookarchiver.core

import org.jsoup.nodes.CDataNode
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode

/**
 * Limpieza del texto extraído: espacios, caracteres invisibles y bloques vacíos.
 * Traducción de src/text_clean.py. Se aplica al extraer cada página y otra vez al
 * encuadernar (así también se arreglan los archivos de versiones anteriores).
 * Todas las funciones son idempotentes.
 */
object TextClean {

    // Guion blando, espacio de ancho cero, marcas de dirección, unión de palabras y BOM.
    private val INVISIBLE_RE = Regex("[\\u00ad\\u200b\\u200e\\u200f\\u2060\\ufeff]")
    private val ODD_SPACE_RE = Regex("[\\u00a0\\u1680\\u2000-\\u200a\\u202f\\u205f\\u3000\\t\\r\\f\\u000b\\n\\u2028\\u2029]")
    private val MULTI_SPACE_RE = Regex(" {2,}")
    private val SPACE_BEFORE_PUNCT_RE = Regex(" +([,.;:!?)\\]}»”…]+)(?=$|[\\s,.;:!?)\\]}»”…\"'])")
    private val SPACE_AFTER_OPEN_RE = Regex("([(\\[{¿¡«“]) +")

    /** Marca interna de <br> mientras se recorre el DOM. */
    const val BR = ' '
    private val PARAGRAPH_SPLIT_RE = Regex("$BR[\\s$BR]*$BR")

    val BLOCK_LEVEL = setOf(
        "address", "article", "aside", "blockquote", "dd", "details", "dialog", "div", "dl", "dt",
        "fieldset", "figcaption", "figure", "footer", "form", "h1", "h2", "h3", "h4", "h5", "h6",
        "header", "hgroup", "hr", "li", "main", "nav", "ol", "p", "pre", "section", "summary",
        "table", "tbody", "thead", "tfoot", "tr", "td", "th", "caption", "ul", "center",
    )

    /** Una sola línea limpia: sin invisibles, sin espacios repetidos ni sobrantes. */
    fun clean(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        var s = INVISIBLE_RE.replace(text, "")
        s = ODD_SPACE_RE.replace(s, " ")
        s = MULTI_SPACE_RE.replace(s, " ").trim()
        s = SPACE_BEFORE_PUNCT_RE.replace(s, "$1")
        s = SPACE_AFTER_OPEN_RE.replace(s, "$1")
        return s
    }

    /** True si el texto tiene al menos una letra o cifra. */
    fun isMeaningful(text: String?): Boolean = !text.isNullOrEmpty() && text.any { it.isLetterOrDigit() }

    /** Código: conserva la indentación; quita espacios finales, invisibles y líneas en blanco repetidas. */
    fun cleanCode(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        val s = INVISIBLE_RE.replace(text, "").replace("\r\n", "\n").replace('\r', '\n').replace(' ', ' ')
        val out = mutableListOf<String>()
        for (raw in s.split('\n')) {
            val line = raw.trimEnd()
            if (line.isEmpty() && (out.isEmpty() || out.last().isEmpty())) continue
            out += line
        }
        while (out.isNotEmpty() && out.last().isEmpty()) out.removeAt(out.size - 1)
        return out.joinToString("\n")
    }

    private fun gather(node: Element, sb: StringBuilder, skip: ((Element) -> Boolean)?) {
        for (child in node.childNodes()) {
            when (child) {
                is CDataNode -> sb.append(child.wholeText.replace(BR, ' '))
                is TextNode -> sb.append(child.wholeText.replace(BR, ' '))
                is Element -> {
                    if (skip != null && skip(child)) continue
                    val name = child.normalName()
                    when {
                        name == "br" -> sb.append(BR)
                        name == "img" -> {}
                        else -> {
                            val block = name in BLOCK_LEVEL
                            if (block) sb.append(' ')
                            gather(child, sb, skip)
                            if (block) sb.append(' ')
                        }
                    }
                }
            }
        }
    }

    /**
     * Texto de un elemento dividido en párrafos. No mete espacios entre etiquetas
     * en línea y respeta los saltos: dos <br> seguidos separan párrafos; uno solo
     * se convierte en espacio.
     */
    fun paragraphs(el: Element, skip: ((Element) -> Boolean)? = null): List<String> {
        val sb = StringBuilder()
        gather(el, sb, skip)
        return PARAGRAPH_SPLIT_RE.split(sb).map { clean(it) }.filter { it.isNotEmpty() }
    }

    /** Texto de un elemento en una sola línea limpia. */
    fun text(el: Element, skip: ((Element) -> Boolean)? = null): String = paragraphs(el, skip).joinToString(" ")

    private fun cleanRows(rows: List<List<String>>): List<List<String>> {
        val cleaned = rows.map { r -> r.map { clean(it) } }.filter { r -> r.any { it.isNotEmpty() } }
        if (cleaned.isEmpty()) return emptyList()
        val width = cleaned.maxOf { it.size }
        val keep = (0 until width).filter { i -> cleaned.any { i < it.size && it[i].isNotEmpty() } }
        return cleaned.map { r -> keep.map { i -> r.getOrElse(i) { "" } } }
    }

    /**
     * Limpia los bloques de una página y quita los que solo dejarían hueco:
     * párrafos vacíos o de solo signos, párrafos repetidos seguidos, tablas y filas
     * vacías, títulos sin contenido al final, etc.
     */
    fun tidy(blocks: List<Block>): List<Block> {
        val out = mutableListOf<Block>()
        for (b in blocks) {
            when (b.type) {
                "heading", "text" -> {
                    val txt = clean(b.text)
                    if (!isMeaningful(txt)) continue
                    val prev = out.lastOrNull()
                    if (prev != null && prev.type == b.type && prev.text == txt && prev.tag == b.tag && prev.level == b.level) continue
                    out += b.copy(text = txt)
                }
                "code" -> {
                    val code = cleanCode(b.text)
                    if (code.isNotBlank()) out += b.copy(text = code)
                }
                "table" -> {
                    val rows = cleanRows(b.rows ?: emptyList())
                    if (rows.isNotEmpty()) out += b.copy(rows = rows)
                }
                "image" -> {
                    val alt = clean(b.alt)
                    out += b.copy(alt = if (isMeaningful(alt)) alt else "")
                }
                else -> out += b
            }
        }
        while (out.isNotEmpty() && out.last().type == "heading") out.removeAt(out.size - 1)
        return out
    }
}
