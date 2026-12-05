package com.webbookarchiver.core

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExtractorTest {
    private fun run(
        html: String,
        url: String = "https://e.com/p",
        sniffed: List<String> = emptyList(),
    ): Pair<ExtractedPage, List<Pair<String, String>>> {
        val calls = mutableListOf<Pair<String, String>>()
        val page = Extractor.extract(html, url, { u, k ->
            calls += u to k
            "media/${k}_${calls.size}.bin"
        }, { it.startsWith("https://e.com") }, sniffed)
        return page to calls
    }

    @Test
    fun blocksAndTitle() {
        val html = """<html><head><title>Título head</title></head><body><main>
          <h1>Título real</h1><h2>Sub</h2><h5>Menor</h5>
          <p>Párrafo uno.</p>
          <ul><li>Uno<ul><li>Uno.a</li></ul></li><li><p>Dos</p></li></ul>
          <blockquote><p>Cita</p></blockquote>
          <dl><dt>Término</dt><dd>Definición</dd></dl>
          <table><tr><th>A</th></tr><tr><td>1</td></tr></table>
        </main></body></html>"""
        val (page, _) = run(html)
        assertEquals("Título real", page.title)
        val kinds = page.blocks.map { Triple(it.type, it.tag ?: it.level, it.text) }
        assertFalse(Triple("heading", "h1", "Título real") in kinds)
        assertTrue(Triple("heading", "h2", "Sub") in kinds)
        assertTrue(Triple("heading", "h4", "Menor") in kinds)
        assertTrue(Triple("text", "li", "Uno") in kinds)
        assertTrue(Triple("text", "li", "Uno.a") in kinds)
        assertTrue(Triple("text", "li", "Dos") in kinds)
        assertTrue(Triple("text", "blockquote", "Cita") in kinds)
        assertTrue(Triple("text", "dt", "Término") in kinds)
        assertEquals(1, page.blocks.first { it.text == "Uno.a" }.depth)
        assertEquals(listOf(listOf("A"), listOf("1")), page.blocks.first { it.type == "table" }.rows)
    }

    @Test
    fun titleFallsBackToHeadTitleThenUrl() {
        assertEquals("Sólo head", run("<html><head><title>Sólo head</title></head><body><p>Hola mundo</p></body></html>").first.title)
        assertEquals("https://e.com/p", run("<html><body><p>Hola mundo</p></body></html>").first.title)
    }

    @Test
    fun codeKeepsIndentation() {
        val (page, _) = run("<main><pre>\ndef f():\n    if x:\n        return 1\n</pre></main>")
        assertEquals(Block(type = "code", text = "def f():\n    if x:\n        return 1"), page.blocks[0])
    }

    @Test
    fun linksCollectedBeforeCleaningAndFiltered() {
        val html = """<body><nav><a href="/menu">Menú</a></nav><main>
          <a href="/a?utm_source=x#f">A</a><a href="https://otro.com/">fuera</a>
          <a href="mailto:x@e.com">mail</a><a href="javascript:void(0)">js</a>
          <a class="ad-banner" href="/publi">publi</a><a href="/a">A otra vez</a>
          <p>Texto de la página</p></main></body>"""
        assertEquals(listOf("https://e.com/menu", "https://e.com/a"), run(html).first.links)
    }

    @Test
    fun baseHrefIsRespected() {
        val (page, calls) = run("<head><base href=\"https://e.com/sub/\"></head><body><main><a href=\"x\">x</a><img src=\"i.png\" alt=\"i\"></main></body>")
        assertEquals(listOf("https://e.com/sub/x"), page.links)
        assertEquals("https://e.com/sub/i.png" to "image", calls[0])
    }

    @Test
    fun imagesSrcsetPictureAndPixels() {
        val html = """<main>
          <img src="/a.png" alt="A">
          <img src="/a.png" alt="A repetida">
          <img src="/pixel.gif" width="1" height="1">
          <img srcset="/s-320.jpg 320w, /s-1024.jpg 1024w">
          <picture><source srcset="/p.webp 1x, /p2.webp 2x"><img alt="pic"></picture>
          <img src="https://securepubads.g.doubleclick.net/x.png">
        </main>"""
        val (page, calls) = run(html)
        assertEquals(listOf("https://e.com/a.png", "https://e.com/s-1024.jpg", "https://e.com/p2.webp"), calls.map { it.first })
        assertEquals(listOf("A", "", "pic"), page.blocks.filter { it.type == "image" }.map { it.alt })
    }

    @Test
    fun dataUriImageIsPassedToDownloader() {
        val payload = Base64.getEncoder().encodeToString(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47) + ByteArray(100))
        val (page, calls) = run("<main><img src=\"data:image/png;base64,$payload\" alt=\"inline\"></main>")
        assertTrue(calls[0].first.startsWith("data:image/png;base64,"))
        assertEquals("", page.blocks[0].url)
    }

    @Test
    fun audioVideoAndSniffedMedia() {
        val (page, _) = run(
            "<main><audio src=\"/a.mp3\"></audio><video><source src=\"/v.mp4\"></video></main>",
            sniffed = listOf("https://cdn.e.com/stream.webm", "https://e.com/a.mp3"),
        )
        assertEquals(
            listOf("audio" to "https://e.com/a.mp3", "video" to "https://e.com/v.mp4", "video" to "https://cdn.e.com/stream.webm"),
            page.blocks.map { it.type to it.url },
        )
    }

    @Test
    fun pickBestSrcset() {
        assertEquals("b.jpg", Extractor.pickBestSrcset("a.jpg 320w, b.jpg 1200w, c.jpg 800w"))
        assertEquals("b.jpg", Extractor.pickBestSrcset("a.jpg 1x, b.jpg 2x"))
        assertEquals("solo.jpg", Extractor.pickBestSrcset("solo.jpg"))
        assertNull(Extractor.pickBestSrcset(" , "))
    }
}
