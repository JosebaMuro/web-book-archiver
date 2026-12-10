"""Reparto del archivo en fascículos para no generar libros enormes.

Un PDF o EPUB de varios GB falla al generarse (memoria de WeasyPrint, límites de
ZIP de 4 GB en EPUB) y muchos lectores no lo abren. Se agrupan las páginas, en
orden y sin partir ninguna, en fascículos que no pasen de un tamaño estimado
(imágenes + texto) ni de un número de capítulos.
"""

from __future__ import annotations

from pathlib import Path

from .builders import EPUB_IMAGE_TYPES, resolve_media

# El PDF ocupa algo más que la suma de imágenes y texto (fuentes, maquetación).
OVERHEAD = 1.15
PAGE_BASE_BYTES = 6_000  # cabecera, estilos y maquetación de cada capítulo


def estimate_page_bytes(page: dict, media_dir: Path, seen: set[str] | None = None) -> int:
    """Tamaño aproximado que aporta una página a un libro. ``seen`` evita contar dos
    veces una imagen repetida dentro del mismo fascículo."""
    total = PAGE_BASE_BYTES
    for b in page.get("blocks", []):
        t = b.get("type")
        if t == "image" and b.get("path"):
            f = resolve_media(b["path"], media_dir)
            if f is None or f.suffix.lower() not in EPUB_IMAGE_TYPES:
                continue
            if seen is not None:
                if f.name in seen:
                    continue
                seen.add(f.name)
            try:
                total += f.stat().st_size
            except OSError:
                pass
        elif t == "table":
            total += sum(len(c) for row in b.get("rows", []) for c in row) * 2
        else:
            total += len(str(b.get("text") or "")) * 2
    return int(total * OVERHEAD)


def split_volumes(pages: list[dict], media_dir: Path, max_mb: float = 500,
                  max_chapters: int = 0) -> list[list[dict]]:
    """Divide ``pages`` en fascículos de como mucho ``max_mb`` MB estimados y
    ``max_chapters`` capítulos (0 = sin límite en ese criterio)."""
    if not pages:
        return []
    limit = int(max_mb * 1024 * 1024) if max_mb and max_mb > 0 else 0
    volumes: list[list[dict]] = []
    current: list[dict] = []
    size = 0
    seen: set[str] = set()
    for page in pages:
        add = estimate_page_bytes(page, media_dir, seen)
        full = (limit and current and size + add > limit) or (max_chapters and len(current) >= max_chapters)
        if full:
            volumes.append(current)
            current, size, seen = [], 0, set()
            add = estimate_page_bytes(page, media_dir, seen)
        current.append(page)
        size += add
    if current:
        volumes.append(current)
    return volumes


def volume_title(book_title: str, index: int, total: int, first: int, last: int) -> str:
    if total <= 1:
        return book_title
    return f"{book_title} — Fascículo {index} de {total} (capítulos {first}–{last})"


def volume_stem(base: str, index: int, total: int) -> str:
    if total <= 1:
        return base
    width = max(2, len(str(total)))
    return f"{base}_fasciculo_{index:0{width}d}"
