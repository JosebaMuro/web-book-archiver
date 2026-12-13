"""Avatar lector: formato .wbavatar (compartido con Android), voz, boca y dibujo."""

from __future__ import annotations

import io
import json
import os
import zipfile
from pathlib import Path

import pytest

from src.avatar import (
    AvatarSpec, AvatarStore, Box, MouthTrack, MS_PER_CHAR, REST, SentenceChunker, complete, epub_chapters,
    expression_of, manual, object_avatar, plain, sentences, slug, speech_text, viseme,
)

FIXTURE = Path(__file__).parent / "fixtures" / "avatar" / "ejemplo.wbavatar"


def test_imports_avatar_shared_with_android(tmp_path):
    # El mismo archivo lo importa la prueba de Kotlin (AvatarStoreTest): formato común.
    e = AvatarStore(tmp_path).import_(FIXTURE)
    assert e.spec.name == "Señor Ejemplo"
    assert e.spec.kind == "FACE"
    assert e.spec.view == "FULL" and e.spec.voice == "es-ES-ejemplo"
    assert (e.folder / e.spec.image).stat().st_size > 1000
    assert e.spec.left_eye.cx < e.spec.right_eye.cx < e.spec.face.right
    assert e.spec.mouth.cy > e.spec.left_eye.cy


def test_export_import_roundtrip_and_collection(tmp_path):
    a = AvatarStore(tmp_path / "a")
    assert a.active() is None
    d = a.new_dir("Gato Ñú")
    assert d.name == "gato-nu"
    (d / "foto.png").write_bytes(b"x" * 500)
    spec = complete(AvatarSpec(name="Gato Ñú", image="foto.png", kind="FACE", face=Box(0.1, 0.1, 0.8, 0.8), pitch=1.3))
    a.save(d, spec)
    a.set_active(d.name)
    assert a.active().spec == spec
    buf = io.BytesIO()
    a.export(d, buf)
    b = AvatarStore(tmp_path / "b")
    e1 = b.import_(buf.getvalue())
    e2 = b.import_(buf.getvalue())
    assert (e1.id, e2.id) == ("gato-nu", "gato-nu-2")
    assert e1.spec.image == "imagen.png" and e1.spec.mouth == spec.mouth and e1.spec.pitch == 1.3
    b.delete(e1.id)
    assert [x.id for x in b.list()] == ["gato-nu-2"]


def test_rejects_non_avatars_and_paths(tmp_path):
    with pytest.raises(ValueError):
        AvatarStore(tmp_path).import_(b"no es un zip")
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        z.writestr("otro.txt", "hola")
    with pytest.raises(ValueError):
        AvatarStore(tmp_path).import_(buf.getvalue())
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        z.writestr("avatar.json", json.dumps({"nombre": "X", "imagen": "../../evil.png", "tipo": "OBJECT"}))
        z.writestr("../../evil.png", b"0" * 10)
    e = AvatarStore(tmp_path / "s").import_(buf.getvalue())
    assert e.spec.image == "imagen.png" and (e.folder / "imagen.png").is_file()
    assert not (tmp_path / "evil.png").exists()


def test_geometry_manual_and_object():
    s = manual(AvatarSpec(), (0.6, 0.4), (0.4, 0.4), (0.5, 0.6))
    assert s.kind == "FACE" and abs(s.left_eye.cx - 0.4) < 0.01 and abs(s.right_eye.cx - 0.6) < 0.01
    o = object_avatar(AvatarSpec())
    assert o.kind == "OBJECT" and o.mouth is not None
    # Ojos cambiados y una boca encima de los ojos: se corrige.
    bad = complete(AvatarSpec(kind="FACE", face=Box(0.3, 0.2, 0.4, 0.5), left_eye=Box(0.52, 0.35, 0.1, 0.07),
                              right_eye=Box(0.38, 0.35, 0.1, 0.07), mouth=Box(0.45, 0.25, 0.1, 0.05)))
    assert bad.left_eye.cx < bad.right_eye.cx and bad.mouth.cy > bad.left_eye.cy


