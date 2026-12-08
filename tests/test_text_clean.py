from src.builders import render_page_html
from src.extractor import extract_content
from src.text_clean import clean_code, clean_text, tidy_blocks


def _extract(html):
    return extract_content(html, "https://e.com/p", lambda u, k: None, lambda u: True)


def _texts(page):
    return [b["text"] for b in page.blocks if b["type"] == "text"]


def test_clean_text_spaces_and_invisibles():
    assert clean_text("  Hola\u00a0\u00a0 mundo\u200b ,  ¿ qué   tal ?\n\tbien .  ") == "Hola mundo, ¿qué tal? bien."
    assert clean_text("usa .NET y 1 .5") == "usa .NET y 1 .5"   # no rompe palabras que empiezan por punto
    assert clean_text("( nota )") == "(nota)"
    assert clean_text("pala\u00adbra") == "palabra"


def test_clean_text_is_idempotent():
    s = clean_text(" a , b ( c ) ¡ d ! ")
    assert clean_text(s) == s


def test_inline_tags_do_not_add_spaces():
    page = _extract("<main><p>Hola <b>mundo</b>. Esto es <a href='/x'>un enlace</a>, <i>vale</i>?</p></main>")
    assert _texts(page) == ["Hola mundo. Esto es un enlace, vale?"]


def test_double_br_splits_paragraphs_and_single_br_is_a_space():
    page = _extract("<main><p>Uno<br>sigue<br><br>  <br>Dos</p></main>")
    assert _texts(page) == ["Uno sigue", "Dos"]


def test_loose_text_in_divs_is_kept_in_order():
    html = """<main>
      <div>Texto suelto sin párrafo que antes se perdía.<br><br>Segundo párrafo suelto, también largo.
        <p>Párrafo normal.</p>
        Texto final tras el párrafo normal.
      </div>
      <div><a href="/a">Inicio</a> | <a href="/b">Contacto</a></div>
    </main>"""
    assert _texts(_extract(html)) == [
        "Texto suelto sin párrafo que antes se perdía.",
        "Segundo párrafo suelto, también largo.",
        "Párrafo normal.",
        "Texto final tras el párrafo normal.",
    ]


def test_empty_and_duplicate_blocks_are_removed():
    html = """<main><h2>Sección</h2><p>\u200b\u200b</p><p>&nbsp;&nbsp;</p><p>- -</p>
      <p>Repetido</p><p>Repetido</p>
      <table><tr><td> </td><td>A</td></tr><tr><td></td><td></td></tr><tr><td></td><td>B</td></tr></table>
      <h3>Colgado al final</h3></main>"""
    page = _extract(html)
    assert _texts(page) == ["Repetido"]
    table = [b for b in page.blocks if b["type"] == "table"][0]
    assert table["rows"] == [["A"], ["B"]]
    assert page.blocks[-1]["type"] == "table"


def test_code_keeps_indentation_but_not_blank_runs():
    assert clean_code("a:\n\n\n\n    b  \n\n") == "a:\n\n    b"


def test_render_cleans_old_saved_pages():
    page = {"url": "https://e.com", "title": " Viejo  título ", "blocks": [
        {"type": "text", "tag": "p", "text": "Hola  mundo ."},
        {"type": "text", "tag": "p", "text": "\u00a0"},
    ]}
    html = render_page_html(page)
    assert "<h1>Viejo título</h1>" in html
    assert "<p>Hola mundo.</p>" in html
    assert html.count("<p>") == 1


def test_tidy_blocks_drops_trailing_heading_only():
    blocks = [{"type": "heading", "level": "h2", "text": "A"}, {"type": "text", "tag": "p", "text": "x y"},
              {"type": "heading", "level": "h2", "text": "B"}]
    assert [b["text"] for b in tidy_blocks(blocks)] == ["A", "x y"]
