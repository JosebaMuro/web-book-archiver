package com.webbookarchiver.core.avatar

import com.webbookarchiver.core.llm.FakeVisionLocal
import com.webbookarchiver.core.llm.Router
import com.webbookarchiver.core.llm.TestConfig
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AvatarTest {
    private fun near(a: Float, b: Float, eps: Float = 0.01f) = kotlin.math.abs(a - b) <= eps

    @Test
    fun parsesGemmaBoxesInThousandths() {
        val raw = """
            ```json
            {"tipo": "cara", "descripcion": "un gato con gorra",
             "cara": [200, 300, 700, 700], "ojo_izq": [350, 380, 420, 480],
             "ojo_der": [350, 520, 420, 620], "boca": [560, 440, 620, 560]}
            ```
        """.trimIndent()
        val s = FaceLocator.parse(raw)
        assertEquals(AvatarKind.FACE, s.kind)
        assertEquals("un gato con gorra", s.description)
        val face = assertNotNull(s.face)
        assertTrue(near(face.x, 0.3f) && near(face.y, 0.2f) && near(face.w, 0.4f) && near(face.h, 0.5f))
        assertTrue(near(s.leftEye!!.cx, 0.43f))
        assertTrue(near(s.rightEye!!.cx, 0.57f))
        assertTrue(near(s.mouth!!.cy, 0.59f))
    }

    @Test
    fun fixesSwappedEyesAndMouthAboveEyes() {
        // Ojos cambiados de lado y una "boca" por encima de los ojos: se corrige.
        val raw = """{"tipo":"cara","cara":[0.2,0.3,0.7,0.7],"ojo_izq":[0.35,0.52,0.42,0.62],"ojo_der":[0.35,0.38,0.42,0.48],"boca":[0.25,0.45,0.3,0.55]}"""
        val s = FaceLocator.parse(raw)
        assertTrue(s.leftEye!!.cx < s.rightEye!!.cx)
        assertTrue(s.mouth!!.cy > s.leftEye!!.cy)
        assertTrue(near(s.mouth!!.cy, 0.2f + 0.5f * 0.77f))
    }

    @Test
    fun objectWithoutFaceGetsCartoonFace() {
        val s = FaceLocator.parse("""{"tipo":"objeto","descripcion":"una taza","cara":[100,200,900,800]}""")
        assertEquals(AvatarKind.OBJECT, s.kind)
        assertEquals("una taza", s.description)
        assertNotNull(s.leftEye); assertNotNull(s.mouth)
        assertTrue(s.face!!.w < 0.6f + 0.01f)
    }

    @Test
    fun garbageAnswerStillGivesUsableAvatar() {
        val s = FaceLocator.parse("No sé qué es esto.")
        assertEquals(AvatarKind.OBJECT, s.kind)
        assertNotNull(s.mouth)
    }

    @Test
    fun manualPlacementFromThreeTaps() {
        val s = FaceLocator.manual(AvatarSpec(), 0.6f to 0.4f, 0.4f to 0.4f, 0.5f to 0.6f)
        assertEquals(AvatarKind.FACE, s.kind)
        assertTrue(near(s.leftEye!!.cx, 0.4f) && near(s.rightEye!!.cx, 0.6f))
        assertTrue(s.face!!.contains(0.5f, 0.6f))
    }

    @Test
    fun locateSendsImageToLocalVisionModel(@TempDir dir: File) {
        val img = File(dir, "foto.png").apply { writeBytes(ByteArray(10)) }
        val local = FakeVisionLocal("""{"tipo":"cara","descripcion":"una persona","cara":[100,100,900,900]}""")
        val r = FaceLocator(Router(TestConfig(emptyList()), local)).locate(img, AvatarSpec(name = "Ana", image = "foto.png"))
        assertEquals(listOf(img.absolutePath), local.requests.single().messages.last().images)
        assertEquals("Ana", r.spec.name)
        assertEquals("foto.png", r.spec.image)
        assertEquals(AvatarKind.FACE, r.spec.kind)
    }

    @Test
    fun savesAndLoads(@TempDir dir: File) {
        assertTrue(AvatarSpec.load(dir).isBuiltIn)
        File(dir, "a.png").writeBytes(ByteArray(4))
        val spec = FaceLocator.parse("""{"tipo":"cara","cara":[100,100,900,900]}""", AvatarSpec(name = "Ana", image = "a.png"))
            .copy(voice = "es-es-x-eea-local", rate = 1.2f, view = ViewMode.FULL)
        AvatarSpec.save(dir, spec)
        assertEquals(spec, AvatarSpec.load(dir))
        // Si falta la imagen, se vuelve al personaje integrado sin perder la voz.
        File(dir, "a.png").delete()
        val loaded = AvatarSpec.load(dir)
        assertNull(loaded.image)
        assertEquals("es-es-x-eea-local", loaded.voice)
    }
}

class SpeechTest {
    @Test
    fun chunksStreamIntoSentences() {
        val c = SentenceChunker()
        val pieces = "Hola, soy tu lector de libros. Este capítulo explica, p. ej., cómo se tejen los puntos. ¿Seguimos?".chunked(7)
        val out = pieces.flatMap { c.feed(it) } + c.flush()
        assertEquals(
            listOf("Hola, soy tu lector de libros.", "Este capítulo explica, p. ej., cómo se tejen los puntos.", "¿Seguimos?"),
            out,
        )
    }

    @Test
    fun longSentenceIsCutAtComma() {
        val c = SentenceChunker(maxChars = 60)
        val text = "Primero se monta la cadeneta de base con el hilo doble, después se hace la vuelta de puntos altos sin parar nunca "
        val out = c.feed(text) + c.flush()
        assertTrue(out.size >= 2)
        assertTrue(out[0].endsWith(","))
    }

