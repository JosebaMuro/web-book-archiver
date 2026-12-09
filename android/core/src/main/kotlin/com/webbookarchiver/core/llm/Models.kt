package com.webbookarchiver.core.llm

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Modelo GGUF recomendado para el móvil (se descarga al usarlo por primera vez). */
data class ModelEntry(
    val id: String,
    val name: String,
    val description: String,
    val url: String,
    val fileName: String,
    val sizeBytes: Long,
    /** SHA-256 publicado por Hugging Face (LFS), para comprobar la descarga. */
    val sha256: String?,
    /** RAM aproximada que necesita el móvil (MB). */
    val minRamMb: Int,
    val license: String,
    /** Capacidad de razonamiento orientativa (0-100) con la que se ordena la lista. */
    val reasoning: Int = 0,
    /** Piensa antes de responder (más lento, mejor comprensión). */
    val thinking: Boolean = false,
    /** Motor que lo ejecuta: llama.cpp (GGUF, CPU) o LiteRT-LM (.litertlm, GPU/NPU). */
    val engine: String = ENGINE_LLAMA,
    /** Entiende imágenes. */
    val vision: Boolean = false,
    /** Compilado para la NPU de un chip concreto (p. ej. "Tensor G5"); null = cualquier móvil. */
    val npuChip: String? = null,
) {
    companion object {
        const val ENGINE_LLAMA = "llama.cpp"
        const val ENGINE_LITERT = "LiteRT-LM"
    }
}

object ModelCatalog {
    private fun hf(repo: String, file: String) = "https://huggingface.co/$repo/resolve/main/$file?download=true"

