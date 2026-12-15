"""Motor local de imágenes: stable-diffusion.cpp (sd-server) con SD-Turbo.

Va dentro del paquete de escritorio (``sdcpp/sd-server``). El modelo
(SD-Turbo GGUF, ~2 GB) se descarga la primera vez que se usa, con su SHA-256
comprobado. Para las poses de los avatares redibuja la imagen (img2img) en 4
pasos, sin internet. También sirve cualquier servidor local compatible con la
API de OpenAI (sd-server, LocalAI…) que ya tengas en marcha: «servidor local».
"""

from __future__ import annotations

import hashlib
import io
import json
import os
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.request
import uuid
from pathlib import Path
from typing import Callable

from .images import ImageError, ImageResult

MODEL_NAME = "sd_turbo-f16-q8_0.gguf"
MODEL_URL = "https://huggingface.co/Green-Sky/SD-Turbo-GGUF/resolve/main/sd_turbo-f16-q8_0.gguf"
MODEL_SIZE = 2_023_745_376
MODEL_SHA256 = "d50be7655f0a554cf8041c145d88b210bd5f3c545423119dee62ae08cae51580"
SIDE = 512
# SD-Turbo: 4 pasos, sin guía; fuerza 0,6 para que la pose cambie sin perder el personaje.
SERVER_ARGS = ["--steps", "4", "--cfg-scale", "1.0", "--strength", "0.6", "-W", str(SIDE), "-H", str(SIDE)]


def server_name() -> str:
    return "sd-server.exe" if sys.platform.startswith("win") else "sd-server"


def find_server() -> Path | None:
    env = os.environ.get("WBA_SD_SERVER")
    cands = [Path(env)] if env else []
    base = getattr(sys, "_MEIPASS", None)
    if base:
        cands.append(Path(base) / "sdcpp" / server_name())
    cands.append(Path(sys.executable).resolve().parent / "sdcpp" / server_name())
    cands.append(Path(__file__).resolve().parent.parent / "packaging" / "sdcpp" / server_name())
    for c in cands:
        if c.is_file():
            return c
    w = shutil.which("sd-server")
    return Path(w) if w else None


