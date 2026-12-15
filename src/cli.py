"""Interfaz de línea de comandos."""

from __future__ import annotations

import argparse
import gc
import json
import os
import sys
from pathlib import Path
from urllib.parse import urlparse

from . import __app_name__, __version__
from .builders import build_epub, build_pdf
from .graph import build_graph_files
from .crawler import UniversalDomainCrawler
from .runtime_env import configure_browsers, configure_fonts, restore_child_library_path
from .urls import ensure_scheme, slugify, versioned_docs_prefix
from .volumes import (VOLUME_SUFFIXES, media_last_use, remove_media, remove_work_data, split_volumes,
                      stale_volume_files, volume_stem, volume_title)

EXIT_OK = 0
EXIT_ERROR = 1
EXIT_NO_CONTENT = 2
EXIT_USAGE = 64


def _positive_int(value: str) -> int:
    try:
        iv = int(value)
    except ValueError as exc:
        raise argparse.ArgumentTypeError(f"'{value}' no es un número entero") from exc
    if iv < 1:
        raise argparse.ArgumentTypeError("debe ser 1 o mayor")
    return iv


def _non_negative_int(value: str) -> int:
    try:
        iv = int(value)
    except ValueError as exc:
        raise argparse.ArgumentTypeError(f"'{value}' no es un número entero") from exc
    if iv < 0:
        raise argparse.ArgumentTypeError("no puede ser negativo")
    return iv


def _non_negative_float(value: str) -> float:
    try:
        fv = float(value)
    except ValueError as exc:
        raise argparse.ArgumentTypeError(f"'{value}' no es un número") from exc
    if fv < 0:
        raise argparse.ArgumentTypeError("no puede ser negativo")
    return fv


_FORMAT_ALIASES = {"both": {"epub", "pdf"}, "all": {"epub", "pdf", "graph"}, "epub": {"epub"},
                   "pdf": {"pdf"}, "graph": {"graph"}, "grafo": {"graph"}}


