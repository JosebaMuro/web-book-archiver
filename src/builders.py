"""Encuadernación del contenido extraído en EPUB 3 y PDF."""

from __future__ import annotations

import hashlib
import html
import re
import uuid
from datetime import datetime, timezone
from pathlib import Path

from .text_clean import clean_text, tidy_blocks

# Caracteres no permitidos en XML 1.0 (rompen el XHTML del EPUB).
_XML_INVALID_RE = re.compile("[\x00-\x08\x0b\x0c\x0e-\x1f\ufffe\uffff]")

EPUB_IMAGE_TYPES = {
    ".png": "image/png", ".jpg": "image/jpeg", ".jpeg": "image/jpeg",
    ".gif": "image/gif", ".webp": "image/webp",
}


def escape_html(text) -> str:
    """Escapa texto para HTML/XHTML, incluidas comillas simples y dobles."""
    return html.escape(_XML_INVALID_RE.sub("", str(text if text is not None else "")), quote=True)


def resolve_media(path: str | None, media_dir: Path) -> Path | None:
    """Localiza un fichero de ``media/`` tanto si el estado guarda rutas
    relativas (versión actual) como absolutas (versión 1)."""
    if not path:
        return None
    candidate = media_dir / Path(path).name
    if candidate.exists():
        return candidate
    p = Path(path)
    return p if p.is_absolute() and p.exists() else None


def render_table_html(rows: list[list[str]]) -> str:
    if not rows:
        return ""
    html_rows = []
    for r_idx, row in enumerate(rows):
        tag = "th" if r_idx == 0 else "td"
        cells = "".join(f"<{tag}>{escape_html(c)}</{tag}>" for c in row)
        html_rows.append(f"<tr>{cells}</tr>")
    return f"<table>{''.join(html_rows)}</table>"


def render_page_html(page: dict, media_prefix: str = "media/",
                     available_images: set[str] | None = None) -> str:
    """HTML (compatible con XHTML) de una página archivada.

    ``available_images``: si se indica, solo se pintan las imágenes cuyo nombre
    de fichero esté en el conjunto (evita referencias rotas en el EPUB).
    """
    parts = [
        f"<h1>{escape_html(clean_text(page['title']) or page['url'])}</h1>",
        f"<p class='source-url'>Fuente: <a href=\"{escape_html(page['url'])}\">{escape_html(page['url'])}</a></p>",
    ]

    # Se vuelve a limpiar al encuadernar: así los archivos guardados con
    # versiones anteriores tampoco dejan párrafos vacíos ni espacios sobrantes.
    gallery: list[str] = []

    def flush_gallery() -> None:
        if gallery:
            parts.append(f"<div class=\"gallery\">{''.join(gallery)}</div>")
            gallery.clear()

    for b in tidy_blocks(page["blocks"]):
        btype = b.get("type")
        if not (btype == "image" and b.get("thumb")):
            flush_gallery()
        if btype == "image" and b.get("thumb"):
            # Miniaturas de tarjetas/galerías: en rejilla, pequeñas y con pie.
            if not b.get("path"):
                continue
            img_name = Path(b["path"]).name
            if available_images is not None and img_name not in available_images:
                continue
            alt_text = b.get("alt") or ""
            caption = f"<figcaption>{escape_html(alt_text)}</figcaption>" if alt_text else ""
            gallery.append(
                f"<figure class=\"thumb\"><img src=\"{escape_html(media_prefix + img_name)}\" "
                f"alt=\"{escape_html(alt_text)}\"/>{caption}</figure>"
            )
        elif btype == "heading":
            lvl = b.get("level", "h2")
            if lvl not in ("h1", "h2", "h3", "h4", "h5", "h6"):
                lvl = "h2"
            if lvl == "h1":
                lvl = "h2"  # h1 queda reservado para el título del capítulo
            parts.append(f"<{lvl}>{escape_html(b['text'])}</{lvl}>")
        elif btype == "text":
            src_tag = b.get("tag", "p")
            if src_tag == "li":
                depth = int(b.get("depth", 0) or 0)
                style = f" style=\"margin-left:{1.2 * depth:.1f}em\"" if depth else ""
                parts.append(f"<p class=\"li\"{style}>• {escape_html(b['text'])}</p>")
            elif src_tag == "blockquote":
                parts.append(f"<blockquote><p>{escape_html(b['text'])}</p></blockquote>")
            elif src_tag == "dt":
                parts.append(f"<p class=\"dt\"><strong>{escape_html(b['text'])}</strong></p>")
            elif src_tag == "dd":
                parts.append(f"<p class=\"dd\">{escape_html(b['text'])}</p>")
            else:
                parts.append(f"<p>{escape_html(b['text'])}</p>")
        elif btype == "code":
            parts.append(f"<pre><code>{escape_html(b['text'])}</code></pre>")
        elif btype == "table":
            parts.append(render_table_html(b.get("rows", [])))
        elif btype == "image" and b.get("path"):
            img_name = Path(b["path"]).name
            if available_images is not None and img_name not in available_images:
                continue
            alt_text = b.get("alt") or ""
            caption = f"<figcaption>{escape_html(alt_text)}</figcaption>" if alt_text else ""
            parts.append(
                f"<figure><img src=\"{escape_html(media_prefix + img_name)}\" alt=\"{escape_html(alt_text)}\"/>"
                f"{caption}</figure>"
            )
        elif btype in ("audio", "video"):
            label = "Audio" if btype == "audio" else "Vídeo"
            local_info = f" — Archivo local: media/{Path(b['path']).name}" if b.get("path") else ""
            url = b.get("url") or ""
            link = f"<a href=\"{escape_html(url)}\">{escape_html(url)}</a>" if url else ""
            parts.append(
                f"<p class=\"media-ref\"><strong>[{label}]</strong> {link}{escape_html(local_info)}</p>"
            )

    flush_gallery()
    return "\n".join(parts)