    @Test
    fun cleansMarkdownForVoice() {
        assertEquals(
            "Título\nPrimero: lee el capítulo 2.\nVer la guía.",
            SpeechText.clean("## Título\n- **Primero**: lee el `capítulo 2`.\n[Ver la guía](https://x.y/z)."),
        )
    }

    @Test
    fun expressionsFollowTheSentence() {
        assertEquals(Expression.CURIOUS, Expressions.of("¿Quieres que siga?"))
        assertEquals(Expression.HAPPY, Expressions.of("¡Claro que sí!"))
        assertEquals(Expression.SORRY, Expressions.of("Lo siento, no encuentro ese dato."))
        assertEquals(Expression.SURPRISED, Expressions.of("¡Vaya, qué capítulo tan largo."))
        assertEquals(Expression.NEUTRAL, Expressions.of("El capítulo trata de la cadeneta."))
    }

    @Test
    fun mouthFollowsLettersAndRestsAfterwards() {
        val t = MouthTrack("ama", 1000, rate = 1f)
        assertEquals(MouthShape.REST, t.at(900))
        assertTrue(t.at(1000).open > 0.9f) // «a»
        val m = t.at(1000 + Visemes.MS_PER_CHAR.toLong()) // «m»: cerrada
        assertTrue(m.open < 0.1f)
        assertEquals(MouthShape.REST, t.at(1000 + t.durationMs.toLong() + 1))
        // Más rápido = más corto.
        assertTrue(MouthTrack("ama", 0, rate = 2f).durationMs < t.durationMs)
        assertEquals(Visemes.of('a'), Visemes.of(Visemes.plain("á")[0]))
    }
}

class AvatarStoreTest {
    @Test
    fun importsAvatarExportedByDesktop(@TempDir tmp: File) {
        // El mismo archivo lo importa la prueba del escritorio (tests/test_avatar.py): formato común.
        val fixture = File(System.getProperty("wba.fixtures")).parentFile.resolve("avatar/ejemplo.wbavatar")
        val e = fixture.inputStream().use { AvatarStore(tmp).import(it) }
        assertEquals("Señor Ejemplo", e.spec.name)
        assertEquals(AvatarKind.FACE, e.spec.kind)
        assertEquals(ViewMode.FULL, e.spec.view)
        assertEquals("es-ES-ejemplo", e.spec.voice)
        assertTrue(File(e.dir, e.spec.image!!).length() > 1000)
        assertTrue(e.spec.leftEye!!.cx < e.spec.rightEye!!.cx)
        assertTrue(e.spec.mouth!!.cy > e.spec.leftEye!!.cy)
    }

    @Test
    fun exportsAndImportsBetweenStores(@TempDir tmp: File) {
        val a = AvatarStore(File(tmp, "a"))
        assertNull(a.active())
        assertTrue(a.activeSpec().first.isBuiltIn)
        val dir = a.newDir("Gato Ñú")
        assertEquals("gato-nu", dir.name)
        File(dir, "foto.png").writeBytes(ByteArray(500) { it.toByte() })
        val spec = FaceLocator.parse("""{"tipo":"cara","cara":[100,100,900,900]}""", AvatarSpec(name = "Gato Ñú", image = "foto.png"))
            .copy(voice = "es-ES-voz", pitch = 1.3f)
        a.save(dir, spec)
        a.setActive(dir.name)
        assertEquals(spec, a.active()!!.spec)

        val bytes = java.io.ByteArrayOutputStream().also { a.export(dir, it) }.toByteArray()
        val b = AvatarStore(File(tmp, "b"))
        val e = b.import(bytes.inputStream())
        assertEquals("Gato Ñú", e.spec.name)
        assertEquals("imagen.png", e.spec.image)
        assertEquals(500, File(e.dir, "imagen.png").length().toInt())
        assertEquals(spec.mouth, e.spec.mouth)
        assertEquals(1.3f, e.spec.pitch)
        // Importar dos veces no pisa el primero.
        val e2 = b.import(bytes.inputStream())
        assertEquals("gato-nu-2", e2.id)
        assertEquals(2, b.list().size)
        b.delete(e.id)
        assertEquals(listOf("gato-nu-2"), b.list().map { it.id })
    }

    @Test
    fun rejectsFilesThatAreNotAvatars(@TempDir tmp: File) {
        val zip = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.ZipOutputStream(out).use { it.putNextEntry(java.util.zip.ZipEntry("otro.txt")); it.write("hola".toByteArray()); it.closeEntry() }
        }.toByteArray()
        val err = runCatching { AvatarStore(tmp).import(zip.inputStream()) }.exceptionOrNull()
        assertTrue(err is IllegalArgumentException)
    }

    @Test
    fun importIgnoresPathsInsideZip(@TempDir tmp: File) {
        val zip = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.ZipOutputStream(out).use {
                it.putNextEntry(java.util.zip.ZipEntry("avatar.json"))
                it.write("""{"nombre":"X","imagen":"../../evil.png","tipo":"OBJECT"}""".toByteArray()); it.closeEntry()
                it.putNextEntry(java.util.zip.ZipEntry("../../evil.png")); it.write(ByteArray(10)); it.closeEntry()
            }
        }.toByteArray()
        val e = AvatarStore(File(tmp, "s")).import(zip.inputStream())
        assertEquals("imagen.png", e.spec.image)
        assertTrue(File(e.dir, "imagen.png").isFile)
        assertTrue(!File(tmp, "evil.png").exists())
    }
}
