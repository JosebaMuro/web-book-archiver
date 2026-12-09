import json
import re
import zipfile
from pathlib import Path

from lxml import etree

from src.cli import _parse_formats
from src.graph import build_graph, build_graph_files

ROOT = Path(__file__).resolve().parent.parent


def _pages():
    return [
        {"url": "https://e.com/", "title": "Bordado", "links": ["https://e.com/cadeneta", "https://fuera.com/x"],
         "blocks": [
             {"type": "heading", "level": "h2", "text": "Puntadas básicas"},
             {"type": "text", "tag": "p", "text": "El punto de cadeneta es una puntada decorativa de la Royal School of Needlework."},
             {"type": "text", "tag": "p", "text": "El punto de cadeneta se usa en bordes. La Royal School of Needlework lo enseña."},
             {"type": "image", "path": "media/cadeneta.png", "alt": "Punto de cadeneta", "url": "https://e.com/c.png"},
             {"type": "audio", "path": None, "url": "https://e.com/clase.mp3"},
         ]},
        {"url": "https://e.com/cadeneta", "title": "Cadeneta", "links": ["https://e.com/"],
         "blocks": [
             {"type": "heading", "level": "h4", "text": "Resumen (IA)"},
             {"type": "text", "tag": "blockquote", "text": "Texto de resumen que no cuenta."},
             {"type": "text", "tag": "p", "text": "La cadeneta abierta y la cadeneta cerrada son variantes del punto de cadeneta."},
             {"type": "text", "tag": "p", "text": "Cada punto de cadeneta forma un bucle."},
             {"type": "image", "path": "media/cadeneta.png", "alt": "Punto de cadeneta"},
         ]},
    ]


def test_graph_nodes_and_edges():
    g = build_graph(_pages(), "Libro")
    types = {}
    for n in g["nodes"]:
        types.setdefault(n["type"], []).append(n)
    assert [n["label"] for n in types["page"]] == ["Bordado", "Cadeneta"]
    assert [n["label"] for n in types["section"]] == ["Puntadas básicas"]
    media = types["media"]
    # La misma imagen en dos páginas es un solo nodo; el audio sin descargar usa su URL.
    assert [(m["kind"], m.get("path")) for m in media] == [("image", "media/cadeneta.png"), ("audio", None)]
    labels = {n["label"] for n in types["concept"]}
    assert "Royal School of Needlework" in labels
    assert any("cadeneta" in label.lower() for label in labels)
    assert not any("resumen" in label.lower() for label in labels)
    etypes = {(e["source"], e["target"], e["type"]) for e in g["edges"]}
    assert ("p1", "p2", "links") in etypes and ("p2", "p1", "links") in etypes
    assert ("p1", "s1_1", "contains") in etypes
    assert ("p1", "m1", "includes") in etypes and ("p2", "m1", "includes") in etypes
    assert any(t == "mentions" for _, _, t in etypes)


def test_graph_files_and_zip_with_media(tmp_path):
    media = tmp_path / "media"
    media.mkdir()
    (media / "cadeneta.png").write_bytes(b"\x89PNG fake")
    files = build_graph_files(_pages(), "Libro <1>", tmp_path, "e_com")
    names = [f.name for f in files]
    assert names == ["e_com.grafo.html", "e_com.grafo.json", "e_com.graphml", "e_com.grafo.zip"]
    data = json.loads(files[1].read_text(encoding="utf-8"))
    assert data["format"] == "web-book-archiver-graph/1"
    html = files[0].read_text(encoding="utf-8")
    assert "/*GRAPH_DATA*/" not in html and "Libro &lt;1&gt;" in html and '"nodes"' in html
    etree.fromstring(files[2].read_bytes())  # GraphML bien formado
    with zipfile.ZipFile(files[3]) as z:
        assert sorted(z.namelist()) == ["e_com/e_com.grafo.html", "e_com/e_com.grafo.json",
                                        "e_com/e_com.graphml", "e_com/media/cadeneta.png"]


def test_format_option():
    assert _parse_formats("both") == {"epub", "pdf"}
    assert _parse_formats("epub,graph") == {"epub", "graph"}
    assert _parse_formats("all") == {"epub", "pdf", "graph"}


def test_android_viewer_matches_desktop_template():
    kt = (ROOT / "android/core/src/main/kotlin/com/webbookarchiver/core/GraphViewer.kt").read_text(encoding="utf-8")
    inner = re.search(r'const val TEMPLATE = """(.*)"""', kt, re.S).group(1)
    assert inner == (ROOT / "src/grafo_viewer.html").read_text(encoding="utf-8")
