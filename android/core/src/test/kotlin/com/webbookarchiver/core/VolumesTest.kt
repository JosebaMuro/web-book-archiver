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
        assertEquals("web - volumen 3 de 16", Volumes.stem("web", 3, 16))
        assertEquals("T — Volumen 2 de 3 (capítulos 11–20)", Volumes.title("T", 2, 3, 11, 20))
    }

    @Test fun mediaLastUseAndStaleFiles() {
        val vols = listOf(listOf(page(0, img = "a.png"), page(1, img = "b.png")), listOf(page(2, img = "a.png")), listOf(page(3)))
        assertEquals(mapOf("a.png" to 1, "b.png" to 0), Volumes.mediaLastUse(vols))
        val dir = Files.createTempDirectory("vol").toFile()
        for (n in listOf("web - volumen 1 de 3.pdf", "web - volumen 2 de 3.grafo.zip", "web_fasciculo_01.epub",
            "web.epub", "web - copia.pdf", "otra - volumen 1 de 2.pdf")) File(dir, n).writeText("x")
        assertEquals(listOf("web - volumen 1 de 3.pdf", "web - volumen 2 de 3.grafo.zip", "web_fasciculo_01.epub"),
            Volumes.staleFiles(dir, "web").map { it.name })
        File(dir, "web - volumen 4 de.epub").writeText("x")
        assertEquals(4, Volumes.staleFiles(dir, "web").size)
        File(dir, "media").mkdirs(); File(dir, "media/a.png").writeBytes(ByteArray(10))
        assertEquals(10L, Volumes.removeMedia(File(dir, "media"), listOf("a.png", "no.png")))
    }

    @Test fun partsAreRenamedWhenTheTotalIsKnown() {
        val dir = Files.createTempDirectory("vol").toFile()
        for (n in listOf("web - volumen 1 de.pdf", "web - volumen 1 de.grafo.zip", "web - volumen 2 de.pdf", "web - volumen 10 de.epub", "nota.txt"))
            File(dir, n).writeText(n)
        File(dir, "media").mkdirs(); File(dir, "media/a.png").writeBytes(ByteArray(10))
        assertEquals(96L, Volumes.outputBytes(dir, "web"))
        val names = Volumes.finishNames(dir, "web", 10).map { it.name }
        assertEquals(listOf("web - volumen 1 de 10.grafo.zip", "web - volumen 1 de 10.pdf",
            "web - volumen 10 de 10.epub", "web - volumen 2 de 10.pdf"), names)
        assertEquals("web - volumen 2 de.pdf", File(dir, "web - volumen 2 de 10.pdf").readText())
        val one = Files.createTempDirectory("vol").toFile()
        File(one, "web - volumen 1 de.pdf").writeText("x")
        assertEquals(listOf("web.pdf"), Volumes.finishNames(one, "web", 1).map { it.name })
        assertEquals("T — Volumen 3 (capítulos 5–9)", Volumes.partTitle("T", 3, 5, 9))
    }
}
