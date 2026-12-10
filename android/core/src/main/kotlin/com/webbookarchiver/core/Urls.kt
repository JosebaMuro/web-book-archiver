package com.webbookarchiver.core

import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * Utilidades de URL: normalización, alcance del rastreo y nombres de fichero seguros.
 * Traducción de src/urls.py; se comporta igual que la versión de escritorio.
 */
object Urls {

    val SKIP_EXTENSIONS = setOf(
        ".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg", ".ico", ".bmp", ".tiff", ".avif",
        ".mp3", ".wav", ".ogg", ".m4a", ".aac", ".flac", ".opus",
        ".mp4", ".webm", ".ogv", ".mov", ".avi", ".mkv", ".m3u8",
        ".pdf", ".zip", ".rar", ".7z", ".tar", ".gz", ".exe", ".dmg", ".apk", ".msi", ".deb",
        ".css", ".js", ".json", ".xml", ".woff", ".woff2", ".ttf", ".eot", ".rss", ".atom",
    )

    val TRACKING_QUERY_PARAMS = setOf(
        "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content", "utm_id",
        "fbclid", "gclid", "dclid", "msclkid", "mc_cid", "mc_eid", "_ga", "_gl",
        "ref", "source",
    )

    private val MULTI_PART_SUFFIXES = setOf(
        "co.uk", "org.uk", "ac.uk", "gov.uk", "me.uk", "ltd.uk", "plc.uk",
        "com.au", "net.au", "org.au", "edu.au", "gov.au",
        "com.br", "net.br", "org.br", "gov.br",
        "com.mx", "org.mx", "gob.mx", "edu.mx",
        "com.ar", "org.ar", "gob.ar", "edu.ar",
        "com.es", "org.es", "nom.es", "gob.es", "edu.es",
        "co.jp", "ne.jp", "or.jp", "ac.jp",
        "co.nz", "org.nz", "co.za", "org.za", "co.in", "org.in",
        "com.co", "com.pe", "com.ve", "com.uy", "com.ec", "cl.cl",
        "com.cn", "com.tw", "com.hk", "com.sg", "com.tr", "co.kr",
        "github.io", "gitlab.io", "netlify.app", "vercel.app", "pages.dev",
    )

    private val SCHEME_RE = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")
    private val INDEX_RE = Regex("/index\\.(?:html?|php|aspx?)$", RegexOption.IGNORE_CASE)
    private val URL_RE = Regex("^(?:([a-zA-Z][a-zA-Z0-9+.-]*):)?(?://([^/?#]*))?([^?#]*)(?:\\?([^#]*))?(?:#(.*))?$")
    private val IPV4_RE = Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$")

    /** Partes de una URL, como urllib.parse.urlparse (sin "params"). */
    data class Parts(
        val scheme: String,
        val netloc: String,
        val path: String,
        val query: String,
        val fragment: String,
    ) {
        /** Host en minúsculas, sin usuario, puerto ni corchetes IPv6. */
        val hostname: String
            get() {
                var h = netloc.substringAfterLast('@')
                if (h.startsWith("[")) return h.substringAfter('[').substringBefore(']').lowercase()
                h = h.substringBefore(':')
                return h.lowercase()
            }

        fun unparse(): String = buildString {
            if (scheme.isNotEmpty()) append(scheme).append(':')
            if (netloc.isNotEmpty() || scheme in setOf("http", "https", "file")) append("//").append(netloc)
            append(path)
            if (query.isNotEmpty()) append('?').append(query)
            if (fragment.isNotEmpty()) append('#').append(fragment)
        }
    }

    fun parse(url: String): Parts {
        val m = URL_RE.matchEntire(url.trim()) ?: return Parts("", "", url, "", "")
        return Parts(
            scheme = m.groupValues[1].lowercase(),
            netloc = m.groupValues[2],
            path = m.groupValues[3],
            query = m.groupValues[4],
            fragment = m.groupValues[5],
        )
    }

