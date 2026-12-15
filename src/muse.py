"""Avatares animados de Infinito Avatares (formato «muse-avatar»), dentro de WBA.

Infinito Avatares (github.com/JosebaMuro/9000-tokens, MIT) crea avatares como
los de Meta Muse: una imagen fija y un clip animado por cada estado del
asistente (en reposo, pensando, creando algo, ¡hecho!…), más estados propios
(escenas y estados de ánimo con palabras clave). WBA lleva dentro su versión
ligera (sin FreeLLMAPI): el editor se abre en el navegador y guarda los avatares
en ``<datos de WBA>/infinito/avatares``, donde el avatar lector los encuentra.

Paquete en disco (igual que en Infinito)::

    avatar.json                 {"format": "muse-avatar", "name", "still", "states", "dark", "custom_states"}
    avatar.png | avatar.webp
    animations/<estado>.(mp4|gif|webm|webp)
    wba-voz.json                (solo WBA: voz, velocidad, tono y vista)
"""

from __future__ import annotations

import io
import json
import os
import re
import secrets
import shutil
import socket
import subprocess
import sys
import time
import unicodedata
import zipfile
from dataclasses import dataclass, field
from pathlib import Path, PurePosixPath

FORMAT = "muse-avatar"
MANIFEST = "avatar.json"
VOICE_FILE = "wba-voz.json"

# Estados de Muse, en su orden, y qué clip se usa si falta uno (como en Infinito).
STATES = ("waking", "idle", "connecting", "working", "waiting_for_subagents", "making_something", "milestone_level_up")
FALLBACK = {
    "connecting": "idle",
    "waking": "idle",
    "waiting_for_subagents": "working",
    "working": "idle",
    "making_something": "working",
    "milestone_level_up": "idle",
}
# Estados que se ven una vez y vuelven al de fondo.
ONCE = {"waking", "milestone_level_up"}
LABELS = {
    "waking": "Despertando", "idle": "En reposo", "connecting": "Conectando", "working": "Pensando",
    "waiting_for_subagents": "Esperando", "making_something": "Creando algo", "milestone_level_up": "¡Hecho!",
}

IMAGE_EXT = {".webp", ".png", ".jpg", ".jpeg", ".gif"}
CLIP_EXT = {".mp4", ".webm", ".m4v", ".mov", ".gif", ".webp"}
VIDEO_EXT = {".mp4", ".webm", ".m4v", ".mov"}
MAX_FILE = 200_000_000
MAX_TOTAL = 1_000_000_000


# ---------------------------------------------------------------------- datos
@dataclass(frozen=True)
class CustomState:
    id: str
    name: str
    kind: str = ""
    triggers: tuple[str, ...] = ()
    clip: str | None = None


@dataclass(frozen=True)
class MusePack:
    name: str
    still: str | None = None
    states: dict = field(default_factory=dict)
    dark: dict = field(default_factory=dict)
    custom: tuple[CustomState, ...] = ()

    def clip(self, state: str, dark: bool = False) -> str | None:
        """Clip de un estado (``x-<id>`` para los propios), con los respaldos de Muse."""
        if state.startswith("x-"):
            cs = next((c for c in self.custom if c.id == state[2:]), None)
            if cs is not None and cs.clip:
                return cs.clip
            state = "idle"
        s, n = state, 0
        while s and n < 6:
            if dark and self.dark.get(s):
                return self.dark[s]
            if self.states.get(s):
                return self.states[s]
            s, n = FALLBACK.get(s, ""), n + 1
        return None

    def mood_for(self, text: str) -> str | None:
        """Estado propio (``x-<id>``) cuyas palabras clave aparecen en el texto."""
        words = set(re.findall(r"[a-z0-9]+", _plain(text).lower()))
        low = _plain(text).lower()
        for cs in self.custom:
            if not cs.clip:
                continue
            for t in cs.triggers:
                t = _plain(t).lower().strip()
                if t and ((" " in t and t in low) or t in words):
                    return "x-" + cs.id
        return None


def _plain(s: str) -> str:
    return "".join(c for c in unicodedata.normalize("NFD", s) if not unicodedata.combining(c))


