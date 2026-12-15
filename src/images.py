"""IA de imágenes para las poses de los avatares de Infinito Avatares (escritorio).

El Infinito Avatares integrado pide las poses a «FreeLLMAPI» con
``POST /v1/images/generations`` (la imagen va en base64). WBA le da un puente
local con esa misma API, que reparte la petición entre las fuentes que haya:

1. El motor local (stable-diffusion.cpp), si está descargado y va primero.
2. Tu servidor FreeLLMAPI (URL y clave en Avatar lector › IA para las poses).
3. Google AI Studio (Gemini «Nano Banana», gemini-2.5-flash-image) con tu clave.
4. El motor local como reserva.

Misma lógica que ImageRouter.kt en Android.
"""

from __future__ import annotations

import base64
import json
import os
import secrets
import threading
import urllib.error
import urllib.request
from dataclasses import asdict, dataclass
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Callable, Protocol

GEMINI_MODEL = "gemini-2.5-flash-image"
GEMINI_BASE = "https://generativelanguage.googleapis.com/v1beta"
MAX_BODY = 16 * 1024 * 1024


class ImageError(RuntimeError):
    pass


@dataclass
class ImageResult:
    data: bytes
    mime: str
    provider: str


class LocalImageEngine(Protocol):
    name: str

    def available(self) -> bool: ...

    def generate(self, prompt: str, image: bytes | None, mime: str | None) -> ImageResult: ...


@dataclass
class ImageSettings:
    """Ajustes de la IA de imágenes del escritorio (se guardan en ia-imagenes.json)."""

    freellmapi_url: str = ""
    freellmapi_key: str = ""
    google_key: str = ""
    local_server_url: str = ""
    prefer_local: bool = True

    @staticmethod
    def path(root: Path) -> Path:
        return root.parent / "ia-imagenes.json"

    @classmethod
    def load(cls, root: Path) -> "ImageSettings":
        try:
            d = json.loads(cls.path(root).read_text(encoding="utf-8"))
            return cls(**{k: v for k, v in d.items() if k in cls.__dataclass_fields__})
        except (OSError, ValueError, TypeError):
            return cls()

    def save(self, root: Path) -> None:
        p = self.path(root)
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(json.dumps(asdict(self), indent=2), encoding="utf-8")
        try:
            os.chmod(p, 0o600)  # lleva claves
        except OSError:
            pass


def _post(url: str, body: dict, headers: dict, timeout: float = 240) -> dict:
    req = urllib.request.Request(url, json.dumps(body).encode(), {"Content-Type": "application/json", **headers})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return json.loads(r.read())
    except urllib.error.HTTPError as e:
        raise ImageError(f"{url.split('/v1')[0]}: HTTP {e.code} {e.read()[:300].decode('utf-8', 'replace')}") from e
    except (urllib.error.URLError, OSError, ValueError) as e:
        raise ImageError(f"{url.split('/v1')[0]}: {e}") from e


def openai_images(base: str, key: str, prompt: str, image: bytes | None, mime: str | None) -> ImageResult:
    """POST {base}/images/generations como lo acepta FreeLLMAPI (imagen en base64)."""
    base = base.rstrip("/")
    if not base.endswith("/v1"):
        base += "/v1"
    body: dict = {"prompt": prompt, "n": 1, "response_format": "b64_json"}
    if image is not None:
        body["image"] = f"data:{mime or 'image/png'};base64," + base64.b64encode(image).decode()
    r = _post(base + "/images/generations", body, {"Authorization": f"Bearer {key}"} if key else {})
    try:
        d = r["data"][0]
    except (KeyError, IndexError, TypeError) as e:
        raise ImageError("FreeLLMAPI: respuesta sin imagen") from e
    if d.get("b64_json"):
        return ImageResult(base64.b64decode(d["b64_json"]), "image/png", "FreeLLMAPI")
    url = d.get("url") or ""
    if url.startswith("data:"):
        return ImageResult(base64.b64decode(url.split(",", 1)[1]), url[5:].split(";")[0], "FreeLLMAPI")
    if url.startswith("http"):
        with urllib.request.urlopen(url, timeout=120) as resp:
            return ImageResult(resp.read(), "image/png", "FreeLLMAPI")
    raise ImageError("FreeLLMAPI: respuesta sin imagen")


def gemini_image(key: str, prompt: str, image: bytes | None, mime: str | None, base: str = GEMINI_BASE) -> ImageResult:
    parts: list = [{"text": prompt}]
    if image is not None:
        parts.append({"inline_data": {"mime_type": mime or "image/png", "data": base64.b64encode(image).decode()}})
    body = {"contents": [{"parts": parts}], "generationConfig": {"responseModalities": ["TEXT", "IMAGE"]}}
    r = _post(f"{base}/models/{GEMINI_MODEL}:generateContent", body, {"x-goog-api-key": key})
    for c in r.get("candidates") or []:
        for p in (c.get("content") or {}).get("parts") or []:
            inline = p.get("inlineData") or p.get("inline_data")
            if inline and inline.get("data"):
                return ImageResult(base64.b64decode(inline["data"]),
                                   inline.get("mimeType") or inline.get("mime_type") or "image/png", "Google AI Studio")
    raise ImageError("Google AI Studio: Gemini no devolvió ninguna imagen")


