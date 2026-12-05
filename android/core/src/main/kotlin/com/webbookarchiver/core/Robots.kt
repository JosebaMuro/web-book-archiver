package com.webbookarchiver.core

/**
 * Intérprete sencillo de robots.txt (RFC 9309): grupos por User-agent, reglas
 * Allow/Disallow con comodines `*` y `$`, y gana la regla más larga.
 */
class RobotsTxt(text: String) {

    private data class Rule(val allow: Boolean, val pattern: String, val regex: Regex)
    private class Group(val agents: MutableList<String> = mutableListOf(), val rules: MutableList<Rule> = mutableListOf())

    private val groups = mutableListOf<Group>()

    init {
        var current: Group? = null
        var lastWasAgent = false
        for (rawLine in text.lineSequence()) {
            val line = rawLine.substringBefore('#').trim()
            if (line.isEmpty()) continue
            val key = line.substringBefore(':').trim().lowercase()
            val value = line.substringAfter(':', "").trim()
            when (key) {
                "user-agent" -> {
                    if (current == null || !lastWasAgent) {
                        current = Group().also { groups += it }
                    }
                    current.agents += value.lowercase()
                    lastWasAgent = true
                }
                "allow", "disallow" -> {
                    lastWasAgent = false
                    val g = current ?: continue
                    if (value.isEmpty()) continue // "Disallow:" vacío = todo permitido
                    g.rules += Rule(key == "allow", value, toRegex(value))
                }
                else -> lastWasAgent = false
            }
        }
    }

    private fun toRegex(pattern: String): Regex {
        val anchored = pattern.endsWith("$")
        val body = if (anchored) pattern.dropLast(1) else pattern
        val sb = StringBuilder("^")
        for (part in body.split('*').withIndex()) {
            if (part.index > 0) sb.append(".*")
            sb.append(Regex.escape(part.value))
        }
        if (anchored) sb.append("$")
        return Regex(sb.toString())
    }

    private fun groupFor(userAgent: String): Group? {
        val ua = userAgent.lowercase()
        val specific = groups.filter { g -> g.agents.any { it != "*" && it.isNotEmpty() && it in ua } }
        if (specific.isNotEmpty()) {
            return Group(rules = specific.flatMap { it.rules }.toMutableList())
        }
        val wildcard = groups.filter { g -> "*" in g.agents }
        if (wildcard.isEmpty()) return null
        return Group(rules = wildcard.flatMap { it.rules }.toMutableList())
    }

    /** True si [userAgent] puede descargar [url]. */
    fun canFetch(userAgent: String, url: String): Boolean {
        val parts = Urls.parse(url)
        val target = parts.path.ifEmpty { "/" } + if (parts.query.isNotEmpty()) "?" + parts.query else ""
        if (target == "/robots.txt") return true
        val group = groupFor(userAgent) ?: return true
        var best: Rule? = null
        for (rule in group.rules) {
            if (!rule.regex.containsMatchIn(target) && !rule.regex.containsMatchIn(decodePath(target))) continue
            val b = best
            if (b == null || rule.pattern.length > b.pattern.length ||
                (rule.pattern.length == b.pattern.length && rule.allow && !b.allow)
            ) best = rule
        }
        return best?.allow ?: true
    }

    private fun decodePath(p: String): String = try {
        java.net.URLDecoder.decode(p.replace("+", "%2B"), "UTF-8")
    } catch (_: Exception) {
        p
    }
}
