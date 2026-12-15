package com.webbookarchiver.core.avatar

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.text.Normalizer
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Avatares animados de Infinito Avatares (formato «muse-avatar»), el editor de
 * Joseba (github.com/JosebaMuro/9000-tokens, MIT) que va dentro del APK en su
 * versión ligera. Un avatar es una carpeta con avatar.json, la imagen fija y un
 * clip por estado (animations/idle.gif…), como los de Meta Muse, más estados
 * propios (escenas y estados de ánimo) que se activan con palabras clave.
 * Misma lógica que src/muse.py en el escritorio.
 */
data class CustomState(
    val id: String,
    val name: String,
    val kind: String = "",
    val triggers: List<String> = emptyList(),
    val clip: String? = null,
)

data class MusePack(
    val name: String,
    val still: String? = null,
    val states: Map<String, String> = emptyMap(),
    val dark: Map<String, String> = emptyMap(),
    val custom: List<CustomState> = emptyList(),
) {
    /** Clip de un estado («x-<id>» para los propios), con los respaldos de Muse. */
    fun clip(state: String, night: Boolean = false): String? {
        var s = state
        if (s.startsWith("x-")) {
            custom.firstOrNull { it.id == s.removePrefix("x-") }?.clip?.let { return it }
            s = "idle"
        }
        var n = 0
        while (s.isNotEmpty() && n++ < 6) {
            if (night) dark[s]?.let { return it }
            states[s]?.let { return it }
            s = Muse.FALLBACK[s] ?: ""
        }
        return null
    }

    /** Estado propio cuyas palabras clave dice el texto (sin tildes ni mayúsculas). */
    fun moodFor(text: String): String? {
        val low = Muse.plain(text).lowercase()
        val words = Regex("[a-z0-9]+").findAll(low).map { it.value }.toSet()
        for (cs in custom) {
            if (cs.clip == null) continue
            for (t0 in cs.triggers) {
                val t = Muse.plain(t0).lowercase().trim()
                if (t.isNotEmpty() && ((' ' in t && t in low) || t in words)) return "x-" + cs.id
            }
        }
        return null
    }

    /** Número de estados con clip propio (para mostrarlo). */
    val animatedCount: Int get() = Muse.STATES.count { states.containsKey(it) } + custom.count { it.clip != null }
}

object Muse {
    const val FORMAT = "muse-avatar"
    const val VOICE_FILE = "wba-voz.json"
    val STATES = listOf("waking", "idle", "connecting", "working", "waiting_for_subagents", "making_something", "milestone_level_up")
    val FALLBACK = mapOf(
        "connecting" to "idle", "waking" to "idle", "waiting_for_subagents" to "working",
        "working" to "idle", "making_something" to "working", "milestone_level_up" to "idle",
    )
    /** Estados que se ven una vez y vuelven al de fondo. */
    val ONCE = setOf("waking", "milestone_level_up")
    val IMAGE_EXT = setOf("webp", "png", "jpg", "jpeg", "gif")
    val CLIP_EXT = setOf("mp4", "webm", "m4v", "mov", "gif", "webp")
    val VIDEO_EXT = setOf("mp4", "webm", "m4v", "mov")
    const val MAX_FILE = 200_000_000L
    const val MAX_TOTAL = 1_000_000_000L
    private val CUSTOM_ID = Regex("[a-z0-9][a-z0-9-]{0,40}")

    fun plain(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

    /** Ruta relativa limpia que nunca sale de la carpeta del avatar. */
    fun safeRel(rel: String?): String? {
        if (rel.isNullOrEmpty()) return null
        val r = rel.replace('\\', '/')
        if (r.startsWith("/") || ':' in r) return null
        val parts = r.split('/')
        if (parts.any { it.isEmpty() || it == ".." || it == "." }) return null
        return r
    }

    fun isVideo(rel: String) = rel.substringAfterLast('.').lowercase() in VIDEO_EXT

    /** Lee el avatar.json de Infinito (null si no es un paquete muse-avatar). */
    fun load(dir: File): MusePack? {
        val o = try { JSONObject(File(dir, AvatarSpec.FILE).readText()) } catch (_: Exception) { return null }
        if (o.optString("format") != FORMAT) return null
        fun existing(rel: String?): String? = safeRel(rel)?.takeIf { File(dir, it).isFile }
        fun states(m: JSONObject?): Map<String, String> {
            if (m == null) return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (k in m.keys()) if (k in STATES) existing(m.optString(k))?.let { out[k] = it }
            return out
        }
        val custom = ArrayList<CustomState>()
        val arr = o.optJSONArray("custom_states") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            val id = c.optString("id")
            if (!CUSTOM_ID.matches(id)) continue
            val trig = c.optJSONArray("triggers")?.let { t -> (0 until t.length()).map { t.optString(it) }.filter { it.isNotBlank() } } ?: emptyList()
            custom += CustomState(id, c.optString("name", id).ifBlank { id }, c.optString("kind"), trig, existing(c.optString("clip", "")))
        }
        return MusePack(
            name = o.optString("name").trim().ifEmpty { dir.name },
            still = existing(o.optString("still", "")),
            states = states(o.optJSONObject("states")),
            dark = states(o.optJSONObject("dark")),
            custom = custom,
        )
    }

