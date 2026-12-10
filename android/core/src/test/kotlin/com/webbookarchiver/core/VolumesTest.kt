package com.webbookarchiver.core

import kotlin.test.assertEquals
import kotlin.test.Test
import java.io.File
import java.nio.file.Files

class VolumesTest {
    private fun page(i: Int, textLen: Int = 1000, img: String? = null): Page {
        val blocks = mutableListOf(Block("text", text = "x".repeat(textLen), tag = "p"))
        if (img != null) blocks += Block("image", path = "media/$img")
        return Page("https://a.org/$i", 0, "P$i", blocks)
    }

    @Test fun splitsBySizeKeepingOrder() {
        val media = Files.createTempDirectory("vol").toFile()
        repeat(6) { File(media, "i$it.png").writeBytes(ByteArray(400_000)) }
        val pages = (0 until 6).map { page(it, img = "i$it.png") }
        val vols = Volumes.split(pages, media, maxMb = 1.0)
        assertEquals(pages, vols.flatten())
        assertEquals(listOf(2, 2, 2), vols.map { it.size })
    }

    @Test fun chapterLimitAndDisabled() {
        val tmp = Files.createTempDirectory("vol").toFile()
        val pages = (0 until 10).map { page(it) }
        assertEquals(1, Volumes.split(pages, tmp, maxMb = 0.0).size)
        assertEquals(listOf(4, 4, 2), Volumes.split(pages, tmp, maxMb = 0.0, maxChapters = 4).map { it.size })
        assertEquals(listOf(1, 1), Volumes.split(listOf(page(0, 3_000_000), page(1)), tmp, maxMb = 1.0).map { it.size })
    }

    @Test fun names() {
        assertEquals("web", Volumes.stem("web", 1, 1))
        assertEquals("web_fasciculo_03", Volumes.stem("web", 3, 16))
        assertEquals("T — Fascículo 2 de 3 (capítulos 11–20)", Volumes.title("T", 2, 3, 11, 20))
    }
}