EPUB_CSS = (
    "body { font-family: serif; line-height: 1.55; margin: 5%; color: #1f2328; }"
    "h1 { font-size: 1.45em; border-bottom: 1px solid #d0d7de; padding-bottom: 0.2em; }"
    "h2 { font-size: 1.2em; margin: 1.1em 0 0.4em; }"
    "h3, h4 { margin: 0.9em 0 0.3em; }"
    "p { margin: 0 0 0.6em; }"
    ".source-url { font-size: 0.8em; color: #57606a; word-break: break-all; }"
    "pre { background: #f6f8fa; padding: 0.6em; font-size: 0.85em; white-space: pre-wrap; }"
    "table { border-collapse: collapse; width: 100%; margin: 1em 0; font-size: 0.9em; }"
    "th, td { border: 1px solid #d0d7de; padding: 0.4em; text-align: left; }"
    "figure { margin: 1em 0; text-align: center; }"
    "img { max-width: 100%; height: auto; }"
    "figcaption { font-size: 0.8em; color: #57606a; }"
    ".gallery { margin: 0.6em 0; }"
    ".thumb { display: inline-block; width: 30%; margin: 0 1.5% 0.6em; vertical-align: top; text-align: center; }"
    ".thumb img { max-height: 7em; max-width: 100%; background: #c8d0da; border-radius: 4px; }"
    ".thumb figcaption { font-size: 0.75em; margin-top: 0.2em; }"
    "blockquote { margin: 0.6em 0 0.6em 1em; padding-left: 0.8em; border-left: 3px solid #d0d7de; }"
    "blockquote p { margin: 0; }"
    ".li { margin: 0.15em 0; } .dd { margin: 0 0 0.4em 1.5em; } .dt { margin: 0.5em 0 0.1em; }"
    ".media-ref { background: #f6f8fa; padding: 0.5em; border-left: 3px solid #2b6cb0; word-break: break-all; }"
)


def _book_identifier(book_title: str, pages: list[dict]) -> str:
    seed = book_title + "|" + (pages[0]["url"] if pages else "")
    return "urn:uuid:" + str(uuid.UUID(hashlib.sha256(seed.encode("utf-8")).hexdigest()[:32]))


