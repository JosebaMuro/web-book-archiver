package com.webbookarchiver.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.webbookarchiver.core.Books
import com.webbookarchiver.core.Crawler
import com.webbookarchiver.core.Fetcher
import com.webbookarchiver.core.StaticFetcher
import com.webbookarchiver.core.Urls
import java.io.File

/**
 * Servicio en primer plano que ejecuta el archivado: así el rastreo sigue aunque
 * se cambie de app o se apague la pantalla. Muestra el progreso en una notificación.
 */
class ArchiveService : Service() {

    companion object {
        const val ACTION_START = "com.webbookarchiver.app.START"
        const val ACTION_STOP = "com.webbookarchiver.app.STOP"
        private const val CHANNEL_PROGRESS = "progreso"
        private const val CHANNEL_DONE = "terminado"
        private const val NOTIF_PROGRESS = 1
        private const val NOTIF_DONE = 2
        /** Tamaño máximo de un fascículo PDF en el móvil (MB estimados y capítulos). */
        private const val PDF_MAX_MB = 150.0
        private const val PDF_MAX_CHAPTERS = 300

        /** true mientras el servicio existe (para detectar estados colgados). */
        @Volatile var alive = false
            private set

        fun start(context: Context, request: JobRequest) {
            ArchiveJob.pending = request
            val i = Intent(context, ArchiveService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, ArchiveService::class.java).setAction(ACTION_STOP))
        }

