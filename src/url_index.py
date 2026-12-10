"""Índice de URLs: descubrir primero las direcciones del sitio, ordenarlas como un
índice (jerarquía de la ruta, orden natural de los números) y leerlas después en
ese orden, para que los capítulos del libro salgan correlativos."""

from __future__ import annotations

import gzip
import re
import xml.etree.ElementTree as ET
from typing import Callable, Iterable
from urllib.parse import unquote, urljoin, urlparse

from bs4 import BeautifulSoup

from .urls import normalize_url

_NUM_RE = re.compile(r"(\d+)")
_INDEX_NAMES = {"index", "index.html", "index.htm", "index.php", "default.aspx", ""}


def _natural(seg: str) -> tuple:
    parts = _NUM_RE.split(unquote(seg).lower())
    return tuple((0, int(p), "") if p.isdigit() else (1, 0, p) for p in parts if p != "")


def index_key(url: str, start_url: str | None = None) -> tuple:
    """Clave de orden: la URL inicial primero; luego por segmentos de la ruta (el padre
    antes que sus hijos) con orden natural (cap-2 antes que cap-10) y, al final, la query."""
    if start_url is not None and url == start_url:
        return ("",)
    p = urlparse(url)
    segs = [s for s in p.path.split("/") if s]
    if segs and segs[-1].lower() in _INDEX_NAMES:
        segs = segs[:-1]
    segs = [re.sub(r"\.(html?|php|aspx?)$", "", s, flags=re.I) for s in segs]
    return (p.netloc.lower(), tuple(_natural(s) for s in segs), _natural(p.query))


def sort_urls(urls: Iterable[str], start_url: str | None = None) -> list[str]:
    return sorted(dict.fromkeys(urls), key=lambda u: index_key(u, start_url))


def html_links(html: str, base_url: str) -> list[str]:
    """Enlaces <a href> de una página (sin ejecutar JavaScript)."""
    soup = BeautifulSoup(html, "lxml")
    base = soup.find("base", href=True)
    base_url = urljoin(base_url, base["href"]) if base else base_url
    out = []
    for a in soup.find_all("a", href=True):
        href = a["href"].strip()
        if not href or href.startswith(("#", "mailto:", "tel:", "javascript:", "data:")):
            continue
        out.append(normalize_url(urljoin(base_url, href)))
    return list(dict.fromkeys(out))


def sitemap_urls(fetch_bytes: Callable[[str], bytes | None], start_url: str,
                 robots_text: str | None, limit: int = 100_000) -> list[str]:
    """URLs de los sitemaps del sitio (los de robots.txt, /sitemap.xml y
    /sitemap_index.xml), incluidos índices de sitemaps y .xml.gz."""
    p = urlparse(start_url)
    origin = f"{p.scheme}://{p.netloc}"
    todo = []
    for line in (robots_text or "").splitlines():
        if line.lower().startswith("sitemap:"):
            todo.append(line.split(":", 1)[1].strip())
    todo += [origin + "/sitemap.xml", origin + "/sitemap_index.xml"]
    seen_maps: set[str] = set()
    found: list[str] = []
    while todo and len(seen_maps) < 200 and len(found) < limit:
        sm = todo.pop(0)
        if sm in seen_maps:
            continue
        seen_maps.add(sm)
        data = fetch_bytes(sm)
        if not data:
            continue
        if data[:2] == b"\x1f\x8b":
            try:
                data = gzip.decompress(data)
            except OSError:
                continue
        try:
            root = ET.fromstring(data)
        except ET.ParseError:
            continue
        tag = root.tag.rsplit("}", 1)[-1].lower()
        for loc in root.iter():
            if loc.tag.rsplit("}", 1)[-1].lower() != "loc" or not (loc.text or "").strip():
                continue
            if tag == "sitemapindex":
                todo.append(loc.text.strip())
            else:
                found.append(normalize_url(loc.text.strip()))
    return list(dict.fromkeys(found))[:limit]


def write_index(path, urls: list[str], read: set[str] | None = None) -> None:
    """indice_urls.txt: número de orden, estado (✓ leída / · pendiente) y URL."""
    read = read or set()
    lines = [f"{i:>6}  {'✓' if u in read else '·'}  {u}" for i, u in enumerate(urls, 1)]
    head = f"# Índice de URLs ordenado ({len(urls)}). ✓ = leída, · = pendiente\n"
    path.write_text(head + "\n".join(lines) + "\n", encoding="utf-8")
