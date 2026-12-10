"""Índice de URLs: ordenar primero y leer después en ese orden."""

from src.crawler import UniversalDomainCrawler
from src.url_index import html_links, index_key, sitemap_urls, sort_urls


def test_sort_natural_and_hierarchy():
    urls = ["https://a.org/libro/cap-10", "https://a.org/libro/cap-2", "https://a.org/libro/",
            "https://a.org/libro/cap-2/notas", "https://a.org/libro/cap-1.html", "https://a.org/x?p=10",
            "https://a.org/x?p=9"]
    assert sort_urls(urls, "https://a.org/libro/") == [
        "https://a.org/libro/", "https://a.org/libro/cap-1.html", "https://a.org/libro/cap-2",
        "https://a.org/libro/cap-2/notas", "https://a.org/libro/cap-10",
        "https://a.org/x?p=9", "https://a.org/x?p=10"]
    assert index_key("https://a.org/d/index.html") == index_key("https://a.org/d/")


def test_html_links_and_sitemap():
    links = html_links('<base href="/d/"><a href="b">x</a><a href="#y">y</a><a href="mailto:a@b">m</a>', "https://a.org/")
    assert links == ["https://a.org/d/b"]
    maps = {
        "https://a.org/robots.txt-sm": None,
        "https://a.org/sm-index.xml": b'<sitemapindex xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">'
                                       b'<sitemap><loc>https://a.org/sm1.xml</loc></sitemap></sitemapindex>',
        "https://a.org/sm1.xml": b'<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">'
                                 b'<url><loc>https://a.org/p2</loc></url><url><loc>https://a.org/p1</loc></url></urlset>',
    }
    got = sitemap_urls(maps.get, "https://a.org/", "Sitemap: https://a.org/sm-index.xml\n")
    assert got == ["https://a.org/p2", "https://a.org/p1"]


def _write(site, name, title, links=()):
    body = "".join(f'<p><a href="{l}">{l}</a></p>' for l in links)
    text = " ".join([f"Contenido del {title}."] * 30)
    (site / name).parent.mkdir(parents=True, exist_ok=True)
    (site / name).write_text(f"<html><head><title>{title}</title></head><body><article><h1>{title}</h1>"
                             f"<p>{text}</p>{body}</article></body></html>", encoding="utf-8")


def test_crawl_reads_in_index_order(site_dir, site_url, tmp_path):
    lib = site_dir / "libro"
    _write(lib, "index.html", "Portada", ["cap-10.html", "cap-2.html", "cap-1.html"])
    for n in (1, 2, 10):
        _write(lib, f"cap-{n}.html", f"Capítulo {n}")
    _write(lib, "cap-3.html", "Capítulo 3")  # solo en el sitemap
    (site_dir / "sitemap.xml").write_text(
        '<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">'
        f'<url><loc>{site_url}/libro/cap-3.html</loc></url></urlset>', encoding="utf-8")
    logs = []
    c = UniversalDomainCrawler(start_url=site_url + "/libro/", output_dir=tmp_path / "o", engine="static",
                               delay=0, logger=logs.append, path_prefix="/libro/", max_pages=10)
    pages = c.crawl()
    titles = [p["title"] for p in pages]
    assert titles == ["Portada", "Capítulo 1", "Capítulo 2", "Capítulo 3", "Capítulo 10"]
    read_order = [l.split(") ", 1)[1].split(" ·")[0] for l in logs if l.startswith("[") and "(prof." in l]
    assert read_order == [p["url"] for p in pages]  # se leyó en el orden del índice
    index = (tmp_path / "o" / "indice_urls.txt").read_text(encoding="utf-8")
    assert "cap-3.html" in index and "Fase 1/2" in "\n".join(logs)


def test_crawl_order_keeps_discovery(site_dir, site_url, tmp_path):
    lib = site_dir / "libro"
    _write(lib, "index.html", "Portada", ["cap-10.html", "cap-2.html"])
    for n in (2, 10):
        _write(lib, f"cap-{n}.html", f"Capítulo {n}")
    c = UniversalDomainCrawler(start_url=site_url + "/libro/", output_dir=tmp_path / "o", engine="static",
                               delay=0, logger=lambda m: None, path_prefix="/libro/", order="crawl")
    assert [p["title"] for p in c.crawl()] == ["Portada", "Capítulo 10", "Capítulo 2"]