def _parse_formats(value: str) -> set[str]:
    out: set[str] = set()
    for part in str(value).replace(" ", "").lower().split(","):
        if not part:
            continue
        if part not in _FORMAT_ALIASES:
            raise argparse.ArgumentTypeError(
                f"formato desconocido «{part}» (usa epub, pdf, graph, both o all)")
        out |= _FORMAT_ALIASES[part]
    if not out:
        raise argparse.ArgumentTypeError("indica al menos un formato")
    return out


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="web-book-archiver",
        description="Web Book Archiver: rastrea cualquier web (SSR/SPA), filtra publicidad y genera EPUB y PDF.",
        epilog="Ejemplo: web-book-archiver https://ejemplo.com/docs --prefix /docs -n 50 --title \"Guía\"",
    )
    parser.add_argument("url", nargs="?", help="URL inicial del dominio o sección (ej. https://ejemplo.com/docs)")
    parser.add_argument("-o", "--output", default="salida_archivo", help="Directorio de salida (por defecto: salida_archivo)")
    parser.add_argument("-n", "--max-pages", type=_non_negative_int, default=25,
                        help="Número máximo de páginas (25; 0 = sin límite)")
    parser.add_argument("--max-depth", type=int, default=4,
                        help="Profundidad máxima de enlaces (4; -1 = sin límite)")
    parser.add_argument("--whole-domain", "--todo-el-dominio", dest="whole_domain", action="store_true",
                        help="Recorre todo el dominio de la URL: sin límite de páginas ni de profundidad "
                             "(equivale a -n 0 --max-depth -1). Se puede detener con Ctrl+C y reanudar.")
    parser.add_argument("-d", "--delay", type=_non_negative_float, default=0.8, help="Pausa entre páginas en segundos (0.8)")
    parser.add_argument("--timeout", type=_positive_int, default=25000, help="Timeout por página en ms (25000)")
    parser.add_argument("--prefix", default=None, help="Limitar rastreo a una ruta (ej. /docs/)")
    parser.add_argument("--subdomains", action="store_true", help="Incluir subdominios del dominio raíz")
    parser.add_argument("--no-av", action="store_true", help="No descargar audio/vídeo (solo registrar enlaces)")
    parser.add_argument("--max-media-mb", type=_non_negative_float, default=200,
                        help="Tamaño máximo por fichero multimedia en MB; 0 = sin límite (200)")
    parser.add_argument("--no-resume", action="store_true", help="Ignorar estado previo y empezar desde cero")
    parser.add_argument(
        "--format", type=_parse_formats, default="both", metavar="FORMATOS",
        help="Formatos de salida separados por comas: epub, pdf, graph (grafo de conocimiento: "
             "visor HTML, JSON, GraphML y .zip con los archivos multimedia), both (epub+pdf) "
             "o all (los tres). Por defecto: both",
    )
    parser.add_argument("--order", "--orden", dest="order", choices=["index", "indice", "crawl", "rastreo"],
                        default="index",
                        help="index: primero se hace un índice de URLs (sitemap y enlaces), se ordena por "
                             "ruta y se leen las páginas en ese orden (capítulos correlativos); crawl: "
                             "en el orden en que se encuentran los enlaces (index)")
    parser.add_argument("--volume-mb", "--volumen-mb", "--fasciculo-mb", dest="volume_mb", type=_non_negative_float, default=500,
                        help="Partir el trabajo en volúmenes (EPUB, PDF y grafo de cada uno, «<web> - volumen X de N») "
                             "de como mucho estos MB (aprox.), sin cortar capítulos; 0 = un solo volumen (500)")
    parser.add_argument("--volume-chapters", "--volumen-capitulos", "--fasciculo-capitulos", dest="volume_chapters",
                        type=_non_negative_int, default=0,
                        help="Máximo de capítulos (páginas web) por volumen; 0 = sin límite (0)")
    parser.add_argument("--keep-work", "--conservar-trabajo", dest="keep_work", action="store_true",
                        help="No borrar los datos de trabajo (media/ y crawl_state.json) al terminar cada "
                             "volumen; hace falta para regenerar después con --rebuild. Por defecto se "
                             "borran cuando el archivado termina (no si se detiene, para poder reanudar)")
    parser.add_argument("--title", default=None, help="Título personalizado para el libro")
    parser.add_argument("--author", default="Web Book Archiver", help="Autor que figurará en los metadatos del EPUB")
    parser.add_argument("--engine", choices=["auto", "browser", "firefox", "static"], default="auto",
                        help="Motor de descarga: browser (Chromium; si no está, Edge/Chrome o Firefox "
                             "del sistema; ejecuta JS), firefox (Firefox instalado), static (sin JS) "
                             "o auto (navegador si hay alguno, si no estático) (auto)")
    parser.add_argument("--browser-path", default=os.environ.get("WBA_BROWSER_PATH"),
                        help="Ruta a un ejecutable de Chromium/Chrome ya instalado (o variable WBA_BROWSER_PATH)")
    parser.add_argument("--ignore-robots", action="store_true", help="No respetar robots.txt (úsalo solo con permiso)")
    parser.add_argument("--insecure", action="store_true", help="Aceptar certificados HTTPS no válidos")
    parser.add_argument("--rebuild", action="store_true",
                        help="No rastrear: regenerar EPUB/PDF a partir del crawl_state.json del directorio de salida")
    parser.add_argument("--install-browser", action="store_true",
                        help="Descargar Chromium para Playwright y salir")
    parser.add_argument("--stop-file", default=None, help=argparse.SUPPRESS)  # lo usan la GUI y la TUI
    parser.add_argument("--gui", action="store_true", help="Abrir la interfaz gráfica (ventana)")
    parser.add_argument("--tui", action="store_true", help="Abrir la interfaz de terminal (menús a pantalla completa)")
    parser.add_argument("--avatar", nargs="?", const="", metavar="EPUB",
                        help="Abrir el avatar lector (lee en voz alta un libro EPUB; opcionalmente, el indicado)")
    parser.add_argument("--avatares", action="store_true",
                        help="Abrir Infinito Avatares (crear y editar avatares animados) en el navegador")
    parser.add_argument("-q", "--quiet", action="store_true", help="Mostrar solo errores y resultados")
    parser.add_argument("-V", "--version", action="version", version=f"{__app_name__} {__version__}")
    return parser


def _load_pages_from_state(out_dir: Path) -> tuple[list[dict], str | None]:
    state_file = out_dir / "crawl_state.json"
    if not state_file.exists():
        return [], None
    data = json.loads(state_file.read_text(encoding="utf-8"))
    pages = data.get("pages", [])
    start = data.get("start_url") or (pages[0]["url"] if pages else None)
    return pages, start


def _configure_stdout() -> None:
    # En consolas Windows antiguas (cp1252/cp850) los acentos podrían fallar.
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(errors="replace")  # type: ignore[attr-defined]
        except Exception:
            pass


def _mb(n: int) -> str:
    return f"{n / (1024 * 1024):.1f} MB"


