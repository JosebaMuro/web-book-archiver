"""Filtro heurístico de publicidad, rastreadores y ruido estructural del DOM."""

from __future__ import annotations

import re
from urllib.parse import urlparse

from bs4 import BeautifulSoup, Tag

AD_KEYWORDS_RE = re.compile(
    r"(?:^|[-_:\s])("
    r"ad|ads|advert|advertisement|adsense|adslot|ad-banner|ad_box|ad-container|ad-wrapper|"
    r"sponsor|sponsored|promo|promoted|outbrain|taboola|revcontent|mgid|"
    r"publift|criteo|doubleclick|googlesyndication|cookie-banner|cookie-consent|gdpr|"
    r"newsletter-popup|modal-ad|sticky-ad|billboard|leaderboard|skyscraper|paywall-banner|"
    r"dfp-ad|gpt-ad|prebid|adunit|ad-unit|native-ad|sponsored-content"
    r")(?:[-_:\s]|$)",
    re.IGNORECASE,
)

# Dominios (y sus subdominios) de redes publicitarias y analítica.
AD_DOMAINS = (
    "doubleclick.net",
    "googlesyndication.com",
    "googletagmanager.com",
    "google-analytics.com",
    "googleadservices.com",
    "taboola.com",
    "outbrain.com",
    "criteo.com",
    "pubmatic.com",
    "rubiconproject.com",
    "openx.net",
    "amazon-adsystem.com",
    "scorecardresearch.com",
    "zedo.com",
    "adnxs.com",
    "smartadserver.com",
    "teads.tv",
    "seedtag.com",
    "adform.net",
    "yieldmo.com",
    "media.net",
    "quantserve.com",
    "hotjar.com",
)

# Reglas que dependen de la ruta además del host.
AD_HOST_PREFIXES = ("adservice.google.",)
AD_URL_PATTERNS = (
    re.compile(r"^https?://(?:www\.)?facebook\.com/tr(?:[/?]|$)", re.IGNORECASE),
)

AD_TEXT_LABELS_RE = re.compile(
    r"^\s*(publicidad|anuncio|anuncios|patrocinado|contenido patrocinado|"
    r"sponsored|sponsored content|advertisement|ad|ads|promo|promoción)\s*$",
    re.IGNORECASE,
)

# Fuentes de iconos (Material Icons, Font Awesome, Bootstrap Icons...): su texto es
# el nombre del icono ("navigate_next", "expand_more") y no pinta nada en un libro.
ICON_FONT_CLASS_RE = re.compile(
    r"(?:^|\s)(material-icons[\w-]*|material-symbols[\w-]*|glyphicon[\w-]*|fa[srbld]?|fa-[\w-]+|"
    r"bi|bi-[\w-]+|icon|icons|icon-[\w-]+|[\w-]+-icon|mdi|mdi-[\w-]+|ion-[\w-]+)(?:\s|$)",
    re.IGNORECASE,
)
ICON_LIGATURE_RE = re.compile(r"^[a-z0-9_]{0,40}$")

NOISY_TAGS = {"script", "style", "noscript", "template", "svg", "canvas", "iframe", "form", "button"}
STRUCTURAL_NOISE_TAGS = {"nav", "footer", "aside", "header"}


class AdCleaner:
    """Filtro multicapa para eliminar publicidad, rastreadores y ruido estructural del DOM."""

    @staticmethod
    def is_ad_url(url: str) -> bool:
        """True si la URL apunta a un dominio publicitario o de seguimiento.

        Compara por host (dominio exacto o subdominio) para no marcar URLs
        legítimas que solo contienen el nombre del dominio en la ruta o la query.
        """
        if not url:
            return False
        try:
            host = (urlparse(url.strip()).hostname or "").lower()
        except ValueError:
            return False
        if host:
            if any(host == dom or host.endswith("." + dom) for dom in AD_DOMAINS):
                return True
            if any(host.startswith(prefix) for prefix in AD_HOST_PREFIXES):
                return True
        return any(rx.match(url.strip()) for rx in AD_URL_PATTERNS)

    @staticmethod
    def _collect_attributes(el: Tag) -> str:
        attrs_to_check = (
            "id", "class", "role", "aria-label", "data-testid",
            "data-ad", "data-ad-slot", "data-ad-unit", "data-google-query-id",
            "data-component", "data-widget", "name"
        )
        parts: list[str] = []
        for attr in attrs_to_check:
            val = el.get(attr)
            if isinstance(val, list):
                parts.extend(str(item) for item in val)
            elif val:
                parts.append(str(val))
        return " ".join(parts)

    def _has_ad_resource(self, el: Tag) -> bool:
        for attr in ("src", "data-src", "data-lazy-src", "href", "poster"):
            val = el.get(attr)
            if val and self.is_ad_url(str(val)):
                return True
        return False

    def is_ad_or_noise(self, el: Tag) -> bool:
        if not isinstance(el, Tag) or not el.name:
            return False

        if el.name in NOISY_TAGS:
            return True

        if el.has_attr("hidden") or el.get("aria-hidden") == "true":
            return True
        style = str(el.get("style") or "").replace(" ", "").lower()
        if "display:none" in style or "visibility:hidden" in style:
            return True

        if self._has_ad_resource(el):
            return True

        if el.name in ("i", "span"):
            cls = el.get("class")
            cls_str = " ".join(cls) if isinstance(cls, list) else str(cls or "")
            if cls_str and ICON_FONT_CLASS_RE.search(cls_str) and \
                    ICON_LIGATURE_RE.match(el.get_text("", strip=True)):
                return True

        attr_str = self._collect_attributes(el)
        if attr_str and AD_KEYWORDS_RE.search(attr_str):
            if el.name in ("p", "article", "main", "section") and len(el.get_text(strip=True)) > 450:
                return False
            return True

        if el.name in ("div", "span", "p", "aside", "small", "label", "strong"):
            txt = el.get_text(" ", strip=True)
            if 0 < len(txt) <= 28 and AD_TEXT_LABELS_RE.match(txt):
                return True

        return False

    def clean(self, soup: BeautifulSoup, keep_header: bool = False) -> BeautifulSoup:
        tags_to_strip = set(STRUCTURAL_NOISE_TAGS)
        if keep_header:
            tags_to_strip.discard("header")

        for noisy in soup.find_all(list(tags_to_strip)):
            if noisy.parent is None:  # ya eliminado junto con un ancestro
                continue
            if noisy.name == "header" and noisy.find_parent("article"):
                continue
            noisy.decompose()

        for el in list(soup.find_all(True)):
            if el.parent is None:
                continue
            if self.is_ad_or_noise(el):
                el.decompose()

        return soup
