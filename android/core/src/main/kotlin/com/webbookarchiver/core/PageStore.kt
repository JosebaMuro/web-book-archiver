package com.webbookarchiver.core

import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

/**
 * Límite de memoria para el contenido de los archivos (páginas, texto, imágenes).
 * Se calcula al empezar cada archivado ([configure]) a partir de la RAM libre del
 * sistema en ese momento y del montón de Java que Android da a la app, dejando
 * margen para el sistema y el resto de la app; nunca pasa de 1 GB. Lo que no
 * cabe se queda en disco.
 */
object MemoryBudget {
    const val MAX_BYTES = 1L shl 30
    private const val MIN_BYTES = 16L shl 20

    @Volatile private var configured: Long? = null

    /** Presupuesto vigente en bytes. */
    val bytes: Long
        get() = configured ?: compute(null, false)

    /**
     * Fija el presupuesto. [systemAvailBytes]: RAM libre del sistema al arrancar
     * (ActivityManager.MemoryInfo.availMem); [lowRam]: móvil con poca memoria.
     */
    fun configure(systemAvailBytes: Long?, lowRam: Boolean): Long =
        compute(systemAvailBytes, lowRam).also { configured = it }

    /** Calcula el presupuesto sin fijarlo. */
    fun compute(systemAvailBytes: Long?, lowRam: Boolean): Long {
        // Del montón de Java, como mucho un tercio de lo que queda libre (el resto es
        // para la interfaz, el WebView, la IA y los picos al encuadernar).
        var b = available() / 3
        // De la RAM libre del sistema, una cuarta parte (una octava en móviles con poca RAM).
        if (systemAvailBytes != null && systemAvailBytes > 0) b = minOf(b, systemAvailBytes / if (lowRam) 8 else 4)
        return b.coerceIn(MIN_BYTES, MAX_BYTES)
    }

    /** Memoria que aún puede pedir la app (montón máximo menos lo ocupado). */
    fun available(): Long {
        val rt = Runtime.getRuntime()
        return rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
    }

    fun describe(b: Long = bytes): String = "${b / (1024 * 1024)} MB"
}

/**
 * Lista de páginas guardada en disco (una página JSON por línea, pages.jsonl).
 * Las páginas se escriben en cuanto llegan y solo se guardan en memoria las
 * últimas leídas mientras quepan en [MemoryBudget]: así una web de miles de
 * páginas no llena la RAM del móvil. Es una [List] normal: los fascículos son
 * subList() de ella y se leen del disco según se encuadernan.
 */
class PageStore(val file: File, private val budgetBytes: Long = MemoryBudget.bytes) : AbstractList<Page>(), AutoCloseable {
    private var offsets = LongArray(64)
    private var count = 0
    private var end = 0L
    private var raf: RandomAccessFile? = null

    /** Caché LRU de páginas ya leídas, limitada por tamaño estimado. */
    private val cache = object : LinkedHashMap<Int, Pair<Page, Long>>(64, 0.75f, true) {}
    private var cacheBytes = 0L

    init {
        file.parentFile?.mkdirs()
        if (file.isFile) index()
    }

    /** Recorre el fichero para saber dónde empieza cada línea (sin cargarlo entero). */
    private fun index() {
        val f = io()
        f.seek(0)
        val buf = ByteArray(256 * 1024)
        var pos = 0L
        var lineStart = 0L
        while (true) {
            val n = f.read(buf)
            if (n < 0) break
            for (i in 0 until n) {
                if (buf[i] == '\n'.code.toByte()) {
                    if (pos + i > lineStart) pushOffset(lineStart)
                    lineStart = pos + i + 1
                }
            }
            pos += n
        }
        // Una última línea sin '\n' es una escritura cortada: se descarta.
        end = lineStart
        if (f.length() != end) f.setLength(end)
    }

    private fun pushOffset(o: Long) {
        if (count == offsets.size) offsets = offsets.copyOf(offsets.size * 2)
        offsets[count++] = o
    }

    private fun io(): RandomAccessFile = raf ?: RandomAccessFile(file, "rw").also { raf = it }

    override val size: Int @Synchronized get() = count

    @Synchronized
    override fun get(index: Int): Page {
        if (index < 0 || index >= count) throw IndexOutOfBoundsException("$index de $count")
        cache[index]?.let { return it.first }
        val start = offsets[index]
        val stop = if (index + 1 < count) offsets[index + 1] else end
        val len = (stop - start - 1).toInt() // sin el '\n'
        val bytes = ByteArray(len)
        val f = io()
        f.seek(start)
        f.readFully(bytes)
        val page = Page.fromJson(JSONObject(String(bytes, Charsets.UTF_8)))
        remember(index, page, len.toLong() * 3)
        return page
    }

    private fun remember(index: Int, page: Page, weight: Long) {
        if (weight > budgetBytes / 4) return // páginas enormes: no se guardan en memoria
        cache[index] = page to weight
        cacheBytes += weight
        val it = cache.entries.iterator()
        while (cacheBytes > budgetBytes && it.hasNext()) {
            cacheBytes -= it.next().value.second
            it.remove()
        }
    }

    /** Añade una página al final (se escribe en disco en el acto). Devuelve los bytes escritos. */
    @Synchronized
    fun append(page: Page): Long {
        val bytes = (page.toJson().toString() + "\n").toByteArray(Charsets.UTF_8)
        val f = io()
        f.seek(end)
        f.write(bytes)
        pushOffset(end)
        end += bytes.size
        return bytes.size.toLong()
    }

    /** Se queda con las primeras [n] páginas (al reanudar, descarta las no guardadas en el estado). */
    @Synchronized
    fun truncate(n: Int) {
        if (n >= count) return
        end = if (n <= 0) 0L else offsets[n]
        count = maxOf(0, n)
        io().setLength(end)
        cache.keys.removeAll { it >= count }
        cacheBytes = cache.values.sumOf { it.second }
    }

    @Synchronized
    fun clear() {
        count = 0
        end = 0
        cache.clear(); cacheBytes = 0
        io().setLength(0)
    }

    /** Libera la caché de páginas (p. ej. cuando el sistema avisa de poca memoria). */
    @Synchronized
    fun trimMemory() {
        cache.clear(); cacheBytes = 0
    }

    @Synchronized
    override fun close() {
        try { raf?.close() } catch (_: Exception) {}
        raf = null
    }

    companion object {
        const val FILE = "pages.jsonl"

        /** Copia [src] en un almacén nuevo en [dest] aplicando [transform] a cada página. */
        fun map(src: List<Page>, dest: File, transform: (Int, Page) -> Page): PageStore {
            val out = PageStore(dest)
            out.clear()
            for (i in src.indices) out.append(transform(i, src[i]))
            return out
        }
    }
}
