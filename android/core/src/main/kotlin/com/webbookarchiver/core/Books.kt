package com.webbookarchiver.core

import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Encuadernación del contenido extraído: EPUB 3 (escrito a mano, sin librerías)
 * y el HTML que Android imprime a PDF. Traducción de src/builders.py.
 */
object Books {

    private val XML_INVALID_RE = Regex("[\\x00-\\x08\\x0b\\x0c\\x0e-\\x1f\\ufffe\\uffff]")

    val EPUB_IMAGE_TYPES = mapOf(
        ".png" to "image/png", ".jpg" to "image/jpeg", ".jpeg" to "image/jpeg",
        ".gif" to "image/gif", ".webp" to "image/webp",
    )

    /** Escapa texto para HTML/XHTML, incluidas comillas simples y dobles. */
    fun escape(text: String?): String {
        val s = XML_INVALID_RE.replace(text ?: "", "")
        val sb = StringBuilder(s.length + 16)
        for (c in s) {
            when (c) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&#x27;")
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    /** Localiza un fichero de media/ a partir de la ruta guardada en el estado. */
    fun resolveMedia(path: String?, mediaDir: File): File? {
        if (path.isNullOrEmpty()) return null
        val candidate = File(mediaDir, path.substringAfterLast('/'))
        return candidate.takeIf { it.exists() }
    }

    fun renderTableHtml(rows: List<List<String>>): String {
        if (rows.isEmpty()) return ""
        val sb = StringBuilder("<table>")
        rows.forEachIndexed { r, row ->
            val tag = if (r == 0) "th" else "td"
            sb.append("<tr>")
            row.forEach { sb.append("<$tag>").append(escape(it)).append("</$tag>") }
            sb.append("</tr>")
        }
        return sb.append("</table>").toString()
    }

    /**
     * HTML (compatible con XHTML) de una página archivada. Si se indica
     * [availableImages], solo se pintan las imágenes cuyo nombre esté en el conjunto.
     */
    fun renderPageHtml(
        page: Page,
        mediaPrefix: String = "media/",
        availableImages: Set<String>? = null,
        /** Ruta que se pone en src= para cada imagen (p. ej. una copia reducida para el PDF). */
        imageSrc: ((String) -> String)? = null,
    ): String {
        fun src(name: String) = imageSrc?.invoke(name) ?: (mediaPrefix + name)
        val parts = mutableListOf(
            "<h1>${escape(TextClean.clean(page.title).ifEmpty { page.url })}</h1>",
            "<p class=\"source-url\">Fuente: <a href=\"${escape(page.url)}\">${escape(page.url)}</a></p>",
        )
        // Se vuelve a limpiar al encuadernar: así los archivos guardados con versiones
        // anteriores tampoco dejan párrafos vacíos ni espacios sobrantes.
        val gallery = StringBuilder()
        fun flushGallery() {
            if (gallery.isNotEmpty()) {
                parts += "<div class=\"gallery\">$gallery</div>"
                gallery.setLength(0)
            }
        }
        for (b in TextClean.tidy(page.blocks)) {
            if (b.type == "image" && b.thumb) {
                // Miniaturas de tarjetas/galerías: en rejilla, pequeñas y con pie.
                val path = b.path ?: continue
                val name = path.substringAfterLast('/')
                if (availableImages != null && name !in availableImages) continue
                val alt = b.alt ?: ""
                val caption = if (alt.isNotEmpty()) "<figcaption>${escape(alt)}</figcaption>" else ""
                gallery.append("<figure class=\"thumb\"><img src=\"${escape(src(name))}\" alt=\"${escape(alt)}\"/>$caption</figure>")
                continue
            }
            flushGallery()
            when (b.type) {
                "heading" -> {
                    var lvl = b.level ?: "h2"
                    if (lvl !in setOf("h1", "h2", "h3", "h4", "h5", "h6")) lvl = "h2"
                    if (lvl == "h1") lvl = "h2" // h1 queda reservado para el título del capítulo
                    parts += "<$lvl>${escape(b.text)}</$lvl>"
                }
                "text" -> parts += when (b.tag ?: "p") {
                    "li" -> {
                        val style = if (b.depth > 0) " style=\"margin-left:${String.format(Locale.ROOT, "%.1f", 1.2 * b.depth)}em\"" else ""
                        "<p class=\"li\"$style>• ${escape(b.text)}</p>"
                    }
                    "blockquote" -> "<blockquote><p>${escape(b.text)}</p></blockquote>"
                    "dt" -> "<p class=\"dt\"><strong>${escape(b.text)}</strong></p>"
                    "dd" -> "<p class=\"dd\">${escape(b.text)}</p>"
                    else -> "<p>${escape(b.text)}</p>"
                }
                "code" -> parts += "<pre><code>${escape(b.text)}</code></pre>"
                "table" -> parts += renderTableHtml(b.rows ?: emptyList())
                "image" -> {
                    val path = b.path ?: continue
                    val name = path.substringAfterLast('/')
                    if (availableImages != null && name !in availableImages) continue
                    val alt = b.alt ?: ""
                    val caption = if (alt.isNotEmpty()) "<figcaption>${escape(alt)}</figcaption>" else ""
                    parts += "<figure><img src=\"${escape(src(name))}\" alt=\"${escape(alt)}\"/>$caption</figure>"
                }
                "audio", "video" -> {
                    val label = if (b.type == "audio") "Audio" else "Vídeo"
                    val local = b.path?.let { " — Archivo local: media/${it.substringAfterLast('/')}" } ?: ""
                    val url = b.url ?: ""
                    val link = if (url.isNotEmpty()) "<a href=\"${escape(url)}\">${escape(url)}</a>" else ""
                    parts += "<p class=\"media-ref\"><strong>[$label]</strong> $link${escape(local)}</p>"
                }
            }
        }
        flushGallery()
        return parts.joinToString("\n")
    }

    const val EPUB_CSS =
        "body { font-family: serif; line-height: 1.55; margin: 5%; color: #1f2328; }\n" +
            "h1 { font-size: 1.45em; border-bottom: 1px solid #d0d7de; padding-bottom: 0.2em; }\n" +
            "h2 { font-size: 1.2em; margin: 1.1em 0 0.4em; }\n" +
            "h3, h4 { margin: 0.9em 0 0.3em; }\n" +
            "p { margin: 0 0 0.6em; }\n" +
            ".source-url { font-size: 0.8em; color: #57606a; word-break: break-all; }\n" +
            "pre { background: #f6f8fa; padding: 0.6em; font-size: 0.85em; white-space: pre-wrap; }\n" +
            "table { border-collapse: collapse; width: 100%; margin: 1em 0; font-size: 0.9em; }\n" +
            "th, td { border: 1px solid #d0d7de; padding: 0.4em; text-align: left; }\n" +
            "figure { margin: 1em 0; text-align: center; }\n" +
            "img { max-width: 100%; height: auto; }\n" +
            "figcaption { font-size: 0.8em; color: #57606a; }\n" +
            ".gallery { margin: 0.6em 0; }\n" +
            ".thumb { display: inline-block; width: 30%; margin: 0 1.5% 0.6em; vertical-align: top; text-align: center; }\n" +
            ".thumb img { max-height: 7em; max-width: 100%; background: #c8d0da; border-radius: 4px; }\n" +
            ".thumb figcaption { font-size: 0.75em; margin-top: 0.2em; }\n" +
            "blockquote { margin: 0.6em 0 0.6em 1em; padding-left: 0.8em; border-left: 3px solid #d0d7de; }\n" +
            "blockquote p { margin: 0; }\n" +
            ".li { margin: 0.15em 0; } .dd { margin: 0 0 0.4em 1.5em; } .dt { margin: 0.5em 0 0.1em; }\n" +
            ".media-ref { background: #f6f8fa; padding: 0.5em; border-left: 3px solid #2b6cb0; word-break: break-all; }\n"

    fun bookIdentifier(title: String, pages: List<Page>): String {
        val seed = title + "|" + (pages.firstOrNull()?.url ?: "")
        val hex = Urls.sha256Hex(seed).take(32)
        val uuid = UUID(java.lang.Long.parseUnsignedLong(hex.take(16), 16), java.lang.Long.parseUnsignedLong(hex.drop(16), 16))
        return "urn:uuid:$uuid"
    }

    private fun xhtmlDoc(title: String, body: String, extraNs: String = "", head: String = "") =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<!DOCTYPE html>\n" +
            "<html xmlns=\"http://www.w3.org/1999/xhtml\"$extraNs xml:lang=\"es\" lang=\"es\">\n<head>\n" +
            "<meta charset=\"utf-8\"/>\n<title>${escape(title)}</title>\n" +
            "<link rel=\"stylesheet\" type=\"text/css\" href=\"style/main.css\"/>\n$head</head>\n" +
            "<body>\n$body\n</body>\n</html>\n"

    /** Genera un EPUB 3 (con NCX para lectores antiguos) en [epubFile]. */
    fun buildEpub(
        pages: List<Page>,
        title: String,
        epubFile: File,
        author: String = "Web Book Archiver",
        mediaDir: File = File(epubFile.parentFile, "media"),
    ): File {
        require(pages.isNotEmpty()) { "No hay páginas que encuadernar." }
        val bookId = bookIdentifier(title, pages)
        val now = Date()
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(now)
        val modified = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(now)

        val addedImages = linkedMapOf<String, File>() // nombre -> fichero
        val chapters = mutableListOf<Pair<String, String>>() // (fichero, título)
        val firstUrl = pages[0].url

        epubFile.parentFile?.mkdirs()
        val tmp = File(epubFile.path + ".tmp")
        // Se escribe por partes: cada capítulo va al .zip en cuanto se genera y las
        // imágenes se copian del disco a trozos. En memoria solo queda el índice.
        ZipOutputStream(FileOutputStream(tmp).buffered(256 * 1024)).use { zip ->
            // "mimetype" debe ir el primero y sin comprimir.
            val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            val mimeEntry = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mimeBytes.size.toLong()
                compressedSize = mimeBytes.size.toLong()
                crc = CRC32().apply { update(mimeBytes) }.value
            }
            zip.putNextEntry(mimeEntry); zip.write(mimeBytes); zip.closeEntry()

            fun addText(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray(Charsets.UTF_8)); zip.closeEntry()
            }

            pages.forEachIndexed { i, page ->
                val idx = i + 1
                val chapTitle = TextClean.clean(page.title).ifEmpty { page.url }.ifEmpty { "Capítulo $idx" }.take(90)
                for (b in page.blocks) {
                    if (b.type != "image" || b.path == null) continue
                    val img = resolveMedia(b.path, mediaDir) ?: continue
                    if (img.name in addedImages) continue
                    if (EPUB_IMAGE_TYPES[Urls.extension(img.name.lowercase())] == null) continue // p. ej. AVIF
                    addedImages[img.name] = img
                }
                val body = renderPageHtml(page, mediaPrefix = "images/", availableImages = addedImages.keys)
                val file = String.format(Locale.ROOT, "chap_%03d.xhtml", idx)
                chapters += file to chapTitle
                addText("EPUB/$file", xhtmlDoc(chapTitle, body))
            }
            addedImages.forEach { (name, f) ->
                zip.putNextEntry(ZipEntry("EPUB/images/$name"))
                f.inputStream().use { it.copyTo(zip, 256 * 1024) }
                zip.closeEntry()
            }

        val manifest = StringBuilder()
        manifest.append("<item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>\n")
        manifest.append("<item id=\"ncx\" href=\"toc.ncx\" media-type=\"application/x-dtbncx+xml\"/>\n")
        manifest.append("<item id=\"style_main\" href=\"style/main.css\" media-type=\"text/css\"/>\n")
        chapters.forEachIndexed { i, (file, _) ->
            manifest.append("<item id=\"chap_${i + 1}\" href=\"$file\" media-type=\"application/xhtml+xml\"/>\n")
        }
        addedImages.keys.forEachIndexed { i, name ->
            val mt = EPUB_IMAGE_TYPES.getValue(Urls.extension(name.lowercase()))
            manifest.append("<item id=\"img_${i + 1}\" href=\"images/${escape(name)}\" media-type=\"$mt\"/>\n")
        }
        val spine = StringBuilder("<itemref idref=\"nav\"/>\n")
        chapters.indices.forEach { spine.append("<itemref idref=\"chap_${it + 1}\"/>\n") }

        val opf = """<?xml version="1.0" encoding="utf-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id" xml:lang="es">
<metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
<dc:identifier id="id">${escape(bookId)}</dc:identifier>
<dc:title>${escape(title)}</dc:title>
<dc:language>es</dc:language>
<dc:creator id="creator">${escape(author)}</dc:creator>
<dc:date>$date</dc:date>
<dc:source>${escape(firstUrl)}</dc:source>
<meta property="dcterms:modified">$modified</meta>
</metadata>
<manifest>
$manifest</manifest>
<spine toc="ncx">
$spine</spine>
</package>
"""
        val navItems = chapters.joinToString("\n") { (file, t) -> "<li><a href=\"$file\">${escape(t)}</a></li>" }
        val nav = xhtmlDoc(
            title,
            "<nav epub:type=\"toc\" id=\"toc\">\n<h1>${escape(title)}</h1>\n<ol>\n$navItems\n</ol>\n</nav>",
            extraNs = " xmlns:epub=\"http://www.idpf.org/2007/ops\"",
        )
        val navPoints = chapters.mapIndexed { i, (file, t) ->
            "<navPoint id=\"np_${i + 1}\" playOrder=\"${i + 1}\"><navLabel><text>${escape(t)}</text></navLabel>" +
                "<content src=\"$file\"/></navPoint>"
        }.joinToString("\n")
        val ncx = """<?xml version="1.0" encoding="utf-8"?>
<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
<head><meta name="dtb:uid" content="${escape(bookId)}"/><meta name="dtb:depth" content="1"/>
<meta name="dtb:totalPageCount" content="0"/><meta name="dtb:maxPageNumber" content="0"/></head>
<docTitle><text>${escape(title)}</text></docTitle>
<navMap>
$navPoints
</navMap>
</ncx>
"""
        val container = """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
<rootfiles><rootfile full-path="EPUB/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>
"""
            addText("META-INF/container.xml", container)
            addText("EPUB/content.opf", opf)
            addText("EPUB/nav.xhtml", nav)
            addText("EPUB/toc.ncx", ncx)
            addText("EPUB/style/main.css", EPUB_CSS)
        }
        if (epubFile.exists()) epubFile.delete()
        if (!tmp.renameTo(epubFile)) throw java.io.IOException("No se pudo escribir ${epubFile.path}")
        return epubFile
    }

