"""Extracción semántica: convierte el HTML renderizado en bloques tipados.

Es una función pura respecto a la red: las descargas de medios se delegan en un
callback, lo que permite probarla sin navegador ni conexión.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Callable
from urllib.parse import urljoin

from bs4 import BeautifulSoup, NavigableString, Tag

from .ad_filter import AdCleaner
from .urls import normalize_url

CONTENT_TAGS = [
    "h1", "h2", "h3", "h4", "h5", "h6",
    "p", "li", "blockquote", "pre", "dt", "dd",
    "table", "img", "audio", "video",
]

HEADING_LEVEL = {"h1": "h1", "h2": "h2", "h3": "h3", "h4": "h4", "h5": "h4", "h6": "h4"}

# (url_absoluta, tipo: "image" | "audio" | "video") -> ruta relativa local o None
MediaDownloader = Callable[[str, str], "str | None"]

VIDEO_HINTS = (".mp4", ".webm", ".mov", ".m4v", ".ogv", ".mkv")


@dataclass
class ExtractedPage:
    title: str
    blocks: list[dict] = field(default_factory=list)
    links: list[str] = field(default_factory=list)


def pick_best_srcset(srcset: str) -> str | None:
    """Elige la variante de mayor ancho (``w``) o densidad (``x``) de un srcset."""
    candidates: list[tuple[float, str]] = []
    for entry in srcset.split(","):
        parts = entry.strip().split()
        if not parts:
            continue
        weight = 1.0
        if len(parts) > 1:
            desc = parts[1].lower()
            try:
                if desc.endswith("w"):
                    weight = float(desc[:-1])
                elif desc.endswith("x"):
                    weight = float(desc[:-1]) * 1000  # 2x ~ más resolución
            except ValueError:
                pass
        candidates.append((weight, parts[0]))
    if not candidates:
        return None
    candidates.sort(key=lambda x: x[0], reverse=True)
    return candidates[0][1]


def extract_table(table_el: Tag) -> list[list[str]]:
    rows: list[list[str]] = []
    for tr in table_el.find_all("tr"):
        # Ignora filas de tablas anidadas: pertenecen a otra tabla.
        if tr.find_parent("table") is not table_el:
            continue
        cells = [td.get_text(" ", strip=True) for td in tr.find_all(["th", "td"], recursive=False)]
        if any(cells):
            rows.append(cells)
    return rows


def _own_list_item_text(li: Tag) -> str:
    """Texto de un ``<li>`` sin el de sus sublistas (que generan bloques propios)."""
    pieces: list[str] = []
    for s in li.find_all(string=True):
        if not isinstance(s, NavigableString):
            continue
        if s.find_parent("li") is li:
            pieces.append(str(s))
    return " ".join(" ".join(pieces).split())


def _code_text(pre: Tag) -> str:
    """Conserva la indentación del código; solo recorta líneas vacías extremas."""
    text = pre.get_text()
    lines = text.replace("\r\n", "\n").split("\n")
    while lines and not lines[0].strip():
        lines.pop(0)
    while lines and not lines[-1].strip():
        lines.pop()
    return "\n".join(line.rstrip() for line in lines)


def _img_src(el: Tag) -> str | None:
    for attr in ("src", "data-src", "data-lazy-src", "data-original"):
        val = el.get(attr)
        if val and isinstance(val, str) and not val.startswith("data:image/gif;base64,R0lGOD"):
            # Los GIF transparentes 1x1 en base64 son marcadores de lazy-loading.
            return val.strip()
    for attr in ("srcset", "data-srcset"):
        if el.get(attr):
            best = pick_best_srcset(el[attr])
            if best:
                return best
    picture = el.find_parent("picture")
    if picture:
        for source in picture.find_all("source"):
            if source.get("srcset"):
                best = pick_best_srcset(source["srcset"])
                if best:
                    return best
    return None


def _is_tracking_pixel(el: Tag) -> bool:
    w, h = el.get("width"), el.get("height")
    try:
        if w is not None and float(str(w).rstrip("px")) <= 3:
            return True
        if h is not None and float(str(h).rstrip("px")) <= 3:
            return True
    except ValueError:
        pass
    return False


def extract_content(
    html: str | bytes,
    page_url: str,
    download: MediaDownloader,
    is_allowed_link: Callable[[str], bool],
    sniffed_media: list[str] | None = None,
    cleaner: AdCleaner | None = None,
) -> ExtractedPage:
    cleaner = cleaner or AdCleaner()
    soup = BeautifulSoup(html, "lxml")

    base_tag = soup.find("base", href=True)
    base_url = urljoin(page_url, base_tag["href"]) if base_tag else page_url

    # 1) Enlaces: se recogen ANTES de limpiar para no perder los del menú.
    raw_links: list[str] = []
    for a in soup.find_all("a", href=True):
        href = str(a["href"]).strip()
        if not href or href.startswith(("javascript:", "mailto:", "tel:", "#")):
            continue
        if cleaner.is_ad_or_noise(a):
            continue
        absolute = normalize_url(urljoin(base_url, href))
        if is_allowed_link(absolute):
            raw_links.append(absolute)

    # 2) Título: <title> se lee antes de limpiar (vive en <head>).
    title_tag = soup.find("title")
    head_title = title_tag.get_text(" ", strip=True) if title_tag else ""

    soup = cleaner.clean(soup)

    h1_tag = soup.find("h1")
    h1_text = h1_tag.get_text(" ", strip=True) if h1_tag else ""
    title = h1_text or head_title or page_url

    container = soup.find("main") or soup.find("article") or soup.body or soup
    blocks: list[dict] = []
    seen_media: set[str] = set()
    title_heading_skipped = False

    for el in container.find_all(CONTENT_TAGS):
        name = el.name
        if name != "table" and el.find_parent("table") is not None:
            continue
        if name in ("p", "pre") and el.find_parent(["li", "blockquote"]) is not None:
            continue
        if name not in ("img", "audio", "video") and el.find_parent("pre") is not None:
            continue

        if name in HEADING_LEVEL:
            txt = el.get_text(" ", strip=True)
            if not txt:
                continue
            # El título de la página ya se pinta como <h1>: no lo repetimos.
            if not title_heading_skipped and name == "h1" and txt == title:
                title_heading_skipped = True
                continue
            blocks.append({"type": "heading", "level": HEADING_LEVEL[name], "text": txt})

        elif name == "li":
            txt = _own_list_item_text(el)
            if len(txt) > 1:
                depth = len(el.find_parents(["ul", "ol"])) - 1
                blocks.append({"type": "text", "tag": "li", "text": txt, "depth": max(depth, 0)})

        elif name in ("p", "blockquote", "dt", "dd"):
            txt = el.get_text(" ", strip=True)
            if len(txt) > 1:
                blocks.append({"type": "text", "tag": name, "text": txt})

        elif name == "pre":
            code_txt = _code_text(el)
            if code_txt.strip():
                blocks.append({"type": "code", "text": code_txt})

        elif name == "table":
            rows = extract_table(el)
            if rows:
                blocks.append({"type": "table", "rows": rows})

        elif name == "img":
            if _is_tracking_pixel(el):
                continue
            src = _img_src(el)
            if not src:
                continue
            abs_src = src if src.startswith("data:") else urljoin(base_url, src)
            if abs_src in seen_media or cleaner.is_ad_url(abs_src):
                continue
            seen_media.add(abs_src)
            local_path = download(abs_src, "image")
            if local_path:
                blocks.append({
                    "type": "image",
                    "path": local_path,
                    "alt": str(el.get("alt", "")).strip(),
                    "url": abs_src if not abs_src.startswith("data:") else "",
                })

        elif name in ("audio", "video"):
            src = el.get("src")
            if not src:
                source_el = el.find("source", src=True)
                src = source_el.get("src") if source_el else None
            if not src:
                continue
            abs_src = urljoin(base_url, str(src))
            if abs_src in seen_media or cleaner.is_ad_url(abs_src):
                continue
            seen_media.add(abs_src)
            blocks.append({"type": name, "path": download(abs_src, name), "url": abs_src})

    for m_url in sniffed_media or []:
        if m_url in seen_media or cleaner.is_ad_url(m_url):
            continue
        seen_media.add(m_url)
        m_type = "video" if any(ext in m_url.lower() for ext in VIDEO_HINTS) else "audio"
        blocks.append({"type": m_type, "path": download(m_url, m_type), "url": m_url})

    return ExtractedPage(title=title, blocks=blocks, links=list(dict.fromkeys(raw_links)))
