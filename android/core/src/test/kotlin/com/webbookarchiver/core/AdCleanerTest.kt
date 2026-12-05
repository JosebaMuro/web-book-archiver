package com.webbookarchiver.core

import org.jsoup.Jsoup
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdCleanerTest {
    @Test
    fun isAdUrlMatchesByHost() {
        val c = AdCleaner()
        assertTrue(c.isAdUrl("https://securepubads.g.doubleclick.net/tag/js/gpt.js"))
        assertTrue(c.isAdUrl("https://www.googletagmanager.com/gtm.js?id=1"))
        assertTrue(c.isAdUrl("https://adservice.google.es/ddm"))
        assertTrue(c.isAdUrl("https://www.facebook.com/tr?id=1"))
        assertFalse(c.isAdUrl("https://ejemplo.com/articulo-sobre-taboola.com"))
        assertFalse(c.isAdUrl("https://www.facebook.com/travel"))
        assertFalse(c.isAdUrl(""))
        assertFalse(c.isAdUrl("https://ejemplo.com/foto.png"))
    }

    @Test
    fun cleanRemovesAdsAndStructureButKeepsContent() {
        val html = """
        <html><body>
          <header>Cabecera</header><nav>Menú</nav>
          <main>
            <article><header><h1>Título del artículo</h1></header>
              <p>Contenido real.</p>
              <div class="ad-banner">Compra</div>
              <div id="taboola-feed">Recomendado</div>
              <div class="cookie-consent">Cookies</div>
              <span>Publicidad</span>
              <p style="display: none">oculto</p>
              <p hidden>oculto2</p>
              <img src="https://pagead2.googlesyndication.com/x.gif">
              <div class="header-image">No es publicidad</div>
              <div class="download">Tampoco</div>
            </article>
          </main>
          <aside>Lateral</aside><footer>Pie</footer>
          <script>alert(1)</script>
        </body></html>"""
        val doc = AdCleaner().clean(Jsoup.parse(html))
        val text = doc.text()
        assertTrue("Contenido real." in text)
        assertTrue("Título del artículo" in text)
        for (gone in listOf("Cabecera", "Menú", "Compra", "Recomendado", "Cookies", "Publicidad", "oculto", "Lateral", "Pie", "alert")) {
            assertFalse(gone in text, gone)
        }
        assertTrue("No es publicidad" in text)
        assertTrue("Tampoco" in text)
        assertNull(doc.selectFirst("img"))
    }

    @Test
    fun longArticleWithAdLikeClassIsKept() {
        val long = "Texto largo. ".repeat(60)
        val doc = AdCleaner().clean(Jsoup.parse("<main><article class=\"promo\">$long</article></main>"))
        assertTrue("Texto largo." in doc.text())
    }
}
