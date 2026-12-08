package com.webbookarchiver.core.llm

import org.json.JSONArray
import org.json.JSONObject

/** Mensaje de chat en formato OpenAI (solo texto). */
data class ChatMessage(val role: String, val content: String)

/** Petición de chat normalizada (subconjunto de /v1/chat/completions de OpenAI). */
data class ChatRequest(
    val model: String = "auto",
    val messages: List<ChatMessage>,
    val stream: Boolean = false,
    val temperature: Double? = null,
    val topP: Double? = null,
    val maxTokens: Int? = null,
    val stop: List<String> = emptyList(),
    val seed: Int? = null,
    /**
     * Solo para el modelo local: false pide a los modelos que razonan (Qwen3) que
     * respondan sin pensar antes, mucho más rápido en el móvil. No se envía a la nube.
     */
    val localThinking: Boolean? = null,
) {
    companion object {
        /** Lee el JSON de una petición OpenAI. Acepta contenido como texto o lista de partes. */
        fun fromJson(o: JSONObject): ChatRequest {
            val arr = o.optJSONArray("messages") ?: throw IllegalArgumentException("falta 'messages'")
            val messages = (0 until arr.length()).map { i ->
                val m = arr.getJSONObject(i)
                ChatMessage(m.optString("role", "user"), contentText(m.opt("content")))
            }
            if (messages.isEmpty()) throw IllegalArgumentException("'messages' está vacío")
            val stop = when (val s = o.opt("stop")) {
                is String -> listOf(s)
                is JSONArray -> (0 until s.length()).map { s.getString(it) }
                else -> emptyList()
            }
            val maxTokens = when {
                o.has("max_completion_tokens") && !o.isNull("max_completion_tokens") -> o.getInt("max_completion_tokens")
                o.has("max_tokens") && !o.isNull("max_tokens") -> o.getInt("max_tokens")
                else -> null
            }
            return ChatRequest(
                model = o.optString("model", "auto").ifEmpty { "auto" },
                messages = messages,
                stream = o.optBoolean("stream", false),
                temperature = if (o.has("temperature") && !o.isNull("temperature")) o.getDouble("temperature") else null,
                topP = if (o.has("top_p") && !o.isNull("top_p")) o.getDouble("top_p") else null,
                maxTokens = maxTokens,
                stop = stop,
                seed = if (o.has("seed") && !o.isNull("seed")) o.getInt("seed") else null,
            )
        }

        private fun contentText(c: Any?): String = when (c) {
            null, JSONObject.NULL -> ""
            is String -> c
            is JSONArray -> (0 until c.length()).mapNotNull { i ->
                val part = c.optJSONObject(i)
                if (part != null && part.optString("type") == "text") part.optString("text") else null
            }.joinToString("\n")
            else -> c.toString()
        }
    }

    /** JSON para reenviar la petición a un proveedor compatible con OpenAI. */
    fun toJson(modelId: String, stream: Boolean): JSONObject {
        val o = JSONObject().put("model", modelId).put("stream", stream)
        o.put("messages", JSONArray().apply {
            messages.forEach { put(JSONObject().put("role", it.role).put("content", it.content)) }
        })
        temperature?.let { o.put("temperature", it) }
        topP?.let { o.put("top_p", it) }
        maxTokens?.let { o.put("max_tokens", it) }
        if (stop.isNotEmpty()) o.put("stop", JSONArray(stop))
        seed?.let { o.put("seed", it) }
        return o
    }
}

/** Resultado de una respuesta completa. */
data class ChatResult(
    val text: String,
    val provider: String,
    val model: String,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val finishReason: String = "stop",
)

/** Recibe la respuesta en streaming. Devolver false cancela la generación. */
fun interface TokenSink {
    fun onToken(text: String): Boolean
}
