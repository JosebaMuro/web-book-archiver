package com.webbookarchiver.core.llm

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.UUID

/**
 * Cliente de stable-diffusion.cpp (sd-server) o de cualquier servidor local con
 * la API de imágenes de OpenAI (LocalAI…). Con imagen pide /images/edits
 * (img2img, redibuja la pose); sin ella, /images/generations.
 */
object SdServer {
    const val MODEL_NAME = "sd_turbo-f16-q8_0.gguf"
    const val MODEL_URL = "https://huggingface.co/Green-Sky/SD-Turbo-GGUF/resolve/main/sd_turbo-f16-q8_0.gguf"
    const val MODEL_SIZE = 2_023_745_376L
    const val MODEL_SHA256 = "d50be7655f0a554cf8041c145d88b210bd5f3c545423119dee62ae08cae51580"
    const val SIDE = 512
    /** SD-Turbo: 4 pasos, sin guía; fuerza 0,6 para que cambie la pose sin perder el personaje. */
    val SERVER_ARGS = listOf("--steps", "4", "--cfg-scale", "1.0", "--strength", "0.6", "-W", "$SIDE", "-H", "$SIDE")

    fun v1(base: String): String = base.trimEnd('/').let { if (it.endsWith("/v1")) it else "$it/v1" }

    fun request(base: String, prompt: String, png: ByteArray?, timeoutMs: Int = 900_000): ByteArray {
        val conn: HttpURLConnection
        if (png != null) {
            val b = UUID.randomUUID().toString().replace("-", "")
            val out = ByteArrayOutputStream()
            fun field(k: String, v: String) =
                out.write("--$b\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n".toByteArray())
            field("prompt", prompt); field("n", "1"); field("output_format", "png")
            out.write(("--$b\r\nContent-Disposition: form-data; name=\"image[]\"; filename=\"pose.png\"\r\n" +
                "Content-Type: image/png\r\n\r\n").toByteArray())
            out.write(png); out.write("\r\n--$b--\r\n".toByteArray())
            conn = open(v1(base) + "/images/edits", timeoutMs, "multipart/form-data; boundary=$b", out.toByteArray())
        } else {
            val body = JSONObject().put("prompt", prompt).put("n", 1).put("size", "${SIDE}x$SIDE").toString()
            conn = open(v1(base) + "/images/generations", timeoutMs, "application/json", body.toByteArray())
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.readBytes()?.decodeToString()?.take(300).orEmpty()
                throw ProviderException("motor local", code, "HTTP $code $err")
            }
            val d = JSONObject(conn.inputStream.readBytes().decodeToString())
            val b64 = d.optJSONArray("data")?.optJSONObject(0)?.optString("b64_json").orEmpty()
            if (b64.isEmpty()) throw ProviderException("motor local", 0, "respuesta sin imagen")
            return Base64.getDecoder().decode(b64)
        } finally {
            conn.disconnect()
        }
    }

    /** ¿El servidor ya tiene el modelo cargado? (sd-server lista el modelo solo cuando está listo). */
    fun ready(base: String): Boolean = try {
        val c = URL(v1(base) + "/models").openConnection() as HttpURLConnection
        c.connectTimeout = 2000; c.readTimeout = 2000
        try {
            c.responseCode == 200 && (JSONObject(c.inputStream.readBytes().decodeToString()).optJSONArray("data")?.length() ?: 0) > 0
        } finally { c.disconnect() }
    } catch (e: Exception) { false }

    private fun open(url: String, timeoutMs: Int, ctype: String, body: ByteArray): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true
        c.connectTimeout = 10_000; c.readTimeout = timeoutMs
        c.setRequestProperty("Content-Type", ctype)
        c.setFixedLengthStreamingMode(body.size)
        c.outputStream.use { it.write(body) }
        return c
    }
}

/** Un servidor local de imágenes que ya tienes (sd-server, LocalAI…), por su URL. */
class LocalSdServer(private val url: String, private val prepare: (ByteArray) -> ByteArray = { it }) : LocalImageEngine {
    override val name = "Servidor local ($url)"
    override fun available() = url.isNotBlank()
    override fun generate(prompt: String, image: ByteArray?, mime: String?) =
        ImageResult(SdServer.request(url, prompt, image?.let(prepare)), "image/png", name)
}
