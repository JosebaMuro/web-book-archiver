"""Grafo de conocimiento del sitio archivado.

Nodos: páginas (capítulos), secciones (títulos h2/h3), conceptos (términos clave
detectados en el texto) y archivos multimedia (imágenes, audio y vídeo). Aristas:
página -> página (enlaces), página -> sección (contiene), página -> multimedia
(incluye), página -> concepto (menciona) y concepto <-> concepto (aparecen juntos
en el mismo párrafo). Sin IA ni red: es determinista y reproducible.

Salidas: JSON (formato propio, fácil de reutilizar), GraphML (Gephi, yEd,
Cytoscape...), un visor HTML interactivo y un .zip con todo lo anterior más los
archivos multimedia (media/), listo para abrir en cualquier ordenador.

La versión de Android (core/Graph.kt) sigue el mismo algoritmo y además puede
añadir relaciones extraídas con IA.
"""

from __future__ import annotations

import json
import math
import zipfile
import re
import unicodedata
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path
from xml.sax.saxutils import escape as xml_escape

from .text_clean import clean_text

FORMAT_ID = "web-book-archiver-graph/1"

STOPWORDS = set("""
a al algo algunas algunos ante antes aquel aquella aquellas aquellos aqui asi aun bajo bien cada casi
como con contra cual cuales cuando cuanto de del desde donde dos durante e el ella ellas ellos en entre
era eran es esa esas ese eso esos esta estaba estado estan estar estas este esto estos fue fueron gran
ha haber habia han hasta hay hace hacer la las le les lo los mas me mi mientras mismo mucho muy nada ni
no nos nosotros nuestra nuestro o otra otras otro otros para pero poco por porque puede pueden que quien
se sea segun ser si sido siempre sin sino sobre solo son su sus tal tambien tan tanto te tiene tienen
todo todos tras tu un una uno unos unas usted ya yo vez veces cosa cosas parte forma tipo
the of and to in is it that for on with as are this be by or an at from was were which their there these
those have has had not but can will would should could may also more most other some such than then into
its our your they them what when where who how all any each about over only very you we he she his her
""".split())
# Palabras que no aportan como concepto aunque sean largas y frecuentes.
GENERIC = set("""
pagina paginas inicio menu buscar leer mas ver siguiente anterior volver aqui click clic enlace enlaces
web sitio cookies cookie politica privacidad terminos condiciones contacto copyright derechos reservados
page pages home search read next previous back here link links site privacy terms conditions contact
""".split())

_WORD_RE = re.compile(r"[^\W\d_][\w'’-]*", re.UNICODE)
_CONNECTORS = {"de", "del", "la", "las", "los", "el", "y", "e", "of", "the", "and", "for", "en", "da", "do"}

MAX_CONCEPTS = 80
CONCEPTS_PER_PAGE = 10
MAX_SECTIONS_PER_PAGE = 15


def norm_key(text: str) -> str:
    """Clave para agrupar variantes: minúsculas, sin acentos, singular aproximado."""
    plain = unicodedata.normalize("NFD", text.lower())
    plain = "".join(ch for ch in plain if unicodedata.category(ch) != "Mn")
    words = [w for w in re.split(r"[^a-z0-9]+", plain) if w]
    return " ".join(_stem(w) for w in words)


def _stem(w: str) -> str:
    if any(ch.isdigit() for ch in w):
        return w
    if len(w) > 4 and w.endswith("es"):
        w = w[:-2]
    elif len(w) > 3 and w.endswith("s"):
        w = w[:-1]
    return w


def _plain(word: str) -> str:
    p = unicodedata.normalize("NFD", word.lower())
    return "".join(ch for ch in p if unicodedata.category(ch) != "Mn")


def page_paragraphs(page: dict) -> list[str]:
    """Texto de la página por párrafos (títulos, texto, celdas y pies de imagen)."""
    out: list[str] = []
    skip_summary = False
    for b in page.get("blocks") or []:
        t = b.get("type")
        if t == "heading" and b.get("text") == "Resumen (IA)":
            skip_summary = True
            continue
        if skip_summary:
            skip_summary = False
            if t == "text" and b.get("tag") == "blockquote":
                continue
        if t in ("heading", "text"):
            out.append(clean_text(b.get("text")))
        elif t == "table":
            out.extend(" · ".join(clean_text(c) for c in row) for row in (b.get("rows") or [])[:40])
        elif t == "image" and b.get("alt"):
            out.append(clean_text(b.get("alt")))
    return [p for p in out if p]