    /** Añade `https://` si el usuario escribió la URL sin esquema. */
    fun ensureScheme(url: String): String {
        val u = url.trim()
        return if (SCHEME_RE.containsMatchIn(u)) u else "https://$u"
    }

    /**
     * Resuelve [href] respecto a [base] según la RFC 3986 (equivalente a urljoin).
     * Devuelve null si el resultado no es una URL utilizable.
     */
    fun join(base: String, href: String): String? {
        val r = href.trim().replace("\\", "/").filter { it != '\n' && it != '\r' && it != '\t' }
        val b = parse(base.trim())
        val ref = parse(r)
        val hasAuthority = Regex("^(?:[a-zA-Z][a-zA-Z0-9+.-]*:)?//").containsMatchIn(r)
        val hasQuery = r.substringBefore('#').contains('?')
        val result: Parts = when {
            ref.scheme.isNotEmpty() && Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(r) ->
                ref.copy(path = removeDotSegments(ref.path))
            hasAuthority -> Parts(b.scheme, ref.netloc, removeDotSegments(ref.path), ref.query, ref.fragment)
            ref.path.isEmpty() -> Parts(b.scheme, b.netloc, b.path, if (hasQuery) ref.query else b.query, ref.fragment)
            ref.path.startsWith("/") -> Parts(b.scheme, b.netloc, removeDotSegments(ref.path), ref.query, ref.fragment)
            else -> {
                val merged = if (b.netloc.isNotEmpty() && b.path.isEmpty()) "/" + ref.path
                else b.path.substringBeforeLast('/', "") + "/" + ref.path
                Parts(b.scheme, b.netloc, removeDotSegments(merged), ref.query, ref.fragment)
            }
        }
        if (result.scheme.isEmpty()) return null
        return result.unparse()
    }

    /** Algoritmo remove_dot_segments de la RFC 3986 (5.2.4). */
    private fun removeDotSegments(path: String): String {
        if (!path.contains('.')) return path
        val input = path.split('/')
        val out = ArrayList<String>()
        for ((i, seg) in input.withIndex()) {
            when (seg) {
                "." -> if (i == input.size - 1) out.add("")
                ".." -> {
                    if (out.size > 1 || (out.size == 1 && out[0] != "")) out.removeAt(out.size - 1)
                    if (i == input.size - 1) out.add("")
                }
                else -> out.add(seg)
            }
        }
        val joined = out.joinToString("/")
        return if (path.startsWith("/") && !joined.startsWith("/")) "/$joined" else joined
    }

    private fun parseQsl(query: String): List<Pair<String, String>> {
        if (query.isEmpty()) return emptyList()
        return query.split('&').filter { it.isNotEmpty() }.map { part ->
            val k = part.substringBefore('=')
            val v = if ('=' in part) part.substringAfter('=') else ""
            decode(k) to decode(v)
        }
    }

