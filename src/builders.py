import hashlib
from pathlib import Path
from ebooklib import epub
import weasyprint


def escape_html(text: str) -> str:
    return (
        text.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace('"', "&quot;")
    )


def render_table_html(rows: list[list[str]]) -> str:
    if not rows:
        return ""
    html_rows = []
    for r_idx, row in enumerate(rows):
        tag = "th" if r_idx == 0 else "td"
        cells = "".join(f"<{tag}>{escape_html(c)}</{tag}>" for c in row)
        html_rows.append(f"<tr>{cells}</tr>")
    return f"<table>{''.join(html_rows)}</table>"


def render_page_html(page: dict, media_prefix: str = "media/") -> str:
    parts = [
        f"<h1>{escape_html(page['title'])}</h1>",
        f"<p class='source-url'>Fuente: <a href='{escape_html(page['url'])}'>{escape_html(page['url'])}</a></p>",
    ]

    for b in page["blocks"]:
        btype = b["type"]
        if btype == "heading":
            lvl = b["level"]
            parts.append(f"<{lvl}>{escape_html(b['text'])}</{lvl}>")
        elif btype == "text":
            tag = "p" if b["tag"] == "li" else b["tag"]
            prefix = "• " if b["tag"] == "li" else ""
            parts.append(f"<{tag}>{prefix}{escape_html(b['text'])}</{tag}>")
        elif btype == "code":
            parts.append(f"<pre><code>{escape_html(b['text'])}</code></pre>")
        elif btype == "table":
            parts.append(render_table_html(b.get("rows", [])))
        elif btype == "image" and b.get("path"):
            img_name = Path(b["path"]).name
            alt = escape_html(b.get("alt") or img_name)
            parts.append(
                f"<figure><img src='{media_prefix}{img_name}' alt='{alt}'/>"
                f"<figcaption>{alt}</figcaption></figure>"
            )
        elif btype == "audio":
            local_info = f" — Archivo local: {media_prefix}{Path(b['path']).name}" if b.get("path") else ""
            parts.append(
                f"<p class='media-ref'><strong>[Audio]</strong> "
                f"<a href='{escape_html(b['url'])}'>{escape_html(b['url'])}</a>{escape_html(local_info)}</p>"
            )
        elif btype == "video":
            local_info = f" — Archivo local: {media_prefix}{Path(b['path']).name}" if b.get("path") else ""
            parts.append(
                f"<p class='media-ref'><strong>[Vídeo]</strong> "
                f"<a href='{escape_html(b['url'])}'>{escape_html(b['url'])}</a>{escape_html(local_info)}</p>"
            )

    return "\n".join(parts)


def build_epub(pages: list[dict], book_title: str, epub_path: Path, author: str = "Web Book Archiver") -> Path:
    book = epub.EpubBook()
    book.set_identifier(hashlib.sha256(book_title.encode("utf-8")).hexdigest()[:16])
    book.set_title(book_title)
    book.set_language("es")
    book.add_author(author)

    epub_css = epub.EpubItem(
        uid="style_main",
        file_name="style/main.css",
        media_type="text/css",
        content=(
            "body { font-family: serif; line-height: 1.55; margin: 5%; color: #1f2328; }"
            "h1 { font-size: 1.45em; border-bottom: 1px solid #d0d7de; padding-bottom: 0.2em; }"
            "h2 { font-size: 1.2em; margin-top: 1.2em; }"
            ".source-url { font-size: 0.8em; color: #57606a; word-break: break-all; }"
            "pre { background: #f6f8fa; padding: 0.6em; font-size: 0.85em; white-space: pre-wrap; }"
            "table { border-collapse: collapse; width: 100%; margin: 1em 0; font-size: 0.9em; }"
            "th, td { border: 1px solid #d0d7de; padding: 0.4em; text-align: left; }"
            "figure { margin: 1em 0; text-align: center; }"
            "img { max-width: 100%; height: auto; }"
            "figcaption { font-size: 0.8em; color: #57606a; }"
            ".media-ref { background: #f6f8fa; padding: 0.5em; border-left: 3px solid #2b6cb0; }"
        ).encode("utf-8"),
    )
    book.add_item(epub_css)

    added_images: set[str] = set()
    chapters = []

    for idx, page in enumerate(pages, start=1):
        chap = epub.EpubHtml(
            title=page["title"][:90],
            file_name=f"chap_{idx:03d}.xhtml",
            lang="es",
        )
        chap.add_item(epub_css)

        for b in page["blocks"]:
            if b["type"] == "image" and b.get("path"):
                img_file = Path(b["path"])
                if img_file.exists() and img_file.name not in added_images:
                    ext = img_file.suffix.lower().lstrip(".")
                    media_type = f"image/{'jpeg' if ext == 'jpg' else ext}"
                    img_item = epub.EpubItem(
                        uid=f"img_{img_file.stem}",
                        file_name=f"images/{img_file.name}",
                        media_type=media_type,
                        content=img_file.read_bytes(),
                    )
                    book.add_item(img_item)
                    added_images.add(img_file.name)

        body_html = render_page_html(page, media_prefix="images/")
        chap.content = f"<html><head><link rel='stylesheet' href='style/main.css'/></head><body>{body_html}</body></html>"
        book.add_item(chap)
        chapters.append(chap)

    book.toc = tuple(chapters)
    book.add_item(epub.EpubNcx())
    book.add_item(epub.EpubNav())
    book.spine = ["nav"] + chapters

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
  .chapter { margin-top: 18px; padding-top: 10px; border-top: 2px solid #cbd5e1; }
  h1 { font-size: 14pt; color: #0f172a; margin: 0 0 4px 0; page-break-after: avoid; }
  h2 { font-size: 12pt; color: #1e3a5f; margin-top: 12px; page-break-after: avoid; }
  h3, h4 { font-size: 10.5pt; color: #334155; page-break-after: avoid; }
  .source-url { font-size: 8pt; color: #64748b; word-break: break-all; margin-top: 0; }
  pre { background: #f1f5f9; border: 1px solid #e2e8f0; padding: 8px; font-size: 8.5pt; white-space: pre-wrap; word-wrap: break-word; }
  table { border-collapse: collapse; width: 100%; margin: 10px 0; font-size: 8.5pt; }
  th, td { border: 1px solid #cbd5e1; padding: 5px 7px; text-align: left; }
  th { background: #e2e8f0; }
  figure { margin: 10px 0; text-align: center; page-break-inside: avoid; }
  figure img { max-width: 100%; max-height: 150mm; height: auto; }
  figcaption { font-size: 8pt; color: #475569; margin-top: 4px; }
  .media-ref { background: #f1f5f9; border-left: 3px solid #1e3a5f; padding: 6px 10px; font-size: 9pt; word-break: break-all; }
"""


def build_pdf(pages: list[dict], book_title: str, output_dir: Path, pdf_path: Path) -> Path:
    toc_items = [
        f"<li><a href='#sec-{i}'>{escape_html(p['title'])}</a></li>"
        for i, p in enumerate(pages, start=1)
    ]

    sections_html = []
    for idx, page in enumerate(pages, start=1):
        sec = render_page_html(page, media_prefix="media/")
        sections_html.append(f"<section id='sec-{idx}' class='chapter'>{sec}</section>")

    full_html = f"""<!DOCTYPE html>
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

    weasyprint.HTML(string=full_html, base_url=str(output_dir)).write_pdf(str(pdf_path))
    return pdf_path
