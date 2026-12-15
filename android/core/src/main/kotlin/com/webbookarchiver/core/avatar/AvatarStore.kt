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
class AvatarStore(val root: File, infinitoRoot: File? = null) {
    data class Entry(val id: String, val dir: File, val spec: AvatarSpec)

    /** Avatares de Infinito Avatares: el editor integrado los guarda aquí (INFINITO_HOME/avatares). */
    val infinitoRoot: File = infinitoRoot ?: File(root.parentFile, "infinito/avatares")

    private val activeFile get() = File(root, "activo.txt")

    fun dirOf(id: String): File = if (id.startsWith(INFINITO)) File(infinitoRoot, id.removePrefix(INFINITO)) else File(root, id)

    fun idOf(dir: File): String = if (dir.parentFile == infinitoRoot) INFINITO + dir.name else dir.name

    fun list(): List<Entry> {
        val own = (root.listFiles()?.filter { it.isDirectory && File(it, AvatarSpec.FILE).isFile } ?: emptyList())
            .sortedBy { it.name }.map { Entry(it.name, it, AvatarSpec.load(it)) }
        val inf = (infinitoRoot.listFiles()?.filter { it.isDirectory && File(it, AvatarSpec.FILE).isFile } ?: emptyList())
            .sortedBy { it.name }.map { Entry(INFINITO + it.name, it, AvatarSpec.load(it)) }.filter { it.spec.muse != null }
        return own + inf
    }

    /** Cambia cuando se crea, borra o edita un avatar (para recargar la lista). */
    fun signature(): List<Pair<String, Long>> = listOf(root, infinitoRoot).flatMap { base ->
        (base.listFiles() ?: emptyArray()).mapNotNull { d -> File(d, AvatarSpec.FILE).takeIf { it.isFile }?.let { it.path to it.lastModified() } }
    }.sortedBy { it.first }

    fun activeId(): String? = runCatching { activeFile.readText().trim() }.getOrNull()
        ?.takeIf { it.isNotEmpty() && File(dirOf(it), AvatarSpec.FILE).isFile }

    /** El avatar activo; si no hay ninguno, el personaje integrado (sin carpeta). */
    fun active(): Entry? = activeId()?.let { id -> dirOf(id).let { Entry(id, it, AvatarSpec.load(it)) } }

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
        if (spec.muse != null) {
            // El avatar.json es de Infinito: WBA solo guarda aparte su voz y su vista.
            File(dir, Muse.VOICE_FILE).writeText(spec.voiceJson().toString(2))
            return
        }
        AvatarSpec.save(dir, spec)
        // Quitar imágenes antiguas que ya no usa.
        dir.listFiles()?.filter { it.isFile && it.name != AvatarSpec.FILE && it.name != spec.image && !it.name.endsWith(".tmp") }
            ?.forEach { it.delete() }
    }

    fun delete(id: String) {
        dirOf(id).deleteRecursively()
        if (activeId() == null) setActive(null)
    }

    /** Escribe el avatar [dir] como .wbavatar. */
    fun export(dir: File, out: OutputStream) {
        if (Muse.load(dir) != null) return Muse.export(dir, out)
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
    fun import(input: InputStream, tmp: File = File(root, ".importando")): Entry {
        // Se mira primero qué es: un paquete de Infinito/Muse o un .wbavatar.
        val buffered = java.io.BufferedInputStream(input, 1 shl 16)
        val f = File(tmp.parentFile ?: root, tmp.name + ".zip")
        f.parentFile?.mkdirs()
        try {
            f.outputStream().use { buffered.copyTo(it) }
            val names = ArrayList<String>()
            var manifest: String? = null
            ZipInputStream(f.inputStream()).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    names += e.name
                    if (e.name.substringAfterLast('/') == AvatarSpec.FILE && manifest == null) manifest = String(readLimited(zip, 1_000_000))
                }
            }
            if (Muse.looksLikePack(names, manifest)) {
                val dirs = f.inputStream().use { Muse.importZip(it, infinitoRoot, tmp) }
                return Entry(INFINITO + dirs.first().name, dirs.first(), AvatarSpec.load(dirs.first()))
            }
            return f.inputStream().use { importWb(it) }
        } finally {
            f.delete()
        }
    }

    private fun importWb(input: InputStream): Entry {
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
        const val INFINITO = "infinito:"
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