    /** CSS del PDF. Android imprime con el motor de Chromium del WebView. */
    const val PDF_CSS = """
  *, *::before, *::after { box-sizing: border-box; }
  @page { size: A4; margin: 16mm 14mm; }
  body { font-family: 'Noto Sans', 'Roboto', sans-serif; font-size: 10pt; line-height: 1.5; color: #1e293b; margin: 0; padding: 0; }
  .cover { background-color: #1e3a5f; color: #ffffff; padding: 24px 20px; margin-bottom: 18px; border-radius: 4px;
           -webkit-print-color-adjust: exact; print-color-adjust: exact; }
  .cover h1 { margin: 0 0 6px 0; font-size: 18pt; color: #ffffff; border: none; }
  .cover p { margin: 0; font-size: 9.5pt; color: #cbd5e1; }
  .toc-box { background: #f8fafc; border: 1px solid #cbd5e1; padding: 12px 16px; margin-bottom: 20px; }
  .toc-box h2 { margin-top: 0; font-size: 12pt; color: #1e3a5f; }
  .toc-box ol { margin: 0; padding-left: 18px; font-size: 9pt; }
  .chapter { break-before: page; }
  h1 { font-size: 14pt; color: #0f172a; margin: 0 0 4px 0; break-after: avoid; }
  h2 { font-size: 12pt; color: #1e3a5f; margin: 12px 0 4px; break-after: avoid; }
  h3, h4, h5, h6 { font-size: 10.5pt; color: #334155; margin: 10px 0 3px; break-after: avoid; }
  p { margin: 0 0 6px; orphans: 2; widows: 2; }
  .source-url { font-size: 8pt; color: #64748b; word-break: break-all; margin-top: 0; }
  pre { background: #f1f5f9; border: 1px solid #e2e8f0; padding: 8px; font-size: 8.5pt; white-space: pre-wrap; word-wrap: break-word;
        -webkit-print-color-adjust: exact; print-color-adjust: exact; }
  table { border-collapse: collapse; width: 100%; margin: 10px 0; font-size: 8.5pt; }
  th, td { border: 1px solid #cbd5e1; padding: 5px 7px; text-align: left; }
  th { background: #e2e8f0; }
  figure { margin: 10px 0; text-align: center; break-inside: avoid; }
  figure img { max-width: 100%; max-height: 120mm; height: auto; }
  figcaption { font-size: 8pt; color: #475569; margin-top: 4px; }
  .gallery { margin: 6px 0; }
  .thumb { display: inline-block; width: 18.5%; margin: 0 0.6% 6px; vertical-align: top; text-align: center; break-inside: avoid; }
  .thumb img { max-width: 100%; max-height: 26mm; background: #c8d0da; border-radius: 3px;
               -webkit-print-color-adjust: exact; print-color-adjust: exact; }
  .thumb figcaption { font-size: 7pt; margin-top: 2px; }
  blockquote { margin: 6px 0 6px 12px; padding-left: 10px; border-left: 3px solid #cbd5e1; color: #475569; }
  blockquote p { margin: 0; }
  .li { margin: 1px 0; }
  .dt { margin: 6px 0 1px; }
  .dd { margin: 0 0 4px 1.5em; }
  a { color: #1d4ed8; text-decoration: none; }
  .media-ref { background: #f1f5f9; border-left: 3px solid #1e3a5f; padding: 6px 10px; font-size: 9pt; word-break: break-all; }
"""

