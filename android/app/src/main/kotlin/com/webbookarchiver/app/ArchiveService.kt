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
        /**
         * Marca de un archivo cuyo trabajo ya terminó y cuyos datos descargados (media/)
         * se borraron: el texto (crawl_state.json y pages.jsonl) queda para «Leer con IA»,
         * pero el siguiente archivado de esa web empieza de cero en vez de reanudar.
         */
        const val WORK_FREED_MARK = ".trabajo_liberado"
        /** Progreso de un archivado por partes (páginas ya encuadernadas y volúmenes hechos). */
        const val PARTS_FILE = ".volumenes.json"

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
            if (File(dir, WORK_FREED_MARK).exists()) {
                // El trabajo anterior terminó y se borró lo descargado: no se puede reanudar.
                for (n in listOf(Crawler.STATE_FILE, com.webbookarchiver.core.PageStore.FILE, WORK_FREED_MARK, PARTS_FILE)) File(dir, n).delete()
                log("[i] El archivado anterior de esta web ya terminó: se empieza de nuevo.")
            }
            // Presupuesto de memoria según la RAM libre ahora mismo: las páginas van a disco
            // en cuanto se descargan y en memoria solo queda lo que cabe en él.
            log("[i] Memoria: " + MemoryGuard.configure(this))
            if (req.autoPrefix && prefix.isNotEmpty()) {
                log("[i] Solo se archiva $prefix: las demás versiones e idiomas de la web quedan fuera " +
                    "(escribe «/» en «Prefijo de ruta» para recorrerlas todas)")
            }

            if (req.storageLimitMb > 0) {
                log("[i] Espacio de trabajo: ${(req.storageLimitMb / 1024).let { "%.1f".format(it) }} GB para esta web " +
                    "(la mitad para lo descargado y el resto para encuadernar). Si la web no cabe, se archiva por " +
                    "partes: se encuadernan los volúmenes, se borra lo descargado y se sigue rastreando.")
            }
            storageLimitBytes = if (req.storageLimitMb > 0) (req.storageLimitMb * 1024 * 1024).toLong() else 0L
            if (storageLimitBytes > 0) {
                // Sin el espacio de trabajo libre no se empieza (la app ya ofreció usar menos si
                // faltaba). Los libros ya hechos no cuentan.
                dir.mkdirs()
                val S = com.webbookarchiver.core.Storage
                val needed = storageLimitBytes - (S.dirSize(dir) - com.webbookarchiver.core.Volumes.outputBytes(dir, Urls.slugify(netloc)))
                val free = dir.usableSpace
                if (free in 1 until needed) {
                    throw IllegalStateException("faltan ${S.mb(needed - free)} MB de almacenamiento: esta web necesita " +
                        "${S.mb(storageLimitBytes)} MB de espacio de trabajo y solo hay ${S.mb(free)} MB libres. " +
                        "Libera espacio y vuelve a intentarlo.")
                }
            }
            val options = req.options.copy(maxStorageMb = req.storageLimitMb.takeIf { it > 0 })
            val c = Crawler(options, dir, log = log, onProgress = { p ->
                ArchiveJob.progress(p.pages, p.maxPages, p.queued, p.currentUrl, p.pending, p.visited)
                val limit = if (p.maxPages > 0) "/${p.maxPages}" else " (todo el dominio)"
                updateProgress("${p.pages}$limit páginas · ${p.queued} en cola", p.pages, p.maxPages)
            })
            crawler = c
            val newFetcher: () -> Fetcher = { if (req.engine == "static") {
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
            } }
            val base = Urls.slugify(netloc)
            val title = req.title?.takeIf { it.isNotBlank() } ?: "Archivo de $netloc"
            c.finishedBytes = { com.webbookarchiver.core.Volumes.outputBytes(dir, base) }
            // Archivado por partes: si la web no cabe en el espacio de trabajo, se encuaderna
            // lo descargado, se libera y se sigue rastreando. Lo hecho se guarda en
            // .volumenes.json para reanudar sin repetir volúmenes.
            val progressFile = File(dir, PARTS_FILE)
            if (!req.options.resume) progressFile.delete()
            var (bound, volumeCount) = readParts(progressFile)
            var part = 0
            var total = 0
            while (true) {
                val all = newFetcher().use { c.crawl(it) }
                total = all.size
                part++
                if (bound > all.size) { bound = 0; volumeCount = 0 }
                var fresh: List<com.webbookarchiver.core.Page> = all.subList(bound, all.size)
                val more = c.storageFull && !c.interrupted && fresh.isNotEmpty()
                if (fresh.isNotEmpty()) {
                    if (part == 1 && volumeCount == 0) {
                        // Volúmenes de una ejecución anterior que ya no corresponden.
                        com.webbookarchiver.core.Volumes.staleFiles(dir, base, kinds(req)).forEach { it.delete() }
                    }
                    if (more || part > 1 || volumeCount > 0) log("[i] Parte $part: se encuadernan ${fresh.size} páginas (capítulos ${bound + 1}–${all.size}).")
                    else log("[i] Encuadernando ${fresh.size} páginas…")
                    if (req.aiSummary && !c.interrupted) {
                        fresh = describeImages(fresh, dir, part)
                        fresh = summarize(fresh, dir, part)
                    }
                    // Con todo en una sola parte se sabe ya cuántos volúmenes habrá.
                    val single = !more && part == 1 && volumeCount == 0
                    volumeCount += buildVolumes(fresh, dir, c.mediaDir, base, title, req,
                        firstVolume = volumeCount + 1, firstChapter = bound + 1, totalKnown = single,
                        ai = req.aiSummary && !c.interrupted)
                    bound = all.size
                    writeParts(progressFile, bound, volumeCount)
                    // Lo descargado de esta parte ya está en sus volúmenes: fuera de disco y de RAM.
                    val freed = com.webbookarchiver.core.Storage.dirSize(c.mediaDir) +
                        com.webbookarchiver.core.Storage.dirSize(File(dir, ".pdf_media")) +
                        aiStores.sumOf { it.file.length() }
                    aiStores.forEach { it.close(); it.file.delete() }
                    aiStores.clear()
                    c.mediaDir.listFiles()?.forEach { it.deleteRecursively() }
                    File(dir, ".pdf_media").deleteRecursively()
                    c.pages.trimMemory()
                    MemoryGuard.release(this)?.let { log(it) }
                    log("[i] Parte $part terminada: liberados ${com.webbookarchiver.core.Storage.mb(freed)} MB de datos descargados.")
                }
                if (!more) break
                c.continueAfterFreeing()
                log("[i] Se sigue rastreando la web (parte ${part + 1}).")
            }

            if (total == 0) {
                finalStatus = "No se ha obtenido ninguna página con contenido."
                log("[!] $finalStatus Revisa la URL, el prefijo o prueba con el otro motor.")
            } else {
                val files = if (!c.interrupted) {
                    // Terminado: ya se sabe N. Se renombran todos de golpe: «web - volumen 3 de» -> «… de N».
                    progressFile.delete()
                    File(dir, WORK_FREED_MARK).writeText("1")
                    if (volumeCount > 1) log("[OK] Archivado completo en $volumeCount volúmenes.")
                    com.webbookarchiver.core.Volumes.finishNames(dir, base, volumeCount)
                } else {
                    log("[i] Detenido: los volúmenes hechos se quedan con su nombre provisional («volumen X de») " +
                        "hasta terminar; al reanudar se sigue por el siguiente.")
                    com.webbookarchiver.core.Volumes.outputFiles(dir, base)
                }
                for (f in files) {
                    val mime = when {
                        f.name.endsWith(".epub") -> "application/epub+zip"
                        f.name.endsWith(".pdf") -> "application/pdf"
                        f.name.endsWith(".grafo.zip") -> "application/zip"
                        f.name.endsWith(".grafo.html") -> "text/html"
                        else -> continue
                    }
                    val copy = req.copyToDownloads && !c.interrupted && mime != "text/html" && Downloads.copy(this, f, mime)
                    outputs += OutputFile(f, mime, copy)
                }
                if (outputs.any { it.downloadsCopy }) log("[i] Copia guardada en Descargas/${Downloads.FOLDER}")
                val stopped = when {
                    c.interrupted -> " (detenido; puedes reanudarlo)"
                    c.storageFull -> " (parado: no queda espacio libre en el móvil)"
                    else -> ""
                }
                finalStatus = "Listo: $total páginas" + (if (volumeCount > 1) " en $volumeCount volúmenes" else "") + "$stopped."
            }
        } catch (e: OutOfMemoryError) {
            finalStatus = "Error: memoria agotada. El progreso está guardado: reanuda el archivado o baja el tamaño de los volúmenes."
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

    /** Extensiones de los ficheros que genera el trabajo según los formatos pedidos. */
    private fun kinds(req: JobRequest): List<String> = buildList {
        if (req.makeEpub) add(".epub")
        if (req.makePdf) add(".pdf")
        if (req.makeGraph) addAll(com.webbookarchiver.core.Volumes.SUFFIXES.filter { it != ".epub" && it != ".pdf" })
    }

    /** Páginas ya encuadernadas y volúmenes hechos de un archivado por partes. */
    private fun readParts(f: File): Pair<Int, Int> = try {
        val o = org.json.JSONObject(f.readText())
        o.optInt("paginas_encuadernadas", 0) to o.optInt("volumenes", 0)
    } catch (_: Exception) { 0 to 0 }

    private fun writeParts(f: File, bound: Int, volumes: Int) {
        f.writeText(org.json.JSONObject().put("paginas_encuadernadas", bound).put("volumenes", volumes).toString())
    }

    /**
     * Encuaderna [pages] (una parte del archivado) volumen a volumen: EPUB, PDF y grafo
     * de cada uno. Si [totalKnown] (todo el trabajo cabe en esta parte), se nombran ya
     * «<web> - volumen X de N»; si no, «<web> - volumen X» y se renombran al terminar.
     * Al terminar cada volumen se borra lo descargado que ya no usa ningún volumen
     * pendiente y se libera la RAM. Los libros y grafos generados no se borran nunca.
     * Un fallo (o falta de memoria) en un volumen no impide los demás.
     * Devuelve cuántos volúmenes tiene esta parte.
     */
    private fun buildVolumes(
        pages: List<com.webbookarchiver.core.Page>, dir: File, mediaDir: File, base: String, title: String,
        req: JobRequest, firstVolume: Int, firstChapter: Int, totalKnown: Boolean, ai: Boolean,
    ): Int {
        val V = com.webbookarchiver.core.Volumes
        val S = com.webbookarchiver.core.Storage
        // Un solo reparto para los tres formatos. El PDF manda en el tamaño: el motor de
        // impresión de Chromium maqueta el volumen entero en memoria, así que su tope sale
        // de la reserva de RAM de trabajo.
        val (pdfMb, pdfChapters) = com.webbookarchiver.core.MemoryBudget.pdfVolume()
        val maxMb = if (req.makePdf) (if (req.volumeMb > 0) minOf(req.volumeMb, pdfMb) else pdfMb) else req.volumeMb
        val maxChapters = if (req.makePdf) pdfChapters else 0
        val volumes = V.split(pages, mediaDir, maxMb, maxChapters)
        val total = volumes.size
        if (total > 1) {
            log("[i] ${if (totalKnown) "El trabajo" else "Esta parte"} se reparte en $total volúmenes (máx. ${maxMb.toInt()} MB" +
                (if (maxChapters > 0) " y $maxChapters capítulos" else "") + " cada uno). Cada volumen lleva " +
                listOfNotNull("EPUB".takeIf { req.makeEpub }, "PDF".takeIf { req.makePdf }, "grafo".takeIf { req.makeGraph }).joinToString(", ") +
                " y, al terminarlo, se borra lo descargado que ya no hace falta.")
        }
        val lastUse = V.mediaLastUse(volumes)
        var first = firstChapter
        volumes.forEachIndexed { i, vol ->
            val n = firstVolume + i
            val last = first + vol.size - 1
            val vTitle = if (totalKnown) V.title(title, n, total, first, last) else V.partTitle(title, n, first, last)
            val stem = if (totalKnown) V.stem(base, n, total) else V.partStem(base, n)
            val tag = if (totalKnown && total <= 1) "" else if (totalKnown) " (volumen $n de $total)" else " (volumen $n de …)"
            if (tag.isNotEmpty()) log("[i] Volumen $n${if (totalKnown) " de $total" else ""}: capítulos $first–$last")
            var ok = true
            if (storageLimitBytes > 0) {
                // Solo cuenta el espacio de trabajo: los volúmenes ya hechos quedan fuera.
                val used = S.dirSize(dir) - V.outputBytes(dir, base)
                val seen = mutableSetOf<String>()
                val estimate = vol.sumOf { V.estimatePageBytes(it, mediaDir, seen) } *
                    (listOf(req.makeEpub, req.makePdf).count { it }.coerceAtLeast(1))
                if (used + estimate > storageLimitBytes) {
                    log("[!] El volumen$tag no se genera: pasaría del espacio de trabajo " +
                        "(${S.mb(used)} MB usados + ~${S.mb(estimate)} MB de ${S.mb(storageLimitBytes)} MB). " +
                        "Prueba con volúmenes más pequeños.")
                    ok = false
                }
            }
            if (ok) {
                if (req.makeEpub) ok = make("EPUB", tag) {
                    File(dir, "$stem.epub").also { Books.buildEpub(vol, vTitle, it, mediaDir = mediaDir) }
                } && ok
                if (req.makePdf) ok = make("PDF", tag) {
                    File(dir, "$stem.pdf").also { PdfExporter.export(this, vol, vTitle, dir, it) }
                } && ok
                if (req.makeGraph) ok = makeGraph(vol, vTitle, dir, mediaDir, base, stem, tag, ai) && ok
            }
            // Lo descargado que ya no usa ningún volumen pendiente sobra.
            val freed = V.removeMedia(mediaDir, lastUse.filterValues { it == i }.keys)
            if (tag.isNotEmpty() && freed > 0) log("[i] Volumen $n terminado: liberados ${S.mb(freed)} MB de datos descargados.")
            // RAM: fuera la caché de páginas de este volumen y se vuelve a evaluar el sistema.
            crawler?.pages?.trimMemory()
            aiStores.forEach { it.trimMemory() }
            MemoryGuard.release(this)?.let { log(it) }
            first = last + 1
        }
        return total
    }

    /** Genera un fichero con [build]; false si falla o no cabe en memoria. */
    private fun make(kind: String, tag: String, build: () -> File): Boolean {
        ArchiveJob.setStatus("Generando $kind$tag…")
        return try {
            log("[OK] $kind generado: ${build().name}")
            true
        } catch (e: OutOfMemoryError) {
            log("[!] El $kind$tag no cabe en la memoria del móvil. Prueba con volúmenes más pequeños.")
            false
        } catch (e: Exception) {
            log("[!] Error generando el $kind$tag: ${e.message}")
            false
        }
    }

    private fun makeGraph(
        vol: List<com.webbookarchiver.core.Page>, title: String, dir: File, mediaDir: File, base: String, stem: String,
        tag: String, ai: Boolean,
    ): Boolean {
        ArchiveJob.setStatus("Generando el grafo de conocimiento$tag…")
        return try {
            var graph = com.webbookarchiver.core.Graph.build(vol, title)
            if (ai) graph = com.webbookarchiver.core.Graph.withRelations(graph, extractRelations(vol))
            val S = com.webbookarchiver.core.Storage
            val work = S.dirSize(dir) - com.webbookarchiver.core.Volumes.outputBytes(dir, base)
            val mediaFits = storageLimitBytes <= 0 || work + S.dirSize(mediaDir) <= storageLimitBytes
            if (!mediaFits) log("[i] El .zip del grafo$tag va sin copia de media/ para no pasar del espacio de trabajo.")
            com.webbookarchiver.core.Graph.writeFiles(graph, dir, stem, mediaDir, includeMedia = mediaFits)
            val media = graph.nodes.count { it.type == "media" }
            log("[OK] Grafo generado$tag: ${graph.nodes.size} nodos, ${graph.edges.size} relaciones, $media archivos multimedia")
            true
        } catch (e: OutOfMemoryError) {
            log("[!] El grafo$tag no cabe en la memoria del móvil: se omite.")
            false
        } catch (e: Exception) {
            log("[!] Error generando el grafo$tag: ${e.message}")
            false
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
    private fun describeImages(pages: List<com.webbookarchiver.core.Page>, dir: File, part: Int): List<com.webbookarchiver.core.Page> {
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
            else com.webbookarchiver.core.PageStore.map(pages, File(dir, ".pages_imagenes_$part.jsonl")) { _, p -> describer.apply(p, done) }
                .also { aiStores += it }
        } catch (e: Exception) {
            ArchiveJob.log("[!] No se pudieron describir las imágenes: ${e.message?.lineSequence()?.firstOrNull()}")
            pages
        }
    }

    private fun summarize(pages: List<com.webbookarchiver.core.Page>, dir: File, part: Int): List<com.webbookarchiver.core.Page> {
        stopSummaries = false
        val ai = AiEngine.init(this)
        val vision = ai.local.supportsVision()
        if (vision) ArchiveJob.log("[i] El modelo local tiene visión: los resúmenes tendrán en cuenta las imágenes.")
        val s = com.webbookarchiver.core.llm.Summarizer(ai.router, ai.config.summaryModel, siteDir = dir, vision = vision)
        ArchiveJob.log("[i] Resumiendo ${pages.size} capítulos con IA…")
        var ok = 0
        var failures = 0
        // Las páginas resumidas se escriben a disco una a una (no se copian en memoria).
        val out = com.webbookarchiver.core.PageStore.map(pages, File(dir, ".pages_resumen_$part.jsonl")) { i, p ->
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