def _heading_texts(page: dict) -> list[str]:
    return [clean_text(b.get("text")) for b in page.get("blocks") or []
            if b.get("type") == "heading" and b.get("text") != "Resumen (IA)"]


def _candidates(paragraph: str) -> list[tuple[str, str]]:
    """(clave, forma visible) de los términos candidatos de un párrafo."""
    words = _WORD_RE.findall(paragraph)
    out: list[tuple[str, str]] = []
    # 1) Nombres propios de varias palabras: "Royal School of Needlework".
    i = 0
    while i < len(words):
        if words[i][:1].isupper() and len(words[i]) > 1:
            j = i + 1
            last_cap = i
            while j < len(words) and (words[j][:1].isupper() or
                                      (words[j].lower() in _CONNECTORS and j + 1 < len(words)
                                       and words[j + 1][:1].isupper())):
                if words[j][:1].isupper():
                    last_cap = j
                j += 1
            start = i
            # "La Royal School…": el artículo o la palabra vacía inicial no cuentan.
            while start < last_cap and _plain(words[start]) in STOPWORDS:
                start += 1
            if last_cap > start and last_cap - start < 6:
                phrase = " ".join(words[start:last_cap + 1])
                out.append((norm_key(phrase), phrase))
            i = max(j, i + 1)
        else:
            i += 1
    # 2) Unigramas y bigramas de palabras con contenido.
    content = [w for w in words]
    for k, w in enumerate(content):
        p = _plain(w)
        if len(p) < 4 or p in STOPWORDS or p in GENERIC:
            continue
        out.append((norm_key(w), w.lower() if not w.isupper() else w))
        if k + 1 < len(content):
            w2 = content[k + 1]
            p2 = _plain(w2)
            if len(p2) >= 3 and p2 not in STOPWORDS and p2 not in GENERIC:
                bi = f"{w} {w2}"
                out.append((norm_key(bi), bi.lower()))
            # "punto de cadeneta", "historia del arte"
            elif p2 in ("de", "del") and k + 2 < len(content):
                w3 = content[k + 2]
                p3 = _plain(w3)
                if len(p3) >= 4 and p3 not in STOPWORDS and p3 not in GENERIC:
                    tri = f"{w} {w2} {w3}"
                    out.append((norm_key(tri), tri.lower()))
    return out


