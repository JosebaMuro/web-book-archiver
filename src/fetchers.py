"""Motores de descarga.

- ``BrowserFetcher``: Chromium headless vía Playwright. Ejecuta JavaScript, por lo
  que sirve para SPA (React, Vue, Angular...). Bloquea peticiones publicitarias.
- ``StaticFetcher``: solo biblioteca estándar (urllib). No ejecuta JavaScript, pero
  no necesita navegador: útil en servidores, equipos sin Chromium o entornos
  donde Playwright no está disponible.

Ambos exponen la misma interfaz mínima (``render`` y ``fetch_bytes``).
"""

from __future__ import annotations

import gzip
import os
import ssl
import subprocess
import sys
import urllib.error
import urllib.request
import zlib
from dataclasses import dataclass, field
from typing import Callable

from .ad_filter import AdCleaner

USER_AGENT = (
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 WebBookArchiver/1.1"
)

SCROLL_JS = """
async () => {
    if (!document.body) { return; }
    const step = Math.max(350, Math.floor(window.innerHeight * 0.85));
    const maxScroll = Math.min(document.body.scrollHeight, 15000);
    for (let y = 0; y < maxScroll; y += step) {
        window.scrollTo(0, y);
        await new Promise(r => setTimeout(r, 110));
    }
    window.scrollTo(0, 0);
}
"""


class FetchError(Exception):
    pass


class MediaTooLarge(FetchError):
    pass


@dataclass
class RenderResult:
    html: str | bytes | None
    final_url: str
    sniffed_media: list[str] = field(default_factory=list)
    status: int | None = None
    error: str | None = None


@dataclass
class BytesResult:
    body: bytes
    content_type: str


def _is_html_content_type(ct: str) -> bool:
    ct = (ct or "").lower()
    return not ct or "html" in ct


# --------------------------------------------------------------------------- #
# Motor estático (sin JavaScript)
# --------------------------------------------------------------------------- #
class StaticFetcher:
    name = "static"

    def __init__(self, timeout_ms: int = 25000, ignore_https_errors: bool = False,
                 user_agent: str = USER_AGENT):
        self.timeout = max(timeout_ms, 1000) / 1000
        self.user_agent = user_agent
        self._ssl_ctx = ssl.create_default_context()
        if ignore_https_errors:
            self._ssl_ctx.check_hostname = False
            self._ssl_ctx.verify_mode = ssl.CERT_NONE

    def __enter__(self) -> "StaticFetcher":
        return self

    def __exit__(self, *exc) -> None:
        return None

    def _open(self, url: str):
        req = urllib.request.Request(url, headers={
            "User-Agent": self.user_agent,
            "Accept": "text/html,application/xhtml+xml,*/*;q=0.8",
            "Accept-Language": "es-ES,es;q=0.9,en;q=0.8",
            "Accept-Encoding": "gzip, deflate",
        })
        return urllib.request.urlopen(req, timeout=self.timeout, context=self._ssl_ctx)

    @staticmethod
    def _read(resp, max_bytes: int | None) -> bytes:
        length = resp.headers.get("Content-Length")
        if max_bytes and length and length.isdigit() and int(length) > max_bytes:
            raise MediaTooLarge(f"{int(length) // (1024 * 1024)} MB > límite")
        chunks, total = [], 0
        while True:
            chunk = resp.read(64 * 1024)
            if not chunk:
                break
            total += len(chunk)
            if max_bytes and total > max_bytes:
                raise MediaTooLarge("supera el límite de tamaño")
            chunks.append(chunk)
        data = b"".join(chunks)
        encoding = (resp.headers.get("Content-Encoding") or "").lower()
        if encoding == "gzip":
            data = gzip.decompress(data)
        elif encoding == "deflate":
            try:
                data = zlib.decompress(data)
            except zlib.error:
                data = zlib.decompress(data, -zlib.MAX_WBITS)
        return data

    def render(self, url: str) -> RenderResult:
        try:
            with self._open(url) as resp:
                ct = resp.headers.get("Content-Type", "")
                final_url = resp.geturl()
                if not _is_html_content_type(ct):
                    return RenderResult(None, final_url, status=resp.status,
                                        error=f"contenido no HTML ({ct})")
                body = self._read(resp, 20 * 1024 * 1024)
                charset = resp.headers.get_content_charset()
                html: str | bytes = body
                if charset:
                    try:
                        html = body.decode(charset)
                    except (LookupError, UnicodeDecodeError):
                        html = body  # BeautifulSoup detectará la codificación
                return RenderResult(html, final_url, status=resp.status)
        except urllib.error.HTTPError as exc:
            return RenderResult(None, url, status=exc.code, error=f"HTTP {exc.code}")
        except Exception as exc:  # red, DNS, timeout, SSL...
            return RenderResult(None, url, error=str(exc))

    def fetch_bytes(self, url: str, max_bytes: int | None = None) -> BytesResult:
        try:
            with self._open(url) as resp:
                return BytesResult(self._read(resp, max_bytes), resp.headers.get("Content-Type", "").lower())
        except MediaTooLarge:
            raise
        except urllib.error.HTTPError as exc:
            raise FetchError(f"HTTP {exc.code}") from exc
        except Exception as exc:
            raise FetchError(str(exc)) from exc

    def fetch_text(self, url: str) -> str | None:
        """Descarga sencilla de texto (usada para robots.txt)."""
        try:
            return self.fetch_bytes(url, max_bytes=512 * 1024).body.decode("utf-8", "replace")
        except FetchError:
            return None


