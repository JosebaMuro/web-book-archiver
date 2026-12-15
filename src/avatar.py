"""Avatar lector, al estilo de los avatares de Muse (versión de escritorio).

Cualquier imagen (un retrato, un dibujo, un animal o un objeto) se convierte en
un personaje que lee en voz alta con la boca y la expresión sincronizadas. Es el
mismo formato y la misma lógica que la app Android (core/avatar/*.kt): los
avatares se exportan e importan como archivo ``.wbavatar`` (un ZIP con
``avatar.json`` y la imagen) y sirven en los dos sitios.

Aquí solo está la lógica, sin interfaz: datos del avatar, colección con
importación y exportación, troceado en frases, limpieza del texto para la voz,
expresiones y visemas (forma de la boca para cada letra).
"""

from __future__ import annotations

import io
import json
import math
import os
import re
import sys
import unicodedata
import zipfile
from bisect import bisect_right
from dataclasses import dataclass, field, replace
from pathlib import Path

from . import muse
from .muse import MusePack, load_pack, load_voice, save_voice

AVATAR_FILE = "avatar.json"
EXTENSION = "wbavatar"
MAX_IMAGE_BYTES = 20_000_000
IMAGE_EXT = {"png", "jpg", "jpeg", "webp", "gif", "bmp"}
VIEW_MODES = ("VOICE", "SIDE", "FULL")


# ---------------------------------------------------------------------- datos
@dataclass(frozen=True)
class Box:
    """Rectángulo normalizado: 0..1 respecto al ancho y alto de la imagen."""

    x: float
    y: float
    w: float
    h: float

    @property
    def cx(self) -> float:
        return self.x + self.w / 2

    @property
    def cy(self) -> float:
        return self.y + self.h / 2

    @property
    def right(self) -> float:
        return self.x + self.w

    @property
    def bottom(self) -> float:
        return self.y + self.h

    @staticmethod
    def centered(cx: float, cy: float, w: float, h: float) -> "Box":
        return Box(cx - w / 2, cy - h / 2, w, h)

    def clamped(self) -> "Box | None":
        if self.x >= 0 and self.y >= 0 and self.right <= 1 and self.bottom <= 1:
            return self if self.w >= 0.005 and self.h >= 0.005 else None
        left, top = min(max(self.x, 0.0), 1.0), min(max(self.y, 0.0), 1.0)
        r, b = min(max(self.right, 0.0), 1.0), min(max(self.bottom, 0.0), 1.0)
        if r - left < 0.005 or b - top < 0.005:
            return None
        return Box(left, top, r - left, b - top)

    def to_json(self) -> list[float]:
        return [self.x, self.y, self.w, self.h]

    @staticmethod
    def from_json(v) -> "Box | None":
        try:
            if not isinstance(v, list) or len(v) != 4:
                return None
            nums = [float(n) for n in v]
            if any(math.isnan(n) for n in nums):
                return None
            return Box(*nums).clamped()
        except (TypeError, ValueError):
            return None


