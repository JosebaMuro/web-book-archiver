package com.webbookarchiver.core.llm

import org.json.JSONArray
import org.json.JSONObject

/**
 * Mensaje de chat en formato OpenAI. [images] son rutas de archivos de imagen
 * (PNG, JPEG, WebP…) que solo ve el modelo local con visión; a los proveedores
 * de la nube se envía solo el texto.
 */
data class ChatMessage(val role: String, val content: String, val images: List<String> = emptyList())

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
    /**
     * Tokens máximos de razonamiento cuando el modelo local piensa (Gemma 4 con
     * LiteRT-LM lo respeta; llama.cpp no). null = el valor por defecto del motor.
     */
    val thinkingBudget: Int? = null,
) {
    val hasImages: Boolean get() = messages.any { it.images.isNotEmpty() }

    companion object {
        /** Lee el JSON de una petición OpenAI. Acepta contenido como texto o lista de partes. */
        fun fromJson(o: JSONObject): ChatRequest {
            val arr = o.optJSONArray("messages") ?: throw IllegalArgumentException("falta 'messages'")
            val messages = (0 until arr.length()).map { i ->
                val m = arr.getJSONObject(i)
                ChatMessage(m.optString("role", "user"), contentText(m.opt("content")), contentImages(m.opt("content")))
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

        /**
         * Imágenes de un mensaje OpenAI ({"type":"image_url","image_url":{"url":"data:…"}}).
         * Las "data:" se guardan en archivos temporales; las rutas locales se aceptan tal cual.
         */
        private fun contentImages(c: Any?): List<String> {
            if (c !is JSONArray) return emptyList()
            val out = mutableListOf<String>()
            for (i in 0 until c.length()) {
                val part = c.optJSONObject(i) ?: continue
                if (part.optString("type") != "image_url") continue
                val url = part.optJSONObject("image_url")?.optString("url") ?: part.optString("image_url")
                when {
                    url.startsWith("data:") && url.contains(";base64,") -> {
                        val ext = url.substringAfter("data:image/", "png").substringBefore(';').take(5).ifEmpty { "png" }
                        val bytes = java.util.Base64.getDecoder().decode(url.substringAfter(";base64,"))
                        val f = java.io.File.createTempFile("wba-img", ".$ext")
                        f.deleteOnExit()
                        f.writeBytes(bytes)
                        out += f.absolutePath
                    }
                    url.startsWith("file://") -> out += url.removePrefix("file://")
                    url.startsWith("/") -> out += url
                }
            }
            return out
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
    /** Razonamiento del modelo (si lo da aparte de la respuesta), para mostrarlo o depurar. */
    val reasoning: String? = null,
)

/** Recibe la respuesta en streaming. Devolver false cancela la generación. */
fun interface TokenSink {
    fun onToken(text: String): Boolean
}