def _square_png(image: bytes) -> bytes:
    """La imagen en 512×512 (lo que espera SD-Turbo), centrada sobre su color de fondo."""
    from PIL import Image

    im = Image.open(io.BytesIO(image)).convert("RGB")
    s = min(im.width, im.height)
    im = im.crop(((im.width - s) // 2, (im.height - s) // 2, (im.width + s) // 2, (im.height + s) // 2))
    buf = io.BytesIO()
    im.resize((SIDE, SIDE), Image.LANCZOS).save(buf, "PNG")
    return buf.getvalue()


def _multipart(fields: dict, files: dict) -> tuple[bytes, str]:
    b = uuid.uuid4().hex
    out = io.BytesIO()
    for k, v in fields.items():
        out.write(f"--{b}\r\nContent-Disposition: form-data; name=\"{k}\"\r\n\r\n{v}\r\n".encode())
    for k, (name, data, mime) in files.items():
        out.write(f"--{b}\r\nContent-Disposition: form-data; name=\"{k}\"; filename=\"{name}\"\r\n"
                  f"Content-Type: {mime}\r\n\r\n".encode() + data + b"\r\n")
    out.write(f"--{b}--\r\n".encode())
    return out.getvalue(), f"multipart/form-data; boundary={b}"


def sd_request(base: str, prompt: str, image: bytes | None, timeout: float = 900) -> bytes:
    """Pide una imagen a un sd-server (o servidor compatible): /images/edits con imagen, /images/generations sin ella."""
    base = base.rstrip("/")
    if not base.endswith("/v1"):
        base += "/v1"
    if image is not None:
        body, ctype = _multipart({"prompt": prompt, "n": "1", "output_format": "png"},
                                 {"image[]": ("pose.png", _square_png(image), "image/png")})
        req = urllib.request.Request(base + "/images/edits", body, {"Content-Type": ctype})
    else:
        req = urllib.request.Request(base + "/images/generations",
                                     json.dumps({"prompt": prompt, "n": 1, "size": f"{SIDE}x{SIDE}"}).encode(),
                                     {"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            d = json.loads(r.read())
    except urllib.error.HTTPError as e:
        raise ImageError(f"motor local: HTTP {e.code} {e.read()[:300].decode('utf-8', 'replace')}") from e
    except (OSError, ValueError) as e:
        raise ImageError(f"motor local: {e}") from e
    import base64

    try:
        return base64.b64decode(d["data"][0]["b64_json"])
    except (KeyError, IndexError, TypeError, ValueError) as e:
        raise ImageError("motor local: respuesta sin imagen") from e


class LocalServer:
    """Un servidor local de imágenes que ya tienes (sd-server, LocalAI…), por su URL."""

    def __init__(self, url: str) -> None:
        self.url = url
        self.name = f"Servidor local ({url})"

    def available(self) -> bool:
        return bool(self.url.strip())

    def generate(self, prompt: str, image: bytes | None, mime: str | None) -> ImageResult:
        return ImageResult(sd_request(self.url, prompt, image), "image/png", self.name)


class LocalSD:
    """stable-diffusion.cpp integrado: arranca sd-server bajo demanda con el modelo descargado."""

    name = "Motor local (stable-diffusion.cpp · SD-Turbo)"

    def __init__(self, models_dir: Path, server: Path | None = None) -> None:
        self.models_dir = models_dir
        self.server = server or find_server()
        self.proc: subprocess.Popen | None = None
        self.port = -1
        self._lock = threading.Lock()

    @property
    def model(self) -> Path:
        return self.models_dir / MODEL_NAME

    @property
    def installed(self) -> bool:
        return self.server is not None

    def available(self) -> bool:
        return self.server is not None and self.model.is_file()

    # ---------------------------------------------------------------- descarga
    def download(self, progress: Callable[[int, int], None] = lambda d, t: None,
                 cancel: Callable[[], bool] = lambda: False) -> Path:
        """Descarga el modelo (se puede reanudar) y comprueba su SHA-256."""
        self.models_dir.mkdir(parents=True, exist_ok=True)
        part = self.model.with_suffix(".part")
        done = part.stat().st_size if part.exists() else 0
        req = urllib.request.Request(MODEL_URL, headers={"Range": f"bytes={done}-"} if done else {})
        with urllib.request.urlopen(req, timeout=60) as r, open(part, "ab" if done and r.status == 206 else "wb") as f:
            if r.status != 206:
                done = 0
            while True:
                if cancel():
                    raise ImageError("descarga cancelada")
                chunk = r.read(1 << 20)
                if not chunk:
                    break
                f.write(chunk)
                done += len(chunk)
                progress(done, MODEL_SIZE)
        h = hashlib.sha256()
        with open(part, "rb") as f:
            for chunk in iter(lambda: f.read(1 << 22), b""):
                h.update(chunk)
        if h.hexdigest() != MODEL_SHA256:
            part.unlink(missing_ok=True)
            raise ImageError("el modelo descargado está dañado (SHA-256 distinto); vuelve a intentarlo")
        os.replace(part, self.model)
        return self.model

    # ---------------------------------------------------------------- servidor
    def _start(self, timeout: float = 600) -> str:
        with self._lock:
            if self.proc is not None and self.proc.poll() is None:
                return f"http://127.0.0.1:{self.port}"
            if not self.available():
                raise ImageError("el motor local no está listo: descarga el modelo SD-Turbo primero")
            with socket.socket() as s:
                s.bind(("127.0.0.1", 0))
                self.port = s.getsockname()[1]
            flags = 0x08000000 if sys.platform.startswith("win") else 0
            self.proc = subprocess.Popen(
                [str(self.server), "-m", str(self.model), "--listen-ip", "127.0.0.1", "--listen-port", str(self.port),
                 *SERVER_ARGS], cwd=str(self.models_dir), stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL, creationflags=flags)
            import atexit

            atexit.register(self.stop)
            base = f"http://127.0.0.1:{self.port}"
            end = time.monotonic() + timeout
            while time.monotonic() < end:  # cargar el modelo tarda (segundos o minutos)
                if self.proc.poll() is not None:
                    raise ImageError(f"sd-server se cerró al arrancar (código {self.proc.returncode})")
                try:
                    with urllib.request.urlopen(base + "/v1/models", timeout=2) as r:
                        if json.loads(r.read()).get("data"):
                            return base
                except (OSError, ValueError):
                    pass
                time.sleep(1)
            self.stop()
            raise ImageError("sd-server no terminó de cargar el modelo a tiempo")

    def generate(self, prompt: str, image: bytes | None, mime: str | None) -> ImageResult:
        base = self._start()
        return ImageResult(sd_request(base, prompt, image), "image/png", self.name)

    def stop(self) -> None:
        if self.proc is not None and self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                self.proc.kill()
        self.proc = None


class LocalChain:
    """El «motor local» del puente: tu servidor local si lo has puesto; si no, el integrado."""

    def __init__(self, settings: Callable[[], object], engine: LocalSD | None) -> None:
        self.settings = settings
        self.engine = engine

    def _pick(self):
        url = getattr(self.settings(), "local_server_url", "") or ""
        if url.strip():
            return LocalServer(url.strip())
        return self.engine

    @property
    def name(self) -> str:
        p = self._pick()
        return p.name if p else "motor local"

    def available(self) -> bool:
        p = self._pick()
        return p is not None and p.available()

    def generate(self, prompt: str, image: bytes | None, mime: str | None) -> ImageResult:
        p = self._pick()
        if p is None:
            raise ImageError("no hay motor local de imágenes")
        return p.generate(prompt, image, mime)
