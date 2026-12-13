package com.webbookarchiver.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/** Opciones del rastreo (las mismas que la versión de escritorio). */
data class CrawlOptions(
    val startUrl: String,
    /** 0 = sin límite de páginas. */
    val maxPages: Int = 30,
    /** Negativo = sin límite de profundidad. Con los dos sin límite se recorre todo el dominio. */
    val maxDepth: Int = 4,
    val delaySeconds: Double = 0.8,
    val pathPrefix: String? = null,
    val allowSubdomains: Boolean = false,
    val downloadAudioVideo: Boolean = true,
    val resume: Boolean = true,
    val respectRobots: Boolean = true,
    val maxMediaMb: Double? = 200.0,
    /** Reintentos por página ante errores pasajeros (429, 503, tiempo agotado…). */
    val retries: Int = 2,
    /** Pausa base entre reintentos; crece con cada intento y respeta Retry-After. */
    val retryBaseSeconds: Double = 5.0,
    /**
     * Espacio máximo (MB) que puede ocupar la carpeta del archivo, libros incluidos;
     * null o 0 = sin límite. El rastreo usa como mucho [crawlStorageShare] de él y
     * deja el resto para EPUB, PDF y grafo.
     */
    val maxStorageMb: Double? = null,
    val crawlStorageShare: Double = 0.5,
    /** Se para si en el disco quedan menos de estos MB libres. */
    val minFreeDiskMb: Double = 300.0,
)

/** Progreso que la interfaz muestra mientras se rastrea. */
data class CrawlProgress(
    val pages: Int,
    /** 0 = sin límite (todo el dominio). */
    val maxPages: Int,
    val queued: Int,
    val currentUrl: String?,
    /** Próximas URLs de la cola, en orden (las primeras [Crawler.PENDING_SHOWN]). */
    val pending: List<String> = emptyList(),
    val visited: Int = 0,
)

/**
 * Orquestación del rastreo: cola BFS, alcance, robots.txt, medios y reanudación.
 * Traducción de UniversalDomainCrawler (src/crawler.py).
 *
 * El motor ([Fetcher]) se inyecta: en Android es un WebView o el motor estático;
 * en las pruebas, el estático contra un servidor local.
 */