    // Tamaños y SHA-256 comprobados en la API de Hugging Face (dic. 2026).
    // La lista se muestra ordenada por capacidad de razonamiento.
    val ALL = listOf(
        // Gemma 4 en el formato propio de LiteRT-LM (.litertlm). La variante "-gpu"
        // es la optimizada para la GPU de los móviles (Tensor: Mali/PowerVR; Snapdragon:
        // Adreno). Entienden texto, imágenes y audio y pueden pensar antes de responder.
        ModelEntry(
            "gemma4-e4b", "Gemma 4 E4B · visión · razona · GPU",
            "Predeterminado. El 4B con mejor razonamiento: lee imágenes y capturas, piensa antes de responder " +
                "y va acelerado en la GPU (Google Tensor, Snapdragon 8 Gen). Necesita 8 GB de RAM.",
            hf("litert-community/gemma-4-E4B-it-litert-lm", "gemma-4-E4B-it-gpu.litertlm"),
            "gemma-4-E4B-it-gpu.litertlm", 3_310_938_740,
            "ea168f5a601b543e02712f9381f26b06ddc7d4cbe2406410387c82d69b995a60", 7168, "Apache-2.0",
            reasoning = 80, thinking = true, engine = ModelEntry.ENGINE_LITERT, vision = true,
        ),
        ModelEntry(
            "gemma4-e2b", "Gemma 4 E2B · visión · razona · GPU",
            "Versión ligera de Gemma 4 para móviles con 6 GB de RAM: también lee imágenes y razona.",
            hf("litert-community/gemma-4-E2B-it-litert-lm", "gemma-4-E2B-it-gpu.litertlm"),
            "gemma-4-E2B-it-gpu.litertlm", 2_340_870_772,
            "d3cfec6ae2e027a994e51366d44dbf522ec7531a4a35fbbfcd3e9cc9b927afc1", 5120, "Apache-2.0",
            reasoning = 66, thinking = true, engine = ModelEntry.ENGINE_LITERT, vision = true,
        ),
        ModelEntry(
            "gemma4-e2b-tensor-g5", "Gemma 4 E2B · NPU Tensor G5 (Pixel 10)",
            "Compilado para la NPU (TPU) del Google Tensor G5. Experimental: si la NPU no arranca se usa la GPU.",
            hf("litert-community/gemma-4-E2B-it-litert-lm", "gemma-4-E2B-it_Google_Tensor_G5.litertlm"),
            "gemma-4-E2B-it_Google_Tensor_G5.litertlm", 3_206_299_658,
            "72d056066f34362adcecf6b76995de67ad899f6f33dfe9079593c1acd2984191", 5120, "Apache-2.0",
            reasoning = 65, thinking = true, engine = ModelEntry.ENGINE_LITERT, vision = true, npuChip = "Tensor G5",
        ),
        ModelEntry(
            "gemma4-e2b-tensor-g6", "Gemma 4 E2B · NPU Tensor G6",
            "Compilado para la NPU (TPU) del Google Tensor G6. Experimental: si la NPU no arranca se usa la GPU.",
            hf("litert-community/gemma-4-E2B-it-litert-lm", "gemma-4-E2B-it_Google_Tensor_G6.litertlm"),
            "gemma-4-E2B-it_Google_Tensor_G6.litertlm", 3_453_960_202,
            "d6cbe8d625f4965a8c32565f65ae774d19598d0d967a4c2101a7e04988daaf58", 5120, "Apache-2.0",
            reasoning = 65, thinking = true, engine = ModelEntry.ENGINE_LITERT, vision = true, npuChip = "Tensor G6",
        ),
        ModelEntry(
            "qwen3-1.7b", "Qwen3 1.7B (Q4_K_M) · razona",
            "Recomendado para comprender: piensa antes de responder (más lento). Buen español.",
            hf("unsloth/Qwen3-1.7B-GGUF", "Qwen3-1.7B-Q4_K_M.gguf"),
            "Qwen3-1.7B-Q4_K_M.gguf", 1_107_409_472,
            "b139949c5bd74937ad8ed8c8cf3d9ffb1e99c866c823204dc42c0d91fa181897", 3072, "Apache-2.0",
            reasoning = 60, thinking = true,
        ),
        ModelEntry(
            "qwen2.5-0.5b", "Qwen2.5 0.5B Instruct (Q4_K_M)",
            "El más ligero y rápido. Útil para resúmenes cortos y pruebas; respuestas sencillas.",
            hf("bartowski/Qwen2.5-0.5B-Instruct-GGUF", "Qwen2.5-0.5B-Instruct-Q4_K_M.gguf"),
            "Qwen2.5-0.5B-Instruct-Q4_K_M.gguf", 397_808_192,
            "6eb923e7d26e9cea28811e1a8e852009b21242fb157b26149d3b188f3a8c8653", 2048, "Apache-2.0",
            reasoning = 15,
        ),
        ModelEntry(
            "qwen2.5-1.5b", "Qwen2.5 1.5B Instruct (Q4_K_M)",
            "Rápido y equilibrado; escribe bien en español. Responde sin pensar antes.",
            hf("bartowski/Qwen2.5-1.5B-Instruct-GGUF", "Qwen2.5-1.5B-Instruct-Q4_K_M.gguf"),
            "Qwen2.5-1.5B-Instruct-Q4_K_M.gguf", 986_048_768,
            "1adf0b11065d8ad2e8123ea110d1ec956dab4ab038eab665614adba04b6c3370", 3072, "Apache-2.0",
            reasoning = 35,
        ),
        ModelEntry(
            "llama3.2-1b", "Llama 3.2 1B Instruct (Q4_K_M)",
            "Modelo pequeño de Meta, multilingüe.",
            hf("bartowski/Llama-3.2-1B-Instruct-GGUF", "Llama-3.2-1B-Instruct-Q4_K_M.gguf"),
            "Llama-3.2-1B-Instruct-Q4_K_M.gguf", 807_694_464,
            "6f85a640a97cf2bf5b8e764087b1e83da0fdb51d7c9fab7d0fece9385611df83", 3072, "Llama 3.2 Community License",
            reasoning = 25,
        ),
        ModelEntry(
            "gemma3-1b", "Gemma 3 1B IT (Q4_K_M)",
            "Modelo pequeño de Google.",
            hf("unsloth/gemma-3-1b-it-GGUF", "gemma-3-1b-it-Q4_K_M.gguf"),
            "gemma-3-1b-it-Q4_K_M.gguf", 806_058_272,
            "8270790f3ab69fdfe860b7b64008d9a19986d8df7e407bb018184caa08798ebd", 3072, "Gemma Terms of Use",
            reasoning = 28,
        ),
        ModelEntry(
            "llama3.2-3b", "Llama 3.2 3B Instruct (Q4_K_M)",
            "Más capaz, pero lento: solo para móviles con 6 GB de RAM o más.",
            hf("bartowski/Llama-3.2-3B-Instruct-GGUF", "Llama-3.2-3B-Instruct-Q4_K_M.gguf"),
            "Llama-3.2-3B-Instruct-Q4_K_M.gguf", 2_019_377_696,
            "6c1a2b41161032677be168d354123594c0e6e67d2b9227c84f296ad037c728ff", 6144, "Llama 3.2 Community License",
            reasoning = 45,
        ),
    )

