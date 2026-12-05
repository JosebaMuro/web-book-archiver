#!/usr/bin/env python3
import argparse
import re
from pathlib import Path
from urllib.parse import urlparse

from src.crawler import UniversalDomainCrawler
from src.builders import build_epub, build_pdf


def slugify(text: str) -> str:
    return re.sub(r"[^a-zA-Z0-9_-]+", "_", text).strip("_") or "archivo_web"


def main() -> None:
    parser = argparse.ArgumentParser(
        description="Web Book Archiver: rastrea cualquier web (SSR/SPA), filtra publicidad y genera EPUB y PDF."
    )
    parser.add_argument("url", help="URL inicial del dominio o sección (ej. https://ejemplo.com/docs)")
    parser.add_argument("-o", "--output", default="salida_archivo", help="Directorio de salida")
    parser.add_argument("-n", "--max-pages", type=int, default=25, help="Número máximo de páginas")
    parser.add_argument("--max-depth", type=int, default=4, help="Profundidad máxima de enlaces")
    parser.add_argument("-d", "--delay", type=float, default=0.8, help="Pausa entre páginas (segundos)")
    parser.add_argument("--timeout", type=int, default=25000, help="Timeout por página en ms")
    parser.add_argument("--prefix", default=None, help="Limitar rastreo a una ruta (ej. /docs/)")
    parser.add_argument("--subdomains", action="store_true", help="Incluir subdominios del dominio raíz")
    parser.add_argument("--no-av", action="store_true", help="No descargar audio/vídeo (solo registrar enlaces)")
    parser.add_argument("--no-resume", action="store_true", help="Ignorar estado previo y empezar desde cero")
    parser.add_argument("--format", choices=["both", "epub", "pdf"], default="both", help="Formato(s) de salida")
    parser.add_argument("--title", default=None, help="Título personalizado para el libro")
    args = parser.parse_args()

    out_dir = Path(args.output).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    domain_name = urlparse(args.url).netloc or "dominio"
    safe_base = slugify(domain_name)
    book_title = args.title or f"Archivo de {domain_name}"

    crawler = UniversalDomainCrawler(
        start_url=args.url,
        output_dir=out_dir,
        max_pages=args.max_pages,
        max_depth=args.max_depth,
        delay=args.delay,
        timeout_ms=args.timeout,
        path_prefix=args.prefix,
        allow_subdomains=args.subdomains,
        download_av=not args.no_av,
        resume=not args.no_resume,
    )

    pages = crawler.crawl()
    if not pages:
        print("[!] No se obtuvo contenido editorial válido.")
        return

    if args.format in ("both", "epub"):
        epub_file = build_epub(pages, book_title, out_dir / f"{safe_base}.epub")
        print(f"[OK] EPUB generado: {epub_file}")

    if args.format in ("both", "pdf"):
        try:
            pdf_file = build_pdf(pages, book_title, out_dir, out_dir / f"{safe_base}.pdf")
            print(f"[OK] PDF generado: {pdf_file}")
        except Exception as exc:
            print(f"[!] Error generando PDF con WeasyPrint: {exc}")


if __name__ == "__main__":
    main()
