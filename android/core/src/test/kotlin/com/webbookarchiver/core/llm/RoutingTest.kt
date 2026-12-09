package com.webbookarchiver.core.llm

import com.webbookarchiver.core.Block
import com.webbookarchiver.core.Page
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RoutingTest {
    private val keys = listOf(
        Credential("groq", "g"), Credential("cerebras", "c"), Credential("google", "x"), Credential("sambanova", "s"),
    )

    @Test
    fun defaultOrdersByReasoning() {
        val r = Router(TestConfig(keys), null)
        val chain = r.effectiveChain().map { it.publicId }
        assertEquals("google/gemini-2.5-pro", chain.first(), chain.toString())
        // Los modelos que razonan van por delante de los que no, dentro del mismo nivel.
        assertTrue(chain.indexOf("cerebras/gpt-oss-120b") < chain.indexOf("cerebras/qwen-3-235b-a22b-instruct-2507"), chain.toString())
        assertTrue(chain.indexOf("groq/llama-3.3-70b-versatile") > chain.indexOf("google/gemini-2.5-flash"), chain.toString())
        // "auto" sin configurar = auto:smart
        assertEquals(chain, r.candidatesFor("auto").map { it.publicId })
        assertEquals(chain, r.candidatesFor("auto:razonamiento").map { it.publicId })
    }

    @Test
    fun otherStrategiesAndProfiles() {
        val r = Router(TestConfig(keys), null)
        val fast = r.candidatesFor("auto:fast").map { it.publicId }
        assertTrue(fast.first().startsWith("cerebras/"), fast.toString())
        val reading = r.candidatesFor("auto:lectura").map { it.publicId }
        assertEquals("sambanova/Meta-Llama-3.3-70B-Instruct", reading.last(), "poco contexto: al final")
        assertEquals("google/gemini-2.5-pro", reading.first())
        assertFailsWith<IllegalArgumentException> { r.candidatesFor("auto:inventado") }
        val ids = r.listModels().map { it.first }
        assertTrue(ids.containsAll(listOf("auto", "auto:smart", "auto:fast", "auto:reliable", "auto:balanced", "auto:lectura")))
    }

    @Test
    fun failuresLowerReliability() {
        val fake = FakeOpenAi()
        try {
            fake.behaviour = { name, _ -> if (name == "a") Triple(500, emptyMap(), "x") else FakeOpenAi.json("ok") }
            val creds = listOf(Credential("custom:a", "k", true, "${fake.base}/a", "a|m"), Credential("custom:b", "k", true, "${fake.base}/b", "b|m"))
            val r = Router(TestConfig(creds), null)
            assertEquals("custom:a/m", r.effectiveChain().first().publicId)
            r.chat(ChatRequest(messages = listOf(ChatMessage("user", "x"))))
            assertEquals("custom:b/m", r.effectiveChain().first().publicId, "a falló: baja su fiabilidad")
        } finally {
            fake.stop()
        }
    }

    @Test
    fun manualPriorityKeepsChain() {
        val chain = listOf(ChainEntry("groq", "llama-3.3-70b-versatile"), ChainEntry("google", "gemini-2.5-pro"))
        val cfg = object : RouterConfig {
            override fun credentials() = keys
            override fun chain() = chain
            override fun preferLocal() = false
            override fun strategy() = RoutingStrategy.PRIORITY
        }
        assertEquals(chain, Router(cfg, null).effectiveChain())
    }
}

class FreeLlmApiServerTest {
    private val fake = FakeOpenAi()
    @AfterEach fun stop() = fake.stop()

    @Test
    fun ownFreeLlmApiServerGoesFirstWithSmartRouting() {
        fake.behaviour = { name, body -> FakeOpenAi.json("$name:${body.getString("model")}") }
        val creds = listOf(
            Credential("groq", "g"),
            Credential(Providers.FREELLMAPI, "freellmapi-abc", true, "${fake.base}/fl"),
        )
        val r = Router(TestConfig(creds), null)
        assertEquals("freellmapi/auto:smart", r.effectiveChain().first().publicId)
        val res = r.chat(ChatRequest(messages = listOf(ChatMessage("user", "hola"))))
        assertEquals("fl:auto:smart", res.text)
        assertEquals("Bearer freellmapi-abc", fake.auth.single())
    }

    @Test
    fun apiRejectsUnknownProfileAndSendsRoutedVia() {
        fake.behaviour = { _, _ -> FakeOpenAi.json("ok") }
        val router = Router(TestConfig(listOf(Credential("custom:a", "k", true, "${fake.base}/a", "a|m1"))), null)
        val api = ApiServer(router, "t", port = 0).also { it.start() }
        try {
            fun post(model: String): HttpURLConnection {
                val c = URL("http://127.0.0.1:${api.boundPort}/v1/chat/completions").openConnection() as HttpURLConnection
                c.requestMethod = "POST"; c.doOutput = true
                c.setRequestProperty("Authorization", "Bearer t")
                c.outputStream.use { it.write("""{"model":"$model","messages":[{"role":"user","content":"x"}]}""".toByteArray()) }
                return c
            }
            assertEquals(400, post("auto:nadadenada").responseCode)
            val ok = post("auto:lectura")
            assertEquals(200, ok.responseCode)
            assertEquals("custom:a/m1", ok.getHeaderField("X-Routed-Via"))
        } finally {
            api.stop()
        }
    }

