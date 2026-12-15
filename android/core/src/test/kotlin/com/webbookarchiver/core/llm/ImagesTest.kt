package com.webbookarchiver.core.llm

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Puente de imágenes para las poses de Infinito Avatares: /v1/images/generations. */
class ImagesTest {
    private class Fake(val tag: String, val ok: Boolean = true) : ImageGenerator, LocalImageEngine {
        var lastPrompt = ""
        var lastImage: ByteArray? = null
        override val name = tag
        override fun available() = true
        override fun sources() = listOf(tag)
        override fun generate(prompt: String, image: ByteArray?, mime: String?): ImageResult {
            if (!ok) throw IllegalStateException("$tag falla")
            lastPrompt = prompt; lastImage = image
            return ImageResult("PNG-$tag".toByteArray(), "image/png", tag)
        }
    }

    private fun post(port: Int, token: String, body: String): Pair<Int, String> {
        val c = URL("http://127.0.0.1:$port/v1/images/generations").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Authorization", "Bearer $token")
        c.outputStream.use { it.write(body.toByteArray()) }
        val code = c.responseCode
        return code to ((if (code / 100 == 2) c.inputStream else c.errorStream).use { String(it.readBytes()) })
    }

    @Test
    fun editsImageThroughFreeLLMAPIServerAndFallsBackToLocal() {
        // «Tu servidor FreeLLMAPI»: aquí otro ApiServer con un generador falso.
        val remote = Fake("remoto")
        val server = ApiServer(Router(TestConfig(emptyList()), null), "clave", port = 0, images = remote).also { it.start() }
        val local = Fake("local")
        val cfg = TestConfig(listOf(Credential(Providers.FREELLMAPI, "clave", true, "http://127.0.0.1:${server.boundPort}/v1")))
        val router = ImageRouter(cfg, local, preferLocal = { false })
        val bridge = ApiServer(Router(cfg, null), "puente", port = 0, images = router).also { it.start() }
        try {
            assertEquals(listOf("FreeLLMAPI (tu servidor)", "local"), router.sources())
            val img = Base64.getEncoder().encodeToString("cara".toByteArray())
            val (code, text) = post(bridge.boundPort, "puente", """{"prompt":"pensando","n":1,"image":"data:image/png;base64,$img","response_format":"b64_json"}""")
            assertEquals(200, code, text)
            val b64 = JSONObject(text).getJSONArray("data").getJSONObject(0).getString("b64_json")
            assertEquals("PNG-remoto", String(Base64.getDecoder().decode(b64)))
            assertEquals("pensando", remote.lastPrompt)
            assertEquals("cara", String(remote.lastImage!!))
            // Sin token: 401. Servidor caído: el motor local de reserva.
            assertEquals(401, post(bridge.boundPort, "otro", """{"prompt":"x"}""").first)
            server.stop()
            val (c2, t2) = post(bridge.boundPort, "puente", """{"prompt":"celebrando"}""")
            assertEquals(200, c2, t2)
            assertTrue(String(Base64.getDecoder().decode(JSONObject(t2).getJSONArray("data").getJSONObject(0).getString("b64_json"))) == "PNG-local")
        } finally {
            bridge.stop(); server.stop()
        }
    }

    @Test
    fun noSourceGivesClearError() {
        val bridge = ApiServer(Router(TestConfig(emptyList()), null), "t", port = 0, images = ImageRouter(TestConfig(emptyList()))).also { it.start() }
        try {
            val (code, text) = post(bridge.boundPort, "t", """{"prompt":"x"}""")
            assertEquals(502, code)
            assertTrue("No hay IA de imágenes" in text, text)
        } finally {
            bridge.stop()
        }
    }
}