    /** Estados que nombra un archivo: «idle.mp4», «making-something.mp4», «working_dark.mp4»… */
    fun statesFromName(name: String): Pair<List<String>, Boolean> {
        val n = name.substringAfterLast('/').substringBeforeLast('.').lowercase().replace(Regex("[^a-z0-9]+"), "_")
        val words = n.split('_').toSet()
        val dark = words.any { it in setOf("dark", "night", "oscuro") }
        fun has(vararg ws: String) = ws.any { it in words || (it.length > 6 && n.contains(it)) }
        val out = ArrayList<String>()
        if (has("milestone", "levelup", "level_up", "celebrate", "celebration", "logro") || ("level" in words && "up" in words)) out += "milestone_level_up"
        if (has("making", "something", "creating", "creando", "making_something")) out += "making_something"
        if (has("working", "thinking", "pensando", "trabajando")) out += "working"
        if (has("waiting", "subagents", "subagent", "esperando")) out += "waiting_for_subagents"
        if (has("waking", "wake", "wakeup", "despertando", "intro")) out += "waking"
        if (has("connecting", "conectando")) out += "connecting"
        if (has("idle", "reposo", "loop", "default")) out += "idle"
        return out to dark
    }

    private fun groupKey(rel: String): String {
        val i = rel.lastIndexOf('/')
        if (i < 0) return ""
        val parent = rel.substring(0, i)
        val last = parent.substringAfterLast('/').lowercase()
        if (last in setOf("animations", "animaciones", "states", "estados", "clips", "videos", "vídeos", "dark", "oscuro")) {
            val j = parent.lastIndexOf('/')
            return if (j < 0) "" else parent.substring(0, j)
        }
        return parent
    }