        /** Carpeta donde se guardan los archivos de un sitio. */
        fun archivesRoot(context: Context): File =
            File(context.getExternalFilesDir(null) ?: context.filesDir, "archivos").apply { mkdirs() }
    }

    @Volatile private var crawler: Crawler? = null
    @Volatile private var worker: Thread? = null
    @Volatile private var stopSummaries = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotify = 0L
    /** Copias temporales de las páginas con descripciones o resúmenes de la IA. */
    private val aiStores = java.util.concurrent.CopyOnWriteArrayList<com.webbookarchiver.core.PageStore>()
    /** Límite de almacenamiento del trabajo en curso (0 = sin límite). */
    private var storageLimitBytes = 0L
    @Volatile private var jobDir: File? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        alive = true
        CrashLog.install(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                crawler?.cancel()
                stopSummaries = true
                ArchiveJob.setStatus("Deteniendo… (se termina la página en curso)")
                if (worker == null) stopSelf()
            }
            ACTION_START -> {
                val request = ArchiveJob.pending
                ArchiveJob.pending = null
                try {
                    startInForeground("Preparando…")
                } catch (e: Exception) {
                    // Sin servicio en primer plano el sistema cerraría la app: se informa y se para.
                    CrashLog.record(this, "Android no permitió el servicio en primer plano", e)
                    ArchiveJob.log("[!] Android no permitió iniciar el archivado: ${e.javaClass.simpleName}: ${e.message}")
                    ArchiveJob.setStatus("No se pudo iniciar (ver registro)")
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (request == null || worker != null) {
                    if (worker == null) stopSelf()
                    return START_NOT_STICKY
                }
                worker = Thread({ runJob(request) }, "archivado").apply { start() }
            }
        }
        return START_NOT_STICKY
    }

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_PROGRESS, "Progreso del archivado", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_DONE, "Archivado terminado", NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun progressNotification(text: String, pages: Int = 0, max: Int = 0): Notification {
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ArchiveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Archivando web")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .setProgress(max, pages, max == 0)
            .addAction(Notification.Action.Builder(null, "Detener", stop).build())
            .build()
    }

    private fun startInForeground(text: String) {
        createChannels()
        val n = progressNotification(text)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_PROGRESS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_PROGRESS, n)
        }
    }

    private fun updateProgress(text: String, pages: Int, max: Int) {
        val now = System.currentTimeMillis()
        if (now - lastNotify < 700) return // no saturar el gestor de notificaciones
        lastNotify = now
        getSystemService(NotificationManager::class.java).notify(NOTIF_PROGRESS, progressNotification(text, pages, max))
    }

    private fun runJob(req: JobRequest) {
        val log = ArchiveJob::log
        val outputs = mutableListOf<OutputFile>()
        var outDir: File? = null
        var finalStatus: String
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WebBookArchiver:archivado")
            .apply { acquire(6 * 60 * 60 * 1000L) }
        ArchiveJob.started(req.options.maxPages)
        try {
            val startUrl = Urls.normalize(Urls.ensureScheme(req.options.startUrl))
            val netloc = Urls.parse(startUrl).netloc
            val prefix = Urls.normalizePrefix(req.options.pathPrefix)
            val dir = File(archivesRoot(this), Urls.slugify(netloc + prefix))
            outDir = dir
            jobDir = dir
            log("[i] Carpeta de trabajo: ${dir.absolutePath}")
            // Presupuesto de memoria según la RAM libre ahora mismo: las páginas van a disco
            // en cuanto se descargan y en memoria solo queda lo que cabe en él.
            log("[i] Memoria para el contenido: " + MemoryGuard.configure(this))
            if (req.autoPrefix && prefix.isNotEmpty()) {
                log("[i] Solo se archiva $prefix: las demás versiones e idiomas de la web quedan fuera " +
                    "(escribe «/» en «Prefijo de ruta» para recorrerlas todas)")
            }

            if (req.storageLimitMb > 0) {
                log("[i] Límite de almacenamiento: ${(req.storageLimitMb / 1024).let { "%.1f".format(it) }} GB para esta web " +
                    "(la mitad para lo descargado y el resto para EPUB, PDF y grafo).")
            }
            storageLimitBytes = if (req.storageLimitMb > 0) (req.storageLimitMb * 1024 * 1024).toLong() else 0L
            val options = req.options.copy(maxStorageMb = req.storageLimitMb.takeIf { it > 0 })
            val c = Crawler(options, dir, log = log, onProgress = { p ->
                ArchiveJob.progress(p.pages, p.maxPages, p.queued, p.currentUrl, p.pending, p.visited)
                val limit = if (p.maxPages > 0) "/${p.maxPages}" else " (todo el dominio)"
                updateProgress("${p.pages}$limit páginas · ${p.queued} en cola", p.pages, p.maxPages)
            })
            crawler = c
            val fetcher: Fetcher = if (req.engine == "static") {
                // Mismo agente y mismas cookies que el navegador: las sesiones iniciadas valen también aquí.
                val ua = BrowserProfile.userAgent(this, req.browser)
                object : StaticFetcher(req.timeoutMs, req.ignoreHttpsErrors, ua) {
                    override val acceptLanguage = BrowserProfile.acceptLanguage()
                    override fun extraHeaders(url: String): Map<String, String> {
                        val cookie = try { android.webkit.CookieManager.getInstance().getCookie(url) } catch (_: Exception) { null }
                        return if (cookie.isNullOrEmpty()) emptyMap() else mapOf("Cookie" to cookie)
                    }
                }
            } else {
                WebViewFetcher(this, req.timeoutMs, req.blockAds, req.ignoreHttpsErrors, req.browser, log)
            }
            var pages: List<com.webbookarchiver.core.Page> = fetcher.use { c.crawl(it) }
            if (req.aiSummary && pages.isNotEmpty() && !c.interrupted) {
                pages = describeImages(pages, dir)
                pages = summarize(pages, dir)
            }
            aiStores.forEach { if (it !== pages) it.close() }

            if (pages.isEmpty()) {
                finalStatus = "No se ha obtenido ninguna página con contenido."
                log("[!] $finalStatus Revisa la URL, el prefijo o prueba con el otro motor.")
            } else {
                val base = Urls.slugify(netloc)
                val title = req.title?.takeIf { it.isNotBlank() } ?: "Archivo de $netloc"
                log("[i] Encuadernando ${pages.size} páginas…")
                for (ext in listOf("epub", "pdf")) {
                    dir.listFiles { f -> f.name.startsWith("${base}_fasciculo_") && f.name.endsWith(".$ext") }?.forEach { it.delete() }
                }
                // Los fascículos son vistas de las páginas en disco: cada uno se lee y se
                // escribe por partes. El PDF los hace más pequeños porque el motor de
                // impresión de Chromium maqueta el fascículo entero en memoria.
                if (req.makeEpub) {
                    val volumes = com.webbookarchiver.core.Volumes.split(pages, c.mediaDir, req.volumeMb)
                    if (volumes.size > 1) log("[i] El EPUB se reparte en ${volumes.size} fascículos (máx. ${req.volumeMb.toInt()} MB cada uno).")
                    writeVolumes(volumes, title, base, "EPUB", outputs, req) { vol, vTitle, stem ->
                        Books.buildEpub(vol, vTitle, File(dir, "$stem.epub"), mediaDir = c.mediaDir) to "application/epub+zip"
                    }
                }
                if (req.makePdf) {
                    val pdfMb = if (req.volumeMb > 0) minOf(req.volumeMb, PDF_MAX_MB) else PDF_MAX_MB
                    val volumes = com.webbookarchiver.core.Volumes.split(pages, c.mediaDir, pdfMb, PDF_MAX_CHAPTERS)
                    if (volumes.size > 1) log("[i] El PDF se reparte en ${volumes.size} fascículos (máx. ${pdfMb.toInt()} MB y $PDF_MAX_CHAPTERS capítulos cada uno, para no agotar la memoria del móvil).")
                    writeVolumes(volumes, title, base, "PDF", outputs, req) { vol, vTitle, stem ->
                        val pdf = File(dir, "$stem.pdf")
                        PdfExporter.export(this, vol, vTitle, dir, pdf)
                        pdf to "application/pdf"
                    }
                }
                if (req.makeGraph) {
                    ArchiveJob.setStatus("Generando el grafo de conocimiento…")
                    try {
                        var graph = com.webbookarchiver.core.Graph.build(pages, title)
                        if (req.aiSummary && !c.interrupted) graph = com.webbookarchiver.core.Graph.withRelations(graph, extractRelations(pages))
                        val mediaFits = storageLimitBytes <= 0 ||
                            com.webbookarchiver.core.Storage.dirSize(dir) + com.webbookarchiver.core.Storage.dirSize(c.mediaDir) <= storageLimitBytes
                        if (!mediaFits) log("[i] El .zip del grafo va sin copia de media/ para no pasar del límite de almacenamiento.")
                        val files = com.webbookarchiver.core.Graph.writeFiles(graph, dir, base, c.mediaDir, includeMedia = mediaFits)
                        val media = graph.nodes.count { it.type == "media" }
                        log("[OK] Grafo generado: ${graph.nodes.size} nodos, ${graph.edges.size} relaciones, $media archivos multimedia")
                        outputs += OutputFile(files[0], "text/html", false)
                        outputs += OutputFile(files[3], "application/zip", req.copyToDownloads && Downloads.copy(this, files[3], "application/zip"))
                    } catch (e: Exception) {
                        log("[!] Error generando el grafo: ${e.message}")
                    } catch (e: OutOfMemoryError) {
                        log("[!] El grafo no cabe en la memoria del móvil: se omite (los libros sí se han generado).")
                    }
                }
                if (outputs.any { it.downloadsCopy }) log("[i] Copia guardada en Descargas/${Downloads.FOLDER}")
                val stopped = when {
                    c.interrupted -> " (detenido; puedes reanudarlo)"
                    c.storageFull -> " (parado por el límite de almacenamiento)"
                    else -> ""
                }
                finalStatus = "Listo: ${pages.size} páginas$stopped."
            }
        } catch (e: OutOfMemoryError) {
            finalStatus = "Error: memoria agotada. El progreso está guardado: reanuda el archivado o baja el tamaño de los fascículos."
            log("[!] $finalStatus")
            CrashLog.record(this, "Memoria agotada durante el archivado", e)
        } catch (e: Throwable) {
            finalStatus = "Error: ${e.message ?: e.javaClass.simpleName}"
            log("[!] $finalStatus")
        } finally {
            crawler?.pages?.close()
            aiStores.forEach { it.close(); it.file.delete() }
            aiStores.clear()
            crawler = null
            try { wakeLock?.release() } catch (_: Exception) {}
        }
        ArchiveJob.finished(outputs, outDir, finalStatus)
        notifyDone(finalStatus, outputs.isNotEmpty())
        worker = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * Genera un fichero por fascículo con [make]. Un fallo (o falta de memoria) en
     * uno no impide los demás: la memoria del que falló se libera al salir.
     */
    private fun writeVolumes(
        volumes: List<List<com.webbookarchiver.core.Page>>, title: String, base: String, kind: String,
        outputs: MutableList<OutputFile>, req: JobRequest,
        make: (List<com.webbookarchiver.core.Page>, String, String) -> Pair<File, String>,
    ) {
        val total = volumes.size
        var first = 1
        volumes.forEachIndexed { i, vol ->
            val n = i + 1
            val last = first + vol.size - 1
            val vTitle = com.webbookarchiver.core.Volumes.title(title, n, total, first, last)
            val stem = com.webbookarchiver.core.Volumes.stem(base, n, total)
            val tag = if (total > 1) " (fascículo $n de $total)" else ""
            if (storageLimitBytes > 0) {
                val dir = jobDir!!
                val used = com.webbookarchiver.core.Storage.dirSize(dir)
                val seen = mutableSetOf<String>()
                val estimate = vol.sumOf { com.webbookarchiver.core.Volumes.estimatePageBytes(it, File(dir, "media"), seen) }
                if (used + estimate > storageLimitBytes) {
                    ArchiveJob.log("[!] El $kind$tag no se genera: pasaría del límite de almacenamiento " +
                        "(${com.webbookarchiver.core.Storage.mb(used)} MB usados + ~${com.webbookarchiver.core.Storage.mb(estimate)} MB " +
                        "de ${com.webbookarchiver.core.Storage.mb(storageLimitBytes)} MB).")
                    first = last + 1
                    return@forEachIndexed
                }
            }
            ArchiveJob.setStatus("Generando $kind$tag…")
            try {
                val (file, mime) = make(vol, vTitle, stem)
                log("[OK] $kind generado: ${file.name}")
                outputs += OutputFile(file, mime, req.copyToDownloads && Downloads.copy(this, file, mime))
            } catch (e: OutOfMemoryError) {
                ArchiveJob.log("[!] El $kind$tag no cabe en la memoria del móvil. Prueba con fascículos más pequeños.")
            } catch (e: Exception) {
                ArchiveJob.log("[!] Error generando el $kind$tag: ${e.message}")
            }
            first = last + 1
        }
    }

    private fun log(line: String) = ArchiveJob.log(line)

    /** Relaciones sujeto-relación-objeto de cada capítulo extraídas con IA (para el grafo). */
    private fun extractRelations(pages: List<com.webbookarchiver.core.Page>): List<com.webbookarchiver.core.Triple> {
        stopSummaries = false
        val ai = AiEngine.init(this)
        val ex = com.webbookarchiver.core.llm.GraphExtractor(ai.router, ai.config.readingModel)
        ArchiveJob.log("[i] Buscando relaciones con IA en ${pages.size} capítulos…")
        val out = mutableListOf<com.webbookarchiver.core.Triple>()
        for ((i, p) in pages.withIndex()) {
            if (stopSummaries) break
            ArchiveJob.setStatus("Relaciones con IA: capítulo ${i + 1} de ${pages.size}")
            try {
                out += ex.extract(p, i + 1)
            } catch (e: Exception) {
                ArchiveJob.log("[!] Relaciones del capítulo ${i + 1}: ${e.message}")
            }
        }
        ArchiveJob.log("[OK] Relaciones encontradas con IA: ${out.size}")
        return out
    }

    /** Resume cada capítulo con el enrutador de IA; si falla, el capítulo queda como estaba. */
    /**
     * Con un modelo local con visión (Gemma 4), lee las imágenes sin texto
     * alternativo y les pone una descripción (y el texto que contengan).
     */
    private fun describeImages(pages: List<com.webbookarchiver.core.Page>, dir: File): List<com.webbookarchiver.core.Page> {
        val ai = AiEngine.init(this)
        stopSummaries = false
        if (!ai.config.describeImages || !ai.local.supportsVision()) return pages
        ArchiveJob.log("[i] Leyendo las imágenes sin descripción con el modelo local (visión)…")
        return try {
            var described = 0
            val describer = com.webbookarchiver.core.llm.ImageDescriber(ai.router, dir)
            val done = describer.describePending(
                pages,
                onProgress = { n, total ->
                    described = n
                    ArchiveJob.setStatus("Leyendo imágenes con IA $n/$total…")
                    updateProgress("Leyendo imágenes con IA $n/$total", n, total)
                },
                cancelled = { stopSummaries },
            )
            ArchiveJob.log("[OK] Imágenes descritas: $described")
            if (done.isEmpty()) pages
            else com.webbookarchiver.core.PageStore.map(pages, File(dir, ".pages_imagenes.jsonl")) { _, p -> describer.apply(p, done) }
                .also { aiStores += it }
        } catch (e: Exception) {
            ArchiveJob.log("[!] No se pudieron describir las imágenes: ${e.message?.lineSequence()?.firstOrNull()}")
            pages
        }
    }

    private fun summarize(pages: List<com.webbookarchiver.core.Page>, dir: File): List<com.webbookarchiver.core.Page> {
        stopSummaries = false
        val ai = AiEngine.init(this)
        val vision = ai.local.supportsVision()
        if (vision) ArchiveJob.log("[i] El modelo local tiene visión: los resúmenes tendrán en cuenta las imágenes.")
        val s = com.webbookarchiver.core.llm.Summarizer(ai.router, ai.config.summaryModel, siteDir = dir, vision = vision)
        ArchiveJob.log("[i] Resumiendo ${pages.size} capítulos con IA…")
        var ok = 0
        var failures = 0
        // Las páginas resumidas se escriben a disco una a una (no se copian en memoria).
        val out = com.webbookarchiver.core.PageStore.map(pages, File(dir, ".pages_resumen.jsonl")) { i, p ->
            if (stopSummaries || failures >= 3) return@map p
            ArchiveJob.setStatus("Resumiendo con IA ${i + 1}/${pages.size}…")
            updateProgress("Resumiendo con IA ${i + 1}/${pages.size}", i + 1, pages.size)
            try {
                val text = s.summarize(p)
                if (text != null) { ok++; s.withSummary(p, text) } else p
            } catch (e: Exception) {
                failures++
                ArchiveJob.log("[!] Sin resumen para \"${p.title}\": ${e.message?.lineSequence()?.firstOrNull()}")
                if (failures == 3) ArchiveJob.log("[!] Demasiados errores de la IA: se dejan de resumir los capítulos restantes.")
                p
            }
        }
        ArchiveJob.log("[OK] Resúmenes añadidos: $ok de ${pages.size}")
        aiStores += out
        return out
    }

    private fun notifyDone(text: String, ok: Boolean) {
        val n = Notification.Builder(this, CHANNEL_DONE)
            .setSmallIcon(if (ok) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
            .setContentTitle(if (ok) "Libro listo" else "Archivado terminado")
            .setContentText(text)
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)
            .build()
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_DONE, n)
        } catch (_: SecurityException) {
            // Sin permiso de notificaciones: el resultado se ve igualmente en la app.
        }
    }

    /** Android pide liberar memoria: se vacía la caché de páginas (siguen en disco). */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        crawler?.pages?.trimMemory()
        aiStores.forEach { it.trimMemory() }
    }

    override fun onDestroy() {
        alive = false
        crawler?.cancel()
        super.onDestroy()
    }
}
