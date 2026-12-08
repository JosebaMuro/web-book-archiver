package com.webbookarchiver.core.llm

import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Servidor falso compatible con OpenAI: cada ruta /<nombre>/chat/completions se comporta según [behaviour]. */
class FakeOpenAi {
    val calls = mutableListOf<Pair<String, JSONObject>>()
    val auth = mutableListOf<String?>()
    var behaviour: (name: String, body: JSONObject) -> Triple<Int, Map<String, String>, String> = { _, _ -> Triple(500, emptyMap(), "") }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            val name = ex.requestURI.path.trim('/').substringBefore('/')
            val body = JSONObject(ex.requestBody.readBytes().toString(Charsets.UTF_8))
            synchronized(calls) { calls += name to body; auth += ex.requestHeaders.getFirst("Authorization") }
            val (status, headers, text) = behaviour(name, body)
            headers.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
            val bytes = text.toByteArray()
            ex.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) } else ex.close()
        }
        start()
    }
    val base get() = "http://127.0.0.1:${server.address.port}"
    fun stop() = server.stop(0)

    companion object {
        fun json(text: String, model: String = "m") = Triple(200, mapOf("Content-Type" to "application/json"),
            """{"model":"$model","choices":[{"message":{"role":"assistant","content":${JSONObject.quote(text)}},"finish_reason":"stop"}],"usage":{"prompt_tokens":3,"completion_tokens":2}}""")

        fun sse(vararg pieces: String) = Triple(200, mapOf("Content-Type" to "text/event-stream"),
            pieces.joinToString("") { "data: {\"choices\":[{\"delta\":{\"content\":${JSONObject.quote(it)}}}]}\n\n" } +
                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":${pieces.size}}}\n\ndata: [DONE]\n\n")
    }
}

class TestConfig(
    var creds: List<Credential>,
    var chainList: List<ChainEntry> = emptyList(),
    var local: Boolean = false,
    var strat: RoutingStrategy = RoutingStrategy.DEFAULT,
) : RouterConfig {
    override fun strategy() = strat
    override fun credentials() = creds
    override fun chain() = chainList
    override fun preferLocal() = local
}

class FakeLocal(var name: String? = "qwen-tiny") : LocalModelProvider {
    var calls = 0
    override fun availableModelName() = name
    override fun chat(request: ChatRequest, sink: TokenSink?): ChatResult {
        calls++
        sink?.onToken("ho"); sink?.onToken("la")
        return ChatResult("hola", "local", name!!, 4, 2)
    }
}

class RouterTest {
    private val fake = FakeOpenAi()
    @AfterEach fun tearDown() = fake.stop()

    private fun custom(name: String, model: String = "m1", key: String = "k-$name") =
        Credential("custom:$name", key, true, "${fake.base}/$name", "$name|$model")

    private val hi = ChatRequest(messages = listOf(ChatMessage("user", "hola")))

    @Test
    fun failsOverOn429AndRemembersCooldown() {
        var now = 1_000_000L
        fake.behaviour = { name, _ ->
            if (name == "a") Triple(429, mapOf("Retry-After" to "30"), """{"error":{"message":"rate limited"}}""")
            else FakeOpenAi.json("desde b")
        }
        // Orden manual: así se ve el efecto de la pausa sin que influya la fiabilidad.
        val r = Router(TestConfig(listOf(custom("a"), custom("b")), strat = RoutingStrategy.PRIORITY), null, clock = { now })
        val res = r.chat(hi)
        assertEquals("desde b", res.text)
        assertEquals("custom:b", res.provider)
        assertEquals(listOf("a", "b"), fake.calls.map { it.first })
        assertEquals("Bearer k-a", fake.auth[0])
        assertEquals("m1", fake.calls[0].second.getString("model"))

        // En pausa: la siguiente petición empieza por b.
        fake.calls.clear()
        r.chat(hi)
        assertEquals(listOf("b"), fake.calls.map { it.first })

        // Pasado el Retry-After, a vuelve a ser el primero.
        now += 31_000
        fake.calls.clear()
        r.chat(hi)
        assertEquals("a", fake.calls.first().first)
        assertEquals(2L, r.usage.of("custom:a").errors.get(), "dos errores en a")
    }

    @Test
    fun badKeyIsNotRetried() {
        fake.behaviour = { name, _ -> if (name == "a") Triple(401, emptyMap(), "nope") else FakeOpenAi.json("ok") }
        val r = Router(TestConfig(listOf(custom("a"), custom("b"))), null)
        r.chat(hi); r.chat(hi)
        assertEquals(listOf("a", "b", "b"), fake.calls.map { it.first })
    }

    @Test
    fun streamsAndAggregatesUsage() {
        fake.behaviour = { _, body ->
            assertTrue(body.getBoolean("stream"))
            FakeOpenAi.sse("Hola", " mundo", " ✓")
        }
        val r = Router(TestConfig(listOf(custom("a"))), null)
        val got = StringBuilder()
        val res = r.chat(hi.copy(stream = true)) { got.append(it); true }
        assertEquals("Hola mundo ✓", got.toString())
        assertEquals("Hola mundo ✓", res.text)
        assertEquals(5, res.promptTokens)
        assertEquals(3, res.completionTokens)
        assertEquals("custom:a/m1", res.model)
    }