class Crawler(
    private val options: CrawlOptions,
    val outputDir: File,
    private val log: (String) -> Unit = {},
    private val onProgress: (CrawlProgress) -> Unit = {},
) {
    companion object {
        const val STATE_VERSION = 3
        const val STATE_FILE = "crawl_state.json"
        const val PENDING_FILE = "pending_urls.txt"
        /** URLs pendientes que se pasan a la interfaz en cada aviso de progreso. */
        const val PENDING_SHOWN = 300
    }

    val startUrl: String = Urls.normalize(Urls.ensureScheme(options.startUrl))
    private var baseNetloc: String
    private var baseHost: String
    private var rootDomain: String
    private val pathPrefix = Urls.normalizePrefix(options.pathPrefix)
    private val unlimitedPages = options.maxPages <= 0
    private val maxPages = if (unlimitedPages) Int.MAX_VALUE else options.maxPages
    private val maxDepth = if (options.maxDepth < 0) Int.MAX_VALUE else options.maxDepth
    private val limitLabel = if (unlimitedPages) "∞" else maxPages.toString()
    private val shownMax = if (unlimitedPages) 0 else maxPages
    private var lastSave = 0L
    private val delayMs = (maxOf(0.0, options.delaySeconds) * 1000).toLong()
    private val maxMediaBytes = options.maxMediaMb?.takeIf { it > 0 }?.let { (it * 1024 * 1024).toLong() }

    val mediaDir = File(outputDir, "media")
    val stateFile = File(outputDir, STATE_FILE)

    private val cleaner = AdCleaner()
    private val visited = mutableSetOf<String>()
    private val downloadedMedia = mutableMapOf<String, String>()
    private val failedMedia = mutableSetOf<String>()
    /** Páginas guardadas en disco (pages.jsonl); en memoria solo una caché limitada. */
    val pages = PageStore(File(outputDir, PageStore.FILE))
    private val contentHashes = mutableSetOf<String>()
    private val queue = ArrayDeque<Pair<String, Int>>()
    private val robots = mutableMapOf<String, RobotsTxt?>()
    private val cancelled = AtomicBoolean(false)

    var interrupted = false
        private set
    /** El rastreo se paró por el límite de almacenamiento o por falta de espacio. */
    var storageFull = false
        private set

    private val storageLimit: Long? = options.maxStorageMb?.takeIf { it > 0 }
        ?.let { (it * 1024 * 1024 * options.crawlStorageShare.coerceIn(0.05, 1.0)).toLong() }
    private val minFreeBytes = (maxOf(0.0, options.minFreeDiskMb) * 1024 * 1024).toLong()
    /** Bytes que ocupa la carpeta (se mide al empezar y se suma lo que se escribe). */
    private var storageUsed = 0L

    /**
     * Bytes de la carpeta que no son espacio de trabajo (libros y grafos ya generados):
     * no cuentan en el límite. Lo fija quien encuaderna por partes.
     */
    var finishedBytes: () -> Long = { 0L }

    /**
     * Tras encuadernar lo guardado y borrar lo descargado, el rastreo puede seguir:
     * se vuelve a medir el espacio en la siguiente llamada a [crawl].
     */
    fun continueAfterFreeing() { storageFull = false }

    /** Bytes que aún se pueden escribir durante el rastreo, o null sin límite. */
    private fun storageLeft(): Long? {
        val byLimit = storageLimit?.let { it - storageUsed }
        val byDisk = if (minFreeBytes > 0) outputDir.usableSpace.takeIf { it > 0 }?.let { it - minFreeBytes } else null
        return listOfNotNull(byLimit, byDisk).minOrNull()
    }

    private fun checkStorage(): Boolean {
        if (storageFull) return false
        val left = storageLeft() ?: return true
        if (left > 0) return true
        storageFull = true
        val why = if (storageLimit != null && storageUsed >= storageLimit)
            "se llenó el espacio de trabajo del rastreo (${storageLimit / (1024 * 1024)} MB; el resto queda para encuadernar)"
        else "queda poco espacio libre en el dispositivo"
        log("[i] Pausa en el rastreo: $why. Se encuadernan las páginas ya guardadas.")
        return false
    }
    var engineUsed: String? = null
        private set

    init {
        val p = Urls.parse(startUrl)
        require((p.scheme == "http" || p.scheme == "https") && p.hostname.isNotEmpty()) {
            "URL inicial no válida: ${options.startUrl}"
        }
        baseHost = p.hostname
        baseNetloc = p.netloc.lowercase()
        rootDomain = Urls.rootDomain(baseHost)
        mediaDir.mkdirs()
        if (options.resume && stateFile.exists()) loadState() else pages.clear()
    }

    /** Pide parar: se termina la página en curso y se guarda el estado. */
    fun cancel() = cancelled.set(true)

    // ------------------------------------------------------------------ alcance
    fun isAllowedUrl(url: String): Boolean {
        val p = Urls.parse(url)
        if (p.scheme != "http" && p.scheme != "https") return false
        val host = p.hostname
        val domainOk = if (options.allowSubdomains) {
            host == rootDomain || host.endsWith(".$rootDomain")
        } else {
            p.netloc.lowercase() == baseNetloc
        }
        if (!domainOk) return false
        if (!Urls.pathInPrefix(p.path, pathPrefix)) return false
        return !Urls.hasSkippedExtension(p.path)
    }

    private fun adoptStartRedirect(finalUrl: String) {
        val p = Urls.parse(finalUrl)
        if (p.netloc.lowercase() != baseNetloc && p.hostname.isNotEmpty()) {
            log("[i] La URL inicial redirige a ${p.netloc}; se ajusta el alcance.")
            baseNetloc = p.netloc.lowercase()
            baseHost = p.hostname
            rootDomain = Urls.rootDomain(baseHost)
        }
    }

    private fun robotsAllows(fetcher: Fetcher, url: String): Boolean {
        if (!options.respectRobots) return true
        val p = Urls.parse(url)
        val origin = "${p.scheme}://${p.netloc}"
        val parser = robots.getOrPut(origin) {
            fetcher.fetchText("$origin/robots.txt")?.let { RobotsTxt(it) }
        } ?: return true
        return parser.canFetch(USER_AGENT, url) && parser.canFetch("WebBookArchiver", url)
    }

    // ------------------------------------------------------------- persistencia
    private fun saveState() {
        lastSave = System.currentTimeMillis()
        // Se escribe por partes (sin montar todo el JSON en memoria). Las páginas
        // van aparte, en pages.jsonl; aquí solo cuántas había al guardar.
        val tmp = File(outputDir, ".crawl_state.tmp")
        tmp.bufferedWriter(Charsets.UTF_8).use { w ->
            fun q(s: String) = JsonStream.quote(s)
            w.write("{\n\"version\": $STATE_VERSION,\n\"start_url\": ${q(startUrl)},\n\"visited\": [")
            visited.sorted().forEachIndexed { i, u -> if (i > 0) w.write(","); w.write("\n"); w.write(q(u)) }
            w.write("],\n\"queue\": [")
            queue.forEachIndexed { i, (u, d) -> if (i > 0) w.write(","); w.write("\n["); w.write(q(u)); w.write(",$d]") }
            w.write("],\n\"downloaded_media\": {")
            var first = true
            downloadedMedia.forEach { (k, v) -> if (!first) w.write(","); first = false; w.write("\n"); w.write(q(k)); w.write(": "); w.write(q(v)) }
            w.write("},\n\"content_hashes\": [")
            contentHashes.sorted().forEachIndexed { i, h -> if (i > 0) w.write(","); w.write(q(h)) }
            w.write("],\n\"pages_file\": ${q(PageStore.FILE)},\n\"pages_count\": ${pages.size}\n}\n")
        }
        // Escritura atómica: un corte a mitad no deja el JSON corrupto.
        if (!tmp.renameTo(stateFile)) {
            stateFile.delete()
            tmp.renameTo(stateFile)
        }
    }

    private fun loadState() {
        try {
            var pagesCount = -1
            var hadInlinePages = false
            var hadQueue = false
            JsonStream(stateFile.bufferedReader(Charsets.UTF_8)).use { js ->
                js.beginObject()
                while (true) {
                    when (js.nextKey() ?: break) {
                        "visited" -> { js.beginArray(); while (js.hasNextElement()) visited += js.readValue() as String }
                        "downloaded_media" -> { js.beginObject(); while (true) { val k = js.nextKey() ?: break; downloadedMedia[k] = js.readValue() as String } }
                        "content_hashes" -> { js.beginArray(); while (js.hasNextElement()) contentHashes += js.readValue() as String }
                        "queue" -> {
                            hadQueue = true
                            js.beginArray()
                            while (js.hasNextElement()) {
                                val item = js.readValue() as JSONArray
                                queue.add(item.getString(0) to item.getInt(1))
                            }
                        }
                        // Estados de versiones anteriores (todas las páginas dentro): se pasan a pages.jsonl.
                        "pages" -> {
                            hadInlinePages = true
                            pages.clear()
                            js.beginArray()
                            while (js.hasNextElement()) pages.append(Page.fromJson(js.readValue() as JSONObject))
                        }
                        "pages_count" -> pagesCount = (js.readValue() as Number).toInt()
                        else -> js.readValue()
                    }
                }
            }
            // Las páginas siguen en pages.jsonl: se descartan las escritas después del último guardado
            // (se volverán a descargar, porque su URL tampoco estaba aún en «visitadas»).
            if (!hadInlinePages && pagesCount >= 0) pages.truncate(pagesCount)
            if (contentHashes.isEmpty()) pages.forEach { contentHashes += contentHash(it.blocks) }
            if (!hadQueue) visited.removeAll(pages.map { it.url }.toSet())
            log("[i] Estado previo cargado: ${pages.size} páginas ya almacenadas, ${queue.size} pendientes en cola.")
        } catch (e: Exception) {
            log("[!] No se pudo cargar estado previo (${e.message}). Se inicia desde cero.")
            visited.clear(); downloadedMedia.clear(); pages.clear(); contentHashes.clear(); queue.clear()
        }
    }

    /** Huella del contenido (sin rutas locales) para descartar páginas duplicadas. */
    internal fun contentHash(blocks: List<Block>): String {
        val sig = blocks.joinToString("\u0001") { b ->
            listOf(b.type, b.text, b.level, b.tag, b.depth.toString(),
                b.rows?.joinToString("\u0003") { it.joinToString("\u0004") }, b.alt, b.url)
                .joinToString("\u0002") { it ?: "" }
        }
        return Urls.sha256Hex(sig)
    }

    // ------------------------------------------------------------------- medios
    private fun downloadMedia(fetcher: Fetcher, mediaUrl: String, mediaType: String): String? {
        if ((mediaType == "audio" || mediaType == "video") && !options.downloadAudioVideo) return null
        if (mediaUrl.isEmpty() || cleaner.isAdUrl(mediaUrl)) return null

        val isData = mediaUrl.startsWith("data:")
        val key = if (isData) "data:" + Urls.sha256Hex(mediaUrl) else mediaUrl
        downloadedMedia[key]?.let { rel -> if (File(outputDir, rel).exists()) return rel }
        if (key in failedMedia) return null
        if (!checkStorage()) return null

        val tmp = File(mediaDir, ".descarga_${Thread.currentThread().id}.tmp")
        try {
            val head: ByteArray
            val contentType: String
            if (isData) {
                if (mediaType != "image") return null
                val decoded = Media.decodeDataUri(mediaUrl) ?: return null
                if (decoded.first.size < 64) return null // marcadores de posición diminutos
                tmp.writeBytes(decoded.first)
                contentType = decoded.second
            } else {
                // Directo a disco: un vídeo de cientos de MB nunca pasa entero por la memoria.
                val left = storageLeft()
                val max = listOfNotNull(maxMediaBytes, left).minOrNull()
                contentType = fetcher.fetchToFile(mediaUrl, tmp, max)
            }
            head = tmp.inputStream().use { input -> ByteArray(32).let { b -> b.copyOf(maxOf(0, input.read(b))) } }
            val ext = Media.guessExt(if (isData) "" else mediaUrl, contentType, mediaType, head)
            if (ext == null) {
                tmp.delete()
                failedMedia += key
                return null
            }
            val filename = Urls.safeFilename(key, ext)
            val dest = File(mediaDir, filename)
            dest.delete()
            if (!tmp.renameTo(dest)) { tmp.copyTo(dest, overwrite = true); tmp.delete() }
            val rel = "media/$filename"
            storageUsed += dest.length()
            downloadedMedia[key] = rel
            return rel
        } catch (e: MediaTooLargeException) {
            tmp.delete()
            log("[!] $mediaType omitido por tamaño (${e.message}): $mediaUrl")
        } catch (e: Exception) {
            tmp.delete()
            log("[!] Error descargando $mediaType (${mediaUrl.take(120)}): ${e.message}")
        }
        failedMedia += key
        return null
    }

    // ----------------------------------------------------------- bucle principal
    private fun sleepInterruptibly(ms: Long) {
        var left = ms
        while (left > 0 && !cancelled.get()) {
            val step = minOf(left, 200L)
            Thread.sleep(step)
            left -= step
        }
    }

    /**
     * Descarga una página reintentando los fallos pasajeros (servidor saturado,
     * límite de peticiones, tiempo agotado). Respeta la cabecera Retry-After.
     */
    private fun renderWithRetries(fetcher: Fetcher, url: String): RenderResult {
        var result = fetcher.render(url)
        var attempt = 0
        while (result.isTransient && attempt < maxOf(0, options.retries)) {
            attempt++
            val backoff = (maxOf(0.0, options.retryBaseSeconds) * 1000 * attempt).toLong()
            val wait = minOf(120_000L, maxOf(backoff, (result.retryAfterSec ?: 0) * 1000L))
            log("[~] ${result.error ?: "HTTP ${result.status}"} en $url; reintento $attempt de ${options.retries} en ${wait / 1000} s")
            sleepInterruptibly(wait)
            if (cancelled.get()) throw InterruptedException()
            result = fetcher.render(url)
        }
        return result
    }

    /** URLs que quedan en la cola, en el orden en que se visitarán. */
    fun pendingUrls(limit: Int = Int.MAX_VALUE): List<String> =
        queue.asSequence().map { it.first }.filter { it !in visited }.take(limit).toList()

    private fun progress(current: String?) =
        onProgress(CrawlProgress(pages.size, shownMax, queue.size, current, pendingUrls(PENDING_SHOWN), visited.size))

    /** pending_urls.txt: la cola actual (profundidad y URL), como en la versión de escritorio. */
    private fun writePending() {
        try {
            val n = queue.count { it.first !in visited }
            File(outputDir, PENDING_FILE).bufferedWriter(Charsets.UTF_8).use { w ->
                w.write("# $n URLs pendientes · ${pages.size} páginas guardadas · ${visited.size} visitadas\n")
                for ((u, d) in queue) if (u !in visited) { w.write("$d\t$u\n") }
            }
        } catch (_: Exception) {
        }
    }

    /** En rastreos largos el estado (que crece con cada página) se guarda como mucho cada 15 s. */
    private fun saveStateThrottled(): Boolean {
        val interval = if (pages.size > 200) 15_000L else 0L
        if (System.currentTimeMillis() - lastSave < interval) return false
        saveState()
        return true
    }

    fun crawl(fetcher: Fetcher): List<Page> {
        if (queue.isEmpty() && (startUrl !in visited || pages.isEmpty())) {
            visited.remove(startUrl)
            queue.add(startUrl to 0)
        }
        if (queue.isEmpty() && pages.isNotEmpty() && pages.size < maxPages) {
            log("[i] No quedan páginas pendientes en la cola del estado previo.")
        }
        val queued = queue.map { it.first }.toMutableSet()
        engineUsed = fetcher.name
        log("[i] Motor: " + if (fetcher.name == "browser") "navegador (WebView)" else "estático (HTTP)")

        var attempts = 0
        var inProgress: Pair<String, Int>? = null
        storageUsed = maxOf(0L, Storage.dirSize(outputDir) - finishedBytes())
        // Evita bucles infinitos en webs sin contenido (sin límite si se recorre todo el dominio).
        val maxAttempts = if (unlimitedPages) Int.MAX_VALUE else maxPages * 10
        try {
            while (queue.isNotEmpty() && pages.size < maxPages && attempts < maxAttempts) {
                if (cancelled.get()) throw InterruptedException()
                if (!checkStorage()) break
                val (currentUrl, depth) = queue.pollFirst()!!
                if (currentUrl in visited) continue
                visited += currentUrl
                inProgress = currentUrl to depth
                progress(currentUrl)

                if (!robotsAllows(fetcher, currentUrl)) {
                    log("[-] Bloqueada por robots.txt: $currentUrl")
                    inProgress = null
                    continue
                }

                attempts++
                val result = renderWithRetries(fetcher, currentUrl)
                if (cancelled.get()) throw InterruptedException()
                if (result.html == null) {
                    log("[!] No se pudo obtener $currentUrl: ${result.error}")
                    inProgress = null
                    saveStateThrottled()
                    sleepInterruptibly(delayMs)
                    continue
                }

                // Si hubo redirección, se trabaja con la URL final.
                val pageUrl = Urls.normalize(result.finalUrl.ifEmpty { currentUrl })
                if (pageUrl != currentUrl) {
                    if (depth == 0 && currentUrl == startUrl) {
                        adoptStartRedirect(pageUrl)
                    } else if (pageUrl in visited || !isAllowedUrl(pageUrl)) {
                        log("[-] Redirección repetida o fuera de alcance: $currentUrl -> $pageUrl")
                        inProgress = null
                        continue
                    }
                    visited += pageUrl
                }

                val extracted = Extractor.extract(
                    result.html, pageUrl,
                    download = { u, t -> downloadMedia(fetcher, u, t) },
                    isAllowedLink = ::isAllowedUrl,
                    sniffedMedia = result.sniffedMedia,
                    cleaner = cleaner,
                )

                if (extracted.blocks.isNotEmpty()) {
                    val digest = contentHash(extracted.blocks)
                    if (digest in contentHashes) {
                        log("[=] Contenido duplicado, se omite: $pageUrl")
                    } else {
                        contentHashes += digest
                        storageUsed += pages.append(Page(pageUrl, depth, extracted.title, extracted.blocks, extracted.links))
                        log("[${pages.size}/$limitLabel] (prof. $depth) $pageUrl · ${queue.size} en cola")
                    }
                } else {
                    log("[-] Sin contenido editorial: $pageUrl")
                }

                if (depth < maxDepth) {
                    for (link in extracted.links) {
                        if (link !in visited && link !in queued) {
                            queued += link
                            queue.add(link to depth + 1)
                        }
                    }
                }

                inProgress = null
                if (saveStateThrottled()) writePending()
                progress(null)
                if (queue.isNotEmpty() && pages.size < maxPages) sleepInterruptibly(delayMs)
            }
        } catch (_: InterruptedException) {
            interrupted = true
            inProgress?.let {
                // La página a medias se vuelve a poner la primera de la cola.
                visited.remove(it.first)
                queue.addFirst(it)
            }
            log("[!] Detenido por el usuario. Se guarda el progreso.")
        } finally {
            saveState()
            writePending()
        }
        progress(null)
        return pages
    }
}