def _build_volumes(pages: list[dict], formats: set[str], out_dir: Path, safe_base: str,
                   book_title: str, args, out, log, cleanup: bool) -> int:
    """Genera el trabajo volumen a volumen: EPUB, PDF y grafo de cada parte, y
    después borra lo que esa parte ya no necesita (media/ que no usan los volúmenes
    siguientes) y libera su memoria antes de seguir con la siguiente. El número total
    de volúmenes se fija al planificar, antes de empezar, para nombrar los ficheros
    «<web> - volumen X de N». Los libros y grafos generados no se borran nunca."""
    status = EXIT_OK
    media_dir = out_dir / "media"
    volumes = split_volumes(pages, media_dir, args.volume_mb, args.volume_chapters)
    total = len(volumes)
    if total > 1:
        out(f"[i] El trabajo se reparte en {total} volúmenes "
            f"(máx. {args.volume_mb:g} MB{f' y {args.volume_chapters} capítulos' if args.volume_chapters else ''} cada uno). "
            "Cada volumen lleva su EPUB, PDF y grafo"
            + (" y, al terminarlo, se borra lo que ya no hace falta." if cleanup else "."))
    suffixes = tuple(s for s in VOLUME_SUFFIXES
                     if ("epub" in formats and s == ".epub") or ("pdf" in formats and s == ".pdf")
                     or ("graph" in formats and s not in (".epub", ".pdf")))
    for old in stale_volume_files(out_dir, safe_base, suffixes):  # de una ejecución anterior
        try:
            old.unlink()
        except OSError:
            pass
    last_use = media_last_use(volumes) if cleanup else {}
    freed_total = 0
    failed_any = False
    first = 1
    for i, vol in enumerate(volumes):
        n = i + 1
        last = first + len(vol) - 1
        title = volume_title(book_title, n, total, first, last)
        stem = volume_stem(safe_base, n, total)
        tag = f" (volumen {n} de {total})" if total > 1 else ""
        if total > 1:
            out(f"[i] Volumen {n} de {total}: capítulos {first}–{last}")
        ok = True
        if "epub" in formats:
            try:
                epub_file = build_epub(vol, title, out_dir / f"{stem}.epub",
                                       author=args.author, media_dir=media_dir)
                out(f"[OK] EPUB generado: {epub_file}")
            except Exception as exc:
                out(f"[!] Error generando EPUB{tag}: {exc}")
                ok = False
        if "pdf" in formats:
            try:
                pdf_file = build_pdf(vol, title, out_dir, out_dir / f"{stem}.pdf")
                out(f"[OK] PDF generado: {pdf_file}")
            except Exception as exc:
                out(f"[!] Error generando PDF con WeasyPrint{tag}: {exc}")
                ok = False
        if "graph" in formats:
            try:
                files = build_graph_files(vol, title, out_dir, stem, media_dir=media_dir)
                out(f"[OK] Grafo de conocimiento generado: {files[0]}")
                out(f"     También: {files[1].name}, {files[2].name} y {files[3].name} (con los archivos multimedia)")
            except Exception as exc:
                out(f"[!] Error generando el grafo{tag}: {exc}")
                ok = False
        if not ok:
            status = EXIT_ERROR
            failed_any = True
        if cleanup and ok:
            # Lo descargado que ya no usa ningún volumen pendiente sobra.
            done = [name for name, j in last_use.items() if j == i]
            freed = remove_media(media_dir, done)
            freed_total += freed
            for page in vol:  # libera la memoria de este volumen (texto y bloques)
                page["blocks"] = []
                page["links"] = []
            if total > 1 and freed:
                log(f"[i] Volumen {n} terminado: liberados {_mb(freed)} de datos de trabajo.")
        gc.collect()
        first = last + 1

    if cleanup and not failed_any:
        freed_total += remove_work_data(out_dir)
        log(f"[i] Datos de trabajo borrados (media/, crawl_state.json): {_mb(freed_total)} liberados. "
            "Para regenerar los libros con --rebuild usa --conservar-trabajo.")
    elif cleanup and failed_any:
        log("[i] Algún volumen falló: se conservan su media/ y crawl_state.json para regenerarlo con --rebuild.")
    return status


