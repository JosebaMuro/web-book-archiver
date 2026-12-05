import base64

from src.extractor import extract_content, pick_best_srcset


def _run(html, url="https://e.com/p", allowed=lambda u: u.startswith("https://e.com"), sniffed=None):
    calls = []

    def download(u, kind):
        calls.append((u, kind))
        return f"media/{kind}_{len(calls)}.bin"

    page = extract_content(html, url, download, allowed, sniffed_media=sniffed)
    return page, calls


def test_blocks_and_title():
    html = """<html><head><title>Título head</title></head><body><main>
      <h1>Título real</h1><h2>Sub</h2><h5>Menor</h5>
      <p>Párrafo uno.</p>
      <ul><li>Uno<ul><li>Uno.a</li></ul></li><li><p>Dos</p></li></ul>
      <blockquote><p>Cita</p></blockquote>
      <dl><dt>Término</dt><dd>Definición</dd></dl>
      <table><tr><th>A</th></tr><tr><td>1</td></tr></table>
    </main></body></html>"""
    page, _ = _run(html)
    assert page.title == "Título real"
    kinds = [(b["type"], b.get("tag") or b.get("level"), b.get("text")) for b in page.blocks]
    # El h1 del título no se duplica como bloque
    assert ("heading", "h1", "Título real") not in kinds
    assert ("heading", "h2", "Sub") in kinds
    assert ("heading", "h4", "Menor") in kinds
    assert ("text", "li", "Uno") in kinds          # sin el texto de la sublista
    assert ("text", "li", "Uno.a") in kinds
    assert ("text", "li", "Dos") in kinds
    assert ("text", "blockquote", "Cita") in kinds
    assert ("text", "dt", "Término") in kinds
    nested = [b for b in page.blocks if b.get("text") == "Uno.a"][0]
    assert nested["depth"] == 1
    tables = [b for b in page.blocks if b["type"] == "table"]
    assert tables[0]["rows"] == [["A"], ["1"]]


def test_title_falls_back_to_head_title_then_url():
    page, _ = _run("<html><head><title>Sólo head</title></head><body><p>Hola mundo</p></body></html>")
    assert page.title == "Sólo head"
    page, _ = _run("<html><body><p>Hola mundo</p></body></html>")
    assert page.title == "https://e.com/p"


def test_code_keeps_indentation():
    html = "<main><pre>\ndef f():\n    if x:\n        return 1\n</pre></main>"
    page, _ = _run(html)
    assert page.blocks[0] == {"type": "code", "text": "def f():\n    if x:\n        return 1"}


def test_links_collected_before_cleaning_and_filtered():
    html = """<body><nav><a href="/menu">Menú</a></nav><main>
      <a href="/a?utm_source=x#f">A</a><a href="https://otro.com/">fuera</a>
      <a href="mailto:x@e.com">mail</a><a href="javascript:void(0)">js</a>
      <a class="ad-banner" href="/publi">publi</a><a href="/a">A otra vez</a>
      <p>Texto de la página</p></main></body>"""
    page, _ = _run(html)
    assert page.links == ["https://e.com/menu", "https://e.com/a"]


def test_base_href_is_respected():
    page, calls = _run('<head><base href="https://e.com/sub/"></head><body><main>'
                       '<a href="x">x</a><img src="i.png" alt="i"></main></body>')
    assert page.links == ["https://e.com/sub/x"]
    assert calls[0] == ("https://e.com/sub/i.png", "image")


def test_images_srcset_picture_and_pixels():
    html = """<main>
      <img src="/a.png" alt="A">
      <img src="/a.png" alt="A repetida">
      <img src="/pixel.gif" width="1" height="1">
      <img srcset="/s-320.jpg 320w, /s-1024.jpg 1024w">
      <picture><source srcset="/p.webp 1x, /p2.webp 2x"><img alt="pic"></picture>
      <img src="https://securepubads.g.doubleclick.net/x.png">
    </main>"""
    page, calls = _run(html)
    urls = [u for u, _ in calls]
    assert urls == ["https://e.com/a.png", "https://e.com/s-1024.jpg", "https://e.com/p2.webp"]
    assert [b["alt"] for b in page.blocks if b["type"] == "image"] == ["A", "", "pic"]


def test_data_uri_image_is_passed_to_downloader():
    payload = base64.b64encode(b"\x89PNG\r\n\x1a\n" + b"0" * 100).decode()
    page, calls = _run(f'<main><img src="data:image/png;base64,{payload}" alt="inline"></main>')
    assert calls[0][0].startswith("data:image/png;base64,")
    assert page.blocks[0]["url"] == ""


def test_audio_video_and_sniffed_media():
    html = """<main><audio src="/a.mp3"></audio><video><source src="/v.mp4"></video></main>"""
    page, calls = _run(html, sniffed=["https://cdn.e.com/stream.webm", "https://e.com/a.mp3"])
    assert [(b["type"], b["url"]) for b in page.blocks] == [
        ("audio", "https://e.com/a.mp3"),
        ("video", "https://e.com/v.mp4"),
        ("video", "https://cdn.e.com/stream.webm"),
    ]


def test_pick_best_srcset():
    assert pick_best_srcset("a.jpg 320w, b.jpg 1200w, c.jpg 800w") == "b.jpg"
    assert pick_best_srcset("a.jpg 1x, b.jpg 2x") == "b.jpg"
    assert pick_best_srcset("solo.jpg") == "solo.jpg"
    assert pick_best_srcset(" , ") is None