def build_epub(pages: list[dict], book_title: str, epub_path: Path,
               author: str = "Web Book Archiver", media_dir: Path | None = None) -> Path:
    from ebooklib import epub  # import diferido

    if not pages:
        raise ValueError("No hay páginas que encuadernar.")
    epub_path = Path(epub_path)
    media_dir = Path(media_dir) if media_dir else epub_path.parent / "media"

    book = epub.EpubBook()
    book.set_identifier(_book_identifier(book_title, pages))
    book.set_title(book_title)
    book.set_language("es")
    book.add_author(author)
    book.add_metadata("DC", "date", datetime.now(timezone.utc).strftime("%Y-%m-%d"))
    book.add_metadata("DC", "source", pages[0]["url"])

    epub_css = epub.EpubItem(uid="style_main", file_name="style/main.css",
                             media_type="text/css", content=EPUB_CSS.encode("utf-8"))
    book.add_item(epub_css)

    added_images: set[str] = set()
    chapters = []

    for idx, page in enumerate(pages, start=1):
        chap_title = (clean_text(page.get("title")) or page.get("url") or f"Capítulo {idx}")[:90]
        chap = epub.EpubHtml(title=chap_title, file_name=f"chap_{idx:03d}.xhtml", lang="es")
        chap.add_item(epub_css)

        for b in page["blocks"]:
            if b.get("type") != "image" or not b.get("path"):
                continue
            img_file = resolve_media(b["path"], media_dir)
            if img_file is None or img_file.name in added_images:
                continue
            media_type = EPUB_IMAGE_TYPES.get(img_file.suffix.lower())
            if not media_type:
                continue  # formato no soportado por EPUB (p. ej. AVIF)
            book.add_item(epub.EpubItem(
                uid="img_" + hashlib.sha1(img_file.name.encode()).hexdigest()[:16],
                file_name=f"images/{img_file.name}",
                media_type=media_type,
                content=img_file.read_bytes(),
            ))
            added_images.add(img_file.name)

        body_html = render_page_html(page, media_prefix="images/", available_images=added_images)
        chap.content = (
            "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head>"
            f"<title>{escape_html(chap_title)}</title>"
            "<link rel=\"stylesheet\" href=\"style/main.css\" type=\"text/css\"/>"
            f"</head><body>{body_html}</body></html>"
        )
        book.add_item(chap)
        chapters.append(chap)

    book.toc = tuple(chapters)
    book.add_item(epub.EpubNcx())
    book.add_item(epub.EpubNav())
    book.spine = ["nav"] + chapters

    epub_path.parent.mkdir(parents=True, exist_ok=True)
    epub.write_epub(str(epub_path), book)
    return epub_path


