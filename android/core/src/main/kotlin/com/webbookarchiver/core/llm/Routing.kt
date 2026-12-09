package com.webbookarchiver.core.llm

import kotlin.math.sqrt

/**
 * Estrategias de orden de la cadena "auto", con los mismos pesos que FreeLLMAPI
 * (server/src/services/scoring.ts): puntuación = fiabilidad·w1 + velocidad·w2 +
 * inteligencia·w3, cada término normalizado a [0, 1].
 */
enum class RoutingStrategy(
    val id: String,
    val label: String,
    val reliability: Double,
    val speed: Double,
    val intelligence: Double,
    val aliases: Set<String>,
) {
    /** Predeterminada: los modelos que mejor razonan primero. */
    SMARTEST("smart", "Razonamiento (los más inteligentes primero)", 0.35, 0.10, 0.55,
        setOf("smart", "smartest", "intelligence", "reasoning", "razonamiento", "razonar")),
    BALANCED("balanced", "Equilibrado (fiabilidad, velocidad e inteligencia)", 0.50, 0.25, 0.25,
        setOf("balanced", "cheap", "cheapest", "budget", "equilibrado")),
    FASTEST("fast", "Velocidad (los más rápidos primero)", 0.35, 0.55, 0.10,
        setOf("fast", "fastest", "speed", "rapido", "rápido", "velocidad")),
    RELIABLE("reliable", "Fiabilidad (los que menos fallan primero)", 0.70, 0.15, 0.15,
        setOf("reliable", "reliability", "fiable", "fiabilidad")),
    /** Sin puntuación: el orden manual de la cadena tal cual. */
    PRIORITY("priority", "Orden manual de la cadena", 0.0, 0.0, 0.0, setOf("priority", "chain", "manual", "cadena"));

    companion object {
        val DEFAULT = SMARTEST
        fun byId(id: String?): RoutingStrategy? = entries.firstOrNull { it.id == id }
        fun fromAlias(name: String): RoutingStrategy? {
            val n = name.trim().lowercase()
            return entries.firstOrNull { n in it.aliases }
        }
    }
}

/**
 * Perfiles con nombre ("auto:<perfil>"), como los de FreeLLMAPI. "lectura" viene
 * preconfigurado para leer y comprender textos largos: ordena por razonamiento y
 * deja al final los modelos con poco contexto.
 */
data class RoutingProfile(
    val id: String,
    val label: String,
    val strategy: RoutingStrategy,
    /** Los modelos con menos contexto que esto van al final de la cadena. */
    val minContext: Int = 0,
)

object RoutingProfiles {
    const val READING = "lectura"
    val ALL = listOf(
        RoutingProfile(READING, "Lectura y comprensión", RoutingStrategy.SMARTEST, minContext = 32000),
    )
    fun byId(id: String): RoutingProfile? = ALL.firstOrNull { it.id == id.trim().lowercase() }
}

/** Datos con los que se puntúa una entrada de la cadena. */
internal data class ScoredEntry(
    val entry: ChainEntry,
    val tier: Tier,
    val rank: Int,
    val speedRank: Int,
    val thinking: Boolean,
    val contextWindow: Int,
)

internal object Scoring {
    /** Como intelligenceComposite de FreeLLMAPI, con un plus para los modelos que razonan (menor que un nivel). */
    fun intelligenceComposite(tier: Tier, rank: Int, thinking: Boolean): Double =
        tier.value * 1000.0 - sqrt(maxOf(1, rank).toDouble()) * 31.0 + (if (thinking) 150.0 else 0.0)

    fun speed(speedRank: Int): Double = ((11 - speedRank.coerceIn(1, 11)) / 10.0)

    /** Media de una Beta(1+éxitos, 1+fallos): un modelo sin datos vale 0,5. */
    fun reliability(successes: Long, failures: Long): Double = (successes + 1.0) / (successes + failures + 2.0)

