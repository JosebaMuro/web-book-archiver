package com.webbookarchiver.core.llm

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Modelo GGUF cargado en memoria y ejecutado con llama.cpp en el propio dispositivo.
 * Solo admite una generación a la vez (las peticiones concurrentes esperan turno).
 */
class LocalModel private constructor(
    val file: File,
    private var handle: Long,
    val contextSize: Int,
) : AutoCloseable {

    companion object {
        /** Plantilla ChatML (Qwen y muchos otros) para modelos sin plantilla propia. */
        private fun chatMl(messages: List<ChatMessage>): String = buildString {
            messages.forEach { append("<|im_start|>").append(it.role).append('\n').append(it.content).append("<|im_end|>\n") }
            append("<|im_start|>assistant\n")
        }

        fun load(file: File, contextSize: Int = 4096, threads: Int = defaultThreads(), backendDir: String? = null): LocalModel {
            require(file.isFile) { "No existe el modelo ${file.path}" }
            LlamaNative.ensureLoaded(backendDir)
            val h = LlamaNative.nativeLoad(file.absolutePath, contextSize, threads)
            return LocalModel(file, h, LlamaNative.nativeContextSize(h))
        }

        /** Núcleos "grandes" aproximados: la mitad de los disponibles, entre 2 y 6. */
        fun defaultThreads(): Int = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 6)
    }

    private val busy = Object()
    private val cancelRequested = AtomicBoolean(false)

    val name: String get() = file.name.removeSuffix(".gguf")

    /** Interrumpe la generación en curso (si la hay). */
    fun cancel() = cancelRequested.set(true)

    fun formatPrompt(messages: List<ChatMessage>): String {
        check(handle != 0L) { "modelo cerrado" }
        val roles = messages.map { it.role }.toTypedArray()
        val contents = messages.map { it.content.toByteArray(Charsets.UTF_8) }.toTypedArray()
        val native = LlamaNative.nativeApplyTemplate(handle, roles, contents, true)
        return native?.toString(Charsets.UTF_8) ?: chatMl(messages)
    }

    fun countTokens(text: String): Int = LlamaNative.nativeCountTokens(handle, text.toByteArray(Charsets.UTF_8))

    /**
     * Genera la respuesta a [request]. Si se pasa [sink], el texto llega en streaming.
     * Las secuencias de parada de la petición se aplican aquí.
     */
    fun chat(request: ChatRequest, sink: TokenSink? = null): ChatResult = synchronized(busy) {
        check(handle != 0L) { "modelo cerrado" }
        cancelRequested.set(false)
        val prompt = formatPrompt(messagesFor(request))
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val pending = ByteArrayOutputStream()
        val full = StringBuilder()
        var emitted = 0 // caracteres de [full] ya enviados al sink
        var promptTokens = 0
        var stoppedBySeq = false
        var stoppedBySink = false
        val maxStop = request.stop.maxOfOrNull { it.length } ?: 0

        fun flush(final: Boolean) {
            // Retiene el final del texto por si es el comienzo de una secuencia de parada.
            val safeEnd = if (final) full.length else maxOf(emitted, full.length - maxOf(0, maxStop - 1))
            if (sink != null && safeEnd > emitted) {
                if (!sink.onToken(full.substring(emitted, safeEnd))) stoppedBySink = true
                emitted = safeEnd
            }
        }

        val cb = object : NativeGenerationCallback {
            override fun onPromptTokens(count: Int) { promptTokens = count }
            override fun onPiece(bytes: ByteArray): Boolean {
                pending.write(bytes)
                val buf = ByteBuffer.wrap(pending.toByteArray())
                val out = CharBuffer.allocate(buf.remaining() + 4)
                decoder.decode(buf, out, false)
                out.flip()
                full.append(out)
                pending.reset()
                if (buf.hasRemaining()) pending.write(buf.array(), buf.position(), buf.remaining())
                if (request.stop.isNotEmpty()) {
                    val from = maxOf(0, full.length - out.length - maxStop)
                    for (s in request.stop) {
                        val idx = full.indexOf(s, from)
                        if (s.isNotEmpty() && idx >= 0) {
                            full.setLength(idx)
                            stoppedBySeq = true
                            return false
                        }
                    }
                }
                flush(false)
                return !stoppedBySink && !cancelRequested.get()
            }
        }
        val maxTokens = (request.maxTokens ?: 1024).coerceIn(1, contextSize)
        val n = LlamaNative.nativeGenerate(
            handle, prompt.toByteArray(Charsets.UTF_8), maxTokens,
            (request.temperature ?: 0.7).toFloat(), (request.topP ?: 0.95).toFloat(), 40, 0.05f, 1.1f,
            request.seed ?: -1, cb,
        )
        if (pending.size() > 0) full.append(String(pending.toByteArray(), Charsets.UTF_8))
        flush(true)
        val generated = kotlin.math.abs(n)
        val finish = when {
            stoppedBySeq -> "stop"
            n < 0 || generated >= maxTokens -> "length"
            else -> "stop"
        }
        ChatResult(full.toString(), "local", name, promptTokens, generated, finish)
    }

    /** Qwen3 entiende "/no_think" al final del mensaje del usuario para no razonar. */
    private fun messagesFor(request: ChatRequest): List<ChatMessage> {
        if (request.localThinking != false || !name.contains("qwen3", ignoreCase = true)) return request.messages
        val i = request.messages.indexOfLast { it.role == "user" }
        if (i < 0) return request.messages
        return request.messages.toMutableList().also { it[i] = it[i].copy(content = it[i].content + " /no_think") }
    }

    override fun close() {
        synchronized(busy) {
            if (handle != 0L) {
                LlamaNative.nativeFree(handle)
                handle = 0L
            }
        }
    }
}
