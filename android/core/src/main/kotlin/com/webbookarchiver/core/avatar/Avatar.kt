package com.webbookarchiver.core.avatar

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Avatar del asistente, al estilo de los avatares de Muse: cualquier imagen
 * (un retrato, una ilustración, un animal o un objeto) se convierte en un
 * personaje que habla con la voz de las respuestas, con la boca y la expresión
 * sincronizadas. Aquí todo es local y ligero: la IA con visión localiza la cara,
 * los ojos y la boca, y la app anima la imagen en 2D mientras la voz del
 * sistema lee la respuesta.
 */

/** Rectángulo normalizado: 0..1 respecto al ancho y alto de la imagen. */
data class Box(val x: Float, val y: Float, val w: Float, val h: Float) {
    val cx: Float get() = x + w / 2
    val cy: Float get() = y + h / 2
    val right: Float get() = x + w
    val bottom: Float get() = y + h

    fun contains(px: Float, py: Float) = px in x..right && py in y..bottom

    /** El mismo rectángulo recortado a la imagen (null si queda vacío). */
    fun clamped(): Box? {
        if (x >= 0f && y >= 0f && right <= 1f && bottom <= 1f) return if (w < 0.005f || h < 0.005f) null else this
        val l = x.coerceIn(0f, 1f)
        val t = y.coerceIn(0f, 1f)
        val r = right.coerceIn(0f, 1f)
        val b = bottom.coerceIn(0f, 1f)
        return if (r - l < 0.005f || b - t < 0.005f) null else Box(l, t, r - l, b - t)
    }

    fun toJson(): JSONArray = JSONArray().put(x.toDouble()).put(y.toDouble()).put(w.toDouble()).put(h.toDouble())

    companion object {
        fun centered(cx: Float, cy: Float, w: Float, h: Float) = Box(cx - w / 2, cy - h / 2, w, h)

        fun fromJson(a: JSONArray?): Box? =
            if (a == null || a.length() != 4) null
            else Box(a.optDouble(0).toFloat(), a.optDouble(1).toFloat(), a.optDouble(2).toFloat(), a.optDouble(3).toFloat())
                .takeIf { listOf(it.x, it.y, it.w, it.h).none(Float::isNaN) }?.clamped()
    }
}

/**
 * FACE: la imagen tiene cara (persona, dibujo, animal) y se anima su propia boca y ojos.
 * OBJECT: un objeto sin cara; la app le dibuja ojos y boca de dibujo animado encima.
 */
enum class AvatarKind { FACE, OBJECT }

/** Las tres formas de ver el avatar, como en Muse. */
enum class ViewMode(val label: String) {
    VOICE("Solo voz"),
    SIDE("Avatar junto a la conversación"),
    FULL("Pantalla completa (cara a cara)"),
}

