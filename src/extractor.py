"""Extracción semántica: convierte el HTML renderizado en bloques tipados.

Es una función pura respecto a la red: las descargas de medios se delegan en un
callback, lo que permite probarla sin navegador ni conexión.
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from typing import Callable
from urllib.parse import urljoin

from bs4 import BeautifulSoup, NavigableString, Tag

from .ad_filter import AdCleaner
from .text_clean import (
    BLOCK_LEVEL, clean_code, clean_text, element_paragraphs, element_text, is_meaningful, tidy_blocks,
)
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

# Contenedores cuyo texto "suelto" (sin <p>) se recupera como párrafos.
LOOSE_TEXT_PARENTS = ["div", "section", "article", "main", "body", "center"]
# Si el texto está dentro de uno de estos, ya lo recoge su propio bloque.
_OWNED_BY = set(CONTENT_TAGS) | {"figure", "figcaption", "a", "button", "label", "summary"}
_MEDIA_TAGS = {"img", "audio", "video", "picture", "table", "pre"}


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
        cells = [element_text(td) for td in tr.find_all(["th", "td"], recursive=False)]
        if any(cells):
            rows.append(cells)
    return rows


def _own_list_item_text(li: Tag) -> str:
    """Texto de un ``<li>`` sin el de sus sublistas (que generan bloques propios)."""
    return element_text(li, skip=lambda t: t.name in ("li", "ul", "ol"))


def _code_text(pre: Tag) -> str:
    """Conserva la indentación del código; solo recorta líneas vacías extremas."""
    text = pre.get_text().replace("\r\n", "\n")
    lines = text.split("\n")
    while lines and not lines[0].strip():
        lines.pop(0)
    return clean_code("\n".join(lines))


def _is_inline(node) -> bool:
    """Nodo que forma parte de una línea de texto (no abre un bloque nuevo)."""
    if isinstance(node, NavigableString):
        return True
    if not isinstance(node, Tag):
        return False
    if node.name in BLOCK_LEVEL or node.name in _MEDIA_TAGS or node.name in ("audio", "video"):
        return False
    # Un <a> o <span> que envuelve bloques (tarjetas) cuenta como bloque.
    return node.find(list(BLOCK_LEVEL)) is None


def _worth_wrapping(run: list) -> bool:
    texts, link_chars = [], 0
    for n in run:
        if isinstance(n, Tag):
            texts.append(element_text(n))
            anchors = [n] if n.name == "a" else n.find_all("a")
            link_chars += sum(len(element_text(a)) for a in anchors)
        elif type(n) is NavigableString:
            texts.append(str(n))
    txt = clean_text(" ".join(texts))
    if not is_meaningful(txt):
        return False
    if link_chars >= len(txt) * 0.8:
        return False  # casi todo enlaces: menús, migas de pan, "leer más"...
    return len(txt) >= 20 or txt[-1] in ".!?:…»\")"


def wrap_loose_text(soup: BeautifulSoup, container: Tag) -> None:
    """Envuelve en <p> el texto que cuelga directamente de <div>/<section>...

    Muchas webs (foros, blogs antiguos, editores visuales) escriben párrafos
    sin <p>, separados con <br>. Antes ese texto se perdía; ahora se convierte
    en párrafos en su sitio, respetando el orden del documento.
    """
    parents = [container] + container.find_all(LOOSE_TEXT_PARENTS)
    for parent in parents:
        if parent.parent is None and parent is not container:
            continue
        if parent.name not in LOOSE_TEXT_PARENTS and parent is not container:
            continue
        if parent.find_parent(list(_OWNED_BY)) is not None:
            continue
        run: list = []

        def flush() -> None:
            if run and _worth_wrapping(run):
                p = soup.new_tag("p")
                run[0].insert_before(p)
                for n in run:
                    p.append(n.extract())
            run.clear()

        for child in list(parent.children):
            if _is_inline(child) or (isinstance(child, Tag) and child.name in ("img", "picture")):
                run.append(child)
            else:
                flush()
        flush()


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


# Clases de imágenes decorativas (iconos de lista, avatares, emojis).
_ICON_IMG_CLASS_RE = re.compile(r"(?:^|[\s_-])(icon|icons|sideicon|favicon|emoji|avatar|bullet)(?:[\s_-]|$)", re.I)


def _dim(el: Tag, attr: str) -> float | None:
    try:
        return float(str(el.get(attr)).strip().rstrip("px"))
    except (TypeError, ValueError):
        return None


def _image_role(el: Tag) -> tuple[str, str]:
    """Papel de una imagen en la página: ("icon", "") se descarta; ("thumb",
    pie) es una miniatura de una tarjeta o galería enlazada y se pinta pequeña;
    ("content", "") es una imagen normal."""
    cls = el.get("class")
    cls_str = " ".join(cls) if isinstance(cls, list) else str(cls or "")
    if _ICON_IMG_CLASS_RE.search(cls_str) or _ICON_IMG_CLASS_RE.search(str(el.get("id") or "")):
        return "icon", ""
    w, h = _dim(el, "width"), _dim(el, "height")
    if (w is not None and w <= 24) or (h is not None and h <= 24):
        return "icon", ""
    link = el.find_parent("a")
    if link is not None:
        caption = element_text(link)
        if is_meaningful(caption):
            # Icono al lado del texto de un elemento de lista o menú: decorativo.
            if link.find_parent(["li", "nav", "td"]) is not None:
                return "icon", ""
            return "thumb", caption
    return "content", ""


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
    head_title = clean_text(title_tag.get_text(" ")) if title_tag else ""

    soup = cleaner.clean(soup)

    h1_tag = soup.find("h1")
    h1_text = element_text(h1_tag) if h1_tag else ""
    title = h1_text or head_title or page_url

    container = soup.find("main") or soup.find("article") or soup.body or soup
    wrap_loose_text(soup, container)
    blocks: list[dict] = []
    # id del <a> que contiene cada bloque de texto (para unir tarjeta y miniatura).
    block_link: dict[int, int] = {}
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
            txt = element_text(el)
            if not txt:
                continue
            # El título de la página ya se pinta como <h1>: no lo repetimos.
            if not title_heading_skipped and name == "h1" and txt == title:
                title_heading_skipped = True
                continue
            blocks.append({"type": "heading", "level": HEADING_LEVEL[name], "text": txt})
            link = el.find_parent("a")
            if link is not None:
                block_link[len(blocks) - 1] = id(link)

        elif name == "li":
            txt = _own_list_item_text(el)
            if len(txt) > 1:
                depth = len(el.find_parents(["ul", "ol"])) - 1
                blocks.append({"type": "text", "tag": "li", "text": txt, "depth": max(depth, 0)})

        elif name in ("p", "blockquote", "dt", "dd"):
            # Dos <br> seguidos dentro de un párrafo separan párrafos de verdad.
            for txt in element_paragraphs(el):
                if len(txt) > 1:
                    blocks.append({"type": "text", "tag": name, "text": txt})
                    link = el.find_parent("a")
                    if link is not None:
                        block_link[len(blocks) - 1] = id(link)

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
            role, caption = _image_role(el)
            if role == "icon":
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
                block = {
                    "type": "image",
                    "path": local_path,
                    "alt": clean_text(str(el.get("alt", ""))),
                    "url": abs_src if not abs_src.startswith("data:") else "",
                }
                if role == "thumb":
                    # El texto de la tarjeta pasa a ser el pie de la miniatura
                    # (y se quita el bloque que lo repetía justo antes).
                    block["thumb"] = True
                    block["alt"] = caption
                    link_id = id(el.find_parent("a"))
                    while blocks and block_link.get(len(blocks) - 1) == link_id:
                        block_link.pop(len(blocks) - 1)
                        blocks.pop()
                blocks.append(block)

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

    return ExtractedPage(title=title, blocks=tidy_blocks(blocks), links=list(dict.fromkeys(raw_links)))