# --------------------------------------------------------------------------- #
# Motor con navegador (Playwright / Chromium)
# --------------------------------------------------------------------------- #
class BrowserFetcher:
    name = "browser"

    def __init__(self, timeout_ms: int = 25000, block_ads: bool = True,
                 browser_path: str | None = None, ignore_https_errors: bool = False,
                 cleaner: AdCleaner | None = None, user_agent: str = USER_AGENT):
        self.timeout_ms = timeout_ms
        self.block_ads = block_ads
        self.browser_path = browser_path
        self.ignore_https_errors = ignore_https_errors
        self.cleaner = cleaner or AdCleaner()
        self.user_agent = user_agent
        self._pw = None
        self._browser = None
        self._context = None
        self.system_browser: str | None = None

    def __enter__(self) -> "BrowserFetcher":
        from playwright.sync_api import sync_playwright  # import diferido

        self._pw = sync_playwright().start()
        try:
            launch_kwargs: dict = {"headless": True}
            if self.browser_path:
                launch_kwargs["executable_path"] = self.browser_path
            try:
                self._browser = self._pw.chromium.launch(**launch_kwargs)
            except Exception as exc:
                # Sin el Chromium de Playwright: se prueba Edge/Chrome/Chromium del sistema.
                system = None if self.browser_path else find_system_browser()
                if system is None or not _is_missing_browser(exc):
                    raise
                launch_kwargs["executable_path"] = system
                self._browser = self._pw.chromium.launch(**launch_kwargs)
                self.system_browser = system
            self._context = self._browser.new_context(
                user_agent=self.user_agent,
                viewport={"width": 1366, "height": 900},
                ignore_https_errors=self.ignore_https_errors,
                locale="es-ES",
            )
        except Exception:
            self.__exit__(None, None, None)
            raise
        return self

    def __exit__(self, *exc) -> None:
        for closer in (self._context, self._browser):
            try:
                if closer is not None:
                    closer.close()
            except Exception:
                pass
        if self._pw is not None:
            try:
                self._pw.stop()
            except Exception:
                pass
        self._pw = self._browser = self._context = None

    def render(self, url: str) -> RenderResult:
        from playwright.sync_api import TimeoutError as PlaywrightTimeout

        page = self._context.new_page()
        sniffed: list[str] = []
        try:
            if self.block_ads:
                def route_handler(route):
                    if self.cleaner.is_ad_url(route.request.url):
                        route.abort()
                    else:
                        route.continue_()

                page.route("**/*", route_handler)

            def on_response(response):
                try:
                    ct = response.headers.get("content-type", "").lower()
                    if ct.startswith(("audio/", "video/")) and response.url not in sniffed:
                        sniffed.append(response.url)
                except Exception:
                    pass

            page.on("response", on_response)

            response = page.goto(url, wait_until="domcontentloaded", timeout=self.timeout_ms)
            status = response.status if response else None
            if response is not None:
                ct = response.headers.get("content-type", "")
                if status and status >= 400:
                    return RenderResult(None, page.url, status=status, error=f"HTTP {status}")
                if not _is_html_content_type(ct):
                    return RenderResult(None, page.url, status=status, error=f"contenido no HTML ({ct})")
            try:
                page.wait_for_load_state("networkidle", timeout=7000)
            except PlaywrightTimeout:
                pass
            try:
                page.evaluate(SCROLL_JS)
                page.wait_for_timeout(350)
            except Exception:
                pass  # el scroll es solo para lazy-loading; no es crítico
            return RenderResult(page.content(), page.url, sniffed_media=list(sniffed), status=status)
        except Exception as exc:
            return RenderResult(None, url, error=str(exc).splitlines()[0] if str(exc) else repr(exc))
        finally:
            try:
                page.close()
            except Exception:
                pass

    def fetch_bytes(self, url: str, max_bytes: int | None = None) -> BytesResult:
        try:
            if max_bytes:
                head = self._context.request.head(url, timeout=self.timeout_ms, fail_on_status_code=False)
                length = head.headers.get("content-length")
                if head.ok and length and length.isdigit() and int(length) > max_bytes:
                    raise MediaTooLarge(f"{int(length) // (1024 * 1024)} MB > límite")
            resp = self._context.request.get(url, timeout=self.timeout_ms)
            if not resp.ok:
                raise FetchError(f"HTTP {resp.status}")
            body = resp.body()
            if max_bytes and len(body) > max_bytes:
                raise MediaTooLarge("supera el límite de tamaño")
            return BytesResult(body, resp.headers.get("content-type", "").lower())
        except FetchError:
            raise
        except Exception as exc:
            raise FetchError(str(exc).splitlines()[0] if str(exc) else repr(exc)) from exc

    def fetch_text(self, url: str) -> str | None:
        try:
            return self.fetch_bytes(url, max_bytes=512 * 1024).body.decode("utf-8", "replace")
        except FetchError:
            return None


