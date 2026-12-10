"""Orquestación del rastreo: cola BFS, alcance, robots.txt, medios y reanudación."""

from __future__ import annotations

import base64
import binascii
import hashlib
import json
import os
import sys
import tempfile
import time
import urllib.robotparser
from collections import deque
from pathlib import Path
from typing import Callable
from urllib.parse import unquote_to_bytes, urlparse, urlunparse

from .ad_filter import AdCleaner
from .extractor import extract_content
from .fetchers import (
    USER_AGENT,
    BrowserFetcher,
    FirefoxFetcher,
    find_firefox,
    selenium_available,
    FetchError,
    MediaTooLarge,
    StaticFetcher,
    playwright_available,
)
from .url_index import html_links, index_key, sitemap_urls, sort_urls, write_index
from .urls import (
    has_skipped_extension,
    normalize_prefix,
    normalize_url,
    path_in_prefix,
    root_domain,
    safe_filename,
)

# Re-exportados por compatibilidad con la versión original del módulo.
from .urls import SKIP_EXTENSIONS, TRACKING_QUERY_PARAMS  # noqa: F401
from .extractor import CONTENT_TAGS  # noqa: F401

STATE_VERSION = 2

IMAGE_SIGNATURES = (
    (b"\x89PNG\r\n\x1a\n", ".png"),
    (b"\xff\xd8\xff", ".jpg"),
    (b"GIF87a", ".gif"),
    (b"GIF89a", ".gif"),
)

CONTENT_TYPE_EXT = {
    "image/png": ".png", "image/jpeg": ".jpg", "image/jpg": ".jpg", "image/gif": ".gif",
    "image/webp": ".webp", "image/avif": ".avif",
    "audio/mpeg": ".mp3", "audio/mp3": ".mp3", "audio/ogg": ".ogg", "audio/wav": ".wav",
    "audio/x-wav": ".wav", "audio/aac": ".aac", "audio/mp4": ".m4a", "audio/flac": ".flac",
    "audio/webm": ".weba", "audio/opus": ".opus",
    "video/mp4": ".mp4", "video/webm": ".webm", "video/ogg": ".ogv", "video/quicktime": ".mov",
}

MEDIA_EXTS = {
    "image": {".png", ".jpg", ".jpeg", ".gif", ".webp", ".avif"},
    "audio": {".mp3", ".ogg", ".oga", ".wav", ".aac", ".m4a", ".flac", ".opus", ".weba"},
    "video": {".mp4", ".webm", ".ogv", ".mov", ".m4v", ".mkv"},
}
FALLBACK_EXT = {"image": ".jpg", "audio": ".mp3", "video": ".mp4"}


def sniff_image_ext(data: bytes) -> str | None:
    for sig, ext in IMAGE_SIGNATURES:
        if data.startswith(sig):
            return ext
    if data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return ".webp"
    if data[4:12] in (b"ftypavif", b"ftypavis"):
        return ".avif"
    return None


def guess_media_ext(url: str, content_type: str, media_type: str, data: bytes) -> str | None:
    """Extensión final del fichero, o ``None`` si el recurso no es válido.

    Para imágenes manda la firma binaria: así se descartan páginas de error HTML
    servidas con código 200 y se corrigen extensiones engañosas (``.php``...).
    """
    ct = (content_type or "").split(";")[0].strip().lower()
    if media_type == "image":
        if "svg" in ct or url.lower().split("?")[0].endswith(".svg"):
            return None  # SVG puede contener scripts; no se incrusta
        return sniff_image_ext(data)

    if "html" in ct:
        return None
    if ct in CONTENT_TYPE_EXT and CONTENT_TYPE_EXT[ct] in MEDIA_EXTS[media_type]:
        return CONTENT_TYPE_EXT[ct]
    ext = os.path.splitext(urlparse(url).path.lower())[1]
    if ext in MEDIA_EXTS[media_type]:
        return ext
    return FALLBACK_EXT[media_type]


def decode_data_uri(uri: str) -> tuple[bytes, str] | None:
    """Decodifica ``data:image/png;base64,...``. Devuelve (bytes, content-type)."""
    try:
        header, payload = uri.split(",", 1)
    except ValueError:
        return None
    meta = header[5:]
    content_type = meta.split(";")[0] or "text/plain"
    try:
        if ";base64" in meta:
            return base64.b64decode(payload, validate=False), content_type
        return unquote_to_bytes(payload), content_type
    except (binascii.Error, ValueError):
        return None