def main(argv: list[str] | None = None) -> int:
    _configure_stdout()
    configure_fonts()
    configure_browsers()
    restore_child_library_path()
    parser = build_parser()
    args = parser.parse_args(argv)

    def log(msg: str) -> None:
        if not args.quiet:
            print(msg, flush=True)

    def out(msg: str) -> None:
        print(msg, flush=True)

    if args.avatares:
        from .avatar import AvatarStore
        from .muse import open_editor, shared_editor
        ed = shared_editor(AvatarStore().root)
        if ed.exe is None:
            print("error: este paquete no lleva Infinito Avatares.", file=sys.stderr)
            return EXIT_ERROR
        try:
            url = open_editor(ed)
            print(f"Infinito Avatares: {url}\nDeja esta ventana abierta mientras lo usas. Ctrl+C para salir.", flush=True)
            ed.proc.wait()
        except KeyboardInterrupt:
            pass
        except (OSError, RuntimeError, TimeoutError) as e:
            print(f"error: {e}", file=sys.stderr)
            return EXIT_ERROR
        finally:
            ed.stop()
        return 0

    if args.avatar is not None:
        from .launch import gui_available
        if not gui_available():
            print("error: el avatar necesita entorno gráfico (DISPLAY).", file=sys.stderr)
            return EXIT_ERROR
        from .avatar_gui import run_avatar
        return run_avatar(Path(args.avatar).expanduser() if args.avatar else None)

    if args.gui or args.tui:
        from .launch import run_interface
        return run_interface("gui" if args.gui else "tui")

    if args.install_browser:
        from .fetchers import install_browser
        return EXIT_OK if install_browser(out) else EXIT_ERROR

    out_dir = Path(args.output).expanduser().resolve()

    crawler = None
    if args.rebuild:
        pages, start = _load_pages_from_state(out_dir)
        if not pages:
            out(f"[!] No hay páginas guardadas en {out_dir / 'crawl_state.json'}.")
            return EXIT_NO_CONTENT
        start_url = ensure_scheme(args.url) if args.url else (start or "https://dominio")
    else:
        if not args.url:
            parser.print_usage(sys.stderr)
            print("error: falta la URL inicial (o usa --gui para la ventana, --tui para la interfaz de terminal, --rebuild o --install-browser)", file=sys.stderr)
            return EXIT_USAGE
        start_url = ensure_scheme(args.url)
        parsed = urlparse(start_url)
        if parsed.scheme not in ("http", "https") or not parsed.hostname:
            print(f"error: URL no válida: {args.url}", file=sys.stderr)
            return EXIT_USAGE

        prefix = args.prefix
        if prefix is None and not args.whole_domain:
            prefix = versioned_docs_prefix(start_url)
            if prefix:
                log(f"[i] Solo se archiva {prefix} (las demás versiones e idiomas de la web quedan fuera; "
                    "usa --prefix / para recorrerlas todas)")
        out_dir.mkdir(parents=True, exist_ok=True)
        try:
            crawler = UniversalDomainCrawler(
                start_url=start_url,
                output_dir=out_dir,
                max_pages=0 if args.whole_domain else args.max_pages,
                max_depth=-1 if args.whole_domain else args.max_depth,
                delay=args.delay,
                timeout_ms=args.timeout,
                path_prefix=prefix,
                allow_subdomains=args.subdomains,
                download_av=not args.no_av,
                resume=not args.no_resume,
                logger=log,
                engine=args.engine,
                browser_path=args.browser_path,
                respect_robots=not args.ignore_robots,
                max_media_mb=args.max_media_mb or None,
                ignore_https_errors=args.insecure,
                stop_file=args.stop_file,
                order="crawl" if args.order in ("crawl", "rastreo") else "index",
            )
            pages = crawler.crawl()
        except (RuntimeError, ValueError) as exc:
            out(f"[!] {exc}")
            return EXIT_ERROR

        if not pages:
            out("[!] No se obtuvo contenido editorial válido.")
            return EXIT_NO_CONTENT
        if crawler.interrupted:
            out(f"[i] Se generan los libros con las {len(pages)} páginas obtenidas hasta ahora.")

    domain_name = urlparse(start_url).netloc or "dominio"
    safe_base = slugify(domain_name)
    book_title = args.title or f"Archivo de {domain_name}"

    formats = args.format if isinstance(args.format, set) else _parse_formats(args.format)
    complete = not (crawler is not None and crawler.interrupted)
    status = _build_volumes(pages, formats, out_dir, safe_base, book_title, args, out, log,
                            cleanup=complete and not args.keep_work)
    if crawler is not None and crawler.interrupted and not args.keep_work:
        log("[i] Se conservan los datos de trabajo (media/ y crawl_state.json) para poder reanudar.")
    return status


if __name__ == "__main__":
    sys.exit(main())
