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

    fun split(pages: List<Page>, mediaDir: File, maxMb: Double = 500.0, maxChapters: Int = 0): List<List<Page>> {
        if (pages.isEmpty()) return emptyList()
        val limit = if (maxMb > 0) (maxMb * 1024 * 1024).toLong() else 0L
        val volumes = mutableListOf<List<Page>>()
        var current = mutableListOf<Page>()
        var size = 0L
        var seen = mutableSetOf<String>()
        for (page in pages) {
            var add = estimatePageBytes(page, mediaDir, seen)
            val full = (limit > 0 && current.isNotEmpty() && size + add > limit) ||
                (maxChapters > 0 && current.size >= maxChapters)
            if (full) {
                volumes += current
                current = mutableListOf(); size = 0L; seen = mutableSetOf()
                add = estimatePageBytes(page, mediaDir, seen)
            }
            current += page
            size += add
        }
        if (current.isNotEmpty()) volumes += current
        return volumes
    }

    fun title(bookTitle: String, index: Int, total: Int, first: Int, last: Int): String =
        if (total <= 1) bookTitle else "$bookTitle — Fascículo $index de $total (capítulos $first–$last)"

    fun stem(base: String, index: Int, total: Int): String {
        if (total <= 1) return base
        val width = maxOf(2, total.toString().length)
        return base + "_fasciculo_" + index.toString().padStart(width, '0')
    }
}
