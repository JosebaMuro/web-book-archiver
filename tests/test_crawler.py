import json

import pytest

from src.crawler import UniversalDomainCrawler, decode_data_uri, guess_media_ext, sniff_image_ext


def make(url, out, **kw):
    kw.setdefault("engine", "static")
    kw.setdefault("delay", 0)
    kw.setdefault("logger", lambda m: None)
    return UniversalDomainCrawler(start_url=url, output_dir=out, **kw)


def test_static_crawl_basic(site_url, tmp_path):
    c = make(site_url + "/", tmp_path)
    pages = c.crawl()
    urls = [p["url"] for p in pages]
    assert urls[0] == site_url + "/"
    assert site_url + "/docs/intro.html" in urls
    assert site_url + "/docs/avanzado.html" in urls
    # /index.html es la misma página que / -> no se duplica
    assert site_url + "/index.html" not in urls
    # La SPA no tiene contenido sin JavaScript
    assert site_url + "/spa.html" not in urls
    home = pages[0]
    texts = " ".join(b.get("text", "") for b in home["blocks"])
    assert "Compra ya" not in texts and "Publicidad" not in texts
    images = [b for b in home["blocks"] if b["type"] == "image"]
    assert len(images) == 1  # el píxel 1x1 se descarta
    assert images[0]["path"].startswith("media/")
    assert (tmp_path / images[0]["path"]).exists()
    assert c.engine_used == "static"


def test_prefix_and_depth(site_url, tmp_path):
    pages = make(site_url + "/docs/intro.html", tmp_path, path_prefix="/docs/").crawl()
    assert [p["url"] for p in pages] == [site_url + "/docs/intro.html", site_url + "/docs/avanzado.html"]
    pages = make(site_url + "/", tmp_path / "d0", max_depth=0).crawl()
    assert len(pages) == 1


def test_resume_continues_from_saved_queue(site_url, tmp_path):
    first = make(site_url + "/", tmp_path, max_pages=1).crawl()
    assert len(first) == 1
    state = json.loads((tmp_path / "crawl_state.json").read_text())
    assert state["version"] == 2 and state["queue"]
    second = make(site_url + "/", tmp_path, max_pages=10).crawl()
    assert len(second) == 3
    assert second[0]["url"] == first[0]["url"]
    # --no-resume empieza de cero
    third = make(site_url + "/", tmp_path, max_pages=1, resume=False).crawl()
    assert len(third) == 1


def test_resume_from_v1_state(site_url, tmp_path):
    """Un estado de la versión original (sin cola) no deja el rastreo atascado."""
    legacy = {
        "visited": [site_url + "/"],
        "downloaded_media": {},
        "pages": [{"url": site_url + "/", "depth": 0, "title": "Portada del sitio",
                   "blocks": [{"type": "text", "tag": "p", "text": "x"}]}],
    }
    (tmp_path / "crawl_state.json").write_text(json.dumps(legacy))
    pages = make(site_url + "/", tmp_path, max_pages=10).crawl()
    assert len(pages) >= 3


def test_corrupt_state_starts_fresh(site_url, tmp_path):
    (tmp_path / "crawl_state.json").write_text("{no es json")
    logs = []
    pages = make(site_url + "/", tmp_path, logger=logs.append).crawl()
    assert pages and any("No se pudo cargar" in m for m in logs)


def test_robots_txt_is_respected(site_url, site_dir, tmp_path):
    (site_dir / "robots.txt").write_text("User-agent: *\nDisallow: /docs/avanzado.html\n")
    urls = [p["url"] for p in make(site_url + "/", tmp_path).crawl()]
    assert site_url + "/docs/avanzado.html" not in urls
    urls = [p["url"] for p in make(site_url + "/", tmp_path / "b", respect_robots=False).crawl()]
    assert site_url + "/docs/avanzado.html" in urls


def test_redirect_is_followed_and_deduplicated(site_url, tmp_path):
    pages = make(site_url + "/redirige", tmp_path).crawl()
    assert pages[0]["url"] == site_url + "/docs/intro.html"
    assert len({p["url"] for p in pages}) == len(pages)


def test_html_served_as_image_is_discarded(site_url, site_dir, tmp_path):
    (site_dir / "falsa.png").write_text("<html>error 404</html>")
    (site_dir / "img.html").write_text('<main><h1>Img</h1><p>Texto</p><img src="falsa.png" alt="x"></main>')
    pages = make(site_url + "/img.html", tmp_path, max_depth=0).crawl()
    assert not [b for b in pages[0]["blocks"] if b["type"] == "image"]


