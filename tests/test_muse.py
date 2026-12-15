"""Avatares animados de Infinito Avatares (formato muse-avatar) dentro de WBA."""

from __future__ import annotations

import io
import json
import urllib.request
import uuid
import zipfile
from pathlib import Path

import pytest
from PIL import Image

from src import muse
from src.avatar import INFINITO, AvatarStore
from src.avatar_render import MuseRenderer, load_clip


def gif_bytes(color, frames=3) -> bytes:
    imgs = [Image.new("RGB", (40, 40), tuple(min(255, c + 30 * i) for c in color)) for i in range(frames)]
    buf = io.BytesIO()
    imgs[0].save(buf, "GIF", save_all=True, append_images=imgs[1:], duration=50, loop=0)
    return buf.getvalue()


def png_bytes() -> bytes:
    buf = io.BytesIO()
    Image.new("RGB", (64, 64), (200, 100, 50)).save(buf, "PNG")
    return buf.getvalue()


def infinito_zip() -> bytes:
    """Como lo exporta Infinito Avatares (avatar.json + imagen + animations/)."""
    man = {"format": "muse-avatar", "version": 1, "id": "gata", "name": "Gata Ñú", "still": "avatar.png",
           "states": {"idle": "animations/idle.gif", "working": "animations/working.gif"},
           "custom_states": [{"id": "feliz", "name": "Feliz", "kind": "animo", "motion": "saltar",
                              "triggers": ["genial", "qué bien"], "clip": "animations/x-feliz.gif"},
                             {"id": "roto", "name": "Roto", "clip": "../../fuera.gif"}]}
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        z.writestr("avatar.json", json.dumps(man))
        z.writestr("avatar.png", png_bytes())
        z.writestr("animations/idle.gif", gif_bytes((10, 10, 10)))
        z.writestr("animations/working.gif", gif_bytes((90, 10, 10)))
        z.writestr("animations/x-feliz.gif", gif_bytes((10, 90, 10)))
    return buf.getvalue()


def test_states_from_name():
    assert muse.states_from_name("idle-and-connecting.mp4") == (["connecting", "idle"], False)
    assert muse.states_from_name("animations/making-something_dark.mp4") == (["making_something"], True)
    assert muse.states_from_name("Milestone.mp4")[0] == ["milestone_level_up"]
    assert muse.states_from_name("retrato.webp") == ([], False)


def test_import_infinito_pack_and_play(tmp_path):
    store = AvatarStore(tmp_path / "avatares")
    e = store.import_(infinito_zip())
    assert e.id == INFINITO + "gata-nu"
    assert e.folder.parent == store.infinito_root == tmp_path / "infinito" / "avatares"
    p = e.spec.muse
    assert p.name == "Gata Ñú" and e.spec.name == "Gata Ñú" and e.spec.image == "avatar.png"
    # Respaldos de Muse: «making_something» usa «working»; «waking», «idle».
    assert p.clip("making_something") == "animations/working.gif"
    assert p.clip("waking") == "animations/idle.gif"
    # Estado propio: sus palabras clave (sin tildes); el de ruta peligrosa queda sin clip.
    assert p.mood_for("¡Qué bien, otro capítulo!") == "x-feliz"
    assert p.mood_for("Es GENIAL.") == "x-feliz"
    assert p.mood_for("Nada especial") is None
    assert [c.clip for c in p.custom] == ["animations/x-feliz.gif", None]
    assert not (tmp_path / "fuera.gif").exists()
    # Aparece en la lista y se puede activar.
    assert [x.id for x in store.list()] == [e.id]
    store.set_active(e.id)
    assert store.active().spec.muse == p
    # La voz se guarda aparte: el avatar.json sigue siendo el de Infinito.
    from dataclasses import replace
    store.save(e.folder, replace(e.spec, rate=1.4, voice="es-x"))
    again = store.active().spec
    assert again.rate == 1.4 and again.voice == "es-x" and again.muse is not None
    assert json.loads((e.folder / "avatar.json").read_text())["format"] == "muse-avatar"
    # Reproducción: despierta, reposa, piensa al leer y celebra con la palabra clave.
    r = MuseRenderer(again, e.folder, (120, 160))
    assert r.frame(0).size == (120, 160)
    r.frame(10_000)  # tras «waking» (una vez) vuelve a «idle»
    assert r.state == "idle"
    r.speaking("Esto es genial.", 10_000)
    assert r.base_state == "working" and r.state == "x-feliz"
    px = r.frame(10_010).getpixel((60, 80))
    assert px[1] > px[0]  # verde: el clip del estado propio
    r.frame(20_000)
    assert r.state == "working"
    r.set_expression("NEUTRAL", 20_000)
    assert r.state == "idle"
    # Exportar: el mismo formato, que otro WBA (o Infinito) vuelve a importar.
    buf = io.BytesIO()
    store.export(e.folder, buf)
    with zipfile.ZipFile(io.BytesIO(buf.getvalue())) as z:
        assert {"avatar.json", "avatar.png", "animations/idle.gif"} <= set(z.namelist())
    other = AvatarStore(tmp_path / "otro" / "avatares").import_(buf.getvalue())
    assert other.spec.muse.clip("working")
    store.delete(e.id)
    assert store.list() == []


