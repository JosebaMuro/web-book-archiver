package com.webbookarchiver.core

import com.webbookarchiver.core.llm.GraphExtractor
import java.io.File
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GraphTest {
    private fun pages() = listOf(
        Page("https://e.com/", 0, "Bordado", listOf(
            Block("heading", "Puntadas básicas", level = "h2"),
            Block("text", "El punto de cadeneta es una puntada decorativa de la Royal School of Needlework.", tag = "p"),
            Block("text", "El punto de cadeneta se usa en bordes. La Royal School of Needlework lo enseña.", tag = "p"),
            Block("image", path = "media/cadeneta.png", alt = "Punto de cadeneta", url = "https://e.com/c.png"),
            Block("audio", path = null, url = "https://e.com/clase.mp3"),
        ), links = listOf("https://e.com/cadeneta", "https://fuera.com/x")),
        Page("https://e.com/cadeneta", 1, "Cadeneta", listOf(
            Block("heading", "Resumen (IA)", level = "h4"),
            Block("text", "Texto de resumen que no cuenta.", tag = "blockquote"),
            Block("text", "La cadeneta abierta y la cadeneta cerrada son variantes del punto de cadeneta.", tag = "p"),
            Block("text", "Cada punto de cadeneta forma un bucle.", tag = "p"),
            Block("image", path = "media/cadeneta.png", alt = "Punto de cadeneta"),
        ), links = listOf("https://e.com/")),
    )

    @Test
    fun nodesAndEdgesMatchDesktop() {
        val g = Graph.build(pages(), "Libro")
        assertEquals(listOf("Bordado", "Cadeneta"), g.nodes.filter { it.type == "page" }.map { it.label })
        assertEquals(listOf("Puntadas básicas"), g.nodes.filter { it.type == "section" }.map { it.label })
        assertEquals(listOf("image" to "media/cadeneta.png", "audio" to null), g.nodes.filter { it.type == "media" }.map { it.kind to it.path })
        // Mismo resultado que src/graph.py con estas páginas (tests/test_graph.py).
        assertEquals(setOf("punto de cadeneta", "puntadas básicas", "Royal School of Needlework"),
            g.nodes.filter { it.type == "concept" }.map { it.label }.toSet())
        val e = g.edges.map { Triple3(it.source, it.target, it.type) }.toSet()
        assertTrue(Triple3("p1", "p2", "links") in e && Triple3("p2", "p1", "links") in e)
        assertTrue(Triple3("p1", "s1_1", "contains") in e)
        assertTrue(Triple3("p1", "m1", "includes") in e && Triple3("p2", "m1", "includes") in e)
    }

    private data class Triple3(val a: String, val b: String, val c: String)

    @Test
    fun aiRelationsAreMergedIntoConcepts() {
        val parsed = GraphExtractor.parse(
            "Aquí tienes:\n```json\n[{\"s\":\"Punto de cadeneta\",\"r\":\"se usa en\",\"o\":\"bordes\"}, [\"a\",\"b\"], {\"s\":\"\",\"r\":\"x\",\"o\":\"y\"}]\n```", 1,
        )
        assertEquals(listOf(Triple("Punto de cadeneta", "se usa en", "bordes", 1)), parsed)
        val g = Graph.withRelations(Graph.build(pages(), "Libro"), parsed)
        val rel = g.edges.single { it.type == "relation" }
        assertEquals("c:punto de cadeneta", rel.source) // se une al concepto ya existente
        assertEquals("se usa en", rel.label)
        assertTrue(g.nodes.any { it.id == rel.target && it.label == "bordes" })
    }

    @Test
    fun writesAllFilesAndZipWithMedia(@org.junit.jupiter.api.io.TempDir dir: File) {
        File(dir, "media").mkdirs()
        File(dir, "media/cadeneta.png").writeBytes(byteArrayOf(1, 2, 3))
        val files = Graph.writeFiles(Graph.build(pages(), "Libro <1>"), dir, "e_com")
        assertEquals(listOf("e_com.grafo.html", "e_com.grafo.json", "e_com.graphml", "e_com.grafo.zip"), files.map { it.name })
        val html = files[0].readText()
        assertFalse("/*GRAPH_DATA*/" in html)
        assertTrue("Libro &lt;1&gt;" in html && "\"nodes\"" in html)
        javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(files[2])
        ZipFile(files[3]).use { z ->
            assertEquals(
                listOf("e_com/e_com.grafo.html", "e_com/e_com.grafo.json", "e_com/e_com.graphml", "e_com/media/cadeneta.png"),
                z.entries().toList().map { it.name }.sorted(),
            )
        }
        val back = Page.fromJson(pages()[0].toJson())
        assertEquals(listOf("https://e.com/cadeneta", "https://fuera.com/x"), back.links)
    }
}