    /** HTML completo del PDF (portada, índice con enlaces y capítulos). */
    fun buildPdfHtml(pages: List<Page>, title: String): String =
        java.io.StringWriter().also { writePdfHtml(pages, title, it) }.toString()

    /**
     * Escribe el HTML del PDF por partes en [out] (capítulo a capítulo, sin montar
     * el libro entero en memoria). [imageSrc] permite apuntar a copias reducidas.
     */
    fun writePdfHtml(pages: List<Page>, title: String, out: java.io.Writer, imageSrc: ((String) -> String)? = null) {
        out.write("""<!DOCTYPE html>
<html lang="es">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>${escape(title)}</title>
<style>$PDF_CSS</style>
</head>
<body>
  <div class="cover">
    <h1>${escape(title)}</h1>
    <p>Compilación documental offline · ${pages.size} páginas archivadas</p>
  </div>
  <div class="toc-box">
    <h2>Índice de contenidos</h2>
    <ol>""")
        pages.forEachIndexed { i, p -> out.write("<li><a href=\"#sec-${i + 1}\">${escape(TextClean.clean(p.title).ifEmpty { p.url })}</a></li>") }
        out.write("</ol>\n  </div>\n  ")
        pages.forEachIndexed { i, p ->
            out.write("<section id=\"sec-${i + 1}\" class=\"chapter\">")
            out.write(renderPageHtml(p, mediaPrefix = "media/", imageSrc = imageSrc))
            out.write("</section>")
        }
        out.write("\n</body>\n</html>")
    }
}
