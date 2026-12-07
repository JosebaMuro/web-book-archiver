package com.webbookarchiver.core

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RetryTest {
    private val tmp: File = Files.createTempDirectory("wba-retry").toFile()

    @AfterTest
    fun cleanup() { tmp.deleteRecursively() }

    private val html = "<html><head><title>Hola</title></head><body><main><h1>Capítulo</h1>" +
        "<p>" + "Texto editorial suficientemente largo para que cuente como contenido. ".repeat(6) + "</p></main></body></html>"

    /** Motor falso: devuelve los resultados de [script] en orden. */
    private class Scripted(val script: List<(String) -> RenderResult>) : Fetcher {
        override val name = "static"
        var calls = 0
        override fun render(url: String): RenderResult = script[minOf(calls++, script.size - 1)](url)
        override fun fetchBytes(url: String, maxBytes: Long?): BytesResult = throw FetchException("no")
    }

    private fun crawler(retries: Int, log: MutableList<String>) = Crawler(
        CrawlOptions(startUrl = "https://ejemplo.test/", maxPages = 1, delaySeconds = 0.0,
            respectRobots = false, resume = false, retries = retries, retryBaseSeconds = 0.0),
        tmp, log = { log += it },
    )

    @Test
    fun retriesTransientErrors() {
        val log = mutableListOf<String>()
        val f = Scripted(listOf(
            { u -> RenderResult(null, u, status = 503, error = "HTTP 503") },
            { u -> RenderResult(null, u, error = "tiempo de espera agotado (25 s)") },
            { u -> RenderResult(html, u, status = 200) },
        ))
        val pages = crawler(2, log).crawl(f)
        assertEquals(3, f.calls)
        assertEquals(1, pages.size)
        assertTrue(log.any { it.startsWith("[~]") })
    }

    @Test
    fun doesNotRetryPermanentErrors() {
        val f = Scripted(listOf({ u -> RenderResult(null, u, status = 404, error = "HTTP 404") }))
        val pages = crawler(3, mutableListOf()).crawl(f)
        assertEquals(1, f.calls)
        assertTrue(pages.isEmpty())
    }

    @Test
    fun retryAfterParsing() {
        assertEquals(30, RenderResult.parseRetryAfter("30"))
        assertNull(RenderResult.parseRetryAfter(""))
        assertNull(RenderResult.parseRetryAfter("mañana"))
        assertTrue((RenderResult.parseRetryAfter("Wed, 21 Oct 2015 07:28:00 GMT") ?: -1) == 0)
        assertTrue(RenderResult(null, "x", status = 429).isTransient)
        assertFalse(RenderResult(null, "x", status = 403).isTransient)
    }
}