class ImageRouter:
    def __init__(self, settings: Callable[[], ImageSettings], local: LocalImageEngine | None = None) -> None:
        self.settings = settings
        self.local = local

    def sources(self) -> list[str]:
        s = self.settings()
        loc = self.local if self.local is not None and self.local.available() else None
        out = [loc.name] if loc and s.prefer_local else []
        if s.freellmapi_url.strip():
            out.append("FreeLLMAPI (tu servidor)")
        if s.google_key.strip():
            out.append(f"Google AI Studio ({GEMINI_MODEL})")
        if loc and not s.prefer_local:
            out.append(loc.name)
        return out

    def generate(self, prompt: str, image: bytes | None = None, mime: str | None = None) -> ImageResult:
        s = self.settings()
        loc = self.local if self.local is not None and self.local.available() else None
        tries: list[Callable[[], ImageResult]] = []
        if loc and s.prefer_local:
            tries.append(lambda: loc.generate(prompt, image, mime))
        if s.freellmapi_url.strip():
            tries.append(lambda: openai_images(s.freellmapi_url.strip(), s.freellmapi_key.strip(), prompt, image, mime))
        if s.google_key.strip():
            tries.append(lambda: gemini_image(s.google_key.strip(), prompt, image, mime))
        if loc and not s.prefer_local:
            tries.append(lambda: loc.generate(prompt, image, mime))
        if not tries:
            raise ImageError("No hay IA de imágenes: descarga el motor local o pon tu servidor FreeLLMAPI o una clave "
                             "de Google AI Studio (Avatar lector › IA para las poses).")
        errors = []
        for t in tries:
            try:
                return t()
            except Exception as e:  # noqa: BLE001 - se prueba la siguiente fuente
                errors.append(str(e))
        raise ImageError(" · ".join(errors))


class ImageBridge:
    """Servidor local con la API de FreeLLMAPI para imágenes (solo 127.0.0.1, con clave)."""

    def __init__(self, router: ImageRouter, log: Callable[[str], None] = lambda s: None) -> None:
        self.router = router
        self.key = "freellmapi-" + secrets.token_hex(24)
        self.log = log
        self.server: ThreadingHTTPServer | None = None

    @property
    def port(self) -> int:
        return self.server.server_address[1] if self.server else -1

    def start(self) -> None:
        if self.server is not None:
            return
        bridge = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *a) -> None:  # noqa: D401 - sin ruido en la consola
                pass

            def _send(self, code: int, obj: dict) -> None:
                data = json.dumps(obj).encode()
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def _auth(self) -> bool:
                h = self.headers.get("Authorization", "")
                ok = secrets.compare_digest(h.removeprefix("Bearer ").strip(), bridge.key) or \
                    secrets.compare_digest(self.headers.get("x-api-key", ""), bridge.key)
                if not ok:
                    self._send(401, {"error": {"message": "token no válido", "type": "authentication_error"}})
                return ok

            def do_GET(self) -> None:
                path = self.path.split("?")[0].rstrip("/")
                if path in ("", "/health"):
                    return self._send(200, {"status": "ok", "service": "web-book-archiver-imagenes"})
                if path in ("/v1/models", "/models"):
                    if self._auth():
                        self._send(200, {"object": "list", "data": [{"id": "wba-imagenes", "object": "model", "owned_by": "wba"}]})
                    return
                self._send(404, {"error": {"message": "ruta desconocida"}})

            def do_POST(self) -> None:
                path = self.path.split("?")[0].rstrip("/")
                if path not in ("/v1/images/generations", "/images/generations"):
                    return self._send(404, {"error": {"message": "ruta desconocida"}})
                if not self._auth():
                    return
                n = int(self.headers.get("Content-Length") or 0)
                if n > MAX_BODY:
                    return self._send(413, {"error": {"message": "petición demasiado grande"}})
                try:
                    body = json.loads(self.rfile.read(n) or b"{}")
                    prompt = str(body.get("prompt") or "").strip()
                    if not prompt:
                        return self._send(400, {"error": {"message": "falta prompt"}})
                    img, mime = None, None
                    raw = body.get("image") or ""
                    if isinstance(raw, str) and raw.startswith("data:"):
                        mime = raw[5:].split(";")[0]
                        img = base64.b64decode(raw.split(",", 1)[1])
                    elif raw:
                        return self._send(400, {"error": {"message": "image debe ir en base64 (data:…)"}})
                except (ValueError, TypeError) as e:
                    return self._send(400, {"error": {"message": f"petición no válida: {e}"}})
                try:
                    r = bridge.router.generate(prompt, img, mime)
                except Exception as e:  # noqa: BLE001
                    return self._send(502, {"error": {"message": str(e), "type": "api_error"}})
                bridge.log(f"imagen generada con {r.provider}")
                self._send(200, {"data": [{"b64_json": base64.b64encode(r.data).decode()}]})

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.server.daemon_threads = True
        threading.Thread(target=self.server.serve_forever, name="wba-imagenes", daemon=True).start()

    def stop(self) -> None:
        if self.server is not None:
            self.server.shutdown()
            self.server.server_close()
            self.server = None