def build_graph(pages: list[dict], title: str = "") -> dict:
    """Construye el grafo (diccionario serializable a JSON)."""
    nodes: list[dict] = []
    edges: list[dict] = []
    url_to_page: dict[str, str] = {}

    for i, page in enumerate(pages, start=1):
        pid = f"p{i}"
        url_to_page[page.get("url", "")] = pid
        nodes.append({"id": pid, "type": "page", "label": clean_text(page.get("title")) or page.get("url", ""),
                      "url": page.get("url", ""), "chapter": i})

    # Secciones (h2/h3) de cada página.
    for i, page in enumerate(pages, start=1):
        n = 0
        for b in page.get("blocks") or []:
            if b.get("type") != "heading" or b.get("level") not in ("h2", "h3"):
                continue
            label = clean_text(b.get("text"))
            if not label or label == "Resumen (IA)":
                continue
            n += 1
            if n > MAX_SECTIONS_PER_PAGE:
                break
            sid = f"s{i}_{n}"
            nodes.append({"id": sid, "type": "section", "label": label, "chapter": i})
            edges.append({"source": f"p{i}", "target": sid, "type": "contains", "weight": 1})

    # Archivos multimedia: un nodo por fichero (aunque salga en varias páginas).
    media_ids: dict[str, str] = {}
    for i, page in enumerate(pages, start=1):
        for b in page.get("blocks") or []:
            kind = b.get("type")
            if kind not in ("image", "audio", "video"):
                continue
            path = b.get("path")
            ref = f"media/{Path(path).name}" if path else ""
            key = ref or b.get("url") or ""
            if not key:
                continue
            mid = media_ids.get(key)
            if mid is None:
                mid = f"m{len(media_ids) + 1}"
                media_ids[key] = mid
                label = clean_text(b.get("alt")) or (Path(path).name if path else key.rsplit("/", 1)[-1][:60])
                node = {"id": mid, "type": "media", "kind": kind, "label": label, "chapter": i}
                if ref:
                    node["path"] = ref
                if b.get("url"):
                    node["url"] = b["url"]
                nodes.append(node)
            edges.append({"source": f"p{i}", "target": mid, "type": "includes", "weight": 1})

    # Enlaces entre páginas archivadas.
    seen_links: set[tuple[str, str]] = set()
    for i, page in enumerate(pages, start=1):
        for link in page.get("links") or []:
            target = url_to_page.get(link)
            src = f"p{i}"
            if target and target != src and (src, target) not in seen_links:
                seen_links.add((src, target))
                edges.append({"source": src, "target": target, "type": "links", "weight": 1})

    # Conceptos: TF-IDF por página con bonificación por aparecer en títulos.
    tf_per_page: list[Counter] = []
    surface: dict[str, Counter] = defaultdict(Counter)
    para_terms: list[tuple[int, set[str]]] = []
    for i, page in enumerate(pages):
        tf: Counter = Counter()
        heads = " ".join(_heading_texts(page))
        head_keys = {k for k, _ in _candidates(heads)} if heads else set()
        for para in page_paragraphs(page):
            keys = set()
            for key, form in _candidates(para):
                if not key:
                    continue
                tf[key] += 1
                surface[key][form] += 1
                keys.add(key)
            para_terms.append((i, keys))
        for k in head_keys:
            tf[k] += 2  # aparecer en un título cuenta más
        tf_per_page.append(tf)

    n_pages = max(1, len(pages))
    df: Counter = Counter()
    for tf in tf_per_page:
        df.update(tf.keys())

    def is_proper(key: str) -> bool:
        form = surface[key].most_common(1)[0][0]
        return " " in form and sum(1 for w in form.split() if w[:1].isupper()) >= 2

    global_score: Counter = Counter()
    page_top: list[list[tuple[str, float]]] = []
    for tf in tf_per_page:
        scored = []
        for key, f in tf.items():
            if f < 2 and not is_proper(key):
                continue
            idf = math.log(1 + n_pages / df[key])
            bonus = 1.6 if " " in key else 1.0
            scored.append((key, f * idf * bonus))
        scored.sort(key=lambda x: (-x[1], x[0]))
        page_top.append(scored[:CONCEPTS_PER_PAGE * 2])
        for key, s in scored[:CONCEPTS_PER_PAGE * 2]:
            global_score[key] += s

    # Quita unigramas absorbidos por un bigrama/nombre propio elegido que los contiene.
    chosen = [k for k, _ in sorted(global_score.items(), key=lambda x: (-x[1], x[0]))]
    final: list[str] = []
    total_tf = Counter()
    for tf in tf_per_page:
        total_tf.update(tf)
    def absorbed(key: str, others) -> bool:
        parts = set(key.split())
        return any(f != key and len(f.split()) > len(key.split()) and parts <= set(f.split())
                   and total_tf[f] >= 0.6 * total_tf[key] for f in others)

    pool = chosen[:MAX_CONCEPTS * 2]
    for key in pool:
        if len(final) >= MAX_CONCEPTS:
            break
        if not absorbed(key, pool):
            final.append(key)
    concept_set = set(final)

    for key in final:
        form = surface[key].most_common(1)[0][0]
        nodes.append({"id": "c:" + key, "type": "concept", "label": form,
                      "weight": round(global_score[key], 2), "pages": df[key]})

    for i, scored in enumerate(page_top, start=1):
        added = 0
        for key, _ in scored:
            if key in concept_set and added < CONCEPTS_PER_PAGE:
                edges.append({"source": f"p{i}", "target": "c:" + key, "type": "mentions",
                              "weight": tf_per_page[i - 1][key]})
                added += 1

    # Conceptos que aparecen juntos en el mismo párrafo (al menos 2 veces).
    co: Counter = Counter()
    for _, keys in para_terms:
        ks = sorted(keys & concept_set)
        for a_i in range(len(ks)):
            for b_i in range(a_i + 1, len(ks)):
                a, b = ks[a_i], ks[b_i]
                if a in b.split() or b in a.split():
                    continue
                co[(a, b)] += 1
    per_concept: Counter = Counter()
    for (a, b), c in sorted(co.items(), key=lambda x: (-x[1], x[0])):
        if c < 2 or per_concept[a] >= 4 or per_concept[b] >= 4:
            continue
        per_concept[a] += 1
        per_concept[b] += 1
        edges.append({"source": "c:" + a, "target": "c:" + b, "type": "related", "weight": c})

    return {
        "format": FORMAT_ID,
        "title": title,
        "created": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "nodes": nodes,
        "edges": edges,
    }


EDGE_LABELS = {"links": "enlaza a", "contains": "contiene", "includes": "incluye", "mentions": "menciona",
               "related": "relacionado con", "relation": "relación"}


