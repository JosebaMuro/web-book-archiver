package com.webbookarchiver.core.llm

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModelsTest {
    private val data = Random(7).nextBytes(3_000_000).also { "GGUF".toByteArray().copyInto(it) }
    private val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    private var cutAt = -1
    private var ranges = mutableListOf<String?>()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/redir") { ex ->
            ex.responseHeaders.add("Location", "/file")
            ex.sendResponseHeaders(302, -1); ex.close()
        }
        createContext("/file") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            ranges += range
            val from = range?.removePrefix("bytes=")?.substringBefore('-')?.toInt() ?: 0
            val slice = data.copyOfRange(from, data.size)
            if (range != null) ex.responseHeaders.add("Content-Range", "bytes $from-${data.size - 1}/${data.size}")
            ex.sendResponseHeaders(if (range != null) 206 else 200, slice.size.toLong())
            try {
                ex.responseBody.use { out ->
                    if (cutAt in 1 until slice.size) {
                        out.write(slice, 0, cutAt); out.flush()
                        cutAt = -1
                        throw IOException("corte simulado")
                    }
                    out.write(slice)
                }
            } catch (_: IOException) {
                ex.close()
            }
        }
        start()
    }
    private val base = "http://127.0.0.1:${server.address.port}"

    @AfterEach fun stop() = server.stop(0)

    @Test
    fun downloadsFollowsRedirectAndVerifies(@TempDir dir: File) {
        val dest = File(dir, "m.gguf")
        var last = 0L
        ModelDownloader().download("$base/redir", dest, data.size.toLong(), sha) { done, _ -> last = done }
        assertTrue(dest.readBytes().contentEquals(data))
        assertEquals(data.size.toLong(), last)
        assertFalse(File(dir, "m.gguf.part").exists())
        assertTrue(ModelDownloader.isGguf(dest))
    }

    @Test
    fun resumesAfterCut(@TempDir dir: File) {
        cutAt = 1_000_000
        val dest = File(dir, "m.gguf")
        ModelDownloader().download("$base/file", dest, data.size.toLong(), sha)
        assertTrue(dest.readBytes().contentEquals(data))
        assertTrue(ranges.any { it != null && it.startsWith("bytes=") && it != "bytes=0-" }, "debe reanudar con Range: $ranges")
    }

    @Test
    fun badHashIsRejected(@TempDir dir: File) {
        val dest = File(dir, "m.gguf")
        assertFailsWith<IOException> { ModelDownloader().download("$base/file", dest, null, "00".repeat(32)) }
        assertFalse(dest.exists())
    }

    @Test
    fun catalogLooksSane() {
        ModelCatalog.ALL.forEach {
            assertTrue(it.url.startsWith("https://huggingface.co/") && it.url.contains(it.fileName), it.id)
            assertEquals(64, it.sha256!!.length)
            assertTrue(it.sizeBytes > 100_000_000)
        }
    }

    @Test
    fun lazyModelLoadsOnDemand() {
        val lib = System.getProperty("wba.llama.lib"); val model = System.getProperty("wba.llama.model")
        assumeTrue(lib != null && model != null, "sin biblioteca nativa o modelo de prueba")
        var file: File? = null
        val lazy = LazyLocalModel({ file }, { 512 }, { 2 })
        assertEquals(null, lazy.availableModelName())
        file = File(model!!)
        assertFalse(lazy.isLoaded)
        val router = Router(TestConfig(emptyList()), lazy)
        val r = router.chat(ChatRequest(messages = listOf(ChatMessage("user", "hola")), maxTokens = 8, seed = 1))
        assertTrue(lazy.isLoaded)
        assertTrue(r.model.startsWith("local:"))
        assertTrue(r.completionTokens in 1..8)
        lazy.unload()
        assertFalse(lazy.isLoaded)
    }
}

class SummarizerTest {
    @Test
    fun addsSummaryBlock() {
        val seen = mutableListOf<ChatRequest>()
        val local = object : LocalModelProvider {
            override fun availableModelName() = "x"
            override fun chat(request: ChatRequest, sink: TokenSink?): ChatResult {
                seen += request
                return ChatResult("  Un resumen.  ", "local", "x")
            }
        }
        val s = Summarizer(Router(TestConfig(emptyList()), local))
        val long = com.webbookarchiver.core.Page("https://e/x", 0, "Título", listOf(
            com.webbookarchiver.core.Block("heading", "Intro", level = "h2"),
            com.webbookarchiver.core.Block("text", "palabra ".repeat(100), tag = "p"),
        ))
        val sum = s.summarize(long)
        assertEquals("Un resumen.", sum)
        assertTrue(seen.single().messages.last().content.contains("## Intro"))
        val p2 = s.withSummary(long, sum!!)
        assertEquals("Resumen (IA)", p2.blocks[0].text)
        assertEquals("blockquote", p2.blocks[1].tag)
        assertEquals(null, s.summarize(long.copy(blocks = listOf(com.webbookarchiver.core.Block("text", "corto")))))
    }
}