def test_speech_helpers_match_android():
    c = SentenceChunker()
    text = "Hola, soy tu lector de libros. Este capítulo explica, p. ej., cómo se tejen los puntos. ¿Seguimos?"
    out = [s for i in range(0, len(text), 7) for s in c.feed(text[i:i + 7])] + c.flush()
    assert out == ["Hola, soy tu lector de libros.", "Este capítulo explica, p. ej., cómo se tejen los puntos.", "¿Seguimos?"]
    assert speech_text("## Título\n- **Primero**: lee el `capítulo 2`.\n[Ver la guía](https://x.y/z).") == \
        "Título\nPrimero: lee el capítulo 2.\nVer la guía."
    assert expression_of("¿Quieres que siga?") == "CURIOUS"
    assert expression_of("¡Claro que sí!") == "HAPPY"
    assert expression_of("Lo siento, no encuentro ese dato.") == "SORRY"
    assert len(sentences("Una frase bastante larga para cortar. Y otra frase más para leer.")) == 2
    t = MouthTrack("ama", 1000)
    assert t.at(900) == REST and t.at(1000)[0] > 0.9 and t.at(1000 + MS_PER_CHAR)[0] < 0.1
    assert viseme(plain("á")[0]) == viseme("a")
    assert slug("¡Hola Mundo!") == "hola-mundo"


def test_renderer_animates_face_object_and_builtin(tmp_path):
    pytest.importorskip("PIL")
    from src.avatar_render import AvatarRenderer

    store = AvatarStore(tmp_path)
    e = store.import_(FIXTURE)
    r = AvatarRenderer(e.spec, e.folder, (180, 240))
    closed = r.frame(0, REST)
    opened = r.frame(0, (1.0, 0.6))
    assert closed.size == (180, 240)
    assert closed.tobytes() != opened.tobytes()  # la boca se mueve
    r.set_expression("THINKING", 0)
    r.frame(500, REST)
    for spec in (AvatarSpec(), object_avatar(e.spec)):
        img = AvatarRenderer(spec, e.folder, (120, 160)).frame(100, (0.8, 0.5))
        assert img.size == (120, 160)


def _epub(path: Path) -> Path:
    from ebooklib import epub

    book = epub.EpubBook()
    book.set_identifier("x")
    book.set_title("Prueba")
    book.set_language("es")
    chs = []
    for i in (1, 2):
        ch = epub.EpubHtml(title=f"Capítulo {i}", file_name=f"c{i}.xhtml", lang="es")
        ch.content = f"<html><body><h1>Capítulo {i}</h1><p>Texto del capítulo {i}, con frases que leer.</p></body></html>"
        book.add_item(ch)
        chs.append(ch)
    book.toc = chs
    book.add_item(epub.EpubNcx())
    book.add_item(epub.EpubNav())
    book.spine = ["nav", *chs]
    epub.write_epub(str(path), book)
    return path


def test_reads_epub_chapters(tmp_path):
    chapters = epub_chapters(_epub(tmp_path / "libro.epub"))
    assert [t for t, _ in chapters][-2:] == ["Capítulo 1", "Capítulo 2"]
    assert "frases que leer" in chapters[-1][1]


def test_avatar_window_reads_a_book(tmp_path):
    tk = pytest.importorskip("tkinter")
    pytest.importorskip("PIL.ImageTk")
    if not os.environ.get("DISPLAY") and os.name != "nt":
        pytest.skip("sin entorno gráfico")
    from src.avatar_gui import AvatarWindow
    from src.tts import Speaker

    root = tk.Tk()
    root.withdraw()
    store = AvatarStore(tmp_path / "av")
    store.set_active(store.import_(FIXTURE).id)
    sp = Speaker()
    sp.rate = 8.0  # rápido para la prueba
    win = AvatarWindow(root, store=store, speaker=sp, book=_epub(tmp_path / "l.epub"))
    try:
        assert win.spec.name == "Señor Ejemplo"
        assert len(win.chapters) >= 2
        win.w_chapter.current(len(win.chapters) - 1)
        win._read()
        for _ in range(60):
            root.update()
            win._tick()
            if win.v_caption.get():
                break
        assert "capítulo" in win.v_caption.get().lower()
        assert win._photo is not None
        win._stop()
        assert not win.reading
    finally:
        win.close()
        root.destroy()