    @Test
    fun contentPartsKeepOnlyText() {
        fake.behaviour = { _, _ ->
            Triple(200, mapOf("Content-Type" to "application/json"),
                """{"choices":[{"message":{"role":"assistant","content":[{"type":"thinking","thinking":[{"type":"text","text":"hmm"}]},{"type":"text","text":"Respuesta"}]},"finish_reason":"stop"}]}""")
        }
        val r = OpenAiClient().chat("x", "${fake.base}/a", "k", "m", ChatRequest(messages = listOf(ChatMessage("user", "x"))), null)
        assertEquals("Respuesta", r.text)
    }
}

class ReasoningTest {
    @Test
    fun stripsThinkBlocks() {
        assertEquals("Hola", Reasoning.strip("<think>\nvoy a pensar\n</think>\n\nHola"))
        assertEquals("Hola", Reasoning.strip("razonamiento suelto</think>Hola"))
        assertEquals("", Reasoning.strip("<think>sin terminar"))
        assertEquals("a < b", Reasoning.strip("a < b"))
    }

    @Test
    fun streamFilterHandlesSplitTags() {
        val out = StringBuilder()
        val f = Reasoning.StreamFilter { out.append(it); true }
        listOf("<thi", "nk>pien", "so</th", "ink>\n\nRes", "puesta <b>", " fin <").forEach { f.onToken(it) }
        f.finish()
        assertEquals("Respuesta <b> fin <", out.toString())
    }
    @Test
    fun gemma4ThoughtChannelIsSeparated() {
        val (thought, answer) = Reasoning.split("<|channel>thought\nCuento los pasos<channel|>La respuesta es 4.")
        assertEquals("Cuento los pasos", thought)
        assertEquals("La respuesta es 4.", answer)
        assertEquals(null to "Sin razonar", Reasoning.split("Sin razonar"))
        val out = StringBuilder()
        val f = Reasoning.StreamFilter { out.append(it); true }
        listOf("<|chan", "nel>thought\nmmm<chan", "nel|>\nHola ", "<i>").forEach { f.onToken(it) }
        f.finish()
        assertEquals("Hola <i>", out.toString())
    }
}

class ReaderTest {
    private fun page(title: String, text: String) = Page("https://e/$title", 0, title, listOf(Block("text", text, tag = "p")))

    private val pages = listOf(
        page("Instalación", "Para instalar el programa descarga el paquete y ejecuta el instalador. " + "relleno ".repeat(60)),
        page("Fotosíntesis", "La fotosíntesis convierte la luz del sol en energía química en las plantas verdes. " + "texto ".repeat(60)),
        page("Configuración", "El archivo de configuración permite cambiar el puerto y el idioma. " + "más ".repeat(60)),
    )

    @Test
    fun searchFindsTheRightChapterIgnoringAccents() {
        val reader = Reader(Router(TestConfig(emptyList()), FakeLocal()), pages)
        assertEquals(2, reader.search("¿qué es la fotosintesis?").first().chapter)
        assertEquals(3, reader.search("cambiar el PUERTO").first().chapter)
    }

    @Test
    fun askSendsRelevantContextAndUsesReadingProfile() {
        val seen = mutableListOf<ChatRequest>()
        val local = object : LocalModelProvider {
            override fun availableModelName() = "m"
            override fun chat(request: ChatRequest, sink: TokenSink?): ChatResult {
                seen += request
                sink?.onToken("<think>x</think>"); sink?.onToken("La luz [Capítulo 2]")
                return ChatResult("<think>x</think>La luz [Capítulo 2]", "local", "m")
            }
        }
        val streamed = StringBuilder()
        val reader = Reader(Router(TestConfig(emptyList()), local), pages, maxContextChars = 800)
        val a = reader.ask("fotosíntesis", { streamed.append(it); true })
        assertEquals("La luz [Capítulo 2]", a.text)
        assertEquals("La luz [Capítulo 2]", streamed.toString())
        assertEquals(2, a.sources.first().chapter)
        assertEquals("auto:lectura", seen.single().model)
        assertTrue(seen.single().messages.last().content.contains("[Capítulo 2: Fotosíntesis]"))
        Reader(Router(TestConfig(emptyList()), local), pages).summarizeBook()
        assertTrue(seen.last().messages.last().content.contains("[3] Configuración"))
        reader.explain(1)
        assertFailsWith<IllegalArgumentException> { reader.explain(9) }
    }

    @Test
    fun loadsPagesFromCrawlState(@org.junit.jupiter.api.io.TempDir dir: java.io.File) {
        java.io.File(dir, "crawl_state.json").writeText(
            JSONObject().put("pages", org.json.JSONArray().put(pages[0].toJson())).toString(),
        )
        assertEquals("Instalación", Reader.loadPages(dir).single().title)
        assertEquals(emptyList(), Reader.loadPages(java.io.File(dir, "no")))
    }
}