data class AvatarSpec(
    val name: String = "Lector",
    /** Archivo de imagen dentro de la carpeta del avatar; null = personaje integrado (un libro). */
    val image: String? = null,
    val kind: AvatarKind = AvatarKind.OBJECT,
    val face: Box? = null,
    /** Ojo que aparece a la izquierda de la imagen. */
    val leftEye: Box? = null,
    val rightEye: Box? = null,
    val mouth: Box? = null,
    /** Qué es, según la IA (p. ej. «un gato atigrado con gorra»). */
    val description: String = "",
    /** Nombre de la voz del sistema (TextToSpeech); null = la predeterminada en español. */
    val voice: String? = null,
    val rate: Float = 1f,
    val pitch: Float = 1f,
    val view: ViewMode = ViewMode.SIDE,
    /** Hablar las respuestas. Si es false el avatar solo gesticula mientras se escribe. */
    val speak: Boolean = true,
    /** Avatar animado de Infinito Avatares (un clip por estado); null = avatar de WBA. */
    val muse: MusePack? = null,
) {
    val isBuiltIn: Boolean get() = image == null && muse == null

    /** Lo que WBA guarda aparte para un avatar de Infinito (voz y vista). */
    fun voiceJson(): JSONObject = JSONObject().apply {
        voice?.let { put("voz", it) }
        put("velocidad", rate.toDouble())
        put("tono", pitch.toDouble())
        put("vista", view.name)
        put("hablar", speak)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("version", 1)
        put("nombre", name)
        image?.let { put("imagen", it) }
        put("tipo", kind.name)
        face?.let { put("cara", it.toJson()) }
        leftEye?.let { put("ojo_izq", it.toJson()) }
        rightEye?.let { put("ojo_der", it.toJson()) }
        mouth?.let { put("boca", it.toJson()) }
        put("descripcion", description)
        voice?.let { put("voz", it) }
        put("velocidad", rate.toDouble())
        put("tono", pitch.toDouble())
        put("vista", view.name)
        put("hablar", speak)
    }

    companion object {
        const val FILE = "avatar.json"

        fun fromJson(o: JSONObject) = AvatarSpec(
            name = o.optString("nombre", "Lector").ifBlank { "Lector" },
            image = o.optString("imagen", "").ifBlank { null },
            kind = runCatching { AvatarKind.valueOf(o.optString("tipo")) }.getOrDefault(AvatarKind.OBJECT),
            face = Box.fromJson(o.optJSONArray("cara")),
            leftEye = Box.fromJson(o.optJSONArray("ojo_izq")),
            rightEye = Box.fromJson(o.optJSONArray("ojo_der")),
            mouth = Box.fromJson(o.optJSONArray("boca")),
            description = o.optString("descripcion", ""),
            voice = o.optString("voz", "").ifBlank { null },
            rate = o.optDouble("velocidad", 1.0).toFloat().coerceIn(0.5f, 2f),
            pitch = o.optDouble("tono", 1.0).toFloat().coerceIn(0.5f, 2f),
            view = runCatching { ViewMode.valueOf(o.optString("vista")) }.getOrDefault(ViewMode.SIDE),
            speak = o.optBoolean("hablar", true),
        )

        /** Lee el avatar guardado en [dir]; si no hay, el personaje integrado. */
        fun load(dir: File): AvatarSpec = try {
            val f = File(dir, FILE)
            val pack = Muse.load(dir)
            if (pack != null) {
                val v = runCatching { fromJson(JSONObject(File(dir, Muse.VOICE_FILE).readText())) }.getOrDefault(AvatarSpec())
                v.copy(name = pack.name, image = pack.still, kind = AvatarKind.OBJECT, muse = pack)
            } else if (!f.isFile) AvatarSpec()
            else fromJson(JSONObject(f.readText())).let { if (it.image != null && !File(dir, it.image).isFile) it.copy(image = null) else it }
        } catch (_: Exception) {
            AvatarSpec()
        }

        fun save(dir: File, spec: AvatarSpec) {
            dir.mkdirs()
            val tmp = File(dir, "$FILE.tmp")
            tmp.writeText(spec.toJson().toString(2))
            if (!tmp.renameTo(File(dir, FILE))) {
                File(dir, FILE).writeText(tmp.readText())
                tmp.delete()
            }
        }
    }
}

/** Proporciones de una cara típica: sirven para completar lo que la IA no encontró. */
object FaceGeometry {
    fun leftEye(face: Box) = Box.centered(face.x + face.w * 0.32f, face.y + face.h * 0.42f, face.w * 0.2f, face.h * 0.1f)
    fun rightEye(face: Box) = Box.centered(face.x + face.w * 0.68f, face.y + face.h * 0.42f, face.w * 0.2f, face.h * 0.1f)
    fun mouth(face: Box) = Box.centered(face.cx, face.y + face.h * 0.77f, face.w * 0.36f, face.h * 0.1f)

    /** Cara de dibujo animado sobre un objeto: en la parte central-alta del objeto. */
    fun cartoonFace(obj: Box): Box = Box.centered(obj.cx, obj.y + obj.h * 0.45f, obj.w * 0.6f, obj.h * 0.5f)

    /**
     * Completa y corrige las partes: ojos dentro de la cara y por encima de la
     * boca, el ojo izquierdo a la izquierda. Lo que no cuadra se recalcula a
     * partir de la cara.
     */
    fun complete(spec: AvatarSpec): AvatarSpec {
        val face = spec.face ?: return spec
        val margin = 0.15f
        fun inside(b: Box?) = b != null && b.cx in (face.x - face.w * margin)..(face.right + face.w * margin) &&
            b.cy in (face.y - face.h * margin)..(face.bottom + face.h * margin) &&
            b.w <= face.w * 0.8f && b.h <= face.h * 0.6f
        var l = spec.leftEye?.takeIf { inside(it) }
        var r = spec.rightEye?.takeIf { inside(it) }
        if (l != null && r != null && l.cx > r.cx) { val t = l; l = r; r = t }
        var m = spec.mouth?.takeIf { inside(it) }
        val eyesY = listOfNotNull(l?.cy, r?.cy).maxOrNull()
        if (m != null && eyesY != null && m.cy <= eyesY) m = null
        return spec.copy(
            leftEye = l ?: leftEye(face),
            rightEye = r ?: rightEye(face),
            mouth = m ?: mouth(face),
        )
    }
}