def to_graphml(graph: dict) -> str:
    keys = [("label", "node", "string"), ("type", "node", "string"), ("url", "node", "string"),
            ("path", "node", "string"), ("kind", "node", "string"),
            ("chapter", "node", "int"), ("weight", "node", "double"),
            ("etype", "edge", "string"), ("elabel", "edge", "string"), ("eweight", "edge", "double")]
    out = ['<?xml version="1.0" encoding="UTF-8"?>',
           '<graphml xmlns="http://graphml.graphdrawing.org/xmlns">']
    for k, dom, typ in keys:
        name = k[1:] if k.startswith("e") and dom == "edge" else k
        out.append(f'<key id="{k}" for="{dom}" attr.name="{name}" attr.type="{typ}"/>')
    out.append(f'<graph id="G" edgedefault="directed">')
    for n in graph["nodes"]:
        out.append(f'<node id="{xml_escape(n["id"], {chr(34): "&quot;"})}">')
        out.append(f'<data key="label">{xml_escape(str(n.get("label", "")))}</data>')
        out.append(f'<data key="type">{n["type"]}</data>')
        for k in ("url", "path", "kind"):
            if n.get(k):
                out.append(f'<data key="{k}">{xml_escape(n[k])}</data>')
        if n.get("chapter"):
            out.append(f'<data key="chapter">{n["chapter"]}</data>')
        if n.get("weight") is not None:
            out.append(f'<data key="weight">{n["weight"]}</data>')
        out.append("</node>")
    for i, e in enumerate(graph["edges"]):
        q = {chr(34): "&quot;"}
        out.append(f'<edge id="e{i}" source="{xml_escape(e["source"], q)}" target="{xml_escape(e["target"], q)}">')
        out.append(f'<data key="etype">{e["type"]}</data>')
        out.append(f'<data key="elabel">{xml_escape(str(e.get("label") or EDGE_LABELS.get(e["type"], e["type"])))}</data>')
        out.append(f'<data key="eweight">{e.get("weight", 1)}</data>')
        out.append("</edge>")
    out.append("</graph></graphml>")
    return "\n".join(out) + "\n"


VIEWER_TEMPLATE = Path(__file__).with_name("grafo_viewer.html")


def to_html(graph: dict) -> str:
    data = json.dumps(graph, ensure_ascii=False).replace("</", "<\\/")
    html = VIEWER_TEMPLATE.read_text(encoding="utf-8")
    title = xml_escape(graph.get("title") or "Grafo de conocimiento")
    return html.replace("/*GRAPH_DATA*/null", data).replace("{{TITLE}}", title)


def write_graph_files(graph: dict, out_dir: Path, base: str, media_dir: Path | None = None) -> list[Path]:
    """Escribe <base>.grafo.html, <base>.grafo.json, <base>.graphml y <base>.grafo.zip
    (los tres anteriores más los ficheros multimedia del grafo en media/)."""
    out_dir = Path(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    media_dir = Path(media_dir) if media_dir else out_dir / "media"
    html_f, json_f, gml_f, zip_f = (out_dir / f"{base}.grafo.html", out_dir / f"{base}.grafo.json",
                                    out_dir / f"{base}.graphml", out_dir / f"{base}.grafo.zip")
    html_f.write_text(to_html(graph), encoding="utf-8")
    json_f.write_text(json.dumps(graph, ensure_ascii=False, indent=1), encoding="utf-8")
    gml_f.write_text(to_graphml(graph), encoding="utf-8")
    tmp = zip_f.with_suffix(".zip.tmp")
    with zipfile.ZipFile(tmp, "w", zipfile.ZIP_DEFLATED) as z:
        for f in (html_f, json_f, gml_f):
            z.write(f, f"{base}/{f.name}")
        added: set[str] = set()
        for n in graph["nodes"]:
            ref = n.get("path")
            if n.get("type") != "media" or not ref or ref in added:
                continue
            src = media_dir / Path(ref).name
            if src.is_file():
                # Imágenes y audio ya van comprimidos: se guardan tal cual.
                z.write(src, f"{base}/{ref}", compress_type=zipfile.ZIP_STORED)
                added.add(ref)
    tmp.replace(zip_f)
    return [html_f, json_f, gml_f, zip_f]


def build_graph_files(pages: list[dict], title: str, out_dir: Path, base: str,
                      media_dir: Path | None = None) -> list[Path]:
    if not pages:
        raise ValueError("No hay páginas para el grafo.")
    return write_graph_files(build_graph(pages, title), out_dir, base, media_dir)
