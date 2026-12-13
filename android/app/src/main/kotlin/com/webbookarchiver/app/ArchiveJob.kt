package com.webbookarchiver.app

import android.os.Handler
import android.os.Looper
import com.webbookarchiver.core.CrawlOptions
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Parámetros de un trabajo de archivado (lo que se rellena en la pantalla principal). */
data class JobRequest(
    val options: CrawlOptions,
    val title: String?,
    val engine: String, // "browser" | "static"
    val makeEpub: Boolean,
    val makePdf: Boolean,
    /** Grafo de conocimiento (visor HTML, JSON, GraphML y .zip con los archivos multimedia). */
    val makeGraph: Boolean = false,
    /** Volúmenes de como mucho estos MB (aprox.): EPUB, PDF y grafo de cada uno; 0 = uno solo. */
    val volumeMb: Double = 500.0,
    /** Espacio máximo de la carpeta del archivo (MB), libros incluidos; 0 = sin límite. */
    val storageLimitMb: Double = 5120.0,
    val blockAds: Boolean,
    val ignoreHttpsErrors: Boolean,
    val copyToDownloads: Boolean,
    /** Añadir un resumen con IA al principio de cada capítulo. */
    val aiSummary: Boolean = false,
    val timeoutMs: Int = 25000,
    /** Agente de usuario, avisos de cookies, contenido desplegable, reintentos… */
    val browser: BrowserOptions = BrowserOptions(),
    /** El prefijo de ruta lo puso la app (web de documentación con versiones). */
    val autoPrefix: Boolean = false,
)

/** Fichero generado por un trabajo. */
data class OutputFile(val file: File, val mime: String, val downloadsCopy: Boolean)

/**
 * Estado del trabajo en curso, compartido entre el servicio (que lo ejecuta) y
 * la actividad (que lo muestra). Los avisos a la interfaz llegan siempre por el
 * hilo principal.
 */
object ArchiveJob {

    interface Listener {
        fun onLog(line: String) {}
        fun onStateChanged() {}
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()
    private const val MAX_LOG = 600

    @Volatile var running = false
        private set
    @Volatile var pending: JobRequest? = null
    @Volatile var progressPages = 0
        private set
    @Volatile var progressMax = 0
        private set
    @Volatile var queued = 0
        private set
    /** Próximas URLs de la cola del rastreo (las que se ven en «URLs pendientes»). */
    @Volatile var pendingUrls: List<String> = emptyList()
        private set
    @Volatile var visited = 0
        private set
    @Volatile var status: String = ""
        private set
    @Volatile var lastOutputs: List<OutputFile> = emptyList()
        private set
    @Volatile var lastOutputDir: File? = null
        private set

    private val logLines = ArrayDeque<String>()

    fun addListener(l: Listener) = listeners.add(l)
    fun removeListener(l: Listener) = listeners.remove(l)

    @Synchronized
    fun logSnapshot(): List<String> = logLines.toList()

    fun log(line: String) {
        synchronized(this) {
            logLines.addLast(line)
            while (logLines.size > MAX_LOG) logLines.removeFirst()
        }
        main.post { listeners.forEach { it.onLog(line) } }
    }

    private fun changed() = main.post { listeners.forEach { it.onStateChanged() } }

    internal fun started(maxPages: Int) {
        synchronized(this) { logLines.clear() }
        running = true
        progressPages = 0
        progressMax = maxPages
        queued = 0
        pendingUrls = emptyList()
        visited = 0
        lastOutputs = emptyList()
        status = "Iniciando…"
        changed()
    }

    /** [max] = 0: sin límite (todo el dominio). */
    internal fun progress(pages: Int, max: Int, queue: Int, current: String?, pending: List<String> = emptyList(), visitedCount: Int = 0) {
        progressPages = pages
        progressMax = max
        queued = queue
        pendingUrls = pending
        visited = visitedCount
        val limit = if (max > 0) "de $max " else "(todo el dominio) "
        status = if (current != null) "Descargando: $current" else "$pages ${limit}páginas · $queue en cola"
        changed()
    }

    internal fun setStatus(text: String) {
        status = text
        changed()
    }

    internal fun finished(outputs: List<OutputFile>, outDir: File?, finalStatus: String) {
        running = false
        lastOutputs = outputs
        lastOutputDir = outDir
        status = finalStatus
        changed()
    }
}
