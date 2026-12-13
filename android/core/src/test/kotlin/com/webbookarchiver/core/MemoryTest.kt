package com.webbookarchiver.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Gestión de memoria: páginas en disco, lectura por partes y descargas a fichero. */
class MemoryTest {
    private val tmp: File = Files.createTempDirectory("wba-mem").toFile()

    @AfterTest
    fun cleanup() { tmp.deleteRecursively() }

    private fun page(i: Int, chars: Int = 50) = Page(
        "https://x.test/p$i", 1, "Página $i «ñ»\n",
        listOf(Block("text", text = "t".repeat(chars) + " \"comillas\" \\ $i", tag = "p")),
        links = listOf("https://x.test/p${i + 1}"),
    )

    @Test
    fun pageStoreKeepsPagesOnDiskAndReopens() {
        val f = File(tmp, PageStore.FILE)
        PageStore(f, budgetBytes = 10_000).use { s ->
            repeat(200) { s.append(page(it, 2_000)) }
            assertEquals(200, s.size)
            assertEquals(page(137, 2_000), s[137])
            assertEquals(page(0, 2_000), s.first())
            assertEquals((0 until 200).map { "https://x.test/p$it" }, s.map { it.url })
            assertEquals(listOf(page(5, 2_000), page(6, 2_000)), s.subList(5, 7).toList())
        }
        // Una línea cortada al final (corte de luz) se descarta al reabrir.
        f.appendText("{\"url\":\"https://x.test/cortada\"")
        PageStore(f).use { s ->
            assertEquals(200, s.size)
            s.truncate(10)
            assertEquals(10, s.size)
            s.append(page(99))
            assertEquals(page(99), s[10])
        }
        PageStore(f).use { assertEquals(11, it.size) }
    }

    @Test
    fun jsonStreamReadsNestedValues() {
        val o = JSONObject().put("a", JSONArray().put(1).put(2.5).put(true).put(JSONObject.NULL).put("x\nyé\"\\"))
            .put("b", JSONObject().put("c", 12345678901L)).put("vacío", JSONArray())
        JsonStream(o.toString(2).reader()).use { js ->
            val back = js.readValue() as JSONObject
            assertEquals(o.toString(), back.toString())
        }
    }

    @Test
    fun budgetIsBoundedAndUsesSystemRam() {
        val b = MemoryBudget.compute(8L shl 30, lowRam = false)
        assertTrue(b in (16L shl 20)..MemoryBudget.MAX_BYTES)
        assertTrue(MemoryBudget.compute(200L shl 20, lowRam = false) <= 100L shl 20)
        assertTrue(MemoryBudget.compute(200L shl 20, lowRam = true) <= 64L shl 20)
    }

    @Test
    fun workReserveIsAtMostThreeGbAndFollowsFreeRam() {
        assertEquals(3L shl 30, MemoryBudget.reserve(12L shl 30, lowRam = false))
        assertEquals(2L shl 30, MemoryBudget.reserve(4L shl 30, lowRam = false))
        assertEquals(1L shl 30, MemoryBudget.reserve(4L shl 30, lowRam = true))
        assertEquals(512L shl 20, MemoryBudget.reserve(4L shl 30, lowRam = false, lowMemory = true))
        assertEquals(64L shl 20, MemoryBudget.reserve(32L shl 20, lowRam = false))
        assertEquals(300.0 to 500, MemoryBudget.pdfVolume(3L shl 30))
        assertEquals(150.0 to 300, MemoryBudget.pdfVolume(1L shl 30))
        assertEquals(60.0 to 120, MemoryBudget.pdfVolume(100L shl 20))
    }

    @Test
    fun volumesAreViewsOfTheStore() {
        PageStore(File(tmp, "v.jsonl")).use { s ->
            repeat(10) { s.append(page(it)) }
            val vols = Volumes.split(s, tmp, maxMb = 0.0, maxChapters = 4)
            assertEquals(listOf(4, 4, 2), vols.map { it.size })
            assertEquals(page(4), vols[1][0])
            val epub = Books.buildEpub(vols[1], "Fascículo", File(tmp, "f.epub"))
            assertTrue(epub.length() > 0)
            val html = java.io.StringWriter().also { Books.writePdfHtml(vols[2], "T", it) { n -> "x/$n" } }.toString()
            assertTrue("sec-2" in html && "Página 9" in html)
        }
    }

    @Test
    fun legacyStateWithInlinePagesIsMigrated() {
        val legacy = JSONObject().put("version", 2).put("start_url", "https://x.test/")
            .put("visited", JSONArray().put("https://x.test/"))
            .put("queue", JSONArray().put(JSONArray().put("https://x.test/p1").put(1)))
            .put("downloaded_media", JSONObject().put("https://x.test/a.png", "media/a.png"))
            .put("content_hashes", JSONArray().put("abc"))
            .put("pages", JSONArray().put(page(0).toJson()).put(page(1).toJson()))
        File(tmp, Crawler.STATE_FILE).writeText(legacy.toString(1))
        val c = Crawler(CrawlOptions("https://x.test/"), tmp)
        assertEquals(listOf(page(0), page(1)), c.pages.toList())
        assertEquals(listOf("https://x.test/p1"), c.pendingUrls())
        assertEquals(2, com.webbookarchiver.core.llm.Reader.loadPages(tmp).size)
        c.pages.close()
    }

    @Test
    fun mediaIsStreamedToDisk() {
        val fetcher = object : Fetcher {
            override val name = "static"
            var streamed = false
            override fun render(url: String) = RenderResult(null, url)
            override fun fetchBytes(url: String, maxBytes: Long?): BytesResult = error("no debe cargarse en memoria")
            override fun fetchToFile(url: String, dest: File, maxBytes: Long?): String {
                streamed = true
                dest.outputStream().use { o ->
                    o.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
                    o.write(ByteArray(10_000))
                }
                return "image/png"
            }
        }
        val html = "<html><body><article><h1>T</h1><p>${"texto ".repeat(40)}</p><img src=\"/foto\" alt=\"f\"></article></body></html>"
        val c = Crawler(CrawlOptions("https://x.test/", maxPages = 1, delaySeconds = 0.0, respectRobots = false), tmp)
        val withHtml = object : Fetcher by fetcher {
            override fun render(url: String) = RenderResult(html, url, status = 200)
        }
        val pages = c.crawl(withHtml)
        assertTrue(fetcher.streamed)
        val img = pages.single().blocks.first { it.type == "image" }
        assertTrue(img.path!!.endsWith(".png"))
        assertEquals(10_008L, File(tmp, img.path!!).length())
        assertTrue(File(tmp, "media").listFiles()!!.none { it.name.endsWith(".tmp") })
        c.pages.close()
    }
}
