package com.webbookarchiver.core

import com.adobe.epubcheck.api.EpubCheck
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BooksTest {
    private val tmp: File = Files.createTempDirectory("wba-books").toFile()

    @AfterTest
    fun cleanup() { File(tmp, "libro.epub").takeIf { it.exists() }?.copyTo(File("build/sample.epub"), true); tmp.deleteRecursively() }

    private fun samplePages(): List<Page> {
        val media = File(tmp, "media").apply { mkdirs() }
        // PNG 1x1 válido
        val png = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==")
        File(media, "foto_abc.png").writeBytes(png)
        File(media, "raro_abc.avif").writeBytes(ByteArray(10))
        return listOf(
            Page("https://e.com/", 0, "Portada <con> \"comillas\" & 'apóstrofos'", listOf(
                Block("heading", text = "Sección", level = "h1"),
                Block("text", text = "Párrafo con & y <etiquetas> y \u0001 control", tag = "p"),
                Block("text", text = "Elemento", tag = "li", depth = 2),
                Block("text", text = "Cita", tag = "blockquote"),
                Block("text", text = "Término", tag = "dt"),
                Block("text", text = "Definición", tag = "dd"),
                Block("code", text = "if (a < b) {\n    return;\n}"),
                Block("table", rows = listOf(listOf("A", "B"), listOf("1", "2"))),
                Block("image", path = "media/foto_abc.png", alt = "Foto", url = "https://e.com/foto.png"),
                Block("image", path = "media/raro_abc.avif", alt = "", url = "https://e.com/raro.avif"),
                Block("image", path = "media/no_existe.png", alt = "", url = "https://e.com/no.png"),
                Block("audio", path = null, url = "https://e.com/a.mp3"),
                Block("video", path = "media/v_1.mp4", url = "https://e.com/v.mp4"),
            )),
            Page("https://e.com/dos?x=1&y=2", 1, "Segunda página", listOf(
                Block("text", text = "Otra vez la foto", tag = "p"),
                Block("image", path = "media/foto_abc.png", alt = "", url = "https://e.com/foto.png"),
            )),
        )
    }

    @Test
    fun epubPassesEpubcheck() {
        val epub = Books.buildEpub(samplePages(), "Libro de prueba & más", File(tmp, "libro.epub"))
        ZipFile(epub).use { zip ->
            val first = zip.entries().nextElement()
            assertEquals("mimetype", first.name)
            assertEquals(java.util.zip.ZipEntry.STORED, first.method)
            val names = zip.entries().toList().map { it.name }
            assertTrue("EPUB/images/foto_abc.png" in names)
            assertFalse(names.any { it.endsWith(".avif") })
            assertEquals(1, names.count { it.startsWith("EPUB/images/") })
            val chap = zip.getInputStream(zip.getEntry("EPUB/chap_001.xhtml")).readBytes().toString(Charsets.UTF_8)
            assertTrue("&lt;etiquetas&gt;" in chap)
            assertFalse("no_existe" in chap)
        }
        // Mismo resultado que la herramienta de línea de órdenes de EPUBCheck.
        val json = File(tmp, "epubcheck.json")
        val rc = com.adobe.epubcheck.tool.EpubChecker().run(arrayOf(epub.path, "-j", json.path, "-q"))
        val messages = org.json.JSONObject(json.readText()).getJSONArray("messages")
        assertEquals(0, messages.length(), "epubcheck: $messages")
        assertEquals(0, rc)
    }

    @Test
    fun pdfHtmlHasCoverTocAndSections() {
        val html = Books.buildPdfHtml(samplePages(), "Libro")
        assertTrue("<a href=\"#sec-1\">" in html && "<a href=\"#sec-2\">" in html)
        assertTrue("id=\"sec-2\"" in html)
        assertTrue("src=\"media/foto_abc.png\"" in html)
        assertTrue("2 páginas archivadas" in html)
        assertTrue("margin-left:2.4em" in html)
    }

    @Test
    fun escape() {
        assertEquals("&lt;a href=&quot;x&quot;&gt;&#x27;&amp;", Books.escape("<a href=\"x\">'&"))
        assertEquals("ab", Books.escape("a\u0000b"))
    }
}