    fun order(
        entries: List<ScoredEntry>,
        strategy: RoutingStrategy,
        minContext: Int,
        stats: (String) -> Pair<Long, Long>,
    ): List<ChainEntry> {
        if (strategy == RoutingStrategy.PRIORITY || entries.size < 2) {
            return entries.sortedBy { if (it.contextWindow < minContext) 1 else 0 }.map { it.entry }
        }
        val comps = entries.map { intelligenceComposite(it.tier, it.rank, it.thinking) }
        val min = comps.min()
        val max = comps.max()
        return entries.indices.sortedWith(
            compareBy<Int> { if (entries[it].contextWindow < minContext) 1 else 0 }
                .thenByDescending { i ->
                    val e = entries[i]
                    val intel = if (max > min) (comps[i] - min) / (max - min) else 1.0
                    val (ok, ko) = stats(e.entry.publicId)
                    strategy.reliability * reliability(ok, ko) + strategy.speed * speed(e.speedRank) + strategy.intelligence * intel
                }
                .thenBy { it }, // empate: se respeta el orden original
        ).map { entries[it].entry }
    }
}

/**
 * Separa el razonamiento interno que algunos modelos mezclan con la respuesta:
 * <think>…</think> (Qwen3, DeepSeek) y <|channel>thought…<channel|> (Gemma 4).
 */
object Reasoning {
    /** Pares de etiquetas de apertura y cierre del razonamiento. */
    val TAGS = listOf("<think>" to "</think>", "<|channel>" to "<channel|>")

    fun strip(text: String): String = split(text).second

    /** (razonamiento, respuesta). El razonamiento es null si no había. */
    fun split(text: String): Pair<String?, String> {
        var t = text
        val thoughts = StringBuilder()
        for ((open, close) in TAGS) {
            while (true) {
                val a = t.indexOf(open)
                val b = t.indexOf(close)
                when {
                    a >= 0 && b > a -> {
                        thoughts.append(t, a + open.length, b).append('\n')
                        t = t.substring(0, a) + t.substring(b + close.length).trimStart()
                    }
                    // Bloque sin cerrar: respuesta cortada a mitad del razonamiento.
                    a >= 0 -> { thoughts.append(t, a + open.length, t.length); t = t.substring(0, a); break }
                    // Cierre sin apertura (la plantilla ya abrió el bloque).
                    b >= 0 -> { thoughts.append(t, 0, b); t = t.substring(b + close.length); break }
                    else -> break
                }
            }
        }
        val r = thoughts.toString().trim().removePrefix("thought").trim()
        return (r.ifEmpty { null }) to t.trim()
    }

    /** Filtro para streaming: deja pasar solo el texto que está fuera del razonamiento. */
    class StreamFilter(private val out: TokenSink) : TokenSink {
        private val buf = StringBuilder()
        private var close: String? = null // etiqueta de cierre esperada mientras se está dentro
        private var started = false
        private val maxOpen = TAGS.maxOf { it.first.length }

        override fun onToken(text: String): Boolean {
            buf.append(text)
            val emit = StringBuilder()
            while (true) {
                val c = close
                if (c != null) {
                    val end = buf.indexOf(c)
                    if (end < 0) {
                        // Se conserva por si la etiqueta llega partida.
                        if (buf.length > c.length) buf.delete(0, buf.length - c.length)
                        break
                    }
                    buf.delete(0, end + c.length)
                    close = null
                    while (buf.isNotEmpty() && buf[0].isWhitespace()) buf.deleteCharAt(0)
                } else {
                    val hit = TAGS.mapNotNull { (o, cl) -> buf.indexOf(o).takeIf { it >= 0 }?.let { Triple(it, o, cl) } }
                        .minByOrNull { it.first }
                    if (hit != null) {
                        emit.append(buf, 0, hit.first)
                        buf.delete(0, hit.first + hit.second.length)
                        close = hit.third
                        continue
                    }
                    // Puede venir el principio de una etiqueta: se guarda la cola por si acaso.
                    val keep = (1..minOf(maxOpen - 1, buf.length)).lastOrNull { n ->
                        val tail = buf.substring(buf.length - n)
                        TAGS.any { it.first.startsWith(tail) }
                    } ?: 0
                    emit.append(buf, 0, buf.length - keep)
                    buf.delete(0, buf.length - keep)
                    break
                }
            }
            var piece = emit.toString()
            if (!started) {
                piece = piece.trimStart()
                if (piece.isNotEmpty()) started = true
            }
            return if (piece.isEmpty()) true else out.onToken(piece)
        }

        /** Texto pendiente al terminar (una cola que al final no era una etiqueta). */
        fun finish() {
            if (close == null && buf.isNotEmpty()) {
                out.onToken(buf.toString())
                buf.setLength(0)
            }
        }
    }
}
