package com.webbookarchiver.core

import com.webbookarchiver.core.llm.Summarizer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TextCleanTest {
    private fun extract(html: String) =
        Extractor.extract(html, "https://e.com/p", { _, _ -> null }, { true })

    private fun texts(p: ExtractedPage) = p.blocks.filter { it.type == "text" }.map { it.text }

    @Test
    fun cleanTextSpacesAndInvisibles() {
        assertEquals(
            "Hola mundo, ¿qué tal? bien.",
            TextClean.clean("  Hola\u00a0\u00a0 mundo\u200b ,  ¿ qué   tal ?\n\tbien .  "),
        )
        assertEquals("usa .NET y 1 .5", TextClean.clean("usa .NET y 1 .5"))
        assertEquals("(nota)", TextClean.clean("( nota )"))
        assertEquals("palabra", TextClean.clean("pala\u00adbra"))
        val once = TextClean.clean(" a , b ( c ) ¡ d ! ")
        assertEquals(once, TextClean.clean(once))
    }

    @Test
    fun inlineTagsDoNotAddSpaces() {
        val p = extract("<main><p>Hola <b>mundo</b>. Esto es <a href='/x'>un enlace</a>, <i>vale</i>?</p></main>")
        assertEquals(listOf("Hola mundo. Esto es un enlace, vale?"), texts(p))
    }

    @Test
    fun doubleBrSplitsParagraphs() {
        assertEquals(listOf("Uno sigue", "Dos"), texts(extract("<main><p>Uno<br>sigue<br><br>  <br>Dos</p></main>")))
    }

    @Test
    fun looseTextInDivsIsKeptInOrder() {
        val html = """<main>
          <div>Texto suelto sin párrafo que antes se perdía.<br><br>Segundo párrafo suelto, también largo.
            <p>Párrafo normal.</p>
            Texto final tras el párrafo normal.
          </div>
          <div><a href="/a">Inicio</a> | <a href="/b">Contacto</a></div>
        </main>"""
        assertEquals(
            listOf(
                "Texto suelto sin párrafo que antes se perdía.",
                "Segundo párrafo suelto, también largo.",
                "Párrafo normal.",
                "Texto final tras el párrafo normal.",
            ),
            texts(extract(html)),
        )
    }

    @Test
    fun emptyAndDuplicateBlocksAreRemoved() {
        val html = """<main><h2>Sección</h2><p>${"\u200b\u200b"}</p><p>&nbsp;&nbsp;</p><p>- -</p>
          <p>Repetido</p><p>Repetido</p>
          <table><tr><td> </td><td>A</td></tr><tr><td></td><td></td></tr><tr><td></td><td>B</td></tr></table>
          <h3>Colgado al final</h3></main>"""
        val p = extract(html)
        assertEquals(listOf("Repetido"), texts(p))
        assertEquals(listOf(listOf("A"), listOf("B")), p.blocks.first { it.type == "table" }.rows)
        assertEquals("table", p.blocks.last().type)
    }

    @Test
    fun codeKeepsIndentationButNotBlankRuns() {
        assertEquals("a:\n\n    b", TextClean.cleanCode("a:\n\n\n\n    b  \n\n"))
    }

    @Test
    fun renderCleansOldSavedPages() {
        val page = Page("https://e.com", 0, " Viejo  título ", listOf(
            Block("text", "Hola  mundo .", tag = "p"),
            Block("text", "\u00a0", tag = "p"),
        ))
        val html = Books.renderPageHtml(page)
        assertTrue("<h1>Viejo título</h1>" in html)
        assertTrue("<p>Hola mundo.</p>" in html)
        assertEquals(1, Regex("<p>").findAll(html).count())
    }

    @Test
    fun aiTextIsStructuredAndCutAtSentence() {
        val page = Page("https://e.com", 0, "T", listOf(
            Block("heading", Summarizer.SUMMARY_HEADING, level = "h4"),
            Block("text", "Resumen viejo", tag = "blockquote"),
            Block("heading", "Sección", level = "h3"),
            Block("text", "Uno  .", tag = "li"),
            Block("text", "Cita", tag = "blockquote"),
            Block("table", rows = listOf(listOf("A", "B"), listOf("1", "2"))),
            Block("image", path = "media/x.png", alt = "Diagrama del ciclo"),
        ))
        val s = com.webbookarchiver.core.llm.Summarizer(
            com.webbookarchiver.core.llm.Router(com.webbookarchiver.core.llm.TestConfig(emptyList()), com.webbookarchiver.core.llm.FakeLocal()),
        )
        assertEquals("### Sección\n- Uno.\n> Cita\nA | B\n1 | 2\n[Imagen: Diagrama del ciclo]", s.pageText(page))
        assertEquals("Primera frase. […]", Summarizer.cut("Primera frase. Segunda frase muy larga", 20))
        assertEquals(com.webbookarchiver.core.llm.Reader.stem("clases"), com.webbookarchiver.core.llm.Reader.stem("clase"))
        assertEquals(com.webbookarchiver.core.llm.Reader.stem("datos"), com.webbookarchiver.core.llm.Reader.stem("dato"))
    }

    @Test
    fun iconFontLigaturesAreRemoved() {
        val html = """<main><ul><li><a href="/b">Border <i class="material-icons">expand_more</i></a>
          Border stitches decorate.</li></ul><p>Ir <span class="fa fa-arrow">arrow_forward</span></p></main>"""
        assertEquals(listOf("Border Border stitches decorate.", "Ir"), texts(extract(html)))
    }

    @Test
    fun listIconsAreDroppedAndCardsBecomeThumbnails() {
        val html = """<main>
          <ul><li><a href="/s/1"><img src="/i/a_white.png" class="sideicon">Algerian eye</a></li>
              <li><a href="/s/2"><img src="/i/b.png">Back stitch</a></li></ul>
          <div class="wall">
            <a href="/s/1"><h3><span>A</span><span>l</span>gerian eye</h3><img src="/i/a.png" class="stitchicon_large"></a>
            <a href="/s/2"><h3>Back stitch</h3><img src="/i/b2.png"></a>
          </div>
          <p><img src="/foto.jpg" alt="Foto"></p></main>"""
        var n = 0
        val page = Extractor.extract(html, "https://e.com/p", { _, _ -> n++; "media/i$n.png" }, { true })
        val imgs = page.blocks.filter { it.type == "image" }
        assertEquals(listOf(true to "Algerian eye", true to "Back stitch", false to "Foto"), imgs.map { it.thumb to it.alt })
        assertTrue(page.blocks.none { it.type == "heading" })
        val out = Books.renderPageHtml(Page("u", 0, "T", page.blocks))
        assertEquals(1, Regex("class=\"gallery\"").findAll(out).count())
        assertEquals(2, Regex("class=\"thumb\"").findAll(out).count())
        // La marca de miniatura se conserva al guardar y leer el estado.
        assertTrue(Block.fromJson(imgs[0].toJson()).thumb)
    }
}