def test_media_size_limit_and_no_av(site_url, site_dir, tmp_path):
    (site_dir / "grande.mp3").write_bytes(b"\x00" * (2 * 1024 * 1024))
    (site_dir / "audio.html").write_text('<main><h1>Audio</h1><p>Texto</p><audio src="grande.mp3"></audio></main>')
    pages = make(site_url + "/audio.html", tmp_path, max_depth=0, max_media_mb=1).crawl()
    audio = [b for b in pages[0]["blocks"] if b["type"] == "audio"][0]
    assert audio["path"] is None and audio["url"].endswith("grande.mp3")
    pages = make(site_url + "/audio.html", tmp_path / "b", max_depth=0, max_media_mb=5).crawl()
    audio = [b for b in pages[0]["blocks"] if b["type"] == "audio"][0]
    assert audio["path"].endswith(".mp3")
    pages = make(site_url + "/audio.html", tmp_path / "c", max_depth=0, download_av=False).crawl()
    assert [b for b in pages[0]["blocks"] if b["type"] == "audio"][0]["path"] is None


def test_unreachable_site_returns_no_pages(tmp_path):
    pages = make("http://127.0.0.1:9/", tmp_path, timeout_ms=2000).crawl()
    assert pages == []


def test_invalid_start_url(tmp_path):
    with pytest.raises(ValueError):
        make("ftp://e.com/", tmp_path)


def test_scope_rules(tmp_path):
    c = make("https://www.ejemplo.co.uk/docs", tmp_path, allow_subdomains=True)
    assert c._is_allowed_url("https://blog.ejemplo.co.uk/x")
    assert not c._is_allowed_url("https://otro.co.uk/x")
    assert not c._is_allowed_url("https://www.ejemplo.co.uk/foto.jpg")
    c2 = make("https://www.ejemplo.com/", tmp_path / "b")
    assert not c2._is_allowed_url("https://blog.ejemplo.com/x")
    assert not c2._is_allowed_url("mailto:a@b.com")


def test_media_helpers():
    assert sniff_image_ext(b"\x89PNG\r\n\x1a\nxxxx") == ".png"
    assert sniff_image_ext(b"\xff\xd8\xff\xe0") == ".jpg"
    assert sniff_image_ext(b"RIFF\x00\x00\x00\x00WEBPVP8 ") == ".webp"
    assert sniff_image_ext(b"<html>") is None
    assert guess_media_ext("https://e.com/x.php", "image/png", "image", b"\x89PNG\r\n\x1a\n") == ".png"
    assert guess_media_ext("https://e.com/x.svg", "image/svg+xml", "image", b"<svg") is None
    assert guess_media_ext("https://e.com/a", "audio/mpeg", "audio", b"ID3") == ".mp3"
    assert guess_media_ext("https://e.com/v.webm", "", "video", b"") == ".webm"
    assert guess_media_ext("https://e.com/v", "text/html", "video", b"<html>") is None
    assert decode_data_uri("data:image/png;base64,iVBORw0KGgo=")[1] == "image/png"
    assert decode_data_uri("data:text/plain,hola%20mundo") == (b"hola mundo", "text/plain")
    assert decode_data_uri("data:sin-coma") is None


def test_whole_domain_has_no_page_or_depth_limit(site_url, tmp_path):
    limited = make(site_url + "/", tmp_path / "a", max_pages=1)
    assert len(limited.crawl()) == 1
    pending = (tmp_path / "a" / "pending_urls.txt").read_text(encoding="utf-8").splitlines()
    assert pending[0].startswith("# ") and len(pending) > 1
    assert limited.pending_urls() and all("\t" not in u for u in limited.pending_urls())
    whole = make(site_url + "/", tmp_path / "b", max_pages=0, max_depth=-1)
    pages = whole.crawl()
    assert {site_url + "/docs/intro.html", site_url + "/docs/avanzado.html"} <= {p["url"] for p in pages}
    assert whole.pending_urls() == []
    assert (tmp_path / "b" / "pending_urls.txt").read_text(encoding="utf-8").startswith("# 0 URLs pendientes")


def test_cli_whole_domain_flag():
    from src.cli import build_parser
    args = build_parser().parse_args(["https://www.wikipedia.org", "--todo-el-dominio"])
    assert args.whole_domain
    assert build_parser().parse_args(["https://e.com", "-n", "0"]).max_pages == 0