    /** Ordenados de mejor a peor razonamiento. */
    val BY_REASONING: List<ModelEntry> get() = ALL.sortedByDescending { it.reasoning }

    /** Modelo predeterminado (el 4B con mejor razonamiento y visión). */
    const val DEFAULT_ID = "gemma4-e4b"

    fun byId(id: String) = ALL.firstOrNull { it.id == id }
    fun byFileName(name: String) = ALL.firstOrNull { it.fileName == name }

    /** Modelos que tiene sentido ofrecer en este móvil (los de NPU, solo en su chip). */
    fun forDevice(chip: String?): List<ModelEntry> =
        BY_REASONING.filter { it.npuChip == null || (chip != null && chip.contains(it.npuChip, ignoreCase = true)) }

    /**
     * El mejor modelo para este móvil: el de más razonamiento que cabe en la RAM,
     * con prioridad para Gemma 4 E4B (visión y GPU).
     */
    fun recommended(chip: String?, ramMb: Long): ModelEntry {
        val fits = forDevice(chip).filter { it.npuChip == null && it.minRamMb <= ramMb }
        return fits.firstOrNull() ?: ALL.first { it.id == "qwen2.5-0.5b" }
    }

    /** Archivos de modelo que reconoce la app. */
    fun isModelFile(name: String) = name.endsWith(".gguf") || name.endsWith(".litertlm")
    fun engineOf(name: String) = if (name.endsWith(".litertlm")) ModelEntry.ENGINE_LITERT else ModelEntry.ENGINE_LLAMA
}

/** Progreso de una descarga. [total] es -1 si no se conoce. */
fun interface DownloadProgress {
    fun onProgress(done: Long, total: Long)
}

/**
 * Descarga reanudable: escribe en "<destino>.part" y, si se corta, continúa con
 * una cabecera Range. Al terminar comprueba tamaño y SHA-256 y renombra.
 */
class ModelDownloader(private val connectTimeoutMs: Int = 20000, private val readTimeoutMs: Int = 60000) {
    @Volatile private var cancelled = false
    fun cancel() { cancelled = true }

    fun download(
        url: String,
        dest: File,
        expectedSize: Long? = null,
        sha256: String? = null,
        progress: DownloadProgress? = null,
    ): File {
        cancelled = false
        dest.parentFile?.mkdirs()
        val part = File(dest.path + ".part")
        var attempt = 0
        while (true) {
            try {
                fetch(url, part, expectedSize, progress)
                break
            } catch (e: IOException) {
                if (cancelled || e is CancelledException) throw CancelledException()
                if (++attempt >= 5 || e.message?.startsWith("HTTP 4") == true) throw e
                Thread.sleep(2000L * attempt)
            }
        }
        if (expectedSize != null && part.length() != expectedSize) {
            throw IOException("tamaño inesperado: ${part.length()} en vez de $expectedSize")
        }
        if (sha256 != null) {
            val got = sha256Of(part)
            if (!got.equals(sha256, ignoreCase = true)) {
                part.delete()
                throw IOException("el archivo descargado está dañado (SHA-256 no coincide); vuelve a descargarlo")
            }
        }
        if (dest.exists()) dest.delete()
        if (!part.renameTo(dest)) throw IOException("no se pudo guardar ${dest.name}")
        return dest
    }

    class CancelledException : IOException("descarga cancelada")

