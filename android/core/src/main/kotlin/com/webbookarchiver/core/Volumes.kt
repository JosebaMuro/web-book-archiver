package com.webbookarchiver.core

import java.io.File

/**
 * Reparto del archivo en fascículos (misma lógica que src/volumes.py): libros
 * enormes fallan al generarse o no los abre ningún lector. Las páginas se agrupan
 * en orden, sin partir ninguna, hasta un tamaño estimado y un número de capítulos.
 */
object Volumes {
    private const val OVERHEAD = 1.15
    private const val PAGE_BASE_BYTES = 6_000L

    fun estimatePageBytes(page: Page, mediaDir: File, seen: MutableSet<String>? = null): Long {
        var total = PAGE_BASE_BYTES
        for (b in page.blocks) {
            when (b.type) {
                "image" -> {
                    val f = Books.resolveMedia(b.path, mediaDir) ?: continue
                    if (Books.EPUB_IMAGE_TYPES[Urls.extension(f.name.lowercase())] == null) continue
                    if (seen != null && !seen.add(f.name)) continue
                    total += f.length()
                }
                "table" -> total += (b.rows ?: emptyList()).sumOf { row -> row.sumOf { it.length } } * 2L
                else -> total += (b.text?.length ?: 0) * 2L
            }
        }
        return (total * OVERHEAD).toLong()
    }

    /**
     * Devuelve los fascículos como vistas (subList) de [pages]: si las páginas
     * están en disco ([PageStore]) se leen al encuadernar, sin copiarlas en memoria.
     */
    fun split(pages: List<Page>, mediaDir: File, maxMb: Double = 500.0, maxChapters: Int = 0): List<List<Page>> {
        if (pages.isEmpty()) return emptyList()
        val limit = if (maxMb > 0) (maxMb * 1024 * 1024).toLong() else 0L
        val volumes = mutableListOf<List<Page>>()
        var start = 0
        var size = 0L
        var seen = mutableSetOf<String>()
        for (i in pages.indices) {
            val page = pages[i]
            var add = estimatePageBytes(page, mediaDir, seen)
            val count = i - start
            val full = (limit > 0 && count > 0 && size + add > limit) ||
                (maxChapters > 0 && count >= maxChapters)
            if (full) {
                volumes += pages.subList(start, i)
                start = i; size = 0L; seen = mutableSetOf()
                add = estimatePageBytes(page, mediaDir, seen)
            }
            size += add
        }
        volumes += pages.subList(start, pages.size)
        return volumes
    }

    fun title(bookTitle: String, index: Int, total: Int, first: Int, last: Int): String =
        if (total <= 1) bookTitle else "$bookTitle — Volumen $index de $total (capítulos $first–$last)"

    /** Nombre (sin extensión) de los ficheros de un volumen: «web - volumen 2 de 5». */
    fun stem(base: String, index: Int, total: Int): String =
        if (total <= 1) base else "$base - volumen $index de $total"

    /** Ficheros de un volumen (libros y grafo). */
    val SUFFIXES = listOf(".epub", ".pdf", ".grafo.html", ".grafo.json", ".graphml", ".grafo.zip")
    private val VOLUME_RE = Regex(" - volumen \\d+ de( \\d+)?")
    private val PART_RE = Regex(" - volumen (\\d+) de")
    private val FASCICLE_RE = Regex("_fasciculo_\\d+")

    /**
     * Volúmenes (o fascículos de versiones anteriores) de una ejecución anterior en
     * [dir] con alguno de [suffixes]: ya no corresponden al trabajo nuevo.
     */
    fun staleFiles(dir: File, base: String, suffixes: List<String> = SUFFIXES): List<File> =
        dir.listFiles()?.filter { f ->
            if (!f.isFile || !f.name.startsWith(base)) return@filter false
            val suffix = suffixes.firstOrNull { f.name.endsWith(it) } ?: return@filter false
            val rest = f.name.substring(base.length, f.name.length - suffix.length)
            VOLUME_RE.matches(rest) || FASCICLE_RE.matches(rest)
        }?.sortedBy { it.name } ?: emptyList()

    /**
     * Nombre provisional de un volumen cuando aún no se sabe cuántos habrá (el archivado
     * va por partes porque la web no cabe en el espacio de trabajo): «web - volumen 3 de».
     * Al terminar, [finishNames] los renombra todos de golpe a «web - volumen 3 de N».
     */
    fun partStem(base: String, index: Int): String = "$base - volumen $index de"

    fun partTitle(bookTitle: String, index: Int, first: Int, last: Int): String =
        "$bookTitle — Volumen $index (capítulos $first–$last)"

    /** Ficheros finales o provisionales de los volúmenes de [base] en [dir] (libros y grafos). */
    fun outputFiles(dir: File, base: String): List<File> =
        dir.listFiles()?.filter { f ->
            if (!f.isFile || !f.name.startsWith(base)) return@filter false
            val suffix = SUFFIXES.firstOrNull { f.name.endsWith(it) } ?: return@filter false
            val rest = f.name.substring(base.length, f.name.length - suffix.length)
            rest.isEmpty() || VOLUME_RE.matches(rest)
        }?.sortedBy { it.name } ?: emptyList()

    /** Bytes de los libros y grafos ya generados (no cuentan como espacio de trabajo). */
    fun outputBytes(dir: File, base: String): Long = outputFiles(dir, base).sumOf { it.length() }

    /**
     * Al terminar un archivado por partes: «web - volumen 3 de.pdf» pasa a ser
     * «web - volumen 3 de N.pdf» (o «web.pdf» si solo hubo uno). Devuelve los ficheros
     * finales de los volúmenes, en orden.
     */
    fun finishNames(dir: File, base: String, total: Int): List<File> {
        for (f in dir.listFiles() ?: emptyArray()) {
            if (!f.isFile || !f.name.startsWith(base)) continue
            val suffix = SUFFIXES.firstOrNull { f.name.endsWith(it) } ?: continue
            val m = PART_RE.matchEntire(f.name.substring(base.length, f.name.length - suffix.length)) ?: continue
            val n = m.groupValues[1].toInt()
            val target = File(dir, (if (total <= 1) base else stem(base, n, total)) + suffix)
            if (target.exists()) target.delete()
            f.renameTo(target)
        }
        return outputFiles(dir, base)
    }

    /** Ficheros de media/ que usa una página (imágenes, audio, vídeo). */
    fun mediaNames(page: Page): Set<String> =
        page.blocks.mapNotNullTo(HashSet()) { b -> b.path?.takeIf { it.isNotEmpty() }?.substringAfterLast('/') }

    /**
     * Para cada fichero de media/, el último volumen (desde 0) que lo usa: después de
     * generar ese volumen ya se puede borrar. Lee las páginas una vez (de disco).
     */
    fun mediaLastUse(volumes: List<List<Page>>): Map<String, Int> {
        val last = HashMap<String, Int>()
        volumes.forEachIndexed { i, vol -> for (p in vol) for (n in mediaNames(p)) last[n] = i }
        return last
    }

    /** Borra esos ficheros de [mediaDir]; devuelve los bytes liberados. */
    fun removeMedia(mediaDir: File, names: Collection<String>): Long {
        var freed = 0L
        for (n in names) {
            val f = File(mediaDir, n)
            if (f.isFile) { val len = f.length(); if (f.delete()) freed += len }
        }
        return freed
    }
}