    private fun decode(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (_: Exception) {
        s
    }

    /** Equivalente a quote_plus de Python (deja `~` sin codificar y codifica `*`). */
    private fun quotePlus(s: String): String =
        URLEncoder.encode(s, "UTF-8").replace("%7E", "~").replace("*", "%2A")

    /**
     * Forma canónica para deduplicar páginas: sin fragmento ni parámetros de
     * seguimiento, esquema y host en minúsculas, sin puerto por defecto, sin barra
     * final ni `/index.html` (si no hay query).
     */
    fun normalize(url: String): String {
        val p = parse(url.trim().substringBefore('#'))
        val scheme = p.scheme
        var netloc = p.netloc.lowercase()
        if ((scheme == "http" && netloc.endsWith(":80")) || (scheme == "https" && netloc.endsWith(":443"))) {
            netloc = netloc.substringBeforeLast(':')
        }
        val query = parseQsl(p.query)
            .filter { it.first.lowercase() !in TRACKING_QUERY_PARAMS }
            .joinToString("&") { quotePlus(it.first) + "=" + quotePlus(it.second) }
        var path = p.path.ifEmpty { "/" }
        if (query.isEmpty()) path = INDEX_RE.replace(path, "/")
        if (path != "/" && path.endsWith("/")) path = path.trimEnd('/').ifEmpty { "/" }
        return Parts(scheme, netloc, path, query, "").unparse()
    }

    fun hostOf(url: String): String = parse(url).hostname

    /** Dominio registrable aproximado: `blog.ejemplo.co.uk` -> `ejemplo.co.uk`. */
    fun rootDomain(host: String): String {
        val h = host.lowercase().trim('.')
        if (h.isEmpty() || IPV4_RE.matches(h) || ':' in h) return h
        val labels = h.split('.')
        if (labels.size <= 2) return h
        val lastTwo = labels.takeLast(2).joinToString(".")
        return if (lastTwo in MULTI_PART_SUFFIXES) labels.takeLast(3).joinToString(".") else lastTwo
    }

    fun normalizePrefix(prefix: String?): String {
        if (prefix.isNullOrBlank()) return ""
        val p = "/" + prefix.trim().trimStart('/')
        return p.trimEnd('/')
    }

    private val LANG_SEGMENT = Regex("^[a-z]{2}(?:[-_][a-z]{2,4})?$", RegexOption.IGNORE_CASE)
    private val VERSION_SEGMENT = Regex(
        "^(?:v?\\d{1,2}(?:\\.\\d+){0,3}(?:\\.x)?|latest|stable|dev|main|master|current|nightly)$",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Prefijo de idioma/versión de una web de documentación, o null.
     * docs.python.org/es/3.14/ o x.readthedocs.io/en/latest/ enlazan desde cada
     * página a todas sus versiones e idiomas; sin prefijo el rastreo se dispersa.
     * `/es/3.14/tutorial/` -> `/es/3.14`. Igual que versioned_docs_prefix (src/urls.py).
     */
    fun versionedDocsPrefix(url: String): String? {
        val segments = parse(url).path.split('/').filter { it.isNotEmpty() }
        val matched = mutableListOf<String>()
        var hasVersion = false
        for (seg in segments) {
            if (VERSION_SEGMENT.matches(seg)) {
                hasVersion = true
            } else if (!(LANG_SEGMENT.matches(seg) && '.' !in seg && !hasVersion)) {
                break
            }
            matched += seg
            if (matched.size == 3) break
        }
        if (!hasVersion) return null
        while (matched.isNotEmpty() && !VERSION_SEGMENT.matches(matched.last())) matched.removeAt(matched.size - 1)
        return if (matched.isEmpty()) null else "/" + matched.joinToString("/")
    }

    /** `/docs` acepta `/docs` y `/docs/...` pero no `/docsxyz`. */
    fun pathInPrefix(path: String, prefix: String): Boolean {
        if (prefix.isEmpty()) return true
        val p = path.ifEmpty { "/" }
        return p == prefix || p.startsWith("$prefix/")
    }

    /** Extensión al estilo os.path.splitext (incluye el punto, vacía si no hay). */
    fun extension(path: String): String {
        val base = path.substringAfterLast('/')
        val idx = base.lastIndexOf('.')
        if (idx <= 0 || base.substring(0, idx).all { it == '.' }) return ""
        return base.substring(idx)
    }

    fun hasSkippedExtension(path: String): Boolean = extension(path.lowercase()) in SKIP_EXTENSIONS

    fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** Nombre de fichero estable y seguro para un recurso descargado. */
    fun safeFilename(url: String, ext: String): String {
        val base = parse(url).path.substringAfterLast('/')
        val e0 = extension(base)
        val name = if (e0.isNotEmpty()) base.dropLast(e0.length) else base
        val safe = name.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(40).trim('_').ifEmpty { "asset" }
        val digest = sha256Hex(url).take(12)
        val e = if (ext.isNotEmpty() && !ext.startsWith(".")) ".$ext" else ext
        return "${safe}_$digest${e.lowercase()}"
    }

    fun slugify(text: String): String =
        text.replace(Regex("[^a-zA-Z0-9_-]+"), "_").trim('_').ifEmpty { "archivo_web" }
}