    private fun fetch(url: String, part: File, expectedSize: Long?, progress: DownloadProgress?) {
        var current = URL(url)
        var redirects = 0
        val have = if (part.exists()) part.length() else 0L
        if (expectedSize != null && have == expectedSize) return
        while (true) {
            val conn = (current.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                setRequestProperty("User-Agent", "WebBookArchiver-LLM/1.2")
                if (have > 0) setRequestProperty("Range", "bytes=$have-")
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: throw IOException("redirección sin destino")
                    current = URL(current, loc)
                    if (++redirects > 10) throw IOException("demasiadas redirecciones")
                    continue
                }
                if (code == 416 && expectedSize != null && have == expectedSize) return
                if (code != 200 && code != 206) throw IOException("HTTP $code al descargar")
                val append = code == 206 && have > 0
                val length = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                val total = expectedSize ?: if (length >= 0) (if (append) have + length else length) else -1L
                RandomAccessFile(part, "rw").use { raf ->
                    var done = if (append) have else 0L
                    raf.setLength(done)
                    raf.seek(done)
                    val buf = ByteArray(256 * 1024)
                    var lastReport = 0L
                    conn.inputStream.use { input ->
                        while (true) {
                            if (cancelled) throw CancelledException()
                            val n = input.read(buf)
                            if (n < 0) break
                            raf.write(buf, 0, n)
                            done += n
                            if (progress != null && (done - lastReport > 1_000_000 || done == total)) {
                                lastReport = done
                                progress.onProgress(done, total)
                            }
                        }
                    }
                    progress?.onProgress(done, total)
                    if (total > 0 && done < total) throw IOException("conexión cortada ($done de $total bytes)")
                }
                return
            } finally {
                conn.disconnect()
            }
        }
    }

    companion object {
        fun sha256Of(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { input ->
                val buf = ByteArray(1 shl 20)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        /** Comprueba la cabecera mágica "GGUF". */
        fun isGguf(f: File): Boolean = try {
            f.inputStream().use { val b = ByteArray(4); it.read(b) == 4 && String(b, Charsets.US_ASCII) == "GGUF" }
        } catch (_: IOException) {
            false
        }
    }
}

/**
 * Modelo local cargado bajo demanda: se carga en la primera petición y se queda
 * en memoria hasta [unload] (o hasta que se elija otro archivo).
 */
class LazyLocalModel(
    private val currentFile: () -> File?,
    private val contextSize: () -> Int = { 4096 },
    private val threads: () -> Int = { LocalModel.defaultThreads() },
    private val backendDir: String? = null,
    private val log: (String) -> Unit = {},
) : LocalModelProvider {
    @Volatile private var loaded: LocalModel? = null
    private var loadedPath: String? = null
    private var loadedCtx = 0
    private val lock = Any()

    override fun availableModelName(): String? =
        currentFile()?.takeIf { it.isFile }?.name?.removeSuffix(".gguf")

    // Sin bloqueo: la interfaz lo consulta mientras otro hilo carga el modelo.
    val isLoaded: Boolean get() = loaded != null

    fun get(): LocalModel = synchronized(lock) {
        val f = currentFile()?.takeIf { it.isFile } ?: throw ProviderException("local", 0, "no hay modelo local descargado")
        val ctx = contextSize()
        loaded?.let { if (loadedPath == f.path && loadedCtx == ctx) return it }
        unloadLocked()
        log("Cargando ${f.name}…")
        val t0 = System.currentTimeMillis()
        val m = try {
            LocalModel.load(f, ctx, threads(), backendDir)
        } catch (e: Throwable) {
            throw ProviderException("local", 0, e.message ?: "no se pudo cargar el modelo")
        }
        log("Modelo cargado en ${(System.currentTimeMillis() - t0) / 1000.0} s")
        loaded = m; loadedPath = f.path; loadedCtx = ctx
        m
    }

    override fun chat(request: ChatRequest, sink: TokenSink?): ChatResult = get().chat(request, sink)

    fun cancel() = loaded?.cancel()

    fun unload() = synchronized(lock) { unloadLocked() }

    private fun unloadLocked() {
        loaded?.close()
        loaded = null; loadedPath = null
    }
}