def test_import_community_pack_without_manifest(tmp_path):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        for theme in ("robot", "zorro"):
            z.writestr(f"{theme}/avatar.webp", png_bytes())
            z.writestr(f"{theme}/animations/idle-and-connecting.mp4", b"\0" * 100)
            z.writestr(f"{theme}/animations/working.mp4", b"\0" * 100)
            z.writestr(f"{theme}/__MACOSX/._idle.mp4", b"x")
    store = AvatarStore(tmp_path / "avatares")
    store.import_(buf.getvalue())
    names = sorted(e.spec.name for e in store.list())
    assert names == ["robot", "zorro"]
    p = store.list()[0].spec.muse
    assert p.states["idle"] == p.states["connecting"]
    assert p.still == "avatar.webp"


def test_wbavatar_still_works_and_rejects_bad_paths(tmp_path):
    # Un ZIP con rutas que se salen de la carpeta no escribe fuera.
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        z.writestr("../../malo/idle.mp4", b"x")
        z.writestr("ok/working.mp4", b"\0" * 10)
    store = AvatarStore(tmp_path / "a" / "avatares")
    e = store.import_(buf.getvalue())
    assert e.spec.muse.states == {"working": "animations/working.mp4"} or "working" in e.spec.muse.states
    assert not (tmp_path / "malo").exists()


def test_load_clip_gif(tmp_path):
    f = tmp_path / "c.gif"
    f.write_bytes(gif_bytes((0, 0, 200), frames=4))
    c = load_clip(f, (100, 100))
    assert len(c.frames) == 4 and c.total == pytest.approx(200, abs=1)
    img, done = c.at(250, loop=False)
    assert done


def _post_multipart(url: str, fields: dict, files: dict) -> dict:
    b = uuid.uuid4().hex
    body = io.BytesIO()
    for k, v in fields.items():
        body.write(f"--{b}\r\nContent-Disposition: form-data; name=\"{k}\"\r\n\r\n{v}\r\n".encode())
    for k, (name, data) in files.items():
        body.write(f"--{b}\r\nContent-Disposition: form-data; name=\"{k}\"; filename=\"{name}\"\r\n"
                   f"Content-Type: image/png\r\n\r\n".encode() + data + b"\r\n")
    body.write(f"--{b}--\r\n".encode())
    req = urllib.request.Request(url, body.getvalue(), {"Content-Type": f"multipart/form-data; boundary={b}"})
    with urllib.request.urlopen(req, timeout=120) as r:
        return json.loads(r.read())


@pytest.mark.skipif(muse.find_editor() is None, reason="sin binario de Infinito Avatares (tools/build_infinito.sh)")
def test_integrated_editor_creates_avatar_that_wba_plays(tmp_path):
    """El Infinito Avatares integrado crea un avatar (GIF, sin IA) y WBA lo encuentra y lo anima."""
    store = AvatarStore(tmp_path / "avatares")
    ed = muse.Editor(muse.infinito_home(store.root))
    url = ed.start()
    try:
        base, token = url.split("#")[0].rstrip("/"), url.split("#t=")[1].split("&")[0]
        with urllib.request.urlopen(urllib.request.Request(base + "/api/state", headers={"X-Token": token}), timeout=10) as r:
            st = json.loads(r.read())
        assert st.get("editor") is True
        res = _post_multipart(f"{base}/upload/avatar?t={token}", {"mode": "create", "name": "Desde Infinito", "format": "gif"},
                              {"file": ("cara.png", png_bytes())})
        assert res.get("avatars"), res
    finally:
        ed.stop()
    entries = store.list()
    assert [e.spec.name for e in entries] == ["Desde Infinito"]
    e = entries[0]
    assert e.id.startswith(INFINITO) and e.spec.muse.clip("idle", False).endswith(".gif")
    r = MuseRenderer(e.spec, e.folder, (90, 120))
    assert r.frame(0).size == (90, 120)


class FakeLocal:
    name = "motor local (prueba)"

    def __init__(self):
        self.calls = []

    def available(self):
        return True

    def generate(self, prompt, image, mime):
        from src.images import ImageResult
        self.calls.append((prompt, len(image or b""), mime))
        return ImageResult(png_bytes(), "image/png", self.name)


