"""Limpieza del texto extraído: espacios, caracteres invisibles y bloques vacíos.

Se aplica dos veces: al extraer cada página y al encuadernar (así también se
arreglan los archivos guardados con versiones anteriores). Todas las funciones
son idempotentes.
"""

from __future__ import annotations

import re

from bs4 import CData, NavigableString, Tag

# Caracteres invisibles que solo ensucian: guion blando, espacio de ancho cero,
# marcas de dirección, unión de palabras y BOM. (ZWJ/ZWNJ se conservan: los
# usan emojis y algunos alfabetos.)
_INVISIBLE_RE = re.compile("[­​‎‏⁠﻿]")
# Espacios "raros" (duro, finos, ideográfico, tabuladores...) -> espacio normal.
_ODD_SPACE_RE = re.compile("[   -   　\t\r\f\v\n  ]")
_MULTI_SPACE_RE = re.compile(" {2,}")
# "palabra ." / "palabra ," -> sin el espacio, solo si detrás viene fin, espacio
# u otro signo (así ".NET" o "1 .5" no se tocan).
_SPACE_BEFORE_PUNCT_RE = re.compile(r" +([,.;:!?)\]}»”…]+)(?=$|[\s,.;:!?)\]}»”…\"'])")
_SPACE_AFTER_OPEN_RE = re.compile(r"([(\[{¿¡«“]) +")

# Marca interna de <br> mientras se recorre el DOM.
BR = " "
_PARAGRAPH_SPLIT_RE = re.compile(BR + r"[\s" + BR + r"]*" + BR)

BLOCK_LEVEL = {
    "address", "article", "aside", "blockquote", "dd", "details", "dialog", "div", "dl", "dt",
    "fieldset", "figcaption", "figure", "footer", "form", "h1", "h2", "h3", "h4", "h5", "h6",
    "header", "hgroup", "hr", "li", "main", "nav", "ol", "p", "pre", "section", "summary",
    "table", "tbody", "thead", "tfoot", "tr", "td", "th", "caption", "ul", "center",
}


def clean_text(text: str | None) -> str:
    """Una sola línea limpia: sin invisibles, sin espacios repetidos ni sobrantes."""
    if not text:
        return ""
    s = _INVISIBLE_RE.sub("", str(text))
    s = _ODD_SPACE_RE.sub(" ", s)
    s = _MULTI_SPACE_RE.sub(" ", s).strip()
    s = _SPACE_BEFORE_PUNCT_RE.sub(r"\1", s)
    s = _SPACE_AFTER_OPEN_RE.sub(r"\1", s)
    return s


def is_meaningful(text: str | None) -> bool:
    """True si el texto tiene al menos una letra o cifra (no solo signos o espacios)."""
    return bool(text) and any(ch.isalnum() for ch in text)


def clean_code(text: str | None) -> str:
    """Código: conserva la indentación, quita espacios finales, invisibles y
    deja como mucho una línea en blanco seguida."""
    if not text:
        return ""
    s = _INVISIBLE_RE.sub("", str(text)).replace("\r\n", "\n").replace("\r", "\n").replace(" ", " ")
    lines = [line.rstrip() for line in s.split("\n")]
    out: list[str] = []
    for line in lines:
        if not line and (not out or not out[-1]):
            continue
        out.append(line)
    while out and not out[-1]:
        out.pop()
    return "\n".join(out)


def _gather(node: Tag, out: list[str], skip) -> None:
    for child in node.children:
        if isinstance(child, NavigableString):
            if type(child) in (NavigableString, CData):
                out.append(str(child).replace(BR, " "))
            continue
        if not isinstance(child, Tag):
            continue
        if skip is not None and skip(child):
            continue
        name = child.name
        if name == "br":
            out.append(BR)
        elif name in ("img",):
            continue
        else:
            block = name in BLOCK_LEVEL
            if block:
                out.append(" ")
            _gather(child, out, skip)
            if block:
                out.append(" ")


def element_paragraphs(el: Tag, skip=None) -> list[str]:
    """Texto de un elemento dividido en párrafos.

    A diferencia de ``get_text(" ")``, no mete espacios entre etiquetas en
    línea (``<b>hola</b>.`` -> "hola.") y respeta los saltos: dos ``<br>``
    seguidos separan párrafos; uno solo se convierte en espacio.
    """
    pieces: list[str] = []
    _gather(el, pieces, skip)
    raw = "".join(pieces)
    paragraphs = [clean_text(p) for p in _PARAGRAPH_SPLIT_RE.split(raw)]
    return [p for p in paragraphs if p]


def element_text(el: Tag, skip=None) -> str:
    """Texto de un elemento en una sola línea limpia."""
    return " ".join(element_paragraphs(el, skip))


def _clean_rows(rows: list[list[str]]) -> list[list[str]]:
    cleaned = [[clean_text(c) for c in row] for row in rows or []]
    cleaned = [row for row in cleaned if any(row)]
    if not cleaned:
        return []
    width = max(len(r) for r in cleaned)
    keep = [i for i in range(width) if any(i < len(r) and r[i] for r in cleaned)]
    return [[r[i] if i < len(r) else "" for i in keep] for r in cleaned]


def tidy_blocks(blocks: list[dict]) -> list[dict]:
    """Limpia los bloques de una página y quita los que solo dejarían hueco:
    párrafos vacíos o de solo signos, párrafos repetidos seguidos, tablas y
    filas vacías, títulos sin contenido al final, etc."""
    out: list[dict] = []
    for b in blocks or []:
        btype = b.get("type")
        if btype in ("heading", "text"):
            txt = clean_text(b.get("text"))
            if not is_meaningful(txt):
                continue
            prev = out[-1] if out else None
            if prev and prev.get("type") == btype and prev.get("text") == txt and \
                    prev.get("tag") == b.get("tag") and prev.get("level") == b.get("level"):
                continue  # duplicado seguido (p. ej. versiones móvil y escritorio)
            nb = dict(b)
            nb["text"] = txt
            out.append(nb)
        elif btype == "code":
            code = clean_code(b.get("text"))
            if code.strip():
                nb = dict(b)
                nb["text"] = code
                out.append(nb)
        elif btype == "table":
            rows = _clean_rows(b.get("rows") or [])
            if rows:
                nb = dict(b)
                nb["rows"] = rows
                out.append(nb)
        elif btype == "image":
            nb = dict(b)
            alt = clean_text(b.get("alt"))
            nb["alt"] = alt if is_meaningful(alt) else ""
            out.append(nb)
        else:
            out.append(b)
    # Títulos que se quedan colgando al final de la página (sin nada debajo).
    while out and out[-1].get("type") == "heading":
        out.pop()
    return out
