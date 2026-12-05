import hashlib
import json
import os
import re
import time
from collections import deque
from pathlib import Path
from typing import Callable
from urllib.parse import urljoin, urlparse, urldefrag, parse_qsl, urlencode, urlunparse

from bs4 import BeautifulSoup, Tag
from playwright.sync_api import sync_playwright, TimeoutError as PlaywrightTimeout

from .ad_filter import AdCleaner

SKIP_EXTENSIONS = {
    ".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg", ".ico", ".bmp", ".tiff",
    ".mp3", ".wav", ".ogg", ".m4a", ".aac", ".flac", ".opus",
    ".mp4", ".webm", ".ogv", ".mov", ".avi", ".mkv", ".m3u8",
    ".pdf", ".zip", ".rar", ".7z", ".tar", ".gz", ".exe", ".dmg", ".apk",
    ".css", ".js", ".json", ".xml", ".woff", ".woff2", ".ttf", ".eot",
}

TRACKING_QUERY_PARAMS = {
    "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content",
    "fbclid", "gclid", "mc_cid", "mc_eid", "ref", "source"
}

CONTENT_TAGS = [
    "h1", "h2", "h3", "h4",
    "p", "li", "blockquote", "pre",
    "table", "img", "audio", "video"
]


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
    ):
        self.start_url = self.normalize_url(start_url)
        parsed = urlparse(self.start_url)
        self.base_netloc = parsed.netloc.lower()
        self.root_domain = ".".join(self.base_netloc.split(".")[-2:])
        self.path_prefix = path_prefix or ""
        self.allow_subdomains = allow_subdomains

        self.output_dir = output_dir
        self.media_dir = self.output_dir / "media"
        self.state_file = self.output_dir / "crawl_state.json"
        self.media_dir.mkdir(parents=True, exist_ok=True)

        self.max_pages = max_pages
        self.max_depth = max_depth
        self.delay = delay
        self.timeout_ms = timeout_ms
        self.block_ad_requests = block_ad_requests
        self.download_av = download_av
        self.resume = resume
        self.log = logger

        self.ad_cleaner = AdCleaner()
        self.visited: set[str] = set()
        self.downloaded_media: dict[str, str] = {}
        self.pages: list[dict] = []

        if self.resume and self.state_file.exists():
            self._load_state()

    @staticmethod
    def normalize_url(url: str) -> str:
        clean_url, _ = urldefrag(url.strip())
        parsed = urlparse(clean_url)
        filtered_query = [
            (k, v) for k, v in parse_qsl(parsed.query, keep_blank_values=True)
            if k.lower() not in TRACKING_QUERY_PARAMS
        ]
        new_query = urlencode(filtered_query)
        path = parsed.path or "/"
        if path != "/" and path.endswith("/"):
            path = path.rstrip("/")
        return urlunparse((
            parsed.scheme.lower(),
            parsed.netloc.lower(),
            path,
            parsed.params,
            new_query,
            "",
        ))

    def _is_allowed_url(self, url: str) -> bool:
        parsed = urlparse(url)
        if parsed.scheme not in ("http", "https"):
            return False

        host = parsed.netloc.lower()
        if self.allow_subdomains:
            domain_ok = host == self.root_domain or host.endswith(f".{self.root_domain}")
        else:
            domain_ok = host == self.base_netloc

        if not domain_ok:
            return False

        if self.path_prefix and not parsed.path.startswith(self.path_prefix):
            return False

        ext = os.path.splitext(parsed.path.lower())[1]
        if ext in SKIP_EXTENSIONS:
            return False

        return True

    @staticmethod
    def _safe_filename(url: str, fallback_ext: str = ".bin") -> str:
        parsed = urlparse(url)
        base = os.path.basename(parsed.path)
        name, ext = os.path.splitext(base)
        ext = ext.lower() if ext else fallback_ext
        safe_name = re.sub(r"[^a-zA-Z0-9_-]", "_", name)[:40] or "asset"
        digest = hashlib.sha256(url.encode("utf-8")).hexdigest()[:12]
        return f"{safe_name}_{digest}{ext}"

    def _save_state(self) -> None:
        payload = {
            "visited": sorted(self.visited),
            "downloaded_media": self.downloaded_media,
            "pages": self.pages,
        }
        self.state_file.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")

    def _load_state(self) -> None:
        try:
            data = json.loads(self.state_file.read_text(encoding="utf-8"))
            self.visited = set(data.get("visited", []))
            self.downloaded_media = data.get("downloaded_media", {})
            self.pages = data.get("pages", [])
            self.log(f"[i] Estado previo cargado: {len(self.pages)} páginas ya almacenadas.")
        except Exception as exc:
            self.log(f"[!] No se pudo cargar estado previo ({exc}). Se inicia desde cero.")

    def _download_media(self, context, media_url: str, media_type: str) -> str | None:
        if media_type in ("audio", "video") and not self.download_av:
            return None

        media_url = self.normalize_url(media_url)
        if not media_url or media_url.startswith("data:") or self.ad_cleaner.is_ad_url(media_url):
            return None

        if media_url in self.downloaded_media:
            cached = Path(self.downloaded_media[media_url])
            if cached.exists():
                return str(cached)

        fallback_map = {"image": ".jpg", "audio": ".mp3", "video": ".mp4"}
        try:
            resp = context.request.get(media_url, timeout=self.timeout_ms)
            if not resp.ok:
                return None

            content_type = resp.headers.get("content-type", "").lower()
            ext = os.path.splitext(urlparse(media_url).path.lower())[1]
            if not ext:
                if "png" in content_type:
                    ext = ".png"
                elif "webp" in content_type:
                    ext = ".webp"
                elif "gif" in content_type:
                    ext = ".gif"
                elif "svg" in content_type:
                    return None
                elif "mpeg" in content_type and media_type == "audio":
                    ext = ".mp3"
                elif "ogg" in content_type and media_type == "audio":
                    ext = ".ogg"
                elif "mp4" in content_type and media_type == "video":
                    ext = ".mp4"
                elif "webm" in content_type and media_type == "video":
                    ext = ".webm"
                else:
                    ext = fallback_map.get(media_type, ".bin")

            if ext == ".svg":
                return None

            filename = self._safe_filename(media_url, ext)
            dest = self.media_dir / filename
            dest.write_bytes(resp.body())
            self.downloaded_media[media_url] = str(dest)
            return str(dest)
        except Exception as exc:
            self.log(f"[!] Error descargando {media_type} ({media_url}): {exc}")
            return None

    def _render_page(self, context, url: str) -> tuple[str | None, list[str]]:
        page = context.new_page()
        discovered_media_urls: list[str] = []

        try:
            if self.block_ad_requests:
                def route_handler(route):
                    req_url = route.request.url
                    if self.ad_cleaner.is_ad_url(req_url):
                        route.abort()
                    else:
                        route.continue_()

                page.route("**/*", route_handler)

            def on_response(response):
                try:
                    ct = response.headers.get("content-type", "").lower()
                    if ct.startswith("audio/") or ct.startswith("video/"):
                        discovered_media_urls.append(response.url)
                except Exception:
                    pass

            page.on("response", on_response)

            page.goto(url, wait_until="domcontentloaded", timeout=self.timeout_ms)
            try:
                page.wait_for_load_state("networkidle", timeout=7000)
            except PlaywrightTimeout:
                pass

            page.evaluate("""
                async () => {
                    const step = Math.max(350, Math.floor(window.innerHeight * 0.85));
                    const maxScroll = Math.min(document.body.scrollHeight, 15000);
                    for (let y = 0; y < maxScroll; y += step) {
                        window.scrollTo(0, y);
                        await new Promise(r => setTimeout(r, 110));
                    }
                    window.scrollTo(0, 0);
                }
            """)
            page.wait_for_timeout(350)
            return page.content(), discovered_media_urls
        except Exception as exc:
            self.log(f"[!] Error renderizando {url}: {exc}")
            return None, []
        finally:
            page.close()

    @staticmethod
    def _pick_best_srcset(srcset: str) -> str | None:
        candidates = []
        for entry in srcset.split(","):
            parts = entry.strip().split()
            if not parts:
                continue
            u = parts[0]
            weight = 1
            if len(parts) > 1 and parts[1].endswith("w") and parts[1][:-1].isdigit():
                weight = int(parts[1][:-1])
            candidates.append((weight, u))
        if not candidates:
            return None
        candidates.sort(key=lambda x: x[0], reverse=True)
        return candidates[0][1]

    def _extract_table(self, table_el: Tag) -> list[list[str]]:
        rows: list[list[str]] = []
        for tr in table_el.find_all("tr"):
            cells = [td.get_text(" ", strip=True) for td in tr.find_all(["th", "td"])]
            if any(cells):
                rows.append(cells)
        return rows

    def _extract_content(
        self,
        context,
        page_url: str,
        html: str,
        sniffed_media: list[str],
    ) -> tuple[str, list[dict], list[str]]:
        soup = BeautifulSoup(html, "lxml")

        raw_links: list[str] = []
        for a in soup.find_all("a", href=True):
            if self.ad_cleaner.is_ad_or_noise(a):
                continue
            href = self.normalize_url(urljoin(page_url, a["href"]))
            if self._is_allowed_url(href):
                raw_links.append(href)

        soup = self.ad_cleaner.clean(soup)

        title_tag = soup.find("title")
        h1_tag = soup.find("h1")
        title = (
            (h1_tag.get_text(" ", strip=True) if h1_tag else "")
            or (title_tag.get_text(" ", strip=True) if title_tag else "")
            or page_url
        )

        container = soup.find("main") or soup.find("article") or soup.body or soup
        blocks: list[dict] = []
        seen_media_in_page: set[str] = set()

        for el in container.find_all(CONTENT_TAGS):
            if el.name != "table" and el.find_parent("table") is not None:
                continue
            if el.name == "p" and el.find_parent(["li", "blockquote"]) is not None:
                continue

            name = el.name
            if name in ("h1", "h2", "h3", "h4"):
                txt = el.get_text(" ", strip=True)
                if txt:
                    blocks.append({"type": "heading", "level": name, "text": txt})

            elif name in ("p", "li", "blockquote"):
                txt = el.get_text(" ", strip=True)
                if len(txt) > 1:
                    blocks.append({"type": "text", "tag": name, "text": txt})

            elif name == "pre":
                code_txt = el.get_text("\n", strip=True)
                if code_txt:
                    blocks.append({"type": "code", "text": code_txt})

            elif name == "table":
                rows = self._extract_table(el)
                if rows:
                    blocks.append({"type": "table", "rows": rows})

            elif name == "img":
                w = el.get("width")
                h = el.get("height")
                if w and h and str(w).isdigit() and str(h).isdigit():
                    if int(w) <= 3 or int(h) <= 3:
                        continue

                src = (
                    el.get("src")
                    or el.get("data-src")
                    or el.get("data-lazy-src")
                    or (self._pick_best_srcset(el["srcset"]) if el.get("srcset") else None)
                )
                if src:
                    abs_src = urljoin(page_url, src)
                    if abs_src not in seen_media_in_page:
                        seen_media_in_page.add(abs_src)
                        local_path = self._download_media(context, abs_src, "image")
                        if local_path:
                            blocks.append({
                                "type": "image",
                                "path": local_path,
                                "alt": el.get("alt", "").strip(),
                                "url": abs_src,
                            })

            elif name in ("audio", "video"):
                src = el.get("src")
                if not src:
                    source_el = el.find("source")
                    src = source_el.get("src") if source_el else None
                if src:
                    abs_src = urljoin(page_url, src)
                    if abs_src not in seen_media_in_page:
                        seen_media_in_page.add(abs_src)
                        local_path = self._download_media(context, abs_src, name)
                        blocks.append({
                            "type": name,
                            "path": local_path,
                            "url": abs_src,
                        })

        for m_url in sniffed_media:
            if m_url not in seen_media_in_page and not self.ad_cleaner.is_ad_url(m_url):
                seen_media_in_page.add(m_url)
                m_type = "video" if any(ext in m_url.lower() for ext in (".mp4", ".webm", ".mov")) else "audio"
                local_path = self._download_media(context, m_url, m_type)
                blocks.append({"type": m_type, "path": local_path, "url": m_url})

        return title, blocks, list(dict.fromkeys(raw_links))

    def crawl(self) -> list[dict]:
        queue: deque[tuple[str, int]] = deque([(self.start_url, 0)])
        queued_urls: set[str] = {self.start_url}

        with sync_playwright() as p:
            browser = p.chromium.launch(headless=True)
            context = browser.new_context(
                user_agent=(
                    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
                    "(KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
                ),
                viewport={"width": 1366, "height": 900},
                ignore_https_errors=True,
            )

            try:
                while queue and len(self.pages) < self.max_pages:
                    current_url, depth = queue.popleft()
                    if current_url in self.visited:
                        continue

                    self.visited.add(current_url)
                    html, sniffed_media = self._render_page(context, current_url)
                    if not html:
                        continue

                    self.log(f"[{len(self.pages) + 1}/{self.max_pages}] (prof. {depth}) {current_url}")
                    title, blocks, links = self._extract_content(context, current_url, html, sniffed_media)

                    if blocks:
                        self.pages.append({
                            "url": current_url,
                            "depth": depth,
                            "title": title,
                            "blocks": blocks,
                        })
                        self._save_state()

                    if depth < self.max_depth:
                        for link in links:
                            if link not in self.visited and link not in queued_urls:
                                queued_urls.add(link)
                                queue.append((link, depth + 1))

                    time.sleep(self.delay)
            finally:
                context.close()
                browser.close()

        return self.pages
