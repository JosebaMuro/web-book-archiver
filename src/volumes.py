"""Reparto del archivo en volúmenes para no generar libros enormes.

Un PDF o EPUB de varios GB falla al generarse (memoria de WeasyPrint, límites de
ZIP de 4 GB en EPUB) y muchos lectores no lo abren. Se agrupan las páginas, en
orden y sin partir ninguna, en volúmenes que no pasen de un tamaño estimado
(imágenes + texto) ni de un número de capítulos.
"""

from __future__ import annotations

import re
import shutil
from pathlib import Path

from .builders import EPUB_IMAGE_TYPES, resolve_media

# El PDF ocupa algo más que la suma de imágenes y texto (fuentes, maquetación).
OVERHEAD = 1.15
PAGE_BASE_BYTES = 6_000  # cabecera, estilos y maquetación de cada capítulo


def estimate_page_bytes(page: dict, media_dir: Path, seen: set[str] | None = None) -> int:
    """Tamaño aproximado que aporta una página a un libro. ``seen`` evita contar dos
    veces una imagen repetida dentro del mismo volumen."""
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
    """Divide ``pages`` en volúmenes de como mucho ``max_mb`` MB estimados y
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
    return f"{book_title} — Volumen {index} de {total} (capítulos {first}–{last})"


def volume_stem(base: str, index: int, total: int) -> str:
    """Nombre (sin extensión) de los ficheros de un volumen: «web - volumen 2 de 5»."""
    if total <= 1:
        return base
    return f"{base} - volumen {index} de {total}"


# Ficheros de un volumen y de los fascículos de versiones anteriores (para borrar los
# de una ejecución anterior que ya no corresponden).
VOLUME_SUFFIXES = (".epub", ".pdf", ".grafo.html", ".grafo.json", ".graphml", ".grafo.zip")


def stale_volume_files(out_dir: Path, base: str, suffixes=VOLUME_SUFFIXES) -> list[Path]:
    found: list[Path] = []
    for f in Path(out_dir).glob(f"{base}*"):
        name = f.name
        suffix = next((s for s in suffixes if name.endswith(s)), None)
        if suffix is None or not f.is_file():
            continue
        stem = name[: -len(suffix)]
        rest = stem[len(base):]
        if rest.startswith("_fasciculo_") and rest[len("_fasciculo_"):].isdigit():
            found.append(f)
        elif _VOLUME_RE.fullmatch(rest):
            found.append(f)
    return found


_VOLUME_RE = re.compile(r" - volumen \d+ de \d+")


def page_media_names(page: dict) -> set[str]:
    """Nombres de los ficheros de media/ que usa una página (imágenes, audio, vídeo)."""
    return {Path(b["path"]).name for b in page.get("blocks", []) if b.get("path")}


def media_last_use(volumes: list[list[dict]]) -> dict[str, int]:
    """Para cada fichero de media/, el último volumen (desde 0) que lo necesita: después
    de generar ese volumen ya se puede borrar."""
    last: dict[str, int] = {}
    for i, vol in enumerate(volumes):
        for page in vol:
            for name in page_media_names(page):
                last[name] = i
    return last


# Datos de trabajo que sobran cuando el archivado ha terminado y ya están todos los
# volúmenes: el estado del rastreo (páginas y cola) y lo descargado (media/).
WORK_FILES = ("crawl_state.json", "pending_urls.txt")
WORK_DIRS = ("media",)


def remove_work_data(out_dir: Path) -> int:
    """Borra los datos de trabajo de ``out_dir`` (nunca los libros ni el grafo).
    Devuelve los bytes liberados."""
    out_dir = Path(out_dir)
    freed = 0
    victims = [out_dir / n for n in WORK_FILES] + list(out_dir.glob(".crawl_state_*.json"))
    for f in victims:
        try:
            if f.is_file():
                freed += f.stat().st_size
                f.unlink()
        except OSError:
            pass
    for d in WORK_DIRS:
        path = out_dir / d
        if not path.is_dir():
            continue
        for f in path.rglob("*"):
            try:
                if f.is_file():
                    freed += f.stat().st_size
                    f.unlink()
            except OSError:
                pass
        shutil.rmtree(path, ignore_errors=True)
    return freed


def remove_media(media_dir: Path, names) -> int:
    freed = 0
    for name in names:
        f = Path(media_dir) / name
        try:
            if f.is_file():
                freed += f.stat().st_size
                f.unlink()
        except OSError:
            pass
    return freed