def _safe_rel(rel: object) -> str | None:
    """Ruta relativa limpia dentro de la carpeta del avatar (nunca sale de ella)."""
    if not isinstance(rel, str) or not rel:
        return None
    p = PurePosixPath(rel.replace("\\", "/"))
    if p.is_absolute() or any(part in ("..", "") for part in p.parts) or ":" in rel:
        return None
    return str(p)


def load_pack(folder: Path) -> MusePack | None:
    """Lee el avatar.json de Infinito (None si no es un paquete muse-avatar)."""
    try:
        d = json.loads((folder / MANIFEST).read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    if not isinstance(d, dict) or d.get("format") != FORMAT:
        return None

    def existing(rel) -> str | None:
        r = _safe_rel(rel)
        return r if r and (folder / r).is_file() else None

    def states(m) -> dict:
        if not isinstance(m, dict):
            return {}
        out = {}
        for s, rel in m.items():
            r = existing(rel)
            if s in STATES and r:
                out[s] = r
        return out

    custom = []
    for c in d.get("custom_states") or []:
        if not isinstance(c, dict) or not re.fullmatch(r"[a-z0-9][a-z0-9-]{0,40}", str(c.get("id", ""))):
            continue
        trig = tuple(str(t) for t in (c.get("triggers") or []) if isinstance(t, str) and t.strip())
        custom.append(CustomState(str(c["id"]), str(c.get("name") or c["id"]), str(c.get("kind") or ""),
                                  trig, existing(c.get("clip"))))
    return MusePack(name=str(d.get("name") or folder.name).strip() or folder.name,
                    still=existing(d.get("still")), states=states(d.get("states")),
                    dark=states(d.get("dark")), custom=tuple(custom))


def load_voice(folder: Path) -> dict:
    try:
        d = json.loads((folder / VOICE_FILE).read_text(encoding="utf-8"))
        return d if isinstance(d, dict) else {}
    except (OSError, ValueError):
        return {}


def save_voice(folder: Path, data: dict) -> None:
    tmp = folder / (VOICE_FILE + ".tmp")
    tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
    os.replace(tmp, folder / VOICE_FILE)


# ---------------------------------------------------------------------- importar
def states_from_name(name: str) -> tuple[list[str], bool]:
    """Estados que nombra un archivo: «idle.mp4», «making-something.mp4», «working_dark.mp4»…"""
    n = re.sub(r"[^a-z0-9]+", "_", PurePosixPath(name).stem.lower())
    words = set(n.split("_"))
    dark = bool(words & {"dark", "night", "oscuro"})

    def has(*ws: str) -> bool:
        return any(w in words or (len(w) > 6 and w in n) for w in ws)

    out: list[str] = []
    rules = [
        ("milestone_level_up", ("milestone", "levelup", "level_up", "celebrate", "celebration", "logro")),
        ("making_something", ("making", "something", "creating", "creando", "making_something")),
        ("working", ("working", "thinking", "pensando", "trabajando")),
        ("waiting_for_subagents", ("waiting", "subagents", "subagent", "esperando")),
        ("waking", ("waking", "wake", "wakeup", "despertando", "intro")),
        ("connecting", ("connecting", "conectando")),
        ("idle", ("idle", "reposo", "loop", "default")),
    ]
    for state, ws in rules:
        if has(*ws) or (state == "milestone_level_up" and {"level", "up"} <= words):
            out.append(state)
    return out, dark


def _group_key(rel: str) -> str:
    parent = PurePosixPath(rel).parent
    if str(parent) == ".":
        return ""
    if parent.name.lower() in ("animations", "animaciones", "states", "estados", "clips", "videos", "vídeos", "dark", "oscuro"):
        return "" if str(parent.parent) == "." else str(parent.parent)
    return str(parent)


def is_pack_zip(z: zipfile.ZipFile) -> bool:
    """¿Es un paquete de Infinito/Muse (no un .wbavatar)?"""
    for info in z.infolist():
        name = info.filename.replace("\\", "/")
        base = name.rsplit("/", 1)[-1]
        if base == MANIFEST:
            try:
                if json.loads(z.read(info).decode("utf-8")).get("format") == FORMAT:
                    return True
            except (ValueError, UnicodeDecodeError, AttributeError):
                pass
        elif PurePosixPath(base).suffix.lower() in VIDEO_EXT:
            return True
    return False


def new_id(root: Path, name: str) -> str:
    base = re.sub(r"[^a-z0-9]+", "-", _plain(name).lower()).strip("-")[:40] or "avatar"
    ident, n = base, 2
    while (root / ident).exists():
        ident, n = f"{base}-{n}", n + 1
    return ident


def import_zip(z: zipfile.ZipFile, root: Path, name: str = "") -> list[Path]:
    """Copia los avatares de un ZIP (uno por carpeta) a ``root``; devuelve sus carpetas."""
    groups: dict[str, list[zipfile.ZipInfo]] = {}
    total = 0
    for info in z.infolist():
        rel = _safe_rel(info.filename)
        if info.is_dir() or rel is None:
            continue
        base = rel.rsplit("/", 1)[-1]
        if base.startswith(".") or "__MACOSX" in rel:
            continue
        ext = PurePosixPath(base).suffix.lower()
        if base != MANIFEST and ext not in IMAGE_EXT and ext not in CLIP_EXT:
            continue
        if info.file_size > MAX_FILE:
            raise ValueError(f"{base} es demasiado grande para un avatar.")
        total += info.file_size
        if total > MAX_TOTAL:
            raise ValueError("El paquete es demasiado grande.")
        groups.setdefault(_group_key(rel), []).append(info)
    out, errors = [], []
    for key in sorted(groups):
        n = name if name and len(groups) == 1 else (PurePosixPath(key).name if key else name) or "Avatar"
        try:
            out.append(_import_group(z, groups[key], key, n, root))
        except ValueError as e:
            errors.append(f"{key}: {e}" if key else str(e))
    if not out:
        raise ValueError("; ".join(errors) or "No encontré imágenes ni clips de avatar (.webp, .png, .gif, .mp4…).")
    return out


def _import_group(z: zipfile.ZipFile, infos: list[zipfile.ZipInfo], prefix: str, name: str, root: Path) -> Path:
    def rel(info: zipfile.ZipInfo) -> str:
        r = _safe_rel(info.filename) or ""
        return r[len(prefix) + 1:] if prefix and r.startswith(prefix + "/") else r

    by_rel = {rel(i): i for i in infos}
    still: str | None = None
    states: dict[str, str] = {}
    dark: dict[str, str] = {}
    custom: list[dict] = []
    man = None
    if MANIFEST in by_rel:
        try:
            m = json.loads(z.read(by_rel[MANIFEST]).decode("utf-8"))
            man = m if isinstance(m, dict) and m.get("format") == FORMAT else None
        except (ValueError, UnicodeDecodeError):
            man = None
    if man is not None:
        name = str(man.get("name") or name)
        still = _safe_rel(man.get("still")) if _safe_rel(man.get("still")) in by_rel else None
        for src, dst in ((man.get("states"), states), (man.get("dark"), dark)):
            for s, r in (src or {}).items() if isinstance(src, dict) else ():
                if s in STATES and _safe_rel(r) in by_rel:
                    dst[s] = _safe_rel(r)
        for c in man.get("custom_states") or []:
            if isinstance(c, dict) and re.fullmatch(r"[a-z0-9][a-z0-9-]{0,40}", str(c.get("id", ""))):
                c = dict(c)
                c["clip"] = _safe_rel(c.get("clip")) if _safe_rel(c.get("clip")) in by_rel else None
                c["pose"] = _safe_rel(c.get("pose")) if _safe_rel(c.get("pose")) in by_rel else None
                custom.append(c)
    else:
        stills, unnamed = [], []
        for r in sorted(by_rel):
            if r == MANIFEST:
                continue
            ext = PurePosixPath(r).suffix.lower()
            found, is_dark = states_from_name(r)
            in_clips = "/" in r
            if not found:
                if ext in IMAGE_EXT and ext != ".gif" and not in_clips:
                    stills.append(r)
                elif ext in CLIP_EXT:
                    unnamed.append(r)
                continue
            if ext in {".png", ".jpg", ".jpeg"} and not in_clips:
                stills.append(r)
                continue
            for s in found:
                m = dark if is_dark else states
                if s not in m or len(r) < len(m[s]):
                    m[s] = r
        for r in stills:
            if any(w in PurePosixPath(r).name.lower() for w in ("avatar", "main", "still", "portrait")):
                still = r
                break
        if still is None and stills:
            still = stills[0]
        for r in unnamed:
            for s in ("idle", "working", "making_something", "milestone_level_up", "waking"):
                if s not in states:
                    states[s] = r
                    break
    if still is None and not states:
        raise ValueError("no tiene imagen ni clips")

    root.mkdir(parents=True, exist_ok=True)
    ident = new_id(root, name)
    folder = root / ident
    (folder / "animations").mkdir(parents=True)
    copied: dict[str, str] = {}

    def put(src: str, dst: str) -> str:
        if src in copied:
            return copied[src]
        dst += PurePosixPath(src).suffix.lower()
        target = folder / dst
        target.parent.mkdir(parents=True, exist_ok=True)
        with z.open(by_rel[src]) as fin, open(target, "wb") as fout:
            shutil.copyfileobj(fin, fout, 1 << 20)
        copied[src] = dst
        return dst

    try:
        manifest = {"format": FORMAT, "version": 1, "id": ident, "name": name,
                    "states": {}, "source": "importado en Web Book Archiver",
                    "created": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}
        if still:
            manifest["still"] = put(still, "avatar")
        for s, r in states.items():
            manifest["states"][s] = put(r, "animations/" + s.replace("_", "-"))
        if dark:
            manifest["dark"] = {s: put(r, "animations/" + s.replace("_", "-") + "-dark") for s, r in dark.items()}
        for c in custom:
            if c.get("clip"):
                c["clip"] = put(c["clip"], "animations/x-" + c["id"])
            if c.get("pose"):
                c["pose"] = put(c["pose"], "poses/" + c["id"])
        if custom:
            manifest["custom_states"] = [{k: v for k, v in c.items() if v is not None} for c in custom]
        (folder / MANIFEST).write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    except BaseException:
        shutil.rmtree(folder, ignore_errors=True)
        raise
    return folder


def export_pack(folder: Path, out) -> None:
    """Escribe el avatar como .zip de Infinito/Muse (lo importan Infinito y WBA)."""
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        for f in sorted(folder.rglob("*")):
            if f.is_file() and not f.name.endswith(".tmp"):
                z.write(f, f.relative_to(folder).as_posix())


# ---------------------------------------------------------------------- editor integrado
def infinito_home(avatars_root: Path | None = None) -> Path:
    """Carpeta de configuración del Infinito Avatares integrado (INFINITO_HOME)."""
    if avatars_root is None:
        from .avatar import default_root

        avatars_root = default_root()
    return avatars_root.parent / "infinito"


def editor_name() -> str:
    return "infinito-avatares.exe" if sys.platform.startswith("win") else "infinito-avatares"


def find_editor() -> Path | None:
    """El binario de Infinito Avatares que va dentro de WBA (o uno instalado)."""
    env = os.environ.get("WBA_INFINITO")
    cands = [Path(env)] if env else []
    name = editor_name()
    base = getattr(sys, "_MEIPASS", None)
    if base:
        cands.append(Path(base) / "infinito" / name)
    cands.append(Path(sys.executable).resolve().parent / "infinito" / name)
    cands.append(Path(__file__).resolve().parent.parent / "packaging" / "infinito" / name)
    for c in cands:
        if c.is_file():
            return c
    found = shutil.which("infinito-avatares")
    return Path(found) if found else None


def _free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class Editor:
    """Proceso del editor de Infinito Avatares (servidor local en 127.0.0.1)."""

    def __init__(self, home: Path, exe: Path | None = None, bridge=None) -> None:
        self.home = home
        self.exe = exe or find_editor()
        # Puente de imágenes (images.ImageBridge): hace de FreeLLMAPI para las poses con IA.
        self.bridge = bridge
        self.proc: subprocess.Popen | None = None
        self.url = ""

    @property
    def running(self) -> bool:
        return self.proc is not None and self.proc.poll() is None

    def start(self, timeout: float = 15.0) -> str:
        """Arranca el editor (si no lo estaba) y devuelve su URL."""
        if self.running:
            return self.url
        if self.exe is None:
            raise FileNotFoundError("Infinito Avatares no está en este paquete.")
        port, token = _free_port(), secrets.token_hex(16)
        (self.home / "archivos").mkdir(parents=True, exist_ok=True)
        if self.bridge is not None:
            self.bridge.start()
            self._write_config(f"http://127.0.0.1:{self.bridge.port}", self.bridge.key)
        env = dict(os.environ, INFINITO_HOME=str(self.home), INFINITO_DATA=str(self.home / "datos"),
                   INFINITO_FILES=str(self.home / "archivos"), INFINITO_GUI_PORT=str(port),
                   INFINITO_GUI_TOKEN=token)
        flags = 0x08000000 if sys.platform.startswith("win") else 0  # CREATE_NO_WINDOW
        self.proc = subprocess.Popen([str(self.exe), "avatares", "--no-open"], env=env, cwd=str(self.home),
                                     stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                     stderr=subprocess.DEVNULL, creationflags=flags)
        self.url = f"http://127.0.0.1:{port}/app/#t={token}&editor=1"
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            if self.proc.poll() is not None:
                raise RuntimeError(f"Infinito Avatares se cerró al arrancar (código {self.proc.returncode}).")
            try:
                with socket.create_connection(("127.0.0.1", port), timeout=0.5):
                    return self.url
            except OSError:
                time.sleep(0.2)
        self.stop()
        raise TimeoutError("Infinito Avatares no respondió a tiempo.")

    def _write_config(self, url: str, key: str) -> None:
        """config.json de Infinito: su «FreeLLMAPI» es el puente de imágenes de WBA."""
        f = self.home / "config.json"
        try:
            cfg = json.loads(f.read_text(encoding="utf-8"))
            if not isinstance(cfg, dict):
                cfg = {}
        except (OSError, ValueError):
            cfg = {}
        cfg["freellmapi"] = {"id": "freellmapi", "name": "IA de Web Book Archiver", "url": url, "api_key": key, "dashboard": ""}
        cfg["freellmapi_manual"] = True
        f.write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")

    def stop(self) -> None:
        if self.bridge is not None:
            self.bridge.stop()
        if self.proc is not None and self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=3)
            except subprocess.TimeoutExpired:
                self.proc.kill()
        self.proc = None