class UniversalDomainCrawler:
    """Rastreador agnóstico a tecnología web (SSR/SPA/JS) con filtrado de publicidad y caché."""

    def __init__(
        self,
        start_url: str,
        output_dir: Path,
        max_pages: int = 30,
        max_depth: int = 4,
        delay: float = 0.8,
        timeout_ms: int = 25000,
        path_prefix: str | None = None,
        allow_subdomains: bool = False,
        block_ad_requests: bool = True,
        download_av: bool = True,
        resume: bool = True,
        logger: Callable[[str], None] = print,
        engine: str = "auto",
        browser_path: str | None = None,
        respect_robots: bool = True,
        max_media_mb: float | None = 200,
        ignore_https_errors: bool = False,
        stop_file: str | os.PathLike | None = None,
        order: str = "index",
    ):
        if engine not in ("auto", "browser", "firefox", "static"):
            raise ValueError(f"motor desconocido: {engine}")
        self.start_url = normalize_url(start_url)
        parsed = urlparse(self.start_url)
        if parsed.scheme not in ("http", "https") or not parsed.hostname:
            raise ValueError(f"URL inicial no válida: {start_url!r}")
        self.base_host = parsed.hostname.lower()
        self.base_netloc = parsed.netloc.lower()
        self.root_domain = root_domain(self.base_host)
        self.path_prefix = normalize_prefix(path_prefix)
        self.allow_subdomains = allow_subdomains

        self.output_dir = Path(output_dir)
        self.media_dir = self.output_dir / "media"
        self.state_file = self.output_dir / "crawl_state.json"
        self.media_dir.mkdir(parents=True, exist_ok=True)

        # 0 páginas = sin límite; profundidad negativa = sin límite. Con los dos, se
        # recorre todo el dominio (el de la URL inicial, más subdominios si se permiten).
        self.unlimited_pages = int(max_pages) <= 0
        self.max_pages = sys.maxsize if self.unlimited_pages else int(max_pages)
        self.max_depth = sys.maxsize if int(max_depth) < 0 else int(max_depth)
        self.pending_file = self.output_dir / "pending_urls.txt"
        self._last_save = 0.0
        self.delay = max(0.0, float(delay))
        self.timeout_ms = int(timeout_ms)
        self.block_ad_requests = block_ad_requests
        self.download_av = download_av
        self.resume = resume
        self.log = logger
        self.engine = engine
        self.browser_path = browser_path
        self.respect_robots = respect_robots
        self.max_media_bytes = int(max_media_mb * 1024 * 1024) if max_media_mb else None
        self.ignore_https_errors = ignore_https_errors
        self.stop_file = Path(stop_file) if stop_file else None
        if order not in ("index", "crawl"):
            raise ValueError(f"orden desconocido: {order}")
        self.order = order
        self.index_built = False
        self.index_file = self.output_dir / "indice_urls.txt"

        self.ad_cleaner = AdCleaner()
        self.visited: set[str] = set()
        self.downloaded_media: dict[str, str] = {}
        self.failed_media: set[str] = set()
        self.pages: list[dict] = []
        self.content_hashes: set[str] = set()
        self.queue: deque[tuple[str, int]] = deque()
        self.interrupted = False
        self.engine_used: str | None = None
        self._robots: dict[str, urllib.robotparser.RobotFileParser | None] = {}

        if self.resume and self.state_file.exists():
            self._load_state()

    # ------------------------------------------------------------------ #
    # Compatibilidad con la API original
    # ------------------------------------------------------------------ #
    @staticmethod
    def normalize_url(url: str) -> str:
        return normalize_url(url)

    @staticmethod
    def _safe_filename(url: str, fallback_ext: str = ".bin") -> str:
        return safe_filename(url, os.path.splitext(urlparse(url).path)[1] or fallback_ext)

    # ------------------------------------------------------------------ #
    # Alcance
    # ------------------------------------------------------------------ #
    def _is_allowed_url(self, url: str) -> bool:
        parsed = urlparse(url)
        if parsed.scheme not in ("http", "https"):
            return False
        host = (parsed.hostname or "").lower()
        if self.allow_subdomains:
            domain_ok = host == self.root_domain or host.endswith(f".{self.root_domain}")
        else:
            domain_ok = parsed.netloc.lower() == self.base_netloc
        if not domain_ok:
            return False
        if not path_in_prefix(parsed.path, self.path_prefix):
            return False
        if has_skipped_extension(parsed.path):
            return False
        return True

    def _adopt_start_redirect(self, final_url: str) -> None:
        parsed = urlparse(final_url)
        if parsed.netloc.lower() != self.base_netloc and parsed.hostname:
            self.log(f"[i] La URL inicial redirige a {parsed.netloc}; se ajusta el alcance.")
            self.base_netloc = parsed.netloc.lower()
            self.base_host = parsed.hostname.lower()
            self.root_domain = root_domain(self.base_host)

    def _robots_allows(self, fetcher, url: str) -> bool:
        if not self.respect_robots:
            return True
        parsed = urlparse(url)
        origin = f"{parsed.scheme}://{parsed.netloc}"
        if origin not in self._robots:
            parser = None
            text = fetcher.fetch_text(urlunparse((parsed.scheme, parsed.netloc, "/robots.txt", "", "", "")))
            if text is not None:
                parser = urllib.robotparser.RobotFileParser()
                parser.parse(text.splitlines())
            self._robots[origin] = parser
        parser = self._robots[origin]
        if parser is None:
            return True
        return parser.can_fetch(USER_AGENT, url) and parser.can_fetch("WebBookArchiver", url)

    # ------------------------------------------------------------------ #
    # Persistencia
    # ------------------------------------------------------------------ #
    def _limit_label(self) -> str:
        return "∞" if self.unlimited_pages else str(self.max_pages)

    def pending_urls(self, limit: int | None = None) -> list[str]:
        """URLs que quedan en la cola, en el orden en que se visitarán."""
        out = []
        for u, _ in self.queue:
            if limit is not None and len(out) >= limit:
                break
            if u not in self.visited:
                out.append(u)
        return out

    def _write_pending(self) -> None:
        """pending_urls.txt: la cola actual (profundidad y URL), para seguir el proceso."""
        try:
            lines = [f"{d}\t{u}" for u, d in self.queue if u not in self.visited]
            self.pending_file.write_text(
                f"# {len(lines)} URLs pendientes · {len(self.pages)} páginas guardadas · {len(self.visited)} visitadas\n"
                + "\n".join(lines) + ("\n" if lines else ""),
                encoding="utf-8",
            )
        except OSError:
            pass

    def _save_state_throttled(self) -> None:
        """En rastreos largos, el estado (que crece con cada página) se guarda como mucho cada 15 s."""
        interval = 15.0 if len(self.pages) > 200 else 0.0
        if time.monotonic() - self._last_save >= interval:
            self._save_state()

    def _save_state(self) -> None:
        self._last_save = time.monotonic()
        payload = {
            "version": STATE_VERSION,
            "start_url": self.start_url,
            "visited": sorted(self.visited),
            "queue": [[u, d] for u, d in self.queue],
            "index_built": self.index_built,
            "downloaded_media": self.downloaded_media,
            "content_hashes": sorted(self.content_hashes),
            "pages": self.pages,
        }
        # Escritura atómica: un corte a mitad no deja el JSON corrupto.
        fd, tmp = tempfile.mkstemp(prefix=".crawl_state_", suffix=".json", dir=self.output_dir)
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as fh:
                json.dump(payload, fh, ensure_ascii=False, indent=2)
            os.replace(tmp, self.state_file)
        except BaseException:
            try:
                os.unlink(tmp)
            except OSError:
                pass
            raise

    def _load_state(self) -> None:
        try:
            data = json.loads(self.state_file.read_text(encoding="utf-8"))
            self.visited = set(data.get("visited", []))
            self.downloaded_media = data.get("downloaded_media", {})
            self.pages = data.get("pages", [])
            self.content_hashes = set(data.get("content_hashes", []))
            if not self.content_hashes:
                self.content_hashes = {self._content_hash(p["blocks"]) for p in self.pages}
            self.queue = deque((u, int(d)) for u, d in data.get("queue", []))
            self.index_built = bool(data.get("index_built", False))
            if "queue" not in data:
                # Estado de la versión 1 (sin cola guardada): se reconstruye la
                # frontera volviendo a visitar las páginas ya almacenadas.
                self.visited -= {p["url"] for p in self.pages}
            self.log(f"[i] Estado previo cargado: {len(self.pages)} páginas ya almacenadas, "
                     f"{len(self.queue)} pendientes en cola.")
        except Exception as exc:
            self.log(f"[!] No se pudo cargar estado previo ({exc}). Se inicia desde cero.")
            self.visited, self.downloaded_media, self.pages = set(), {}, []
            self.content_hashes, self.queue = set(), deque()

    @staticmethod
    def _content_hash(blocks: list[dict]) -> str:
        sig = json.dumps([{k: v for k, v in b.items() if k != "path"} for b in blocks],
                         ensure_ascii=False, sort_keys=True)
        return hashlib.sha256(sig.encode("utf-8")).hexdigest()

    # ------------------------------------------------------------------ #
    # Medios
    # ------------------------------------------------------------------ #
    def _media_path(self, rel: str) -> Path:
        p = Path(rel)
        return p if p.is_absolute() else self.output_dir / p

    def _download_media(self, fetcher, media_url: str, media_type: str) -> str | None:
        """Descarga un medio y devuelve su ruta relativa (``media/xxx.ext``)."""
        if media_type in ("audio", "video") and not self.download_av:
            return None
        if not media_url or self.ad_cleaner.is_ad_url(media_url):
            return None

        is_data = media_url.startswith("data:")
        key = "data:" + hashlib.sha256(media_url.encode()).hexdigest() if is_data else media_url
        if key in self.downloaded_media and self._media_path(self.downloaded_media[key]).exists():
            return self.downloaded_media[key]
        if key in self.failed_media:
            return None

        try:
            if is_data:
                if media_type != "image":
                    return None
                decoded = decode_data_uri(media_url)
                if not decoded or len(decoded[0]) < 64:
                    return None  # marcadores de posición diminutos
                body, content_type = decoded
            else:
                res = fetcher.fetch_bytes(media_url, self.max_media_bytes)
                body, content_type = res.body, res.content_type

            ext = guess_media_ext(media_url if not is_data else "", content_type, media_type, body)
            if not ext:
                self.failed_media.add(key)
                return None
            filename = safe_filename(key, ext)
            (self.media_dir / filename).write_bytes(body)
            rel = f"media/{filename}"
            self.downloaded_media[key] = rel
            return rel
        except MediaTooLarge as exc:
            self.log(f"[!] {media_type} omitido por tamaño ({exc}): {media_url}")
        except (FetchError, OSError) as exc:
            self.log(f"[!] Error descargando {media_type} ({media_url[:120]}): {exc}")
        self.failed_media.add(key)
        return None

    # ------------------------------------------------------------------ #
    # Motor
    # ------------------------------------------------------------------ #
    def _open_firefox(self):
        """Firefox instalado en el sistema, o None si no hay o no arranca."""
        if not (selenium_available() and find_firefox()):
            return None
        ff = FirefoxFetcher(self.timeout_ms, ignore_https_errors=self.ignore_https_errors,
                            cleaner=self.ad_cleaner)
        try:
            ff.__enter__()
        except Exception as exc:
            first = str(exc).strip().splitlines()[0] if str(exc).strip() else repr(exc)
            self.log(f"[!] No se pudo iniciar Firefox ({first}).")
            ff.__exit__(None, None, None)
            return None
        how = "geckodriver incluido" if ff.geckodriver else "geckodriver de Selenium Manager"
        self.log(f"[i] Se usa Firefox del sistema ({ff.firefox_path}; {how}).")
        return ff

    def _open_fetcher(self):
        static = StaticFetcher(self.timeout_ms, ignore_https_errors=self.ignore_https_errors)
        if self.engine == "static":
            return static
        if self.engine == "firefox":
            ff = self._open_firefox()
            if ff is None:
                raise RuntimeError("No se encontró Firefox o no se pudo iniciar (hace falta conexión "
                                   "la primera vez para descargar geckodriver).")
            return ff
        error = "Playwright no está disponible"
        if playwright_available():
            browser = BrowserFetcher(
                self.timeout_ms, block_ads=self.block_ad_requests, browser_path=self.browser_path,
                ignore_https_errors=self.ignore_https_errors, cleaner=self.ad_cleaner,
            )
            try:
                browser.__enter__()
                if browser.system_browser:
                    self.log(f"[i] Chromium de Playwright no instalado: se usa el navegador del sistema ({browser.system_browser}).")
                return browser
            except Exception as exc:
                error = str(exc).strip().splitlines()[0] if str(exc).strip() else repr(exc)
        if not self.browser_path:
            ff = self._open_firefox()
            if ff is not None:
                return ff
        if self.engine == "browser":
            raise RuntimeError(
                f"No se pudo iniciar Chromium: {error}\n"
                "    Ejecuta 'web-book-archiver --install-browser' (en la ventana: Herramientas › "
                "Instalar Chromium), instala Firefox, Edge o Chrome, o indica --browser-path."
            )
        self.log(f"[!] No se pudo iniciar Chromium ({error}).")
        self.log("    Se usa el motor estático (sin JavaScript). Para webs SPA instala Chromium "
                 "('--install-browser'), Firefox, Edge o Chrome.")
        return static

    # ------------------------------------------------------------------ #
    # Bucle principal
    # ------------------------------------------------------------------ #
    # ------------------------------------------------------------------ #
    # Fase 1: índice de URLs
    # ------------------------------------------------------------------ #
    def _stop_requested(self) -> bool:
        return self.stop_file is not None and self.stop_file.exists()

    def _build_index(self) -> None:
        """Descubre las URLs del sitio (sitemaps y enlaces de las páginas, sin
        JavaScript ni multimedia), las ordena como un índice y deja la cola en ese
        orden. Lo que solo aparezca con JavaScript se añade en la fase 2, en su sitio."""
        static = StaticFetcher(self.timeout_ms, ignore_https_errors=self.ignore_https_errors)
        start = self.start_url
        p = urlparse(start)
        self.log("[i] Fase 1/2: índice de URLs (sitemap y enlaces de las páginas)…")
        cap = 100_000 if self.unlimited_pages else max(self.max_pages * 5, 200)

        def get_bytes(u: str) -> bytes | None:
            try:
                return static.fetch_bytes(u, 20 * 1024 * 1024).body
            except FetchError:
                return None

        robots = static.fetch_text(urlunparse((p.scheme, p.netloc, "/robots.txt", "", "", "")))
        found: dict[str, int] = {start: 0}
        from_sitemap = 0
        for u in sitemap_urls(get_bytes, start, robots, cap):
            if u not in found and self._is_allowed_url(u):
                found[u] = 1
                from_sitemap += 1
        if from_sitemap:
            self.log(f"[i] Sitemap: {from_sitemap} URLs dentro del alcance.")

        frontier: deque[tuple[str, int]] = deque([(start, 0)])
        explored: set[str] = set()
        while frontier and len(found) < cap:
            if self._stop_requested():
                self.log("[!] Índice detenido: se lee lo encontrado hasta ahora.")
                break
            url, d = frontier.popleft()
            if url in explored or d >= self.max_depth:
                continue
            explored.add(url)
            if not self._robots_allows(static, url):
                continue
            res = static.render(url)
            if res.html is None:
                continue
            html = res.html if isinstance(res.html, str) else res.html.decode("utf-8", "replace")
            for link in html_links(html, res.final_url or url):
                if link not in found and self._is_allowed_url(link):
                    found[link] = d + 1
                    frontier.append((link, d + 1))
            if len(explored) % 25 == 0:
                self.log(f"[índice] {len(explored)} páginas exploradas, {len(found)} URLs encontradas…")
            if frontier and self.delay:
                time.sleep(min(self.delay, 0.5))

        ordered = sort_urls(found, start)
        self.queue = deque((u, found[u]) for u in ordered if u not in self.visited)
        self.index_built = True
        write_index(self.index_file, ordered, self.visited)
        self.log(f"[i] Índice listo: {len(ordered)} URLs ordenadas ({self.index_file.name}).")
        self.log("[i] Fase 2/2: lectura de las páginas en el orden del índice.")
        self._save_state()

    def _index_order(self, url: str) -> tuple:
        return index_key(url, self.start_url)

    def crawl(self) -> list[dict]:
        if not self.queue and (self.start_url not in self.visited or not self.pages):
            # Primera ejecución, o una anterior que falló en la propia URL inicial.
            self.visited.discard(self.start_url)
            self.queue.append((self.start_url, 0))
        if not self.queue and self.pages and len(self.pages) < self.max_pages:
            self.log("[i] No quedan páginas pendientes en la cola del estado previo.")
        if self.order == "index" and not self.index_built:
            self._build_index()
        queued_urls: set[str] = {u for u, _ in self.queue}
        queue_dirty = self.order == "index"

        fetcher = self._open_fetcher()
        self.engine_used = fetcher.name
        self.log(f"[i] Motor: {'Chromium (Playwright)' if fetcher.name == 'browser' else 'estático (urllib)'}")
        attempts = 0
        in_progress: tuple[str, int] | None = None
        # Evita bucles infinitos en webs sin contenido (sin límite si se recorre todo el dominio).
        max_attempts = sys.maxsize if self.unlimited_pages else self.max_pages * 10
        try:
            while self.queue and len(self.pages) < self.max_pages and attempts < max_attempts:
                if self.stop_file is not None and self.stop_file.exists():
                    self.interrupted = True
                    self.log("[!] Detenido por el usuario. Se guarda el progreso.")
                    break
                if queue_dirty:
                    # Lo descubierto al leer se coloca en su sitio del índice.
                    self.queue = deque(sorted(self.queue, key=lambda x: self._index_order(x[0])))
                    queue_dirty = False
                current_url, depth = self.queue.popleft()
                if current_url in self.visited:
                    continue
                self.visited.add(current_url)
                in_progress = (current_url, depth)

                if not self._robots_allows(fetcher, current_url):
                    self.log(f"[-] Bloqueada por robots.txt: {current_url}")
                    in_progress = None
                    continue

                attempts += 1
                result = fetcher.render(current_url)
                if result.html is None:
                    self.log(f"[!] No se pudo obtener {current_url}: {result.error}")
                    in_progress = None
                    self._save_state_throttled()
                    time.sleep(self.delay)
                    continue

                # Si hubo redirección, se trabaja con la URL final.
                page_url = normalize_url(result.final_url or current_url)
                if page_url != current_url:
                    if depth == 0 and current_url == self.start_url:
                        # p. ej. ejemplo.com -> www.ejemplo.com: el alcance sigue a la redirección.
                        self._adopt_start_redirect(page_url)
                    elif page_url in self.visited or not self._is_allowed_url(page_url):
                        self.log(f"[-] Redirección repetida o fuera de alcance: {current_url} -> {page_url}")
                        in_progress = None
                        continue
                    self.visited.add(page_url)

                extracted = extract_content(
                    result.html,
                    # Sin normalizar: «/docs/» y «/docs» resuelven distinto los enlaces relativos.
                    result.final_url or current_url,
                    download=lambda u, t: self._download_media(fetcher, u, t),
                    is_allowed_link=self._is_allowed_url,
                    sniffed_media=result.sniffed_media,
                    cleaner=self.ad_cleaner,
                )

                if extracted.blocks:
                    digest = self._content_hash(extracted.blocks)
                    if digest in self.content_hashes:
                        self.log(f"[=] Contenido duplicado, se omite: {page_url}")
                    else:
                        self.content_hashes.add(digest)
                        self.pages.append({
                            "url": page_url,
                            "depth": depth,
                            "title": extracted.title,
                            "blocks": extracted.blocks,
                            "links": extracted.links,
                        })
                        self.log(f"[{len(self.pages)}/{self._limit_label()}] (prof. {depth}) {page_url} · {len(self.queue)} en cola")
                else:
                    self.log(f"[-] Sin contenido editorial: {page_url}")

                if depth < self.max_depth:
                    for link in extracted.links:
                        if link not in self.visited and link not in queued_urls:
                            queued_urls.add(link)
                            self.queue.append((link, depth + 1))
                            queue_dirty = self.order == "index"

                in_progress = None
                self._save_state_throttled()
                self._write_pending()
                if self.queue and len(self.pages) < self.max_pages:
                    time.sleep(self.delay)
        except KeyboardInterrupt:
            self.interrupted = True
            if in_progress is not None:
                # La página a medias se vuelve a poner la primera de la cola.
                self.visited.discard(in_progress[0])
                self.queue.appendleft(in_progress)
            self.log("\n[!] Interrumpido por el usuario. Se guarda el progreso.")
        finally:
            try:
                self._save_state()
                self._write_pending()
            finally:
                fetcher.__exit__(None, None, None)

        if self.order == "index":
            # Capítulos en el orden del índice (aunque alguna página se encontrase tarde).
            ordered = sort_urls([pg["url"] for pg in self.pages] + [u for u, _ in self.queue], self.start_url)
            try:
                write_index(self.index_file, ordered, {pg["url"] for pg in self.pages})
            except OSError:
                pass
            # La página inicial (profundidad 0, aunque redirija) abre siempre el libro.
            return sorted(self.pages, key=lambda pg: (pg.get("depth", 1) != 0, self._index_order(pg["url"])))
        return self.pages
