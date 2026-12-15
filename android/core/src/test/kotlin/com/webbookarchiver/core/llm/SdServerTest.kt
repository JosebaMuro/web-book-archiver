package com.webbookarchiver.core.llm

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Cliente de sd-server: /images/edits con la pose, /images/generations sin imagen. */
class SdServerTest {
    @Test
    fun editsAndGenerations() {
        val seen = ArrayList<String>()
        val png = Base64.getEncoder().encodeToString("IMG".toByteArray())
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        srv.createContext("/") { ex ->
            val body = ex.requestBody.readBytes().decodeToString()
            val resp = if (ex.requestMethod == "GET") """{"data":[{"id":"sd"}]}""" else {
                seen += ex.requestURI.path + ":" + (body.contains("name=\"image[]\"") && body.contains("CARA") || body.contains("\"prompt\""))
                """{"data":[{"b64_json":"$png"}]}"""
            }
            ex.sendResponseHeaders(200, resp.length.toLong()); ex.responseBody.use { it.write(resp.toByteArray()) }
        }
        srv.start()
        try {
            val base = "http://127.0.0.1:${srv.address.port}"
            assertTrue(SdServer.ready(base))
            val eng = LocalSdServer(base)
            assertEquals("IMG", String(eng.generate("brazo arriba", "CARA".toByteArray(), "image/png").bytes))
            assertEquals("IMG", String(SdServer.request("$base/v1", "solo texto", null)))
            assertEquals(listOf("/v1/images/edits:true", "/v1/images/generations:true"), seen)
        } finally { srv.stop(0) }
    }
}
