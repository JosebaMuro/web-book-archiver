package com.webbookarchiver.core

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * Filtro heurístico de publicidad, rastreadores y ruido estructural del DOM.
 * Traducción de src/ad_filter.py (BeautifulSoup -> Jsoup).
 */
class AdCleaner {

    companion object {
        private val AD_KEYWORDS_RE = Regex(
            "(?:^|[-_:\\s])(" +
                "ad|ads|advert|advertisement|adsense|adslot|ad-banner|ad_box|ad-container|ad-wrapper|" +
                "sponsor|sponsored|promo|promoted|outbrain|taboola|revcontent|mgid|" +
                "publift|criteo|doubleclick|googlesyndication|cookie-banner|cookie-consent|gdpr|" +
                "newsletter-popup|modal-ad|sticky-ad|billboard|leaderboard|skyscraper|paywall-banner|" +
                "dfp-ad|gpt-ad|prebid|adunit|ad-unit|native-ad|sponsored-content" +
                ")(?:[-_:\\s]|$)",
            RegexOption.IGNORE_CASE,
        )

        /** Dominios (y sus subdominios) de redes publicitarias y analítica. */
        val AD_DOMAINS = listOf(
            "doubleclick.net", "googlesyndication.com", "googletagmanager.com",
            "google-analytics.com", "googleadservices.com", "taboola.com", "outbrain.com",
            "criteo.com", "pubmatic.com", "rubiconproject.com", "openx.net",
            "amazon-adsystem.com", "scorecardresearch.com", "zedo.com", "adnxs.com",
            "smartadserver.com", "teads.tv", "seedtag.com", "adform.net", "yieldmo.com",
            "media.net", "quantserve.com", "hotjar.com",
        )

        private val AD_HOST_PREFIXES = listOf("adservice.google.")
        private val AD_URL_PATTERNS = listOf(
            Regex("^https?://(?:www\\.)?facebook\\.com/tr(?:[/?]|$)", RegexOption.IGNORE_CASE),
        )

        private val AD_TEXT_LABELS_RE = Regex(
            "^\\s*(publicidad|anuncio|anuncios|patrocinado|contenido patrocinado|" +
                "sponsored|sponsored content|advertisement|ad|ads|promo|promoción)\\s*$",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Fuentes de iconos (Material Icons, Font Awesome...): su texto es el nombre
         * del icono ("navigate_next", "expand_more") y no pinta nada en un libro.
         */
        private val ICON_FONT_CLASS_RE = Regex(
            "(?:^|\\s)(material-icons[\\w-]*|material-symbols[\\w-]*|glyphicon[\\w-]*|fa[srbld]?|fa-[\\w-]+|" +
                "bi|bi-[\\w-]+|icon|icons|icon-[\\w-]+|[\\w-]+-icon|mdi|mdi-[\\w-]+|ion-[\\w-]+)(?:\\s|$)",
            RegexOption.IGNORE_CASE,
        )
        private val ICON_LIGATURE_RE = Regex("^[a-z0-9_]{0,40}$")

        val NOISY_TAGS = setOf("script", "style", "noscript", "template", "svg", "canvas", "iframe", "form", "button")
        val STRUCTURAL_NOISE_TAGS = setOf("nav", "footer", "aside", "header")

        private val ATTRS_TO_CHECK = listOf(
            "id", "class", "role", "aria-label", "data-testid",
            "data-ad", "data-ad-slot", "data-ad-unit", "data-google-query-id",
            "data-component", "data-widget", "name",
        )
        private val RESOURCE_ATTRS = listOf("src", "data-src", "data-lazy-src", "href", "poster")
        private val LABEL_TAGS = setOf("div", "span", "p", "aside", "small", "label", "strong")
        private val LONG_TEXT_TAGS = setOf("p", "article", "main", "section")

        /**
         * True si la URL apunta a un dominio publicitario o de seguimiento. Compara
         * por host para no marcar URLs que solo nombran el dominio en la ruta o la query.
         */
        fun isAdUrlStatic(url: String?): Boolean {
            if (url.isNullOrBlank()) return false
            val u = url.trim()
            val host = Urls.parse(u).hostname
            if (host.isNotEmpty()) {
                if (AD_DOMAINS.any { host == it || host.endsWith(".$it") }) return true
                if (AD_HOST_PREFIXES.any { host.startsWith(it) }) return true
            }
            return AD_URL_PATTERNS.any { it.containsMatchIn(u) }
        }

        /** Texto con espacios colapsados, como get_text(" ", strip=True). */
        fun textOf(el: Element): String = el.text()
    }

    fun isAdUrl(url: String?): Boolean = isAdUrlStatic(url)

    private fun collectAttributes(el: Element): String =
        ATTRS_TO_CHECK.mapNotNull { a -> el.attr(a).takeIf { it.isNotEmpty() } }.joinToString(" ")

    private fun hasAdResource(el: Element): Boolean =
        RESOURCE_ATTRS.any { a -> el.hasAttr(a) && isAdUrl(el.attr(a)) }

    fun isAdOrNoise(el: Element): Boolean {
        val name = el.normalName()
        if (name.isEmpty() || name == "#root") return false
        if (name in NOISY_TAGS) return true

        if (el.hasAttr("hidden") || el.attr("aria-hidden") == "true") return true
        val style = el.attr("style").replace(" ", "").lowercase()
        if ("display:none" in style || "visibility:hidden" in style) return true

        if (hasAdResource(el)) return true

        if ((name == "i" || name == "span") && ICON_FONT_CLASS_RE.containsMatchIn(el.className()) &&
            ICON_LIGATURE_RE.matches(el.text().replace(" ", ""))
        ) return true

        val attrStr = collectAttributes(el)
        if (attrStr.isNotEmpty() && AD_KEYWORDS_RE.containsMatchIn(attrStr)) {
            if (name in LONG_TEXT_TAGS && el.text().replace(Regex("\\s"), "").length > 450) return false
            return true
        }

        if (name in LABEL_TAGS) {
            val txt = el.text()
            if (txt.isNotEmpty() && txt.length <= 28 && AD_TEXT_LABELS_RE.matches(txt)) return true
        }
        return false
    }

    /** Elimina del documento el ruido estructural y los elementos publicitarios. */
    fun clean(doc: Document, keepHeader: Boolean = false): Document {
        val strip = STRUCTURAL_NOISE_TAGS.toMutableSet()
        if (keepHeader) strip.remove("header")

        for (noisy in doc.select(strip.joinToString(","))) {
            if (noisy.parent() == null) continue // ya eliminado junto con un ancestro
            if (noisy.normalName() == "header" && noisy.parents().any { it.normalName() == "article" }) continue
            noisy.remove()
        }
        for (el in doc.body()?.select("*")?.toList() ?: doc.select("*").toList()) {
            if (el.parent() == null || el === doc.body()) continue
            if (!isAttached(el, doc)) continue
            if (isAdOrNoise(el)) el.remove()
        }
        return doc
    }

    private fun isAttached(el: Element, doc: Document): Boolean {
        var cur: Element? = el
        while (cur != null) {
            if (cur === doc) return true
            cur = cur.parent()
        }
        return false
    }
}
