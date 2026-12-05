import shutil
import zipfile

import pytest
from lxml import etree

from src.builders import build_epub, build_pdf, build_pdf_html, escape_html, render_page_html

PNG = (b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR\x00\x00\x00\x01\x00\x00\x00\x01\x08\x02\x00\x00\x00\x90wS\xde"
       b"\x00\x00\x00\x0cIDATx\x9cc\xf8\xcf\xc0\x00\x00\x03\x01\x01\x00\xc9\xfe\x92\xef"
       b"\x00\x00\x00\x00IEND\xaeB`\x82")


@pytest.fixture()
def pages(tmp_path):
    media = tmp_path / "media"
    media.mkdir()
    (media / "foto_abc.png").write_bytes(PNG)
    return [
        {
            "url": "https://e.com/?a=1&b='2'",
            "depth": 0,
            "title": "Título con <etiquetas> & 'comillas'",
            "blocks": [
                {"type": "heading", "level": "h2", "text": "Sección"},
                {"type": "text", "tag": "p", "text": "Texto \x0b con carácter de control"},
                {"type": "text", "tag": "li", "text": "Elemento", "depth": 1},
                {"type": "code", "text": "if a < b:\n    pass"},
                {"type": "table", "rows": [["A", "B"], ["1", "2"]]},
                {"type": "image", "path": "media/foto_abc.png", "alt": "Foto 'roja'", "url": "x"},
                {"type": "image", "path": "media/no_existe.png", "alt": "rota", "url": "y"},
                {"type": "audio", "path": None, "url": "https://e.com/a.mp3"},
            ],
        },
        {"url": "https://e.com/2", "depth": 1, "title": "Segunda", "blocks": [
            {"type": "text", "tag": "p", "text": "Hola"}]},
    ]


def test_escape_html_handles_quotes_and_control_chars():
    assert escape_html("a'b\"c<d>&\x00") == "a&#x27;b&quot;c&lt;d&gt;&amp;"
    assert escape_html(None) == ""


def test_render_page_html_is_well_formed_xml(pages):
    html = render_page_html(pages[0], media_prefix="images/")
    etree.fromstring(f"<div>{html}</div>".encode())  # lanza si no es XML válido
    assert "&#x27;comillas&#x27;" in html


def test_build_epub_structure(pages, tmp_path):
    out = build_epub(pages, "Libro 'prueba'", tmp_path / "libro.epub")
    with zipfile.ZipFile(out) as z:
        names = z.namelist()
        assert names[0] == "mimetype"
        assert z.read("mimetype") == b"application/epub+zip"
        assert "EPUB/images/foto_abc.png" in names
        assert not any("no_existe" in n for n in names)
        for n in names:
            if n.endswith((".xhtml", ".opf", ".ncx")):
                etree.fromstring(z.read(n))  # todos los XML bien formados
        chap = z.read("EPUB/chap_001.xhtml").decode()
        assert "images/foto_abc.png" in chap
        assert "no_existe" not in chap  # sin referencias rotas
        assert "urn:uuid:" in z.read("EPUB/content.opf").decode()


def test_build_epub_accepts_legacy_absolute_paths(pages, tmp_path):
    other = tmp_path / "movido"
    shutil.copytree(tmp_path / "media", other / "media")
    pages[0]["blocks"][5]["path"] = "/ruta/antigua/inexistente/media/foto_abc.png"
    out = build_epub(pages, "Libro", other / "libro.epub")
    with zipfile.ZipFile(out) as z:
        assert "EPUB/images/foto_abc.png" in z.namelist()


def test_build_epub_rejects_empty(tmp_path):
    with pytest.raises(ValueError):
        build_epub([], "x", tmp_path / "x.epub")


def test_pdf_html_contains_toc(pages):
    html = build_pdf_html(pages, "Libro")
    assert 'href="#sec-1"' in html and 'id="sec-2"' in html


def test_build_pdf(pages, tmp_path):
    pytest.importorskip("weasyprint")
    out = build_pdf(pages, "Libro", tmp_path, tmp_path / "libro.pdf")
    data = out.read_bytes()
    assert data.startswith(b"%PDF")
    assert b"/Image" in data or b"/XObject" in data  # la imagen local se incrusta
