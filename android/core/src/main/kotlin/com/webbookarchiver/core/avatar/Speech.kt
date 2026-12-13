package com.webbookarchiver.core.avatar

import java.text.Normalizer

/**
 * Lo que necesita el avatar para hablar a la vez que llega la respuesta: trocear
 * el texto en frases según se genera (así empieza a hablar enseguida, como Muse),
 * limpiarlo para la voz, decidir la expresión de cada frase y calcular cuánto
 * abre la boca en cada momento.
 */

/** Texto apto para leer en voz alta: sin Markdown, enlaces ni símbolos. */
object SpeechText {
    private val LINK = Regex("""\[([^\]]+)]\([^)]*\)""")
    private val URL = Regex("""https?://\S+""")
    private val CODE = Regex("```.*?```", RegexOption.DOT_MATCHES_ALL)
    private val MARKS = Regex("""[*_`#>|~]+""")
    private val BULLET = Regex("""(?m)^\s*(?:[-•+]|\d+[.)])\s+""")
    private val SPACES = Regex("""[ \t]+""")

    fun clean(text: String): String = text
        .replace(CODE, " ")
        .replace(LINK, "$1")
        .replace(URL, "enlace")
        .replace(BULLET, "")
        .replace(MARKS, "")
        .replace("—", ", ")
        .replace(SPACES, " ")
        .lines().joinToString("\n") { it.trim() }
        .trim()
}

/**
 * Junta los trozos que llegan del modelo y devuelve frases completas. Las frases
 * muy cortas se unen con la siguiente y las muy largas se cortan en una coma.
 */
class SentenceChunker(private val minChars: Int = 24, private val maxChars: Int = 280) {
    private val buf = StringBuilder()

    fun feed(piece: String): List<String> {
        buf.append(piece)
        val out = mutableListOf<String>()
        while (true) {
            val cut = nextCut() ?: break
            val s = buf.substring(0, cut).trim()
            buf.delete(0, cut)
            if (s.isNotEmpty()) out += s
        }
        return out
    }

    /** Lo que queda al terminar la respuesta. */
    fun flush(): List<String> {
        val s = buf.toString().trim()
        buf.setLength(0)
        return if (s.isEmpty()) emptyList() else listOf(s)
    }

    private fun nextCut(): Int? {
        var i = 0
        while (i < buf.length) {
            val c = buf[i]
            val end = when {
                c == '\n' && i + 1 < buf.length && buf[i + 1] == '\n' -> i + 2
                c == '\n' && i >= minChars -> i + 1
                (c == '.' || c == '!' || c == '?' || c == '…' || c == ':' || c == ';') &&
                    i + 1 < buf.length && buf[i + 1].isWhitespace() && i + 1 >= minChars && !isAbbreviation(i) -> i + 1
                else -> -1
            }
            if (end > 0) return end
            if (i >= maxChars) {
                val comma = buf.lastIndexOf(", ", i)
                val space = buf.lastIndexOf(" ", i)
                return when {
                    comma > minChars -> comma + 1
                    space > minChars -> space + 1
                    else -> i + 1
                }
            }
            i++
        }
        return null
    }

    /** «p. ej.», «Sr.», «cap. 3», números como «3.5»: no son fin de frase. */
    private fun isAbbreviation(dot: Int): Boolean {
        if (buf[dot] != '.') return false
        var s = dot - 1
        while (s >= 0 && buf[s].isLetter()) s--
        val word = buf.substring(s + 1, dot).lowercase()
        return word.length in 1..3 && word in ABBREVIATIONS || (word.length == 1 && word[0].isLetter())
    }

    companion object {
        private val ABBREVIATIONS = setOf("p", "ej", "sr", "sra", "dr", "dra", "pág", "cap", "etc", "vs", "aprox", "núm", "ud", "uds", "fig")
    }
}

/** Expresiones del avatar. */
enum class Expression { NEUTRAL, THINKING, HAPPY, CURIOUS, SURPRISED, SORRY }

object Expressions {
    private val SORRY = Regex("""\b(lo siento|perd[oó]n|no puedo|no s[eé]|lamentablemente|error|no se encuentra|no hay)\b""", RegexOption.IGNORE_CASE)
    private val HAPPY = Regex("""\b(genial|perfecto|claro|excelente|me alegra|estupendo|buena pregunta|hola)\b""", RegexOption.IGNORE_CASE)
    private val SURPRISE = Regex("""^[¡]?\s*(vaya|oh|guau|caramba|incre[ií]ble|sorprendente)\b""", RegexOption.IGNORE_CASE)