PDF_CSS = """
  *, *::before, *::after { box-sizing: border-box; }
  @page {
    size: A4;
    margin: 18mm 15mm;
    @bottom-right {
      content: "Página " counter(page) " de " counter(pages);
      font-size: 8.5pt;
      color: #64748b;
    }
  }
  body { font-family: 'DejaVu Sans', sans-serif; font-size: 10pt; line-height: 1.5; color: #1e293b; margin: 0; padding: 0; }
  .cover { background-color: #1e3a5f; color: #ffffff; padding: 24px 20px; margin-bottom: 18px; border-radius: 4px; }
  .cover h1 { margin: 0 0 6px 0; font-size: 18pt; color: #ffffff; border: none; }
  .cover p { margin: 0; font-size: 9.5pt; color: #cbd5e1; }
  .toc-box { background: #f8fafc; border: 1px solid #cbd5e1; padding: 12px 16px; margin-bottom: 20px; }
  .toc-box h2 { margin-top: 0; font-size: 12pt; color: #1e3a5f; }
  .toc-box ol { margin: 0; padding-left: 18px; font-size: 9pt; }
  .chapter { page-break-before: always; }
  h1 { font-size: 14pt; color: #0f172a; margin: 0 0 4px 0; page-break-after: avoid; }
  h2 { font-size: 12pt; color: #1e3a5f; margin: 12px 0 4px; page-break-after: avoid; }
  h3, h4, h5, h6 { font-size: 10.5pt; color: #334155; margin: 10px 0 3px; page-break-after: avoid; }
  p { margin: 0 0 6px; orphans: 2; widows: 2; }
  .source-url { font-size: 8pt; color: #64748b; word-break: break-all; margin-top: 0; }
  pre { background: #f1f5f9; border: 1px solid #e2e8f0; padding: 8px; font-size: 8.5pt; white-space: pre-wrap; word-wrap: break-word; }
  table { border-collapse: collapse; width: 100%; margin: 10px 0; font-size: 8.5pt; }
  th, td { border: 1px solid #cbd5e1; padding: 5px 7px; text-align: left; }
  th { background: #e2e8f0; }
  figure { margin: 10px 0; text-align: center; page-break-inside: avoid; }
  figure img { max-width: 100%; max-height: 120mm; height: auto; }
  figcaption { font-size: 8pt; color: #475569; margin-top: 4px; }
  .gallery { margin: 6px 0; }
  .thumb { display: inline-block; width: 18.5%; margin: 0 0.6% 6px; vertical-align: top; text-align: center; page-break-inside: avoid; }
  .thumb img { max-width: 100%; max-height: 26mm; background: #c8d0da; border-radius: 3px; }
  .thumb figcaption { font-size: 7pt; margin-top: 2px; }
  blockquote { margin: 6px 0 6px 12px; padding-left: 10px; border-left: 3px solid #cbd5e1; color: #475569; }
  blockquote p { margin: 0; }
  .li { margin: 1px 0; }
  .dt { margin: 6px 0 1px; }
  .dd { margin: 0 0 4px 1.5em; }
  a { color: #1d4ed8; text-decoration: none; }
  .toc-box a::after { content: leader('.') target-counter(attr(href), page); color: #64748b; }
  .media-ref { background: #f1f5f9; border-left: 3px solid #1e3a5f; padding: 6px 10px; font-size: 9pt; word-break: break-all; }
"""



def build_pdf_html(pages: list[dict], book_title: str) -> str:
    toc_items = [
        f"<li><a href=\"#sec-{i}\">{escape_html(clean_text(p['title']) or p['url'])}</a></li>"
        for i, p in enumerate(pages, start=1)
    ]
    sections_html = []
    for idx, page in enumerate(pages, start=1):
        sec = render_page_html(page, media_prefix="media/")
        sections_html.append(f"<section id=\"sec-{idx}\" class=\"chapter\">{sec}</section>")

    return f"""<!DOCTYPE html>
<html lang="es">
<head>
<meta charset="utf-8">
<title>{escape_html(book_title)}</title>
<style>{PDF_CSS}</style>
</head>
<body>
  <div class="cover">
    <h1>{escape_html(book_title)}</h1>
    <p>Compilación documental offline · {len(pages)} páginas archivadas</p>
  </div>
  <div class="toc-box">
    <h2>Índice de contenidos</h2>
    <ol>{''.join(toc_items)}</ol>
  </div>
  {''.join(sections_html)}
</body>
</html>"""


def build_pdf(pages: list[dict], book_title: str, output_dir: Path, pdf_path: Path) -> Path:
    if not pages:
        raise ValueError("No hay páginas que encuadernar.")
    try:
        import weasyprint  # import diferido: si faltan Pango/Cairo, el EPUB sigue funcionando
    except Exception as exc:  # OSError si faltan librerías del sistema
        raise RuntimeError(
            "WeasyPrint no está disponible o le faltan librerías del sistema (Pango). "
            f"Detalle: {exc}"
        ) from exc

    full_html = build_pdf_html(pages, book_title)
    # base_url debe terminar en "/" para que "media/x.png" se resuelva DENTRO de output_dir.
    base_url = Path(output_dir).resolve().as_uri() + "/"
    Path(pdf_path).parent.mkdir(parents=True, exist_ok=True)
    weasyprint.HTML(string=full_html, base_url=base_url).write_pdf(str(pdf_path))
    return Path(pdf_path)