    fun newId(root: File, name: String): String {
        val base = plain(name).lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).ifEmpty { "avatar" }
        var id = base
        var n = 2
        while (File(root, id).exists()) id = "$base-${n++}"
        return id
    }

    /**
     * Importa un ZIP de Infinito Avatares (o de la comunidad de Muse) en [root]:
     * un avatar por carpeta. Los archivos se descomprimen primero a [tmp], en
     * disco (los clips pueden pesar mucho), y se devuelve la carpeta de cada avatar.
     */
    fun importZip(input: InputStream, root: File, tmp: File): List<File> {
        tmp.deleteRecursively()
        tmp.mkdirs()
        try {
            val files = LinkedHashMap<String, File>()
            var total = 0L
            var n = 0
            ZipInputStream(input).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    val rel = safeRel(e.name) ?: continue
                    if (e.isDirectory) continue
                    val base = rel.substringAfterLast('/')
                    val ext = base.substringAfterLast('.', "").lowercase()
                    if (base.startsWith(".") || "__MACOSX" in rel) continue
                    if (base != AvatarSpec.FILE && ext !in IMAGE_EXT && ext !in CLIP_EXT) continue
                    val f = File(tmp, "f${n++}")
                    f.outputStream().use { out ->
                        val buf = ByteArray(1 shl 16)
                        var size = 0L
                        while (true) {
                            val r = zip.read(buf)
                            if (r < 0) break
                            size += r
                            total += r
                            require(size <= MAX_FILE) { "$base es demasiado grande para un avatar." }
                            require(total <= MAX_TOTAL) { "El paquete es demasiado grande." }
                            out.write(buf, 0, r)
                        }
                    }
                    files[rel] = f
                }
            }
            val groups = files.keys.groupBy { groupKey(it) }.toSortedMap()
            val out = ArrayList<File>()
            val errors = ArrayList<String>()
            for ((key, rels) in groups) {
                val name = key.substringAfterLast('/').ifEmpty { "Avatar" }
                try {
                    out += importGroup(rels.associate { (if (key.isEmpty()) it else it.removePrefix("$key/")) to files.getValue(it) }, name, root)
                } catch (e: IllegalArgumentException) {
                    errors += if (key.isEmpty()) (e.message ?: "") else "$key: ${e.message}"
                }
            }
            require(out.isNotEmpty()) { errors.joinToString("; ").ifEmpty { "No encontré imágenes ni clips de avatar (.webp, .png, .gif, .mp4…)." } }
            return out
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun importGroup(byRel: Map<String, File>, name0: String, root: File): File {
        var name = name0
        var still: String? = null
        val states = LinkedHashMap<String, String>()
        val dark = LinkedHashMap<String, String>()
        val custom = ArrayList<JSONObject>()
        val man = byRel[AvatarSpec.FILE]?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }?.takeIf { it.optString("format") == FORMAT }
        fun inPack(rel: String?) = safeRel(rel)?.takeIf { it in byRel }
        if (man != null) {
            name = man.optString("name").ifBlank { name }
            still = inPack(man.optString("still", ""))
            for ((src, dst) in listOf(man.optJSONObject("states") to states, man.optJSONObject("dark") to dark)) {
                src ?: continue
                for (k in src.keys()) if (k in STATES) inPack(src.optString(k))?.let { dst[k] = it }
            }
            val arr = man.optJSONArray("custom_states") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                if (!CUSTOM_ID.matches(c.optString("id"))) continue
                val copy = JSONObject(c.toString())
                inPack(c.optString("clip", "")).let { if (it == null) copy.remove("clip") else copy.put("clip", it) }
                inPack(c.optString("pose", "")).let { if (it == null) copy.remove("pose") else copy.put("pose", it) }
                custom += copy
            }
        } else {
            val stills = ArrayList<String>()
            val unnamed = ArrayList<String>()
            for (r in byRel.keys.sorted()) {
                if (r == AvatarSpec.FILE) continue
                val ext = r.substringAfterLast('.', "").lowercase()
                val (found, isDark) = statesFromName(r)
                val inClips = '/' in r
                if (found.isEmpty()) {
                    if (ext in IMAGE_EXT && ext != "gif" && !inClips) stills += r else if (ext in CLIP_EXT) unnamed += r
                    continue
                }
                if (ext in setOf("png", "jpg", "jpeg") && !inClips) { stills += r; continue }
                for (s in found) {
                    val m = if (isDark) dark else states
                    val old = m[s]
                    if (old == null || r.length < old.length) m[s] = r
                }
            }
            still = stills.firstOrNull { b -> listOf("avatar", "main", "still", "portrait").any { b.substringAfterLast('/').lowercase().contains(it) } }
                ?: stills.firstOrNull()
            for (r in unnamed) {
                listOf("idle", "working", "making_something", "milestone_level_up", "waking").firstOrNull { it !in states }?.let { states[it] = r }
            }
        }
        require(still != null || states.isNotEmpty()) { "no tiene imagen ni clips" }

        root.mkdirs()
        val id = newId(root, name)
        val dir = File(root, id)
        File(dir, "animations").mkdirs()
        val copied = HashMap<String, String>()
        fun copyIn(src: String, dst0: String): String {
            copied[src]?.let { return it }
            val dst = dst0 + "." + src.substringAfterLast('.').lowercase()
            val target = File(dir, dst)
            target.parentFile?.mkdirs()
            byRel.getValue(src).copyTo(target, overwrite = true)
            copied[src] = dst
            return dst
        }
        try {
            val m = JSONObject().put("format", FORMAT).put("version", 1).put("id", id).put("name", name)
                .put("source", "importado en Web Book Archiver")
            still?.let { m.put("still", copyIn(it, "avatar")) }
            m.put("states", JSONObject().apply { for ((s, r) in states) put(s, copyIn(r, "animations/" + s.replace('_', '-'))) })
            if (dark.isNotEmpty()) m.put("dark", JSONObject().apply { for ((s, r) in dark) put(s, copyIn(r, "animations/" + s.replace('_', '-') + "-dark")) })
            if (custom.isNotEmpty()) {
                val arr = JSONArray()
                for (c in custom) {
                    c.optString("clip", "").takeIf { it.isNotEmpty() }?.let { c.put("clip", copyIn(it, "animations/x-" + c.getString("id"))) }
                    c.optString("pose", "").takeIf { it.isNotEmpty() }?.let { c.put("pose", copyIn(it, "poses/" + c.getString("id"))) }
                    arr.put(c)
                }
                m.put("custom_states", arr)
            }
            File(dir, AvatarSpec.FILE).writeText(m.toString(2))
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw e
        }
        return dir
    }

    /** ¿Es un paquete de Infinito/Muse y no un .wbavatar? (mira el avatar.json o si hay vídeos). */
    fun looksLikePack(names: List<String>, manifest: String?): Boolean =
        (manifest != null && runCatching { JSONObject(manifest).optString("format") == FORMAT }.getOrDefault(false)) ||
            names.any { isVideo(it) }

    /** Escribe el avatar como .zip de Infinito/Muse (lo importan Infinito y WBA). */
    fun export(dir: File, out: OutputStream) {
        ZipOutputStream(out).use { zip ->
            dir.walkTopDown().filter { it.isFile && !it.name.endsWith(".tmp") }.sortedBy { it.path }.forEach { f ->
                zip.putNextEntry(ZipEntry(f.relativeTo(dir).invariantSeparatorsPath))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }
}
