import re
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

AD_DOMAINS = (
    "doubleclick.net",
    "googlesyndication.com",
    "googletagmanager.com",
    "google-analytics.com",
    "adservice.google.",
    "taboola.com",
    "outbrain.com",
    "criteo.com",
    "pubmatic.com",
    "rubiconproject.com",
    "openx.net",
    "amazon-adsystem.com",
    "facebook.com/tr",
    "scorecardresearch.com",
    "zedo.com",
    "adnxs.com",
    "smartadserver.com",
    "teads.tv",
    "seedtag.com",
)

AD_TEXT_LABELS_RE = re.compile(
    r"^\s*(publicidad|anuncio|anuncios|patrocinado|contenido patrocinado|"
    r"sponsored|sponsored content|advertisement|ad|ads|promo|promoción)\s*$",
    re.IGNORECASE,
)

NOISY_TAGS = {"script", "style", "noscript", "template", "svg", "canvas", "iframe", "form", "button"}
STRUCTURAL_NOISE_TAGS = {"nav", "footer", "aside", "header"}


class AdCleaner:
    """Filtro multicapa para eliminar publicidad, rastreadores y ruido estructural del DOM."""

    @staticmethod
    def is_ad_url(url: str) -> bool:
        if not url:
            return False
        low = url.lower()
        return any(dom in low for dom in AD_DOMAINS)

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
        style = (el.get("style") or "").replace(" ", "").lower()
        if "display:none" in style or "visibility:hidden" in style:
            return True

        if self._has_ad_resource(el):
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
            if noisy.name == "header" and noisy.find_parent("article"):
                continue
            noisy.decompose()

        for el in list(soup.find_all(True)):
            if el.parent is None:
                continue
            if self.is_ad_or_noise(el):
                el.decompose()

        return soup