    @Test
    fun localIsFallbackOrFirst() {
        fake.behaviour = { _, _ -> Triple(503, emptyMap(), "down") }
        val local = FakeLocal()
        val cfg = TestConfig(listOf(custom("a")))
        val r = Router(cfg, local)
        val res = r.chat(hi)
        assertEquals("hola", res.text)
        assertEquals("local:qwen-tiny", res.model)
        assertEquals(1, fake.calls.size)

        cfg.local = true
        fake.calls.clear()
        r.chat(hi)
        assertEquals(0, fake.calls.size, "con preferLocal no se llama al remoto")
        assertEquals(listOf("local", "custom:a/m1"), r.effectiveChain().map { it.publicId })

        // "local" explícito
        assertEquals("local:qwen-tiny", r.chat(hi.copy(model = "local")).model)
    }

    @Test
    fun explicitModelAndNoRoute() {
        fake.behaviour = { name, body -> FakeOpenAi.json("$name:${body.getString("model")}") }
        val r = Router(TestConfig(listOf(custom("a"), custom("b", "zz"))), null)
        assertEquals("b:zz", r.chat(hi.copy(model = "custom:b/zz")).text)
        assertEquals("b:zz", r.chat(hi.copy(model = "zz")).text)

        val empty = Router(TestConfig(emptyList()), FakeLocal(null))
        assertFailsWith<NoRouteException> { empty.chat(hi) }

        fake.behaviour = { _, _ -> Triple(500, emptyMap(), "x") }
        val e = assertFailsWith<NoRouteException> { r.chat(hi) }
        assertEquals(2, e.attempts.size)
    }

    @Test
    fun defaultChainUsesCatalogOrder() {
        val r = Router(TestConfig(listOf(Credential("groq", "g"), Credential("google", "x"), Credential("mistral", "", true))), null)
        val chain = r.defaultChain()
        assertTrue(chain.isNotEmpty())
        assertTrue(chain.all { it.providerId == "groq" || it.providerId == "google" }, "sin clave no entra: $chain")
        assertEquals("auto", r.listModels().first().first)
    }
}

class ApiServerTest {
    private val fake = FakeOpenAi()
    private val token = ApiServer.newToken()
    private val router = Router(
        TestConfig(listOf(Credential("custom:a", "k", true, "${fake.base}/a", "a|m1"))),
        FakeLocal(),
    )
    private val api = ApiServer(router, token, port = 0).also { it.start() }

    @AfterEach fun tearDown() { api.stop(); fake.stop() }

    private fun call(method: String, path: String, body: String? = null, auth: String? = token): Pair<Int, String> {
        val c = URL("http://127.0.0.1:${api.boundPort}$path").openConnection() as HttpURLConnection
        c.requestMethod = method
        auth?.let { c.setRequestProperty("Authorization", "Bearer $it") }
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = c.responseCode
        val text = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
        return code to text
    }

    @Test
    fun healthModelsAndAuth() {
        assertTrue(token.startsWith("freellmapi-"))
        assertEquals(200, call("GET", "/health", auth = null).first)
        assertEquals(401, call("GET", "/v1/models", auth = "mal").first)
        val (code, body) = call("GET", "/v1/models")
        assertEquals(200, code)
        val ids = JSONObject(body).getJSONArray("data").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("id") } }
        assertEquals(listOf("auto", "local", "custom:a/m1"), ids.filter { !it.startsWith("auto:") })
        assertTrue("auto:lectura" in ids)
        assertEquals(404, call("GET", "/nada").first)
    }

    @Test
    fun chatJsonAndStream() {
        fake.behaviour = { _, body -> if (body.getBoolean("stream")) FakeOpenAi.sse("¡Ho", "la!") else FakeOpenAi.json("respuesta") }
        val req = """{"model":"auto","messages":[{"role":"user","content":[{"type":"text","text":"hola"}]}]}"""
        val (code, body) = call("POST", "/v1/chat/completions", req)
        assertEquals(200, code, body)
        val o = JSONObject(body)
        assertEquals("respuesta", o.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content"))
        assertEquals(5, o.getJSONObject("usage").getInt("total_tokens"))

        val (c2, sse) = call("POST", "/v1/chat/completions", req.replace("\"auto\"", "\"auto\",\"stream\":true"))
        assertEquals(200, c2)
        val datas = sse.lines().filter { it.startsWith("data: ") }.map { it.removePrefix("data: ") }
        assertEquals("[DONE]", datas.last())
        val text = datas.dropLast(1).map { JSONObject(it) }.joinToString("") {
            it.getJSONArray("choices").getJSONObject(0).getJSONObject("delta").optString("content")
        }
        assertEquals("¡Hola!", text)
        assertEquals("stop", JSONObject(datas[datas.size - 2]).getJSONArray("choices").getJSONObject(0).getString("finish_reason"))

        // Proveedor caído: el local responde.
        fake.behaviour = { _, _ -> Triple(500, emptyMap(), "x") }
        val (c3, b3) = call("POST", "/v1/chat/completions", req)
        assertEquals(200, c3)
        assertEquals("local:qwen-tiny", JSONObject(b3).getString("model"))

        assertEquals(400, call("POST", "/v1/chat/completions", "{}").first)
    }
}
