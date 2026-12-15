package com.webbookarchiver.core.llm

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

/** Imagen generada: bytes, tipo y quién la hizo. */
class ImageResult(val bytes: ByteArray, val mime: String, val provider: String)

/**
 * Generación y edición de imágenes (las poses de los avatares de Infinito
 * Avatares). Recibe un texto y, opcionalmente, la imagen que hay que redibujar.
 */
interface ImageGenerator {
    /** Nombres de las fuentes disponibles ahora mismo (vacío = ninguna). */
    fun sources(): List<String>
    fun generate(prompt: String, image: ByteArray?, mime: String?): ImageResult
}

/** Motor de imágenes local (stable-diffusion.cpp en el móvil o el PC). */
interface LocalImageEngine {
    fun available(): Boolean
    val name: String
    fun generate(prompt: String, image: ByteArray?, mime: String?): ImageResult
}

/**
 * Prueba, en orden, las fuentes de imágenes que haya:
 *  1. El motor local, si [preferLocal] y está listo.
 *  2. Tu servidor FreeLLMAPI (proveedor «freellmapi» con su URL y clave):
 *     POST /images/generations con la imagen en base64, como lo pide Infinito.
 *  3. Google AI Studio (Gemini «Nano Banana», gemini-2.5-flash-image) con tu clave.
 *  4. El motor local como reserva, si no iba primero.
 */
class ImageRouter(
    private val config: RouterConfig,
    private val local: LocalImageEngine? = null,
    private val preferLocal: () -> Boolean = { config.preferLocal() },
    private val timeoutMs: Int = 240_000,
) : ImageGenerator {
    companion object {
        const val GEMINI_MODEL = "gemini-2.5-flash-image"
        private const val GEMINI_BASE = "https://generativelanguage.googleapis.com/v1beta"
    }

    private fun cred(id: String) = config.credentials().firstOrNull { it.providerId == id && it.enabled && it.apiKey.isNotBlank() }

    private fun freellmapi(): Credential? = config.credentials().firstOrNull {
        it.providerId == Providers.FREELLMAPI && it.enabled && !it.baseUrl.isNullOrBlank()
    }

    override fun sources(): List<String> {
        val out = ArrayList<String>()
        val l = local?.takeIf { it.available() }
        if (l != null && preferLocal()) out += l.name
        if (freellmapi() != null) out += "FreeLLMAPI (tu servidor)"
        if (cred("google") != null) out += "Google AI Studio ($GEMINI_MODEL)"
        if (l != null && !preferLocal()) out += l.name
        return out
    }

    override fun generate(prompt: String, image: ByteArray?, mime: String?): ImageResult {
        val tries = ArrayList<() -> ImageResult>()
        val l = local?.takeIf { it.available() }
        if (l != null && preferLocal()) tries += { l.generate(prompt, image, mime) }
        freellmapi()?.let { c -> tries += { openAi(c.baseUrl!!, c.apiKey, prompt, image, mime) } }
        cred("google")?.let { c -> tries += { gemini(c.apiKey, prompt, image, mime) } }
        if (l != null && !preferLocal()) tries += { l.generate(prompt, image, mime) }
        if (tries.isEmpty()) throw ProviderException(
            "imágenes", 0,
            "No hay IA de imágenes: descarga el motor local (Ajustes › IA › Imágenes), pon tu servidor FreeLLMAPI o una clave de Google AI Studio.",
        )
        val errors = ArrayList<String>()
        for (t in tries) {
            try { return t() } catch (e: Exception) { errors += (e.message ?: e.toString()) }
        }
        throw ProviderException("imágenes", 0, errors.joinToString(" · "))
    }

    private fun post(url: String, body: JSONObject, headers: Map<String, String>): JSONObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20_000
            readTimeout = timeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            val text = (if (code / 100 == 2) conn.inputStream else conn.errorStream)?.use { String(it.readBytes()) } ?: ""
            if (code / 100 != 2) throw ProviderException(url.substringBefore("/v1"), code, text.take(300))
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    /** API de OpenAI (/images/generations), con el campo image en base64 como acepta FreeLLMAPI. */
    fun openAi(base: String, key: String?, prompt: String, image: ByteArray?, mime: String?): ImageResult {
        val body = JSONObject().put("prompt", prompt).put("n", 1).put("response_format", "b64_json")
        if (image != null) body.put("image", "data:${mime ?: "image/png"};base64," + Base64.getEncoder().encodeToString(image))
        val h = if (key.isNullOrBlank()) emptyMap() else mapOf("Authorization" to "Bearer $key")
        val r = post(base.trimEnd('/') + "/images/generations", body, h)
        val d = r.optJSONArray("data")?.optJSONObject(0) ?: throw ProviderException("FreeLLMAPI", 0, "respuesta sin imagen")
        val b64 = d.optString("b64_json")
        if (b64.isNotEmpty()) return ImageResult(Base64.getDecoder().decode(b64), "image/png", "FreeLLMAPI")
        val url = d.optString("url")
        if (url.startsWith("data:")) return ImageResult(Base64.getDecoder().decode(url.substringAfter(",")), url.substringAfter("data:").substringBefore(";"), "FreeLLMAPI")
        if (url.startsWith("http")) {
            val bytes = URL(url).openStream().use { it.readBytes() }
            return ImageResult(bytes, "image/png", "FreeLLMAPI")
        }
        throw ProviderException("FreeLLMAPI", 0, "respuesta sin imagen")
    }

    /** Gemini con salida de imagen (generateContent, responseModalities IMAGE). */
    fun gemini(key: String, prompt: String, image: ByteArray?, mime: String?, base: String = GEMINI_BASE): ImageResult {
        val parts = JSONArray().put(JSONObject().put("text", prompt))
        if (image != null) parts.put(JSONObject().put("inline_data", JSONObject()
            .put("mime_type", mime ?: "image/png").put("data", Base64.getEncoder().encodeToString(image))))
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("TEXT").put("IMAGE")))
        val r = post("$base/models/$GEMINI_MODEL:generateContent", body, mapOf("x-goog-api-key" to key))
        val cands = r.optJSONArray("candidates") ?: JSONArray()
        for (i in 0 until cands.length()) {
            val ps = cands.optJSONObject(i)?.optJSONObject("content")?.optJSONArray("parts") ?: continue
            for (j in 0 until ps.length()) {
                val p = ps.optJSONObject(j) ?: continue
                val inline = p.optJSONObject("inlineData") ?: p.optJSONObject("inline_data") ?: continue
                val data = inline.optString("data")
                if (data.isNotEmpty()) return ImageResult(Base64.getDecoder().decode(data),
                    inline.optString("mimeType", inline.optString("mime_type", "image/png")), "Google AI Studio")
            }
        }
        throw ProviderException("Google AI Studio", 0, "Gemini no devolvió ninguna imagen")
    }
}
