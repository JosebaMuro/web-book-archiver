"""Lanza la CLI en un proceso aparte para las interfaces gráfica (GUI) y de terminal (TUI).

Las dos interfaces solo arman los argumentos y leen la salida línea a línea: el
rastreo, Chromium y WeasyPrint corren en otro proceso, así un fallo no cierra la
ventana y «Detener» guarda el progreso igual que Ctrl+C en la consola.
"""

from __future__ import annotations

import os
import subprocess
import sys
import tempfile
import threading
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable
from urllib.parse import urlparse

from .urls import ensure_scheme, slugify


def default_output_root() -> Path:
    """Carpeta base donde se guardan los archivos: Documentos/Web Book Archiver."""
    home = Path.home()
    for name in ("Documents", "Documentos"):
        if (home / name).is_dir():
            return home / name / "Web Book Archiver"
    return home / "Web Book Archiver"


def output_dir_for(root: str | Path, url: str) -> Path:
    """Subcarpeta por dominio dentro de la carpeta base (permite reanudar cada sitio)."""
    host = urlparse(ensure_scheme(url)).netloc or "dominio"
    return Path(root).expanduser() / slugify(host)


@dataclass
class Options:
    url: str = ""
    output_root: str = ""
    title: str = ""
    max_pages: int = 25
    max_depth: int = 4
    whole_domain: bool = False
    prefix: str = ""
    delay: float = 0.8
    engine: str = "auto"
    formats: set[str] = field(default_factory=lambda: {"epub", "pdf"})
    subdomains: bool = False
    no_av: bool = False
    restart: bool = False
    insecure: bool = False
    volume_mb: float = 500
    index_order: bool = True
    free_work: bool = True  # borrar media/ y el estado al terminar cada volumen

    def output_dir(self) -> Path:
        return output_dir_for(self.output_root or default_output_root(), self.url)

    def to_args(self, stop_file: str | None = None) -> list[str]:
        args = [ensure_scheme(self.url.strip()), "-o", str(self.output_dir())]
        if self.whole_domain:
            args.append("--whole-domain")
        else:
            args += ["-n", str(self.max_pages), "--max-depth", str(self.max_depth)]
        args += ["-d", str(self.delay), "--engine", self.engine,
                 "--format", ",".join(sorted(self.formats or {"epub", "pdf"})),
                 "--volume-mb", f"{max(0.0, self.volume_mb):g}",
                 "--order", "index" if self.index_order else "crawl"]
        if self.title.strip():
            args += ["--title", self.title.strip()]
        if self.prefix.strip():
            args += ["--prefix", self.prefix.strip()]
        for flag, on in (("--subdomains", self.subdomains), ("--no-av", self.no_av),
                         ("--no-resume", self.restart), ("--insecure", self.insecure),
                         ("--conservar-trabajo", not self.free_work)):
            if on:
                args.append(flag)
        if stop_file:
            args += ["--stop-file", stop_file]
        return args


def cli_command() -> list[str]:
    """Orden que ejecuta la CLI de este mismo programa."""
    if getattr(sys, "frozen", False):
        exe = Path(sys.executable)
        if sys.platform.startswith("win"):
            console = exe.with_name("web-book-archiver.exe")
            if console.exists():
                return [str(console)]
        return [str(exe)]
    return [sys.executable, "-m", "src"]


class CliRun:
    """Un proceso de la CLI con su salida enviada a ``on_line`` y su fin a ``on_exit``."""

    def __init__(self, args: list[str], on_line: Callable[[str], None],
                 on_exit: Callable[[int], None], *, stoppable: bool = True) -> None:
        self.on_line = on_line
        self.on_exit = on_exit
        self.stop_file: str | None = None
        if stoppable:
            fd, self.stop_file = tempfile.mkstemp(prefix="wba-stop-", suffix=".flag")
            os.close(fd)
            os.unlink(self.stop_file)
            args = args + ["--stop-file", self.stop_file]
        env = dict(os.environ, PYTHONIOENCODING="utf-8", PYTHONUTF8="1", PYTHONUNBUFFERED="1")
        if getattr(sys, "frozen", False) and not sys.platform.startswith("win"):
            # El cargador de PyInstaller vuelve a poner sus librerías; el hijo debe partir limpio.
            for var in ("LD_LIBRARY_PATH",):
                orig = env.get(var + "_ORIG")
                if orig is not None:
                    env[var] = orig
                else:
                    env.pop(var, None)
        flags = 0
        if sys.platform.startswith("win"):
            flags = subprocess.CREATE_NO_WINDOW  # type: ignore[attr-defined]
        self.proc = subprocess.Popen(
            cli_command() + args, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            stdin=subprocess.DEVNULL, env=env, creationflags=flags,
        )
        self._stop_requested = False
        threading.Thread(target=self._pump, daemon=True).start()

    def _pump(self) -> None:
        assert self.proc.stdout is not None
        for raw in iter(self.proc.stdout.readline, b""):
            self.on_line(raw.decode("utf-8", errors="replace").rstrip("\r\n"))
        code = self.proc.wait()
        if self.stop_file:
            try:
                os.unlink(self.stop_file)
            except OSError:
                pass
        self.on_exit(code)

    @property
    def running(self) -> bool:
        return self.proc.poll() is None

    def stop(self) -> bool:
        """Primera vez: pide parar al acabar la página actual (guarda el progreso y
        encuaderna lo descargado). Segunda vez: termina el proceso. Devuelve True si
        se ha forzado."""
        if not self.running:
            return False
        if not self._stop_requested and self.stop_file:
            self._stop_requested = True
            Path(self.stop_file).write_text("stop", encoding="utf-8")
            return False
        self.proc.kill()
        return True


def open_path(path: str | Path) -> None:
    """Abre una carpeta o un archivo con la aplicación del sistema."""
    path = str(path)
    if sys.platform.startswith("win"):
        os.startfile(path)  # type: ignore[attr-defined]
        return
    env = dict(os.environ)
    if getattr(sys, "frozen", False):
        orig = env.get("LD_LIBRARY_PATH_ORIG")
        if orig is not None:
            env["LD_LIBRARY_PATH"] = orig
        else:
            env.pop("LD_LIBRARY_PATH", None)
    opener = "open" if sys.platform == "darwin" else "xdg-open"
    subprocess.Popen([opener, path], env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def manual_pdf() -> Path | None:
    """Ruta del manual en PDF incluido (paquete) o del repositorio."""
    base = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent.parent))
    pdf = base / "docs" / "pdf" / "Manual_de_usuario.pdf"
    return pdf if pdf.exists() else None