def test_image_bridge_routes_to_freellmapi_then_local(tmp_path):
    from src.images import ImageBridge, ImageRouter, ImageSettings, openai_images
    # «Tu servidor FreeLLMAPI»: otro puente con un motor falso.
    remote = FakeLocal()
    server = ImageBridge(ImageRouter(lambda: ImageSettings(prefer_local=True), remote))
    server.start()
    local = FakeLocal()
    settings = ImageSettings(freellmapi_url=f"http://127.0.0.1:{server.port}", freellmapi_key=server.key, prefer_local=False)
    router = ImageRouter(lambda: settings, local)
    assert router.sources() == ["FreeLLMAPI (tu servidor)", "motor local (prueba)"]
    bridge = ImageBridge(router)
    bridge.start()
    try:
        r = openai_images(f"http://127.0.0.1:{bridge.port}/v1", bridge.key, "pensando", b"cara", "image/png")
        assert r.data[:4] == b"\x89PNG" and remote.calls == [("pensando", 4, "image/png")] and not local.calls
        with pytest.raises(Exception):
            openai_images(f"http://127.0.0.1:{bridge.port}", "mala", "x", None, None)
        server.stop()  # servidor caído: el motor local de reserva
        openai_images(f"http://127.0.0.1:{bridge.port}", bridge.key, "celebrando", None, None)
        assert local.calls[-1][0] == "celebrando"
    finally:
        bridge.stop()
        server.stop()
    # Sin ninguna fuente: un error claro.
    from src.images import ImageError
    with pytest.raises(ImageError, match="No hay IA de imágenes"):
        ImageRouter(lambda: ImageSettings()).generate("x")


@pytest.mark.skipif(muse.find_editor() is None, reason="sin binario de Infinito Avatares (tools/build_infinito.sh)")
def test_integrated_editor_ai_poses_use_wba_bridge(tmp_path):
    """«Poses distintas con IA» del editor integrado: la IA de imágenes de WBA redibuja las poses."""
    from src.images import ImageBridge, ImageRouter, ImageSettings
    store = AvatarStore(tmp_path / "avatares")
    local = FakeLocal()
    ed = muse.Editor(muse.infinito_home(store.root), bridge=ImageBridge(ImageRouter(lambda: ImageSettings(), local)))
    url = ed.start()
    try:
        base, token = url.split("#")[0].rstrip("/"), url.split("#t=")[1].split("&")[0]
        res = _post_multipart(f"{base}/upload/avatar?t={token}",
                              {"mode": "create", "name": "Con IA", "format": "gif", "ai": "1"},
                              {"file": ("cara.png", png_bytes())})
        assert res.get("created"), res
    finally:
        ed.stop()
    # Infinito pidió las poses (pensando, creando, celebrando) al puente de WBA.
    assert len(local.calls) >= 3, (local.calls, res.get("notes"))
    assert all(c[1] > 0 for c in local.calls)
    e = store.list()[0]
    assert e.spec.name == "Con IA" and e.spec.muse.clip("milestone_level_up")


def _fake_sd(tmp_path, monkeypatch):
    import stat
    import sys as _sys

    from src import sdlocal

    exe = tmp_path / "sd-server"
    exe.write_text(f"#!/bin/sh\nexec {_sys.executable} {Path(__file__).parent / 'fixtures/sdcpp/fake_sd_server.py'} \"$@\"\n")
    exe.chmod(exe.stat().st_mode | stat.S_IEXEC)
    monkeypatch.setenv("WBA_SD_SERVER", str(exe))
    models = tmp_path / "modelos-imagen"
    models.mkdir()
    (models / sdlocal.MODEL_NAME).write_bytes(b"gguf")
    return models


def _png_bytes():
    buf = io.BytesIO()
    Image.new("RGBA", (300, 200), (0, 0, 255, 255)).save(buf, "PNG")
    return buf.getvalue()


@pytest.mark.skipif(__import__("sys").platform.startswith("win"), reason="script sh")
def test_local_sd_starts_server_and_redraws_pose(tmp_path, monkeypatch):
    from src import sdlocal

    models = _fake_sd(tmp_path, monkeypatch)
    eng = sdlocal.LocalSD(models)
    assert eng.available()
    try:
        r = eng.generate("brazo levantado", _png_bytes(), "image/png")
        assert Image.open(io.BytesIO(r.data)).size == (512, 512)
        r2 = eng.generate("solo texto", None, None)
        assert r2.data.startswith(b"\x89PNG")
    finally:
        eng.stop()
    log = (models / (sdlocal.MODEL_NAME + ".log")).read_text().split()
    assert log == ["edits", "True", "generations", "True"]


def test_local_sd_not_ready_without_model(tmp_path, monkeypatch):
    from src import sdlocal
    from src.images import ImageError

    monkeypatch.setenv("WBA_SD_SERVER", str(tmp_path / "nada"))
    (tmp_path / "nada").write_text("")
    eng = sdlocal.LocalSD(tmp_path / "m")
    assert not eng.available()
    with pytest.raises(ImageError):
        eng.generate("x", None, None)


@pytest.mark.skipif(__import__("sys").platform.startswith("win"), reason="script sh")
def test_local_chain_prefers_own_server_url(tmp_path, monkeypatch):
    from src import sdlocal
    from src.images import ImageSettings

    models = _fake_sd(tmp_path, monkeypatch)
    own = sdlocal.LocalSD(models)  # hace de «tu servidor local» ya en marcha
    base = own._start()
    try:
        st = ImageSettings(local_server_url=base)
        chain = sdlocal.LocalChain(lambda: st, None)
        assert chain.available() and "Servidor local" in chain.name
        r = chain.generate("pose", _png_bytes(), "image/png")
        assert r.provider.startswith("Servidor local")
        st.local_server_url = ""
        assert not chain.available()
    finally:
        own.stop()
