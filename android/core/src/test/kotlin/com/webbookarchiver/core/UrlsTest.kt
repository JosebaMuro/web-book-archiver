package com.webbookarchiver.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UrlsTest {
    @Test
    fun normalizeUrl() {
        val cases = mapOf(
            "https://Ejemplo.COM/Docs/" to "https://ejemplo.com/Docs",
            "https://ejemplo.com/a?utm_source=x&id=3#frag" to "https://ejemplo.com/a?id=3",
            "https://ejemplo.com" to "https://ejemplo.com/",
            "https://ejemplo.com/docs/index.html" to "https://ejemplo.com/docs",
            "https://ejemplo.com/index.php?p=2" to "https://ejemplo.com/index.php?p=2",
            "http://ejemplo.com:80/x" to "http://ejemplo.com/x",
            "https://ejemplo.com:8443/x" to "https://ejemplo.com:8443/x",
            "https://ejemplo.com/a?fbclid=1&gclid=2" to "https://ejemplo.com/a",
            "https://ejemplo.com/b?q=hola mundo&x=a%2Fb" to "https://ejemplo.com/b?q=hola+mundo&x=a%2Fb",
        )
        cases.forEach { (raw, expected) -> assertEquals(expected, Urls.normalize(raw), raw) }
    }

    @Test
    fun normalizeIsIdempotent() {
        val u = "https://ejemplo.com/a/b/?x=1&utm_medium=y#z"
        assertEquals(Urls.normalize(u), Urls.normalize(Urls.normalize(u)))
    }

    @Test
    fun rootDomain() {
        mapOf(
            "ejemplo.com" to "ejemplo.com", "blog.ejemplo.com" to "ejemplo.com",
            "a.b.ejemplo.co.uk" to "ejemplo.co.uk", "www.bbc.co.uk" to "bbc.co.uk",
            "127.0.0.1" to "127.0.0.1", "localhost" to "localhost",
            "usuario.github.io" to "usuario.github.io",
        ).forEach { (h, e) -> assertEquals(e, Urls.rootDomain(h), h) }
    }

    @Test
    fun prefixMatching() {
        val p = Urls.normalizePrefix("/docs/")
        assertEquals("/docs", p)
        assertTrue(Urls.pathInPrefix("/docs", p))
        assertTrue(Urls.pathInPrefix("/docs/intro", p))
        assertFalse(Urls.pathInPrefix("/docsxyz", p))
        assertFalse(Urls.pathInPrefix("/blog", p))
        assertTrue(Urls.pathInPrefix("/lo-que-sea", Urls.normalizePrefix(null)))
        assertEquals("/guia", Urls.normalizePrefix("guia"))
    }

    @Test
    fun ensureScheme() {
        assertEquals("https://ejemplo.com/x", Urls.ensureScheme("ejemplo.com/x"))
        assertEquals("http://ejemplo.com", Urls.ensureScheme("http://ejemplo.com"))
    }

    @Test
    fun safeFilenameIsStableAndSafe() {
        val a = Urls.safeFilename("https://e.com/img/foto de prueba!.PNG?x=1", ".png")
        assertEquals(a, Urls.safeFilename("https://e.com/img/foto de prueba!.PNG?x=1", ".png"))
        assertTrue(a.endsWith(".png"))
        assertFalse('/' in a || ' ' in a || '!' in a)
        assertTrue(Urls.safeFilename("https://e.com/", "jpg").startsWith("asset_"))
        // Mismo resultado que la versión de escritorio (Python).
        assertEquals("foto_de_prueba_de89f45fe309.png", a)
    }

    @Test
    fun slugify() {
        assertEquals("ejemplo_com_8080", Urls.slugify("ejemplo.com:8080"))
        assertEquals("archivo_web", Urls.slugify("???"))
    }

    @Test
    fun join() {
        assertEquals("https://e.com/sub/x", Urls.join("https://e.com/sub/", "x"))
        assertEquals("https://e.com/a", Urls.join("https://e.com/sub/p", "/a"))
        assertEquals("https://cdn.e.com/i.png", Urls.join("https://e.com/p", "//cdn.e.com/i.png"))
        assertEquals("https://e.com/p?q=1", Urls.join("https://e.com/p", "?q=1"))
        assertEquals("https://e.com/a/c", Urls.join("https://e.com/a/b/d", "../c"))
        assertEquals("https://e.com/c", Urls.join("https://e.com/a/b", "../../../c"))
        assertEquals("https://e.com/a/", Urls.join("https://e.com/a/b", "."))
        assertEquals("https://e.com/p?x=1#s", Urls.join("https://e.com/p?x=1", "#s"))
        assertEquals("http://otro.org/z", Urls.join("https://e.com/p", "http://otro.org/z"))
        assertEquals("mailto:a@b.c", Urls.join("https://e.com/p", "mailto:a@b.c"))
        assertEquals("https://e.com/x", Urls.join("https://e.com", "x"))
    }

    @Test
    fun versionedDocsPrefix() {
        val cases = mapOf(
            "https://docs.python.org/es/3.14/" to "/es/3.14",
            "https://docs.python.org/pt-br/3.13/tutorial/index.html" to "/pt-br/3.13",
            "https://docs.python.org/3/library/os.html" to "/3",
            "https://x.readthedocs.io/en/latest/intro.html" to "/en/latest",
            "https://ejemplo.com/v2/api" to "/v2",
            "https://ejemplo.com/" to null,
            "https://ejemplo.com/es/blog/" to null,
            "https://ejemplo.com/2024/05/entrada" to null,
            "https://ejemplo.com/docs/v2/api" to null,
            "https://rsnstitchbank.org/stitch/couching-stitch" to null,
        )
        cases.forEach { (url, expected) -> assertEquals(expected, Urls.versionedDocsPrefix(url), url) }
    }
}
