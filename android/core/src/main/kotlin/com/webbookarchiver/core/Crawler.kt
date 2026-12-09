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
        const val STATE_VERSION = 2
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
    val pages = mutableListOf<Page>()
    private val contentHashes = mutableSetOf<String>()
    private val queue = ArrayDeque<Pair<String, Int>>()
    private val robots = mutableMapOf<String, RobotsTxt?>()
    private val cancelled = AtomicBoolean(false)

    var interrupted = false
        private set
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
        if (options.resume && stateFile.exists()) loadState()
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
        val payload = JSONObject()
            .put("version", STATE_VERSION)
            .put("start_url", startUrl)
            .put("visited", JSONArray(visited.sorted()))
            .put("queue", JSONArray().apply { queue.forEach { put(JSONArray().put(it.first).put(it.second)) } })
            .put("downloaded_media", JSONObject().apply { downloadedMedia.forEach { (k, v) -> put(k, v) } })
            .put("content_hashes", JSONArray(contentHashes.sorted()))
            .put("pages", JSONArray().apply { pages.forEach { put(it.toJson()) } })
        // Escritura atómica: un corte a mitad no deja el JSON corrupto.
        val tmp = File(outputDir, ".crawl_state.tmp")
        tmp.writeText(payload.toString(1), Charsets.UTF_8)
        if (!tmp.renameTo(stateFile)) {
            stateFile.delete()
            tmp.renameTo(stateFile)
        }
    }

    private fun loadState() {
        try {
            val data = JSONObject(stateFile.readText(Charsets.UTF_8))
            data.optJSONArray("visited")?.let { a -> for (i in 0 until a.length()) visited += a.getString(i) }
            data.optJSONObject("downloaded_media")?.let { o -> o.keys().forEach { k -> downloadedMedia[k] = o.getString(k) } }
            data.optJSONArray("pages")?.let { a -> for (i in 0 until a.length()) pages += Page.fromJson(a.getJSONObject(i)) }
            data.optJSONArray("content_hashes")?.let { a -> for (i in 0 until a.length()) contentHashes += a.getString(i) }
            if (contentHashes.isEmpty()) pages.forEach { contentHashes += contentHash(it.blocks) }
            val q = data.optJSONArray("queue")
            if (q != null) {
                for (i in 0 until q.length()) {
                    val item = q.getJSONArray(i)
                    queue.add(item.getString(0) to item.getInt(1))
                }
            } else {
                visited.removeAll(pages.map { it.url }.toSet())
            }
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

        try {
            val body: ByteArray
            val contentType: String
            if (isData) {
                if (mediaType != "image") return null
                val decoded = Media.decodeDataUri(mediaUrl) ?: return null
                if (decoded.first.size < 64) return null // marcadores de posición diminutos
                body = decoded.first
                contentType = decoded.second
            } else {
                val res = fetcher.fetchBytes(mediaUrl, maxMediaBytes)
                body = res.body
                contentType = res.contentType
            }
            val ext = Media.guessExt(if (isData) "" else mediaUrl, contentType, mediaType, body)
            if (ext == null) {
                failedMedia += key
                return null
            }
            val filename = Urls.safeFilename(key, ext)
            File(mediaDir, filename).writeBytes(body)
            val rel = "media/$filename"
            downloadedMedia[key] = rel
            return rel
        } catch (e: MediaTooLargeException) {
            log("[!] $mediaType omitido por tamaño (${e.message}): $mediaUrl")
        } catch (e: Exception) {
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
            val lines = queue.filter { it.first !in visited }.map { "${it.second}\t${it.first}" }
            File(outputDir, PENDING_FILE).writeText(
                "# ${lines.size} URLs pendientes · ${pages.size} páginas guardadas · ${visited.size} visitadas\n" +
                    lines.joinToString("\n") + if (lines.isNotEmpty()) "\n" else "",
                Charsets.UTF_8,
            )
        } catch (_: Exception) {
        }
    }

    /** En rastreos largos el estado (que crece con cada página) se guarda como mucho cada 15 s. */
    private fun saveStateThrottled() {
        val interval = if (pages.size > 200) 15_000L else 0L
        if (System.currentTimeMillis() - lastSave >= interval) saveState()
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
        // Evita bucles infinitos en webs sin contenido (sin límite si se recorre todo el dominio).
        val maxAttempts = if (unlimitedPages) Int.MAX_VALUE else maxPages * 10
        try {
            while (queue.isNotEmpty() && pages.size < maxPages && attempts < maxAttempts) {
                if (cancelled.get()) throw InterruptedException()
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
                        pages += Page(pageUrl, depth, extracted.title, extracted.blocks, extracted.links)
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
                saveStateThrottled()
                writePending()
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
