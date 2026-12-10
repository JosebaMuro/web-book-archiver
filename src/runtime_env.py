"""Ajustes de entorno para los ejecutables empaquetados (PyInstaller).

En sistemas mínimos (contenedores, instalaciones sin escritorio) puede no haber
ninguna fuente instalada, y Pango/WeasyPrint falla al generar el PDF. Los paquetes
incluyen DejaVu; aquí se genera un ``fonts.conf`` que añade esa carpeta a las
fuentes del sistema sin sustituirlas.
"""

from __future__ import annotations

import os
import sys
import tempfile
from pathlib import Path
from xml.sax.saxutils import escape

FONTS_CONF_TEMPLATE = """<?xml version="1.0"?>
<!DOCTYPE fontconfig SYSTEM "urn:fontconfig:fonts.dtd">
<fontconfig>
  <include ignore_missing="yes">{system_conf}</include>
  <dir>{bundled}</dir>
  {extra_dirs}
  <cachedir>{cache}</cachedir>
</fontconfig>
"""


def bundle_dir() -> Path | None:
    base = getattr(sys, "_MEIPASS", None)
    return Path(base) if base else None


def _cache_root() -> Path:
    if sys.platform.startswith("win"):
        root = os.environ.get("LOCALAPPDATA") or tempfile.gettempdir()
    else:
        root = os.environ.get("XDG_CACHE_HOME") or os.path.expanduser("~/.cache")
    return Path(root) / "web-book-archiver"


def configure_fonts() -> None:
    """Configura fontconfig para usar las fuentes incluidas en el paquete."""
    if os.environ.get("FONTCONFIG_FILE"):
        return
    base = bundle_dir()
    if base is None:
        return
    fonts = base / "fonts"
    if not fonts.is_dir():
        return
    if sys.platform.startswith("win"):
        system_conf = str(base / "etc" / "fonts" / "fonts.conf")
        extra = "<dir>WINDOWSFONTDIR</dir>"
    else:
        system_conf = "/etc/fonts/fonts.conf"
        extra = ("<dir>/usr/share/fonts</dir><dir>/usr/local/share/fonts</dir>"
                 "<dir prefix=\"xdg\">fonts</dir>")
    try:
        cache = _cache_root()
        (cache / "fontconfig").mkdir(parents=True, exist_ok=True)
        conf_path = cache / "fonts.conf"
        conf = FONTS_CONF_TEMPLATE.format(
            system_conf=escape(system_conf), bundled=escape(str(fonts)),
            extra_dirs=extra, cache=escape(str(cache / "fontconfig")),
        )
        if not conf_path.exists() or conf_path.read_text(encoding="utf-8") != conf:
            conf_path.write_text(conf, encoding="utf-8")
        os.environ["FONTCONFIG_FILE"] = str(conf_path)
    except OSError:
        pass  # sin caché escribible: se usa la configuración del sistema


def restore_child_library_path() -> None:
    """Evita que los procesos hijos (Chromium, driver de Playwright) hereden las
    librerías incluidas en el paquete.

    El cargador de PyInstaller en Linux antepone su carpeta interna a
    ``LD_LIBRARY_PATH``; Chromium cargaría entonces nuestras versiones de
    fontconfig/harfbuzz y se cerraría al arrancar. El proceso actual no se ve
    afectado: glibc solo lee esa variable al iniciarse.
    """
    if bundle_dir() is None or sys.platform.startswith("win"):
        return
    for var in ("LD_LIBRARY_PATH", "DYLD_LIBRARY_PATH"):
        orig = os.environ.get(var + "_ORIG")
        if orig is not None:
            os.environ[var] = orig
        else:
            os.environ.pop(var, None)


def configure_browsers() -> None:
    """Guarda Chromium en una carpeta fija también en los ejecutables empaquetados.

    Playwright, dentro de PyInstaller, busca los navegadores en su propia carpeta del
    paquete (``PLAYWRIGHT_BROWSERS_PATH=0``). En el ``.exe`` único esa carpeta es temporal
    y se borra al salir: ``--install-browser`` se perdía y luego no se encontraba Chromium.
    """
    if bundle_dir() is None:
        return
    current = os.environ.get("PLAYWRIGHT_BROWSERS_PATH")
    if current and current != "0":
        return
    bundled = bundle_dir() / "playwright" / "driver" / "package" / ".local-browsers"
    if not getattr(sys, "_MEIPASS", "").startswith(tempfile.gettempdir()) and bundled.is_dir() and any(bundled.iterdir()):
        return  # instalación antigua dentro de la carpeta del programa: se sigue usando
    if sys.platform.startswith("win"):
        root = os.environ.get("LOCALAPPDATA") or os.path.expanduser("~")
        path = os.path.join(root, "ms-playwright")
    elif sys.platform == "darwin":
        path = os.path.expanduser("~/Library/Caches/ms-playwright")
    else:
        path = os.path.join(os.environ.get("XDG_CACHE_HOME") or os.path.expanduser("~/.cache"), "ms-playwright")
    os.environ["PLAYWRIGHT_BROWSERS_PATH"] = path
