package com.webbookarchiver.core.llm

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

/** Error de un proveedor remoto. [status] es el código HTTP (0 si fue de red). */
class ProviderException(
    val provider: String,
    val status: Int,
    message: String,
    /** Segundos de espera que sugiere el proveedor (Retry-After), si los da. */
    val retryAfterSeconds: Long? = null,
) : IOException("$provider: $message")

/** Cliente mínimo de la API /chat/completions de OpenAI (con y sin streaming). */
class OpenAiClient(
    private val connectTimeoutMs: Int = 15000,
    private val readTimeoutMs: Int = 120000,
) {

    fun chat(
        providerLabel: String,
        baseUrl: String,
        apiKey: String?,
        modelId: String,
        request: ChatRequest,
        sink: TokenSink?,
        extraHeaders: Map<String, String> = emptyMap(),
    ): ChatResult {
        val url = baseUrl.trimEnd('/') + "/chat/completions"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", if (sink != null) "text/event-stream" else "application/json")
            if (!apiKey.isNullOrEmpty()) setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("User-Agent", "WebBookArchiver-LLM/1.2")
            extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            val body = request.toJson(modelId, stream = sink != null)
            if (sink != null) body.put("stream_options", JSONObject().put("include_usage", true))
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val status = try {
                conn.responseCode
            } catch (e: SocketTimeoutException) {
                throw ProviderException(providerLabel, 0, "tiempo de espera agotado")
            }
            if (status !in 200..299) {
                val err = conn.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
                val retry = conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
                throw ProviderException(providerLabel, status, "HTTP $status ${summarizeError(err)}".trim(), retry)
            }
            return if (sink != null) readStream(conn, providerLabel, modelId, sink) else readJson(conn, providerLabel, modelId)
        } catch (e: ProviderException) {
            throw e
        } catch (e: IOException) {
            throw ProviderException(providerLabel, 0, e.message ?: e.javaClass.simpleName)
        } finally {
            conn.disconnect()
        }
    }

    /** Lista de modelos del proveedor (GET /models). */
    fun listModels(providerLabel: String, baseUrl: String, apiKey: String?): List<String> {
        val conn = (URL(baseUrl.trimEnd('/') + "/models").openConnection() as HttpURLConnection).apply {
            connectTimeout = connectTimeoutMs
            readTimeout = 30000
            if (!apiKey.isNullOrEmpty()) setRequestProperty("Authorization", "Bearer $apiKey")
        }
        try {
            if (conn.responseCode !in 200..299) throw ProviderException(providerLabel, conn.responseCode, "HTTP ${conn.responseCode}")
            val o = JSONObject(conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
            val arr = o.optJSONArray("data") ?: o.optJSONArray("models") ?: JSONArray()
            return (0 until arr.length()).mapNotNull { i ->
                val m = arr.optJSONObject(i) ?: return@mapNotNull arr.optString(i, null)
                m.optString("id").ifEmpty { m.optString("name") }.removePrefix("models/").ifEmpty { null }
            }.sorted()
        } catch (e: ProviderException) {
            throw e
        } catch (e: Exception) {
            throw ProviderException(providerLabel, 0, e.message ?: e.javaClass.simpleName)
        } finally {
            conn.disconnect()
        }
    }

    private fun summarizeError(body: String): String {
        if (body.isBlank()) return ""
        return try {
            val o = JSONObject(body)
            val e = o.opt("error")
            when (e) {
                is JSONObject -> e.optString("message", e.toString())
                is String -> e
                else -> o.optString("message", body)
            }
        } catch (_: Exception) {
            body
        }.replace(Regex("\\s+"), " ").take(300)
    }

    /**
     * El contenido puede ser texto o, en modelos que razonan (Magistral), una lista
     * de partes "thinking"/"text": solo se devuelve el texto de la respuesta.
     */
    private fun contentOf(c: Any?): String = when (c) {
        null, JSONObject.NULL -> ""
        is String -> c
        is JSONArray -> (0 until c.length()).joinToString("") { i ->
            val part = c.optJSONObject(i)
            when {
                part == null -> c.optString(i, "")
                part.optString("type") == "text" -> part.optString("text")
                else -> "" // "thinking" y otros tipos se omiten
            }
        }
        else -> c.toString()
    }

    private fun readJson(conn: HttpURLConnection, provider: String, modelId: String): ChatResult {
        val o = JSONObject(conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
        val choice = o.optJSONArray("choices")?.optJSONObject(0)
            ?: throw ProviderException(provider, 502, "respuesta sin 'choices'")
        val text = contentOf(choice.optJSONObject("message")?.opt("content"))
        val usage = o.optJSONObject("usage")
        return ChatResult(
            text, provider, o.optString("model", modelId),
            usage?.optInt("prompt_tokens") ?: 0, usage?.optInt("completion_tokens") ?: 0,
            choice.optString("finish_reason", "stop").ifEmpty { "stop" },
        )
    }

    private fun readStream(conn: HttpURLConnection, provider: String, modelId: String, sink: TokenSink): ChatResult {
        val full = StringBuilder()
        var finish = "stop"
        var promptTokens = 0
        var completionTokens = 0
        var model = modelId
        BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (!line.startsWith("data:")) continue
                val data = line.substring(5).trim()
                if (data == "[DONE]") break
                if (data.isEmpty()) continue
                val o = try { JSONObject(data) } catch (_: Exception) { continue }
                o.optJSONObject("error")?.let { throw ProviderException(provider, 502, it.optString("message", "error en el stream")) }
                model = o.optString("model", model)
                o.optJSONObject("usage")?.let {
                    promptTokens = it.optInt("prompt_tokens", promptTokens)
                    completionTokens = it.optInt("completion_tokens", completionTokens)
                }
                val choice = o.optJSONArray("choices")?.optJSONObject(0) ?: continue
                val delta = contentOf(choice.optJSONObject("delta")?.opt("content"))
                if (delta.isNotEmpty() && delta != "null") {
                    full.append(delta)
                    if (!sink.onToken(delta)) {
                        finish = "cancelled"
                        break
                    }
                }
                choice.optString("finish_reason").takeIf { it.isNotEmpty() && it != "null" }?.let { finish = it }
            }
        }
        return ChatResult(full.toString(), provider, model, promptTokens, completionTokens, finish)
    }
}
