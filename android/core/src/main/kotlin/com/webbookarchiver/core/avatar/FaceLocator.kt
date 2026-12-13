package com.webbookarchiver.core.avatar

import com.webbookarchiver.core.llm.ChatMessage
import com.webbookarchiver.core.llm.ChatRequest
import com.webbookarchiver.core.llm.Reasoning
import com.webbookarchiver.core.llm.Router
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Crea un avatar a partir de una imagen cualquiera, como hace Muse: el modelo
 * local con visión (Gemma 4) dice si la imagen tiene cara y dónde están la
 * cara, los ojos y la boca. Si no tiene cara (un objeto), el avatar es el propio
 * objeto con ojos y boca de dibujo animado.
 */
class FaceLocator(private val router: Router) {

    data class Result(val spec: AvatarSpec, val raw: String)

    fun locate(image: File, base: AvatarSpec = AvatarSpec()): Result {
        val req = ChatRequest(
            model = "local",
            messages = listOf(
                ChatMessage("system", PROMPT),
                ChatMessage("user", "Analiza esta imagen para convertirla en un avatar animado.", listOf(image.absolutePath)),
            ),
            temperature = 0.0,
            maxTokens = 260,
            localThinking = false,
        )
        val raw = Reasoning.strip(router.chat(req, null).text)
        return Result(parse(raw, base), raw)
    }

    companion object {
        val PROMPT = """
            Analizas imágenes para animarlas como avatar que habla. Responde SOLO con un objeto JSON, sin texto alrededor:
            {"tipo": "cara" u "objeto", "descripcion": "qué es, en pocas palabras, en español",
             "cara": [ymin, xmin, ymax, xmax], "ojo_izq": [ymin, xmin, ymax, xmax],
             "ojo_der": [ymin, xmin, ymax, xmax], "boca": [ymin, xmin, ymax, xmax]}
            Las coordenadas van de 0 a 1000 respecto al alto (y) y al ancho (x) de la imagen.
            "ojo_izq" es el ojo que se ve a la izquierda de la imagen. Usa "cara" para personas, dibujos y animales
            con cara visible; usa "objeto" si no hay ninguna cara, y entonces "cara" es el recuadro del objeto principal
            y no pongas ojos ni boca.
        """.trimIndent()

        /** Saca el primer objeto JSON del texto (los modelos a veces lo envuelven en ```json). */
        fun extractJson(text: String): JSONObject? {
            var start = text.indexOf('{')
            while (start >= 0) {
                var depth = 0
                var inStr = false
                var i = start
                while (i < text.length) {
                    val c = text[i]
                    if (inStr) {
                        if (c == '\\') i++ else if (c == '"') inStr = false
                    } else when (c) {
                        '"' -> inStr = true
                        '{' -> depth++
                        '}' -> if (--depth == 0) {
                            runCatching { return JSONObject(text.substring(start, i + 1)) }
                            break
                        }
                    }
                    i++
                }
                start = text.indexOf('{', start + 1)
            }
            return null
        }

        /**
         * Un recuadro en cualquiera de las formas habituales: [ymin, xmin, ymax, xmax]
         * en 0..1000 (la que se pide), en 0..1, o {"x","y","w","h"}.
         */
        fun box(v: Any?): Box? = when (v) {
            is JSONArray -> if (v.length() != 4) null else {
                val n = (0 until 4).map { v.optDouble(it).toFloat() }
                if (n.any { it.isNaN() }) null else {
                    val scale = if (n.all { it <= 1.0f }) 1f else 1000f
                    val (y0, x0, y1, x1) = n.map { it / scale }
                    Box(minOf(x0, x1), minOf(y0, y1), kotlin.math.abs(x1 - x0), kotlin.math.abs(y1 - y0)).clamped()
                }
            }
            is JSONObject -> {
                val n = listOf("x", "y", "w", "h").map { v.optDouble(it).toFloat() }
                if (n.any { it.isNaN() }) null else {
                    val scale = if (n.all { it <= 1.0f }) 1f else 1000f
                    Box(n[0] / scale, n[1] / scale, n[2] / scale, n[3] / scale).clamped()
                }
            }
            else -> null
        }

        /** Convierte la respuesta del modelo en avatar, corrigiendo lo que no cuadre. */
        fun parse(raw: String, base: AvatarSpec = AvatarSpec()): AvatarSpec {
            val o = extractJson(raw) ?: return objectAvatar(base, null, "")
            val desc = o.optString("descripcion", "").trim().take(160)
            val area = box(o.opt("cara"))
            val isFace = o.optString("tipo").lowercase().let { it.startsWith("cara") || it == "face" }
            if (!isFace || area == null || area.w < 0.03f || area.h < 0.03f) return objectAvatar(base, area, desc)
            return FaceGeometry.complete(
                base.copy(
                    kind = AvatarKind.FACE,
                    face = area,
                    leftEye = box(o.opt("ojo_izq")),
                    rightEye = box(o.opt("ojo_der")),
                    mouth = box(o.opt("boca")),
                    description = desc,
                ),
            )
        }

        /** Objeto sin cara: se le pone una cara de dibujo animado. */
        fun objectAvatar(base: AvatarSpec, area: Box?, desc: String): AvatarSpec {
            val obj = area?.takeIf { it.w >= 0.1f && it.h >= 0.1f } ?: Box(0.1f, 0.1f, 0.8f, 0.8f)
            val face = FaceGeometry.cartoonFace(obj)
            return FaceGeometry.complete(base.copy(kind = AvatarKind.OBJECT, face = face, leftEye = null, rightEye = null, mouth = null, description = desc))
        }

        /**
         * Avatar colocado a mano: el usuario toca los dos ojos y la boca. La cara se
         * deduce de esos tres puntos.
         */
        fun manual(base: AvatarSpec, leftEye: Pair<Float, Float>, rightEye: Pair<Float, Float>, mouth: Pair<Float, Float>): AvatarSpec {
            val (l, r) = if (leftEye.first <= rightEye.first) leftEye to rightEye else rightEye to leftEye
            val eyeDist = kotlin.math.hypot(r.first - l.first, r.second - l.second).coerceAtLeast(0.02f)
            val eyesY = (l.second + r.second) / 2
            val mouthDrop = (mouth.second - eyesY).coerceAtLeast(eyeDist * 0.4f)
            val faceW = eyeDist / 0.36f
            val faceH = mouthDrop / 0.35f
            val face = Box(
                (l.first + r.first) / 2 - faceW / 2,
                eyesY - faceH * 0.42f,
                faceW,
                faceH,
            )
            val eyeW = eyeDist * 0.55f
            return base.copy(
                kind = AvatarKind.FACE,
                face = face,
                leftEye = Box.centered(l.first, l.second, eyeW, eyeW * 0.5f),
                rightEye = Box.centered(r.first, r.second, eyeW, eyeW * 0.5f),
                mouth = Box.centered(mouth.first, mouth.second, eyeDist * 1.0f, eyeDist * 0.28f),
            )
        }
    }
}