_SHARED: Editor | None = None


def local_engine(avatars_root: Path):
    """Motor local de imágenes (stable-diffusion.cpp), si este paquete lo lleva."""
    try:
        from .images import ImageSettings
        from .sdlocal import LocalChain, LocalSD
    except ImportError:
        return None
    return LocalChain(lambda: ImageSettings.load(avatars_root), LocalSD(avatars_root.parent / "modelos-imagen"))


def shared_editor(avatars_root: Path) -> Editor:
    """El Infinito Avatares integrado, con su puente de imágenes (uno por proceso; se cierra al salir)."""
    global _SHARED
    if _SHARED is None:
        import atexit

        from .images import ImageBridge, ImageRouter, ImageSettings

        bridge = ImageBridge(ImageRouter(lambda: ImageSettings.load(avatars_root), local_engine(avatars_root)))
        _SHARED = Editor(infinito_home(avatars_root), bridge=bridge)
        atexit.register(_SHARED.stop)
    return _SHARED


def open_editor(editor: Editor) -> str:
    """Arranca el editor y lo abre en el navegador."""
    import webbrowser

    url = editor.start()
    webbrowser.open(url)
    return url


def zip_from(src) -> zipfile.ZipFile:
    if isinstance(src, (bytes, bytearray)):
        src = io.BytesIO(src)
    return zipfile.ZipFile(src)