@dataclass(frozen=True)
class AvatarSpec:
    name: str = "Lector"
    image: str | None = None
    kind: str = "OBJECT"  # FACE u OBJECT
    face: Box | None = None
    left_eye: Box | None = None
    right_eye: Box | None = None
    mouth: Box | None = None
    description: str = ""
    voice: str | None = None
    rate: float = 1.0
    pitch: float = 1.0
    view: str = "SIDE"
    speak: bool = True
    # Avatar animado de Infinito Avatares (clips por estado); None = avatar de WBA.
    muse: "MusePack | None" = None

    @property
    def builtin(self) -> bool:
        return self.image is None and self.muse is None

    def voice_json(self) -> dict:
        d: dict = {"velocidad": self.rate, "tono": self.pitch, "vista": self.view, "hablar": self.speak}
        if self.voice:
            d["voz"] = self.voice
        return d

    def to_json(self) -> dict:
        d: dict = {"version": 1, "nombre": self.name}
        if self.image:
            d["imagen"] = self.image
        d["tipo"] = self.kind
        for key, box in (("cara", self.face), ("ojo_izq", self.left_eye),
                         ("ojo_der", self.right_eye), ("boca", self.mouth)):
            if box is not None:
                d[key] = box.to_json()
        d["descripcion"] = self.description
        if self.voice:
            d["voz"] = self.voice
        d.update({"velocidad": self.rate, "tono": self.pitch, "vista": self.view, "hablar": self.speak})
        return d

    @staticmethod
    def from_json(d: dict) -> "AvatarSpec":
        def num(key: str) -> float:
            try:
                return min(max(float(d.get(key, 1.0)), 0.5), 2.0)
            except (TypeError, ValueError):
                return 1.0

        kind = d.get("tipo") if d.get("tipo") in ("FACE", "OBJECT") else "OBJECT"
        view = d.get("vista") if d.get("vista") in VIEW_MODES else "SIDE"
        return AvatarSpec(
            name=str(d.get("nombre") or "Lector").strip() or "Lector",
            image=str(d.get("imagen")) if d.get("imagen") else None,
            kind=kind,
            face=Box.from_json(d.get("cara")),
            left_eye=Box.from_json(d.get("ojo_izq")),
            right_eye=Box.from_json(d.get("ojo_der")),
            mouth=Box.from_json(d.get("boca")),
            description=str(d.get("descripcion") or ""),
            voice=str(d.get("voz")) if d.get("voz") else None,
            rate=num("velocidad"),
            pitch=num("tono"),
            view=view,
            speak=bool(d.get("hablar", True)),
        )

    @staticmethod
    def load(folder: Path) -> "AvatarSpec":
        pack = load_pack(folder)
        if pack is not None:
            v = AvatarSpec.from_json(load_voice(folder))
            return replace(v, name=pack.name, image=pack.still, kind="OBJECT", muse=pack)
        try:
            spec = AvatarSpec.from_json(json.loads((folder / AVATAR_FILE).read_text(encoding="utf-8")))
        except (OSError, ValueError):
            return AvatarSpec()
        if spec.image and not (folder / spec.image).is_file():
            spec = replace(spec, image=None)
        return spec

    def save(self, folder: Path) -> None:
        folder.mkdir(parents=True, exist_ok=True)
        tmp = folder / (AVATAR_FILE + ".tmp")
        tmp.write_text(json.dumps(self.to_json(), ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(tmp, folder / AVATAR_FILE)


# ---------------------------------------------------------------------- geometría
def left_eye_of(face: Box) -> Box:
    return Box.centered(face.x + face.w * 0.32, face.y + face.h * 0.42, face.w * 0.2, face.h * 0.1)


def right_eye_of(face: Box) -> Box:
    return Box.centered(face.x + face.w * 0.68, face.y + face.h * 0.42, face.w * 0.2, face.h * 0.1)


def mouth_of(face: Box) -> Box:
    return Box.centered(face.cx, face.y + face.h * 0.77, face.w * 0.36, face.h * 0.1)


def cartoon_face(obj: Box) -> Box:
    return Box.centered(obj.cx, obj.y + obj.h * 0.45, obj.w * 0.6, obj.h * 0.5)


def complete(spec: AvatarSpec) -> AvatarSpec:
    """Completa ojos y boca a partir de la cara y corrige lo que no cuadra."""
    face = spec.face
    if face is None:
        return spec
    m = 0.15

    def inside(b: Box | None) -> bool:
        return (b is not None and face.x - face.w * m <= b.cx <= face.right + face.w * m
                and face.y - face.h * m <= b.cy <= face.bottom + face.h * m
                and b.w <= face.w * 0.8 and b.h <= face.h * 0.6)

    le = spec.left_eye if inside(spec.left_eye) else None
    re_ = spec.right_eye if inside(spec.right_eye) else None
    if le and re_ and le.cx > re_.cx:
        le, re_ = re_, le
    mo = spec.mouth if inside(spec.mouth) else None
    eyes_y = max([b.cy for b in (le, re_) if b], default=None)
    if mo and eyes_y is not None and mo.cy <= eyes_y:
        mo = None
    return replace(spec, left_eye=le or left_eye_of(face), right_eye=re_ or right_eye_of(face),
                   mouth=mo or mouth_of(face))


def object_avatar(base: AvatarSpec, area: Box | None = None, desc: str = "") -> AvatarSpec:
    obj = area if area is not None and area.w >= 0.1 and area.h >= 0.1 else Box(0.1, 0.1, 0.8, 0.8)
    return complete(replace(base, kind="OBJECT", face=cartoon_face(obj), left_eye=None,
                            right_eye=None, mouth=None, description=desc))


def manual(base: AvatarSpec, eye1: tuple[float, float], eye2: tuple[float, float],
           mouth: tuple[float, float]) -> AvatarSpec:
    """Avatar colocado a mano a partir de tres clics: los dos ojos y la boca."""
    left, right = (eye1, eye2) if eye1[0] <= eye2[0] else (eye2, eye1)
    dist = max(math.hypot(right[0] - left[0], right[1] - left[1]), 0.02)
    eyes_y = (left[1] + right[1]) / 2
    drop = max(mouth[1] - eyes_y, dist * 0.4)
    face_w, face_h = dist / 0.36, drop / 0.35
    face = Box((left[0] + right[0]) / 2 - face_w / 2, eyes_y - face_h * 0.42, face_w, face_h)
    ew = dist * 0.55
    return replace(base, kind="FACE", face=face,
                   left_eye=Box.centered(left[0], left[1], ew, ew * 0.5),
                   right_eye=Box.centered(right[0], right[1], ew, ew * 0.5),
                   mouth=Box.centered(mouth[0], mouth[1], dist, dist * 0.28))


# ---------------------------------------------------------------------- colección
def default_root() -> Path:
    """Carpeta de los avatares del usuario."""
    if sys.platform.startswith("win"):
        base = Path(os.environ.get("APPDATA") or Path.home() / "AppData" / "Roaming")
    else:
        base = Path(os.environ.get("XDG_DATA_HOME") or Path.home() / ".local" / "share")
    return base / "web-book-archiver" / "avatares"


def plain(text: str) -> str:
    """Texto sin tildes (á → a, ñ → n)."""
    return "".join(c for c in unicodedata.normalize("NFD", text) if not unicodedata.combining(c))


def slug(name: str) -> str:
    s = re.sub(r"[^a-z0-9]+", "-", plain(name).lower()).strip("-")[:40]
    return s or "avatar"


@dataclass
class Entry:
    id: str
    folder: Path
    spec: AvatarSpec


INFINITO = "infinito:"


@dataclass
class AvatarStore:
    root: Path = field(default_factory=default_root)
    # Avatares de Infinito Avatares (el editor integrado los guarda aquí).
    infinito_root: Path | None = None

    def __post_init__(self) -> None:
        if self.infinito_root is None:
            self.infinito_root = muse.infinito_home(self.root) / "avatares"

    @property
    def _active_file(self) -> Path:
        return self.root / "activo.txt"

    def folder_of(self, ident: str) -> Path:
        if ident.startswith(INFINITO):
            return self.infinito_root / ident[len(INFINITO):]
        return self.root / ident

    def list(self) -> list[Entry]:
        out = []
        for base, prefix in ((self.root, ""), (self.infinito_root, INFINITO)):
            if base.is_dir():
                for d in sorted(base.iterdir()):
                    if d.is_dir() and (d / AVATAR_FILE).is_file():
                        spec = AvatarSpec.load(d)
                        if prefix and spec.muse is None:
                            continue
                        out.append(Entry(prefix + d.name, d, spec))
        return out

    def signature(self) -> tuple:
        """Cambia cuando se crea, borra o edita un avatar (para recargar la lista)."""
        sig = []
        for base in (self.root, self.infinito_root):
            if base.is_dir():
                for d in sorted(base.iterdir()):
                    m = d / AVATAR_FILE
                    if m.is_file():
                        sig.append((str(m), m.stat().st_mtime_ns))
        return tuple(sig)

    def active_id(self) -> str | None:
        try:
            ident = self._active_file.read_text(encoding="utf-8").strip()
        except OSError:
            return None
        return ident if ident and (self.folder_of(ident) / AVATAR_FILE).is_file() else None

    def active(self) -> Entry | None:
        ident = self.active_id()
        if not ident:
            return None
        folder = self.folder_of(ident)
        return Entry(ident, folder, AvatarSpec.load(folder))

    def set_active(self, ident: str | None) -> None:
        self.root.mkdir(parents=True, exist_ok=True)
        if ident is None:
            self._active_file.unlink(missing_ok=True)
        else:
            self._active_file.write_text(ident, encoding="utf-8")

    def new_dir(self, name: str) -> Path:
        self.root.mkdir(parents=True, exist_ok=True)
        base = slug(name)
        folder, n = self.root / base, 2
        while folder.exists():
            folder, n = self.root / f"{base}-{n}", n + 1
        folder.mkdir()
        return folder

    def save(self, folder: Path, spec: AvatarSpec) -> None:
        if spec.muse is not None:
            # El avatar.json es de Infinito: WBA solo guarda aparte su voz y su vista.
            save_voice(folder, spec.voice_json())
            return
        spec.save(folder)
        for f in folder.iterdir():
            if f.is_file() and f.name not in (AVATAR_FILE, spec.image) and not f.name.endswith(".tmp"):
                f.unlink(missing_ok=True)

    def delete(self, ident: str) -> None:
        import shutil

        shutil.rmtree(self.folder_of(ident), ignore_errors=True)
        if self.active_id() is None:
            self.set_active(None)

    def export(self, folder: Path, out) -> None:
        """Escribe el avatar de ``folder`` como .wbavatar (o .zip de Infinito si es animado)."""
        if load_pack(folder) is not None:
            muse.export_pack(folder, out)
            return
        spec = AvatarSpec.load(folder)
        with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
            z.writestr(AVATAR_FILE, json.dumps(spec.to_json(), ensure_ascii=False, indent=2))
            if spec.image and (folder / spec.image).is_file():
                z.write(folder / spec.image, spec.image)

    def import_(self, src) -> Entry:
        """Añade un .wbavatar o un paquete de Infinito Avatares (.zip) a la colección.

        De un paquete con varios avatares devuelve el primero (los demás quedan añadidos)."""
        if isinstance(src, (bytes, bytearray)):
            src = io.BytesIO(src)
        try:
            z = zipfile.ZipFile(src)
        except zipfile.BadZipFile as e:
            raise ValueError("No es un avatar de Web Book Archiver.") from e
        if muse.is_pack_zip(z):
            with z:
                folders = muse.import_zip(z, self.infinito_root)
            f = folders[0]
            return Entry(INFINITO + f.name, f, AvatarSpec.load(f))
        data: dict | None = None
        images: dict[str, bytes] = {}
        total = 0
        with z:
            for info in z.infolist():
                if info.is_dir():
                    continue
                if info.file_size > MAX_IMAGE_BYTES:
                    raise ValueError("El archivo es demasiado grande para ser un avatar.")
                total += info.file_size
                if total > MAX_IMAGE_BYTES + 1_000_000:
                    raise ValueError("El archivo es demasiado grande para ser un avatar.")
                name = info.filename.replace("\\", "/").rsplit("/", 1)[-1]
                if name == AVATAR_FILE:
                    data = json.loads(z.read(info).decode("utf-8"))
                elif name.rsplit(".", 1)[-1].lower() in IMAGE_EXT:
                    images[name] = z.read(info)
        if not isinstance(data, dict):
            raise ValueError("No es un avatar de Web Book Archiver (falta avatar.json).")
        spec = AvatarSpec.from_json(data)
        folder = self.new_dir(spec.name)
        img = images.get(spec.image.replace("\\", "/").rsplit("/", 1)[-1]) if spec.image else None
        if img is not None:
            ext = "".join(c for c in spec.image.rsplit(".", 1)[-1].lower() if c.isalnum())[:5]
            safe = f"imagen.{ext}"
            (folder / safe).write_bytes(img)
            spec = replace(spec, image=safe)
        else:
            spec = replace(spec, image=None)
        self.save(folder, spec)
        return Entry(folder.name, folder, spec)


# ---------------------------------------------------------------------- voz y boca
_LINK = re.compile(r"\[([^\]]+)]\([^)]*\)")
_URL = re.compile(r"https?://\S+")
_CODE = re.compile(r"```.*?```", re.S)
_MARKS = re.compile(r"[*_`#>|~]+")
_BULLET = re.compile(r"(?m)^\s*(?:[-•+]|\d+[.)])\s+")
_SPACES = re.compile(r"[ \t]+")


def speech_text(text: str) -> str:
    """Texto apto para leer en voz alta: sin Markdown, enlaces ni símbolos."""
    t = _CODE.sub(" ", text)
    t = _LINK.sub(r"\1", t)
    t = _URL.sub("enlace", t)
    t = _BULLET.sub("", t)
    t = _MARKS.sub("", t)
    t = _SPACES.sub(" ", t.replace("—", ", "))
    return "\n".join(line.strip() for line in t.splitlines()).strip()


_ABBR = {"p", "ej", "sr", "sra", "dr", "dra", "pág", "cap", "etc", "vs", "aprox", "núm", "ud", "uds", "fig"}


class SentenceChunker:
    """Junta trozos de texto y devuelve frases completas (igual que en Android)."""

    def __init__(self, min_chars: int = 24, max_chars: int = 280) -> None:
        self.min_chars, self.max_chars = min_chars, max_chars
        self.buf = ""

    def feed(self, piece: str) -> list[str]:
        self.buf += piece
        out = []
        while True:
            cut = self._next_cut()
            if cut is None:
                break
            s, self.buf = self.buf[:cut].strip(), self.buf[cut:]
            if s:
                out.append(s)
        return out

    def flush(self) -> list[str]:
        s, self.buf = self.buf.strip(), ""
        return [s] if s else []

    def _abbr(self, dot: int) -> bool:
        if self.buf[dot] != ".":
            return False
        s = dot - 1
        while s >= 0 and self.buf[s].isalpha():
            s -= 1
        word = self.buf[s + 1:dot].lower()
        return (1 <= len(word) <= 3 and word in _ABBR) or (len(word) == 1 and word.isalpha())

    def _next_cut(self) -> int | None:
        b = self.buf
        for i, c in enumerate(b):
            nxt = b[i + 1] if i + 1 < len(b) else ""
            if c == "\n" and nxt == "\n":
                return i + 2
            if c == "\n" and i >= self.min_chars:
                return i + 1
            if c in ".!?…:;" and nxt and nxt.isspace() and i + 1 >= self.min_chars and not self._abbr(i):
                return i + 1
            if i >= self.max_chars:
                comma, space = b.rfind(", ", 0, i + 1), b.rfind(" ", 0, i + 1)
                if comma > self.min_chars:
                    return comma + 1
                if space > self.min_chars:
                    return space + 1
                return i + 1
        return None


def sentences(text: str) -> list[str]:
    """Todo un texto dividido en frases."""
    c = SentenceChunker()
    return c.feed(text + "\n\n") + c.flush()


_SORRY = re.compile(r"\b(lo siento|perd[oó]n|no puedo|no s[eé]|lamentablemente|error|no se encuentra|no hay)\b", re.I)
_HAPPY = re.compile(r"\b(genial|perfecto|claro|excelente|me alegra|estupendo|buena pregunta|hola)\b", re.I)
_SURPRISE = re.compile(r"^¡?\s*(vaya|oh|guau|caramba|incre[ií]ble|sorprendente)\b", re.I)


def expression_of(sentence: str) -> str:
    """NEUTRAL, HAPPY, CURIOUS, SURPRISED o SORRY (THINKING lo pone la interfaz)."""
    s = sentence.strip()
    if _SORRY.search(s):
        return "SORRY"
    if _SURPRISE.search(s):
        return "SURPRISED"
    if s.endswith("?") or s.startswith("¿"):
        return "CURIOUS"
    if s.endswith("!") or _HAPPY.search(s):
        return "HAPPY"
    return "NEUTRAL"


MS_PER_CHAR = 68.0
REST = (0.0, 0.5)


def viseme(c: str) -> tuple[float, float]:
    """Forma de la boca de una letra: (apertura 0..1, anchura 0 redonda .. 1 estirada)."""
    c = c.lower()
    if c == "a":
        return (1.0, 0.6)
    if c == "e":
        return (0.65, 0.85)
    if c in "iy":
        return (0.4, 1.0)
    if c == "o":
        return (0.8, 0.25)
    if c == "u":
        return (0.5, 0.1)
    if c in "mbp":
        return (0.0, 0.5)
    if c in "fv":
        return (0.15, 0.7)
    if c in "lntdszcr":
        return (0.3, 0.7)
    if c in "gjkqxhñwç":
        return (0.35, 0.55)
    if c.isdigit():
        return (0.45, 0.6)
    return REST


def units(c: str) -> float:
    if c.isalnum():
        return 1.0
    if c in ",;:":
        return 3.0
    if c in ".?!…":
        return 5.0
    return 0.5


def duration_ms(text: str, rate: float = 1.0) -> float:
    return sum(units(c) for c in text) * MS_PER_CHAR / max(rate, 0.1)


class MouthTrack:
    """Forma de la boca en cada instante para un texto que empieza a sonar en ``start`` (ms)."""

    def __init__(self, text: str, start: float, rate: float = 1.0, ms_per_char: float = MS_PER_CHAR) -> None:
        self.start = start
        per = ms_per_char / max(rate, 0.1)
        self.times: list[float] = []
        self.shapes: list[tuple[float, float]] = []
        acc = 0.0
        for c in plain(text):
            self.times.append(acc)
            self.shapes.append(viseme(c))
            acc += units(c) * per
        self.duration = acc

    def at(self, now: float) -> tuple[float, float]:
        e = now - self.start
        if not self.shapes or e < 0 or e >= self.duration:
            return REST
        i = max(0, min(bisect_right(self.times, e) - 1, len(self.shapes) - 1))
        a = self.shapes[i]
        t_next = self.times[i + 1] if i + 1 < len(self.times) else self.duration
        b = self.shapes[i + 1] if i + 1 < len(self.shapes) else REST
        f = min(max((e - self.times[i]) / max(t_next - self.times[i], 1.0), 0.0), 1.0)
        k = f * f * (3 - 2 * f)
        return (a[0] + (b[0] - a[0]) * k, a[1] + (b[1] - a[1]) * k)


# ---------------------------------------------------------------------- libros
def epub_chapters(path: Path) -> list[tuple[str, str]]:
    """Capítulos de un EPUB como (título, texto), en orden de lectura."""
    import warnings

    from bs4 import BeautifulSoup, XMLParsedAsHTMLWarning
    from ebooklib import ITEM_DOCUMENT, epub

    warnings.filterwarnings("ignore", category=XMLParsedAsHTMLWarning)

    book = epub.read_epub(str(path), options={"ignore_ncx": True})
    out: list[tuple[str, str]] = []
    for idref, _linear in book.spine:
        item = book.get_item_with_id(idref)
        if item is None or item.get_type() != ITEM_DOCUMENT:
            continue
        soup = BeautifulSoup(item.get_content(), "lxml")
        for tag in soup(["script", "style", "nav"]):
            tag.decompose()
        heading = soup.find(["h1", "h2", "h3", "title"])
        title = heading.get_text(" ", strip=True) if heading else item.get_name()
        blocks = [el.get_text(" ", strip=True) for el in soup.find_all(["h1", "h2", "h3", "h4", "p", "li", "blockquote", "figcaption", "td"])]
        text = "\n\n".join(b for b in blocks if b)
        if len(text) >= 20:
            out.append((title[:120], text))
    return out
