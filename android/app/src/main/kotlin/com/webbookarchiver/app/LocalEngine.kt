package com.webbookarchiver.app

import android.os.Build
import com.webbookarchiver.core.llm.ChatRequest
import com.webbookarchiver.core.llm.ChatResult
import com.webbookarchiver.core.llm.LazyLocalModel
import com.webbookarchiver.core.llm.LocalModelProvider
import com.webbookarchiver.core.llm.ModelCatalog
import com.webbookarchiver.core.llm.ModelEntry
import com.webbookarchiver.core.llm.ProviderException
import com.webbookarchiver.core.llm.TokenSink
import java.io.File

/**
 * Modelo local de la app: elige el motor según el archivo activo.
 *  - .gguf → llama.cpp en la CPU ([LazyLocalModel]).
 *  - .litertlm → LiteRT-LM en la GPU/NPU ([LiteRtModel]), con visión.
 * Carga el modelo en la primera petición y lo mantiene hasta [unload].
 */
class LocalEngine(
    private val currentFile: () -> File?,
    private val llama: LazyLocalModel,
    private val contextSize: () -> Int,
    private val accelerator: () -> String,
    private val nativeLibDir: String,
    private val cacheDir: String,
    private val log: (String) -> Unit,
) : LocalModelProvider {
    private val lock = Any()
    @Volatile private var lite: LiteRtModel? = null

    private fun isLiteRt(f: File?) = f != null && ModelCatalog.engineOf(f.name) == ModelEntry.ENGINE_LITERT

    override fun availableModelName(): String? =
        currentFile()?.takeIf { it.isFile }?.name?.removeSuffix(".gguf")?.removeSuffix(".litertlm")

    override fun supportsVision(): Boolean {
        val f = currentFile()?.takeIf { it.isFile } ?: return false
        return isLiteRt(f) && (ModelCatalog.byFileName(f.name)?.vision ?: f.name.contains("gemma", ignoreCase = true))
    }

    val isLoaded: Boolean get() = lite != null || llama.isLoaded

    /** Acelerador en uso ("GPU", "NPU", "CPU") o null si no hay nada cargado. */
    val acceleratorInUse: String? get() = lite?.accelerator ?: if (llama.isLoaded) "CPU" else null

    private fun liteRt(f: File): LiteRtModel = synchronized(lock) {
        val ctx = contextSize()
        lite?.let { if (it.file.path == f.path && it.contextSize == ctx) return it }
        unloadLocked()
        val t0 = System.currentTimeMillis()
        val m = try {
            LiteRtModel.load(f, ctx, accelerator(), nativeLibDir, cacheDir, log)
        } catch (e: Throwable) {
            throw ProviderException("local", 0, e.message ?: "no se pudo cargar el modelo")
        }
        log("Modelo cargado en ${(System.currentTimeMillis() - t0) / 1000.0} s (${m.accelerator})")
        lite = m
        m
    }

    override fun chat(request: ChatRequest, sink: TokenSink?): ChatResult {
        val f = currentFile()?.takeIf { it.isFile } ?: throw ProviderException("local", 0, "no hay modelo local descargado")
        return if (isLiteRt(f)) {
            llama.unload()
            liteRt(f).chat(request, sink)
        } else {
            synchronized(lock) { unloadLocked() }
            // llama.cpp no ve imágenes: se quitan para no confundir al modelo.
            val textOnly = if (request.hasImages) request.copy(messages = request.messages.map { it.copy(images = emptyList()) }) else request
            llama.chat(textOnly, sink)
        }
    }

    fun cancel() {
        lite?.cancel()
        llama.cancel()
    }

    fun unload() {
        synchronized(lock) { unloadLocked() }
        llama.unload()
    }

    private fun unloadLocked() {
        lite?.close()
        lite = null
    }

    companion object {
        /** Nombre comercial del chip ("Tensor G4", "SM8650"…) para elegir modelo y acelerador. */
        fun chip(): String {
            val soc = if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}".trim() else ""
            return soc.ifBlank { Build.HARDWARE ?: "" }
        }

        /** Descripción para el usuario: "Google Tensor G4 (GPU Mali)", "Snapdragon (SM8650, GPU Adreno)"… */
        fun chipLabel(): String {
            val c = chip()
            return when {
                c.contains("Tensor G5", true) || c.contains("Tensor G6", true) -> "Google $c · GPU y NPU (TPU)"
                // G1-G4: Google no publica Gemma 4 compilado para su NPU; Gemma 4 va en la GPU (Mali).
                c.contains("Tensor", true) || c.contains("Google", true) -> "Google $c · GPU Mali (Gemma 4 en GPU)"
                c.contains("SM8", true) || c.contains("QTI", true) || c.contains("Qualcomm", true) -> "Snapdragon ($c) · GPU Adreno"
                c.isNotBlank() -> c
                else -> "desconocido"
            }
        }
    }
}
