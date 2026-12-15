package com.webbookarchiver.app

import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.webbookarchiver.core.llm.ApiServer
import com.webbookarchiver.core.llm.ImageRouter
import com.webbookarchiver.core.llm.LocalImageEngine
import com.webbookarchiver.core.llm.LazyLocalModel
import com.webbookarchiver.core.llm.LocalModel
import com.webbookarchiver.core.llm.ModelCatalog
import com.webbookarchiver.core.llm.ModelDownloader
import com.webbookarchiver.core.llm.ModelEntry
import com.webbookarchiver.core.llm.Router
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Motor de IA de la app (uno por proceso): enrutador, modelo local, servidor
 * API y descargas. La pantalla "IA" y los servicios lo comparten.
 */
object AiEngine {
    interface Listener {
        fun onAiChanged() {}
        fun onAiLog(line: String) {}
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()
    fun addListener(l: Listener) = listeners.add(l)
    fun removeListener(l: Listener) = listeners.remove(l)
    fun changed() = main.post { listeners.forEach { it.onAiChanged() } }
    fun log(line: String) = main.post { listeners.forEach { it.onAiLog(line) } }

    @Volatile private var appContext: Context? = null
    lateinit var config: AiConfig
        private set
    lateinit var local: LocalEngine
        private set
    lateinit var router: Router
        private set
    /** Imágenes (poses de los avatares de Infinito Avatares): motor local, FreeLLMAPI o Gemini. */
    lateinit var images: ImageRouter
        private set
    /** Motor local de imágenes (stable-diffusion.cpp del APK o tu servidor local). */
    lateinit var localImages: SdLocalEngine
        private set

    @Synchronized
    fun init(context: Context): AiEngine {
        if (appContext != null) return this
        val app = context.applicationContext
        appContext = app
        config = AiConfig(app)
        val llama = LazyLocalModel(
            currentFile = { activeModel() },
            contextSize = { config.contextSize },
            threads = { config.threads.takeIf { it > 0 } ?: LocalModel.defaultThreads() },
            // llama.cpp carga aquí las variantes de CPU (libggml-cpu-*.so) que van en el APK.
            backendDir = app.applicationInfo.nativeLibraryDir,
            log = { log("[IA] $it") },
        )
        local = LocalEngine(
            currentFile = { activeModel() },
            llama = llama,
            contextSize = { config.contextSize },
            accelerator = { config.accelerator },
            // LiteRT-LM busca aquí las bibliotecas de la NPU y del acelerador GPU.
            nativeLibDir = app.applicationInfo.nativeLibraryDir,
            cacheDir = app.cacheDir.path,
            log = { log("[IA] $it") },
        )
        router = Router(config, local)
        val sd = SdLocalEngine(app, config)
        localImages = sd
        images = ImageRouter(config, sd, preferLocal = { config.imagesPreferLocal })
        return this
    }

    fun modelsDir(): File {
        val ctx = appContext!!
        return File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "modelos").apply { mkdirs() }
    }

    fun downloadedModels(): List<File> =
        modelsDir().listFiles { f -> f.isFile && ModelCatalog.isModelFile(f.name) }?.sortedBy { it.name }.orEmpty()

    fun activeModel(): File? {
        val name = config.activeModelFile ?: return null
        return File(modelsDir(), name).takeIf { it.isFile }
    }

    fun setActiveModel(f: File?) {
        config.activeModelFile = f?.name
        Thread { local.unload() }.start()
        changed()
    }

    /** RAM total del dispositivo en MB (para avisar si un modelo no cabe). */
    fun totalRamMb(): Long {
        val am = appContext!!.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return mi.totalMem / (1024 * 1024)
    }

    // ------------------------------------------------------------ servidor API
    @Volatile var server: ApiServer? = null
        private set
    @Volatile var serverError: String? = null
        private set

    @Synchronized
    fun startServer(): Boolean {
        if (server?.isRunning == true) return true
        return try {
            val s = ApiServer(router, config.apiToken, config.apiPort, config.apiLan, { log("[API] $it") }, images)
            s.start()
            server = s
            serverError = null
            true
        } catch (e: Exception) {
            serverError = "No se pudo abrir el puerto ${config.apiPort}: ${e.message}"
            log("[API] $serverError")
            false
        } finally {
            changed()
        }
    }

    @Synchronized
    fun stopServer() {
        server?.stop()
        server = null
        changed()
    }

    val serverRunning: Boolean get() = server?.isRunning == true

    // ------------------------------------------------------------ descargas
    class Download(val entry: ModelEntry?, val url: String, val fileName: String) {
        @Volatile var done = 0L
        @Volatile var total = -1L
        @Volatile var error: String? = null
        @Volatile var finished = false
        val downloader = ModelDownloader()
    }

    @Volatile var download: Download? = null

    val downloading: Boolean get() = download?.let { !it.finished } == true
}
