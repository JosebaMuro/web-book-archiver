package com.webbookarchiver.core.avatar

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Avatares de Infinito Avatares (muse-avatar): misma lógica que tests/test_muse.py. */
class MuseTest {
    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> for ((n, b) in files) { z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } }
        return out.toByteArray()
    }

    private fun infinitoPack(): ByteArray {
        val man = JSONObject().put("format", "muse-avatar").put("version", 1).put("id", "gata").put("name", "Gata Ñú")
            .put("still", "avatar.png")
            .put("states", JSONObject().put("idle", "animations/idle.gif").put("working", "animations/working.gif"))
            .put("custom_states", JSONArray()
                .put(JSONObject().put("id", "feliz").put("name", "Feliz").put("triggers", JSONArray().put("genial").put("qué bien"))
                    .put("clip", "animations/x-feliz.gif"))
                .put(JSONObject().put("id", "roto").put("clip", "../../fuera.gif")))
        return zip("avatar.json" to man.toString().toByteArray(), "avatar.png" to ByteArray(80) { 1 },
            "animations/idle.gif" to "GIF89a-idle".toByteArray(), "animations/working.gif" to "GIF89a-w".toByteArray(),
            "animations/x-feliz.gif" to "GIF89a-f".toByteArray())
    }

    @Test
    fun statesFromName() {
        assertEquals(listOf("connecting", "idle") to false, Muse.statesFromName("idle-and-connecting.mp4"))
        assertEquals(listOf("making_something") to true, Muse.statesFromName("animations/making-something_dark.mp4"))
        assertEquals(emptyList<String>() to false, Muse.statesFromName("retrato.webp"))
    }

    @Test
    fun importsInfinitoPackAndKeepsVoiceApart(@TempDir tmp: File) {
        val store = AvatarStore(File(tmp, "avatares"))
        val e = store.import(ByteArrayInputStream(infinitoPack()))
        assertEquals(AvatarStore.INFINITO + "gata-nu", e.id)
        assertEquals(File(tmp, "infinito/avatares"), e.dir.parentFile)
        val p = assertNotNull(e.spec.muse)
        assertEquals("Gata Ñú", e.spec.name)
        assertEquals("avatar.png", e.spec.image)
        assertFalse(e.spec.isBuiltIn)
        assertEquals("animations/working.gif", p.clip("making_something"))
        assertEquals("animations/idle.gif", p.clip("waking"))
        assertEquals("x-feliz", p.moodFor("¡Qué bien, otro capítulo!"))
        assertEquals("x-feliz", p.moodFor("Es GENIAL."))
        assertNull(p.moodFor("Nada especial"))
        assertEquals(listOf("animations/x-feliz.gif", null), p.custom.map { it.clip })
        assertFalse(File(tmp, "fuera.gif").exists())
        assertEquals(listOf(e.id), store.list().map { it.id })
        store.setActive(e.id)
        store.save(e.dir, store.active()!!.spec.copy(rate = 1.4f, voice = "es-x"))
        val again = store.active()!!.spec
        assertEquals(1.4f, again.rate)
        assertEquals("muse-avatar", JSONObject(File(e.dir, "avatar.json").readText()).getString("format"))
        // Exportar e importar en otra colección.
        val out = ByteArrayOutputStream()
        store.export(e.dir, out)
        val names = ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { z -> generateSequence { z.nextEntry?.name }.toList() }
        assertTrue(names.containsAll(listOf("avatar.json", "avatar.png", "animations/idle.gif")))
        val other = AvatarStore(File(tmp, "otro/avatares")).import(ByteArrayInputStream(out.toByteArray()))
        assertNotNull(other.spec.muse?.clip("working"))
        store.delete(e.id)
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun importsCommunityPackOnePerFolder(@TempDir tmp: File) {
        val files = listOf("robot", "zorro").flatMap { t ->
            listOf("$t/avatar.webp" to ByteArray(50), "$t/animations/idle-and-connecting.mp4" to ByteArray(100),
                "$t/animations/working.mp4" to ByteArray(100), "$t/__MACOSX/._idle.mp4" to ByteArray(1))
        }.toTypedArray()
        val store = AvatarStore(File(tmp, "avatares"))
        store.import(ByteArrayInputStream(zip(*files)))
        assertEquals(listOf("robot", "zorro"), store.list().map { it.spec.name }.sorted())
        val p = store.list().first().spec.muse!!
        assertEquals(p.states["idle"], p.states["connecting"])
        assertEquals("avatar.webp", p.still)
    }

    @Test
    fun wbavatarStillImports(@TempDir tmp: File) {
        val fixture = File(System.getProperty("wba.fixtures"), "../avatar/ejemplo.wbavatar")
        val e = AvatarStore(File(tmp, "avatares")).import(fixture.inputStream())
        assertNull(e.spec.muse)
        assertEquals("Señor Ejemplo", e.spec.name)
    }
}
