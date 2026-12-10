package com.webbookarchiver.app

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Channel
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.LogSeverity
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import com.webbookarchiver.core.llm.ChatMessage
import com.webbookarchiver.core.llm.ChatRequest
import com.webbookarchiver.core.llm.ChatResult
import com.webbookarchiver.core.llm.ProviderException
import com.webbookarchiver.core.llm.TokenSink
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Motor LiteRT-LM de Google para los modelos .litertlm (Gemma 4): usa la GPU del
 * móvil (Google Tensor: Mali o PowerVR; Snapdragon 8 Gen: Adreno, con OpenCL) o
 * la NPU si el modelo está compilado para ese chip, y la CPU como último recurso.
 * Entiende imágenes y deja el razonamiento aparte (canal "thought").
 */
class LiteRtModel private constructor(
    val file: File,
    private val engine: Engine,
    /** Acelerador con el que arrancó: "NPU", "GPU" o "CPU". */
    val accelerator: String,
    val contextSize: Int,
    /** Copias reducidas de las imágenes que se pasan al modelo de visión. */
    private val visionDir: File,
) : AutoCloseable {

    companion object {
        /** Marcas con las que Gemma 4 rodea su razonamiento (ver su chat_template.jinja). */
        private val THOUGHT = Channel("thought", "<|channel>", "<channel|>")

        /**
         * Carga el modelo probando los aceleradores en orden: [preferred] ("auto",
         * "npu", "gpu" o "cpu"). Con "auto": NPU si el archivo es para la NPU de este
         * chip, si no GPU, y si falla CPU.
         */
        fun load(
            file: File, contextSize: Int, preferred: String, nativeLibDir: String, cacheDir: String,
            log: (String) -> Unit,
        ): LiteRtModel {
            require(file.isFile) { "No existe el modelo ${file.path}" }
            Engine.setNativeMinLogSeverity(LogSeverity.ERROR)
            val npuFile = Regex("Tensor|Qualcomm|NPU", RegexOption.IGNORE_CASE).containsMatchIn(file.name)
            val order = when (preferred) {
                "cpu" -> listOf("CPU")
                "gpu" -> listOf("GPU", "CPU")
                "npu" -> listOf("NPU", "GPU", "CPU")
                else -> if (npuFile) listOf("NPU", "GPU", "CPU") else listOf("GPU", "CPU")
            }
            val errors = mutableListOf<String>()
            for (acc in order) {
                val backend = when (acc) {
                    "NPU" -> Backend.NPU(nativeLibDir)
                    "GPU" -> Backend.GPU()
                    else -> Backend.CPU()
                }
                // La visión va en la GPU salvo que solo quede la CPU.
                val vision = if (acc == "CPU") Backend.CPU() else Backend.GPU()
                val engine = Engine(
                    EngineConfig(
                        modelPath = file.absolutePath,
                        backend = backend,
                        visionBackend = vision,
                        maxNumTokens = contextSize,
                        cacheDir = cacheDir,
                    ),
                )
                try {
                    log("Iniciando ${file.name} en $acc…")
                    engine.initialize()
                    return LiteRtModel(file, engine, acc, contextSize, File(cacheDir, "vision_reducidas"))
                } catch (e: Throwable) {
                    runCatching { engine.close() }
                    errors += "$acc: ${e.message ?: e.javaClass.simpleName}"
                    log("No se pudo usar $acc (${e.message?.lineSequence()?.firstOrNull()}); probando el siguiente…")
                }
            }
            throw IllegalStateException("No se pudo cargar el modelo: " + errors.joinToString("; "))
        }
    }

    private val busy = Object()
    @Volatile private var current: Conversation? = null

    val name: String get() = file.name.removeSuffix(".litertlm")

    fun cancel() {
        runCatching { current?.cancelProcess() }
    }

    private fun contentsOf(m: ChatMessage): Contents {
        val parts = mutableListOf<Content>()
        // Las imágenes grandes se reducen antes: decodificar una de 8000 px dentro del
        // motor nativo puede gastar cientos de MB y cerrar la app.
        m.images.mapNotNull { MemoryGuard.forVision(visionDir, it) }.forEach { parts += Content.ImageFile(it) }
        parts += Content.Text(m.content)
        return Contents.of(parts)
    }

    /**
     * Responde a [request]: el sistema y los mensajes anteriores van como historia
     * de la conversación y el último mensaje del usuario se envía con sus imágenes.
     */
    fun chat(request: ChatRequest, sink: TokenSink?): ChatResult = synchronized(busy) {
        val msgs = request.messages
        val system = msgs.filter { it.role == "system" }.joinToString("\n\n") { it.content }
        val lastUser = msgs.indexOfLast { it.role == "user" }.takeIf { it >= 0 }
            ?: throw ProviderException("local", 400, "falta un mensaje del usuario")
        val history = msgs.subList(0, lastUser).filter { it.role != "system" }.map {
            if (it.role == "assistant") Message.model(contentsOf(it)) else Message.user(contentsOf(it))
        }
        val think = request.localThinking != false
        val thinking = ThinkingConfig(think, request.thinkingBudget ?: if (think) 1024 else 0)
        val config = ConversationConfig(
            systemInstruction = if (system.isNotBlank()) Contents.of(system) else null,
            initialMessages = history,
            samplerConfig = SamplerConfig(
                topK = 40,
                topP = request.topP ?: 0.95,
                temperature = request.temperature ?: 0.7,
                seed = request.seed ?: 0,
            ),
            channels = listOf(THOUGHT),
            maxOutputToken = (request.maxTokens ?: 1024).coerceIn(1, contextSize),
            thinkingConfig = thinking,
        )
        val answer = StringBuilder()
        val thought = StringBuilder()
        var error: Throwable? = null
        var finish = "stop"
        var stopped = false
        val done = CountDownLatch(1)
        engine.createConversation(config).use { conv ->
            current = conv
            try {
                conv.sendMessageAsync(
                    contentsOf(msgs[lastUser]),
                    object : MessageCallback {
                        override fun onMessage(message: Message) {
                            message.channels["thought"]?.let { thought.append(it) }
                            val piece = message.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                            if (piece.isNotEmpty()) {
                                answer.append(piece)
                                if (sink != null && !stopped && !sink.onToken(piece)) {
                                    stopped = true
                                    conv.cancelProcess()
                                }
                            }
                        }
                        override fun onDone() = done.countDown()
                        override fun onError(throwable: Throwable) {
                            if (!stopped) error = throwable
                            done.countDown()
                        }
                    },
                )
                if (!done.await(15, TimeUnit.MINUTES)) {
                    conv.cancelProcess()
                    finish = "length"
                }
            } finally {
                current = null
            }
            error?.let { throw ProviderException("local", 0, it.message ?: "error del modelo local") }
            if (answer.length >= 4 * (request.maxTokens ?: 1024)) finish = "length"
            ChatResult(
                answer.toString(), "local", name,
                promptTokens = 0, completionTokens = runCatching { conv.getTokenCount() }.getOrDefault(0),
                finishReason = finish,
                reasoning = thought.toString().trim().ifEmpty { null },
            )
        }
    }

    override fun close() {
        synchronized(busy) { runCatching { engine.close() } }
    }
}
