package com.webbookarchiver.core.avatar

import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Colección de avatares: cada uno en su carpeta (avatar.json + su imagen) y uno
 * de ellos activo. Se pueden exportar e importar como archivo .wbavatar (un ZIP
 * con avatar.json y la imagen), el mismo formato en Android y en el escritorio.
 */
class AvatarStore(val root: File) {
    data class Entry(val id: String, val dir: File, val spec: AvatarSpec)

    private val activeFile get() = File(root, "activo.txt")

    fun list(): List<Entry> =
        (root.listFiles()?.filter { it.isDirectory && File(it, AvatarSpec.FILE).isFile } ?: emptyList())
            .sortedBy { it.name }
            .map { Entry(it.name, it, AvatarSpec.load(it)) }

    fun activeId(): String? = runCatching { activeFile.readText().trim() }.getOrNull()
        ?.takeIf { it.isNotEmpty() && File(File(root, it), AvatarSpec.FILE).isFile }

    /** El avatar activo; si no hay ninguno, el personaje integrado (sin carpeta). */
    fun active(): Entry? = activeId()?.let { id -> File(root, id).let { Entry(id, it, AvatarSpec.load(it)) } }

    fun activeSpec(): Pair<AvatarSpec, File> = active()?.let { it.spec to it.dir } ?: (AvatarSpec() to root)

    fun setActive(id: String?) {
        root.mkdirs()
        if (id == null) activeFile.delete() else activeFile.writeText(id)
    }

    /** Carpeta nueva para un avatar (no se guarda hasta llamar a [save]). */
    fun newDir(name: String): File {
        root.mkdirs()
        val base = slug(name)
        var dir = File(root, base)
        var n = 2
        while (dir.exists()) dir = File(root, "$base-${n++}")
        dir.mkdirs()
        return dir
    }

    fun save(dir: File, spec: AvatarSpec) {
        AvatarSpec.save(dir, spec)
        // Quitar imágenes antiguas que ya no usa.
        dir.listFiles()?.filter { it.isFile && it.name != AvatarSpec.FILE && it.name != spec.image && !it.name.endsWith(".tmp") }
            ?.forEach { it.delete() }
    }

    fun delete(id: String) {
        File(root, id).deleteRecursively()
        if (activeId() == null) setActive(null)
    }

    /** Escribe el avatar [dir] como .wbavatar. */
    fun export(dir: File, out: OutputStream) {
        val spec = AvatarSpec.load(dir)
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(AvatarSpec.FILE))
            zip.write(spec.toJson().toString(2).toByteArray())
            zip.closeEntry()
            spec.image?.let { File(dir, it) }?.takeIf { it.isFile }?.let { img ->
                zip.putNextEntry(ZipEntry(img.name))
                img.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    /**
     * Lee un .wbavatar y lo añade a la colección. Comprueba que sea un avatar de
     * verdad (avatar.json válido, una sola imagen de tamaño razonable) y devuelve
     * la entrada creada. La voz se guarda tal cual: si no existe en este equipo se
     * usa la predeterminada.
     */
    fun import(input: InputStream): Entry {
        var json: JSONObject? = null
        val images = HashMap<String, ByteArray>()
        ZipInputStream(input).use { zip ->
            var total = 0L
            while (true) {
                val e = zip.nextEntry ?: break
                if (e.isDirectory) continue
                val name = e.name.substringAfterLast('/')
                val bytes = readLimited(zip, MAX_IMAGE_BYTES)
                total += bytes.size
                require(total <= MAX_IMAGE_BYTES + 1_000_000) { "El archivo es demasiado grande para ser un avatar." }
                when {
                    name == AvatarSpec.FILE -> json = JSONObject(String(bytes))
                    name.substringAfterLast('.').lowercase() in IMAGE_EXT -> images[name] = bytes
                }
            }
        }
        val o = requireNotNull(json) { "No es un avatar de Web Book Archiver (falta avatar.json)." }
        var spec = AvatarSpec.fromJson(o)
        val dir = newDir(spec.name)
        val img = spec.image?.let { wanted -> images[wanted.substringAfterLast('/')] }
        spec = if (img != null) {
            val safe = "imagen." + spec.image!!.substringAfterLast('.').lowercase().filter { it.isLetterOrDigit() }.take(5)
            File(dir, safe).writeBytes(img)
            spec.copy(image = safe)
        } else {
            spec.copy(image = null)
        }
        save(dir, spec)
        return Entry(dir.name, dir, spec)
    }

    companion object {
        const val EXTENSION = "wbavatar"
        const val MAX_IMAGE_BYTES = 20_000_000
        val IMAGE_EXT = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")

        fun slug(name: String): String = Visemes.plain(name).lowercase()
            .replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).ifEmpty { "avatar" }

        private fun readLimited(input: InputStream, max: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                require(out.size() <= max) { "El archivo es demasiado grande para ser un avatar." }
            }
            return out.toByteArray()
        }
    }
}
