package com.webbookarchiver.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrawlerTest {
    private val site = TestSite()
    private val tmp: File = Files.createTempDirectory("wba-out").toFile()

    @AfterTest
    fun cleanup() {
        site.close()
        tmp.deleteRecursively()
    }

    private fun make(
        url: String,
        out: File = tmp,
        log: (String) -> Unit = {},
        opts: (CrawlOptions) -> CrawlOptions = { it },
    ) = Crawler(opts(CrawlOptions(startUrl = url, delaySeconds = 0.0)), out, log)

    private fun crawl(url: String, out: File = tmp, log: (String) -> Unit = {}, timeoutMs: Int = 25000,
                      opts: (CrawlOptions) -> CrawlOptions = { it }): List<Page> {
        val c = make(url, out, log, opts)
        return StaticFetcher(timeoutMs).use { c.crawl(it) }
    }

    @Test
    fun staticCrawlBasic() {
        val c = make(site.url + "/")
        val pages = StaticFetcher().use { c.crawl(it) }
        val urls = pages.map { it.url }
        assertEquals(site.url + "/", urls[0])
        assertTrue(site.url + "/docs/intro.html" in urls)
        assertTrue(site.url + "/docs/avanzado.html" in urls)
        assertFalse(site.url + "/index.html" in urls)
        assertFalse(site.url + "/spa.html" in urls) // la SPA no tiene contenido sin JavaScript
        val home = pages[0]
        assertEquals("Portada del sitio", home.title)
        val texts = home.blocks.joinToString(" ") { it.text ?: "" }
        assertFalse("Compra ya" in texts || "Publicidad" in texts)
        assertTrue("\"comillas\" y 'apóstrofos' & ampersands" in texts)
        val images = home.blocks.filter { it.type == "image" }
        assertEquals(1, images.size) // el píxel 1x1 se descarta
        assertTrue(images[0].path!!.startsWith("media/"))
        assertTrue(File(tmp, images[0].path!!).exists())
        assertEquals("static", c.engineUsed)
    }

    @Test
    fun wholeDomainHasNoPageOrDepthLimitAndShowsPending() {
        val progress = mutableListOf<CrawlProgress>()
        val opts = CrawlOptions(startUrl = site.url + "/", delaySeconds = 0.0)
        val c1 = Crawler(opts.copy(maxPages = 1), File(tmp, "a"), onProgress = { progress += it })
        assertEquals(1, StaticFetcher().use { c1.crawl(it) }.size)
        assertTrue(progress.last().pending.isNotEmpty())
        assertEquals(c1.pendingUrls(), progress.last().pending)
        assertTrue(File(tmp, "a/pending_urls.txt").readText().startsWith("# "))
        val all = mutableListOf<CrawlProgress>()
        val c2 = Crawler(opts.copy(maxPages = 0, maxDepth = -1), File(tmp, "b"), onProgress = { all += it })
        val urls = StaticFetcher().use { c2.crawl(it) }.map { it.url }
        assertTrue(site.url + "/docs/intro.html" in urls && site.url + "/docs/avanzado.html" in urls)
        assertEquals(0, all.last().maxPages) // 0 = sin límite
        assertTrue(c2.pendingUrls().isEmpty())
    }

    @Test
    fun storageLimitStopsCrawlAndKeepsPages() {
        val logs = mutableListOf<String>()
        val c = make(site.url + "/", log = { logs += it }) { it.copy(maxPages = 10, maxStorageMb = 0.002) }
        val pages = StaticFetcher().use { c.crawl(it) }
        assertTrue(c.storageFull)
        assertFalse(c.interrupted)
        assertTrue(pages.size in 1..2)
        assertTrue(logs.any { "espacio de trabajo" in it })
        assertTrue(Storage.dirSize(tmp) > 0)
        // Archivado por partes: lo ya hecho deja de contar y el rastreo sigue donde iba.
        val before = pages.size
        c.finishedBytes = { Storage.dirSize(tmp) }
        c.continueAfterFreeing()
        val more = StaticFetcher().use { c.crawl(it) }
        assertTrue(more.size > before)
        assertEquals(more.map { it.url }.distinct().size, more.size)
    }

    @Test
    fun prefixAndDepth() {
        val pages = crawl(site.url + "/docs/intro.html") { it.copy(pathPrefix = "/docs/") }
        assertEquals(listOf(site.url + "/docs/intro.html", site.url + "/docs/avanzado.html"), pages.map { it.url })
        assertEquals(1, crawl(site.url + "/", File(tmp, "d0")) { it.copy(maxDepth = 0) }.size)
    }

    @Test
    fun resumeContinuesFromSavedQueue() {
        val first = crawl(site.url + "/") { it.copy(maxPages = 1) }
        assertEquals(1, first.size)
        val state = JSONObject(File(tmp, "crawl_state.json").readText())
        assertEquals(3, state.getInt("version"))
        assertTrue(File(tmp, "pages.jsonl").isFile)
        assertTrue(state.getJSONArray("queue").length() > 0)
        val second = crawl(site.url + "/") { it.copy(maxPages = 10) }
        assertEquals(3, second.size)
        assertEquals(first[0].url, second[0].url)
        val third = crawl(site.url + "/") { it.copy(maxPages = 1, resume = false) }
        assertEquals(1, third.size)
    }

    @Test
    fun cancelKeepsInProgressPageQueued() {
        lateinit var c: Crawler
        c = Crawler(CrawlOptions(site.url + "/", delaySeconds = 0.0), tmp, onProgress = { p ->
            if (p.currentUrl != null && p.pages == 1) c.cancel()
        })
        val pages = StaticFetcher().use { c.crawl(it) }
        assertTrue(c.interrupted)
        assertEquals(1, pages.size)
        val again = crawl(site.url + "/") { it.copy(maxPages = 10) }
        assertEquals(3, again.size)
    }

    @Test
    fun resumeFromV1State() {
        val legacy = JSONObject()
            .put("visited", JSONArray().put(site.url + "/"))
            .put("downloaded_media", JSONObject())
            .put("pages", JSONArray().put(JSONObject().put("url", site.url + "/").put("depth", 0)
                .put("title", "Portada del sitio")
                .put("blocks", JSONArray().put(JSONObject().put("type", "text").put("tag", "p").put("text", "x")))))
        File(tmp, "crawl_state.json").writeText(legacy.toString())
        assertTrue(crawl(site.url + "/") { it.copy(maxPages = 10) }.size >= 3)
    }

    @Test
    fun corruptStateStartsFresh() {
        File(tmp, "crawl_state.json").writeText("{no es json")
        val logs = mutableListOf<String>()
        val pages = crawl(site.url + "/", log = { logs += it })
        assertTrue(pages.isNotEmpty())
        assertTrue(logs.any { "No se pudo cargar" in it })
    }

    @Test
    fun robotsTxtIsRespected() {
        File(site.dir, "robots.txt").writeText("User-agent: *\nDisallow: /docs/avanzado.html\n")
        assertFalse(site.url + "/docs/avanzado.html" in crawl(site.url + "/").map { it.url })
        assertTrue(site.url + "/docs/avanzado.html" in crawl(site.url + "/", File(tmp, "b")) { it.copy(respectRobots = false) }.map { it.url })
    }

    @Test
    fun redirectIsFollowedAndDeduplicated() {
        val pages = crawl(site.url + "/redirige")
        assertEquals(site.url + "/docs/intro.html", pages[0].url)
        assertEquals(pages.size, pages.map { it.url }.toSet().size)
    }

    @Test
    fun htmlServedAsImageIsDiscarded() {
        File(site.dir, "falsa.png").writeText("<html>error 404</html>")
        File(site.dir, "img.html").writeText("<main><h1>Img</h1><p>Texto</p><img src=\"falsa.png\" alt=\"x\"></main>")
        val pages = crawl(site.url + "/img.html") { it.copy(maxDepth = 0) }
        assertTrue(pages[0].blocks.none { it.type == "image" })
    }

    @Test
    fun mediaSizeLimitAndNoAv() {
        File(site.dir, "grande.mp3").writeBytes(ByteArray(2 * 1024 * 1024))
        File(site.dir, "audio.html").writeText("<main><h1>Audio</h1><p>Texto</p><audio src=\"grande.mp3\"></audio></main>")
        var audio = crawl(site.url + "/audio.html") { it.copy(maxDepth = 0, maxMediaMb = 1.0) }[0].blocks.first { it.type == "audio" }
        assertNull(audio.path)
        assertTrue(audio.url!!.endsWith("grande.mp3"))
        audio = crawl(site.url + "/audio.html", File(tmp, "b")) { it.copy(maxDepth = 0, maxMediaMb = 5.0) }[0].blocks.first { it.type == "audio" }
        assertTrue(audio.path!!.endsWith(".mp3"))
        audio = crawl(site.url + "/audio.html", File(tmp, "c")) { it.copy(maxDepth = 0, downloadAudioVideo = false) }[0].blocks.first { it.type == "audio" }
        assertNull(audio.path)
    }

    @Test
    fun unreachableSiteReturnsNoPages() {
        assertEquals(emptyList(), crawl("http://127.0.0.1:9/", timeoutMs = 2000))
    }

    @Test
    fun invalidStartUrl() {
        assertFailsWith<IllegalArgumentException> { make("ftp://e.com/") }
    }

    @Test
    fun scopeRules() {
        val c = make("https://www.ejemplo.co.uk/docs") { it.copy(allowSubdomains = true) }
        assertTrue(c.isAllowedUrl("https://blog.ejemplo.co.uk/x"))
        assertFalse(c.isAllowedUrl("https://otro.co.uk/x"))
        assertFalse(c.isAllowedUrl("https://www.ejemplo.co.uk/foto.jpg"))
        val c2 = make("https://www.ejemplo.com/", File(tmp, "b"))
        assertFalse(c2.isAllowedUrl("https://blog.ejemplo.com/x"))
        assertFalse(c2.isAllowedUrl("mailto:a@b.com"))
    }

    @Test
    fun mediaHelpers() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        assertEquals(".png", Media.sniffImageExt(png + "xxxx".toByteArray()))
        assertEquals(".jpg", Media.sniffImageExt(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertEquals(".webp", Media.sniffImageExt("RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray()))
        assertNull(Media.sniffImageExt("<html>".toByteArray()))
        assertEquals(".png", Media.guessExt("https://e.com/x.php", "image/png", "image", png))
        assertNull(Media.guessExt("https://e.com/x.svg", "image/svg+xml", "image", "<svg".toByteArray()))
        assertEquals(".mp3", Media.guessExt("https://e.com/a", "audio/mpeg", "audio", "ID3".toByteArray()))
        assertEquals(".webm", Media.guessExt("https://e.com/v.webm", "", "video", ByteArray(0)))
        assertNull(Media.guessExt("https://e.com/v", "text/html", "video", "<html>".toByteArray()))
        assertEquals("image/png", Media.decodeDataUri("data:image/png;base64,iVBORw0KGgo=")!!.second)
        val txt = Media.decodeDataUri("data:text/plain,hola%20mundo")!!
        assertEquals("hola mundo", String(txt.first))
        assertEquals("text/plain", txt.second)
        assertNull(Media.decodeDataUri("data:sin-coma"))
    }

    @Test
    fun robotsParser() {
        val r = RobotsTxt("""
            User-agent: Googlebot
            Disallow: /

            User-agent: *
            Disallow: /privado/
            Allow: /privado/publico.html
            Disallow: /*.pdf$
        """.trimIndent())
        assertTrue(r.canFetch(USER_AGENT, "https://e.com/"))
        assertFalse(r.canFetch(USER_AGENT, "https://e.com/privado/x.html"))
        assertTrue(r.canFetch(USER_AGENT, "https://e.com/privado/publico.html"))
        assertFalse(r.canFetch(USER_AGENT, "https://e.com/docs/a.pdf"))
        assertTrue(r.canFetch(USER_AGENT, "https://e.com/docs/a.pdf?x=1"))
        assertFalse(r.canFetch("Googlebot/2.1", "https://e.com/"))
    }
}