def playwright_available() -> bool:
    try:
        import playwright.sync_api  # noqa: F401
        return True
    except Exception:
        return False


def install_browser(log: Callable[[str], None] = print) -> bool:
    """Descarga Chromium para Playwright (equivale a ``playwright install chromium``).

    Funciona también dentro de los ejecutables empaquetados con PyInstaller,
    porque usa el driver incluido en el propio paquete ``playwright``.
    """
    try:
        from playwright._impl._driver import compute_driver_executable, get_driver_env
    except Exception as exc:
        log(f"[!] Playwright no está disponible: {exc}")
        return False
    driver_executable, driver_cli = compute_driver_executable()
    env = get_driver_env()
    log("[i] Descargando Chromium para Playwright (puede tardar unos minutos)...")
    try:
        completed = subprocess.run([driver_executable, driver_cli, "install", "chromium"], env=env)
    except OSError as exc:
        log(f"[!] No se pudo ejecutar el instalador de Playwright: {exc}")
        return False
    if completed.returncode != 0:
        log("[!] La instalación de Chromium falló.")
        return False
    log("[OK] Chromium instalado.")
    return True


def _is_missing_browser(exc: BaseException) -> bool:
    text = str(exc)
    return "Executable doesn't exist" in text or "playwright install" in text


def system_browser_candidates() -> list[str]:
    """Navegadores Chromium que suelen venir instalados (Edge siempre está en Windows)."""
    if sys.platform.startswith("win"):
        roots = [os.environ.get(v) for v in ("PROGRAMFILES(X86)", "PROGRAMFILES", "LOCALAPPDATA")]
        rels = [r"Microsoft\Edge\Application\msedge.exe", r"Google\Chrome\Application\chrome.exe",
                r"Chromium\Application\chrome.exe", r"BraveSoftware\Brave-Browser\Application\brave.exe"]
        return [os.path.join(root, rel) for rel in rels for root in roots if root]
    if sys.platform == "darwin":
        return ["/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
                "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge",
                "/Applications/Chromium.app/Contents/MacOS/Chromium"]
    import shutil
    names = ("chromium", "chromium-browser", "google-chrome", "google-chrome-stable",
             "microsoft-edge", "microsoft-edge-stable", "brave-browser")
    found = [shutil.which(n) for n in names]
    return [f for f in found if f] + ["/snap/bin/chromium"]


def find_system_browser() -> str | None:
    for cand in system_browser_candidates():
        if cand and os.path.isfile(cand):
            return cand
    return None


def default_browsers_path() -> str:
    """Ruta donde Playwright guarda los navegadores (informativa)."""
    if os.environ.get("PLAYWRIGHT_BROWSERS_PATH"):
        return os.environ["PLAYWRIGHT_BROWSERS_PATH"]
    if sys.platform.startswith("win"):
        return os.path.join(os.environ.get("LOCALAPPDATA", "~"), "ms-playwright")
    if sys.platform == "darwin":
        return os.path.expanduser("~/Library/Caches/ms-playwright")
    return os.path.expanduser("~/.cache/ms-playwright")