    /** La expresión que acompaña a una frase. */
    fun of(sentence: String): Expression {
        val s = sentence.trim()
        return when {
            SORRY.containsMatchIn(s) -> Expression.SORRY
            SURPRISE.containsMatchIn(s) -> Expression.SURPRISED
            s.endsWith("?") || s.startsWith("¿") -> Expression.CURIOUS
            s.endsWith("!") || HAPPY.containsMatchIn(s) -> Expression.HAPPY
            else -> Expression.NEUTRAL
        }
    }
}

/** Forma de la boca: apertura (0 cerrada .. 1 muy abierta) y anchura (0 redonda .. 1 estirada). */
data class MouthShape(val open: Float, val wide: Float) {
    companion object {
        val REST = MouthShape(0f, 0.5f)
    }
}

/**
 * Visemas del español a partir del texto: cada letra da una forma de boca. Con
 * el momento en que la voz empieza cada palabra (TextToSpeech lo avisa) la boca
 * sigue a la voz sin necesidad de analizar el audio.
 */
object Visemes {
    /** Duración media de una letra hablada a velocidad 1 (unas 14 letras por segundo). */
    const val MS_PER_CHAR = 68f

    fun of(c: Char): MouthShape = when (c.lowercaseChar()) {
        'a' -> MouthShape(1.0f, 0.6f)
        'e' -> MouthShape(0.65f, 0.85f)
        'i', 'y' -> MouthShape(0.4f, 1.0f)
        'o' -> MouthShape(0.8f, 0.25f)
        'u' -> MouthShape(0.5f, 0.1f)
        'm', 'b', 'p' -> MouthShape(0.0f, 0.5f)
        'f', 'v' -> MouthShape(0.15f, 0.7f)
        'l', 'n', 't', 'd', 's', 'z', 'c', 'r' -> MouthShape(0.3f, 0.7f)
        'g', 'j', 'k', 'q', 'x', 'h', 'ñ', 'w', 'ç' -> MouthShape(0.35f, 0.55f)
        else -> if (c.isDigit()) MouthShape(0.45f, 0.6f) else MouthShape.REST
    }

    /** Letras sin tildes (á → a) para buscar su visema. */
    fun plain(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

    /** Duración estimada de un texto hablado, en milisegundos. */
    fun durationMs(text: String, rate: Float = 1f): Float {
        var total = 0f
        for (c in text) total += units(c)
        return total * MS_PER_CHAR / rate.coerceAtLeast(0.1f)
    }

    /** Peso de cada carácter en el tiempo: las pausas de la puntuación duran más que una letra. */
    fun units(c: Char): Float = when {
        c.isLetterOrDigit() -> 1f
        c == ',' || c == ';' || c == ':' -> 3f
        c == '.' || c == '?' || c == '!' || c == '…' -> 5f
        else -> 0.5f
    }
}

/**
 * Pista de la boca para un trozo de texto que empieza a sonar en [startMs]:
 * devuelve la forma de la boca en cualquier instante, interpolando entre letras.
 */
class MouthTrack(text: String, private val startMs: Long, rate: Float = 1f) {
    private val letters = Visemes.plain(text)
    private val msPerUnit = Visemes.MS_PER_CHAR / rate.coerceAtLeast(0.1f)
    private val times: FloatArray
    private val shapes: Array<MouthShape>
    val durationMs: Float

    init {
        val t = ArrayList<Float>()
        val s = ArrayList<MouthShape>()
        var acc = 0f
        for (c in letters) {
            t += acc
            s += Visemes.of(c)
            acc += Visemes.units(c) * msPerUnit
        }
        times = t.toFloatArray()
        shapes = s.toTypedArray()
        durationMs = acc
    }

    fun at(nowMs: Long): MouthShape {
        val e = (nowMs - startMs).toFloat()
        if (shapes.isEmpty() || e < 0 || e >= durationMs) return MouthShape.REST
        val i = times.binarySearch(e).let { if (it >= 0) it else -it - 2 }.coerceIn(0, shapes.size - 1)
        val a = shapes[i]
        val tNext = if (i + 1 < times.size) times[i + 1] else durationMs
        val b = if (i + 1 < shapes.size) shapes[i + 1] else MouthShape.REST
        val f = ((e - times[i]) / (tNext - times[i]).coerceAtLeast(1f)).coerceIn(0f, 1f)
        // Transición suave entre letras (como mueve la boca una persona).
        val k = f * f * (3 - 2 * f)
        return MouthShape(a.open + (b.open - a.open) * k, a.wide + (b.wide - a.wide) * k)
    }
}
