#!/usr/bin/env python3
"""Punto de entrada de Web Book Archiver.

- Con argumentos: línea de comandos (ver ``src/cli.py``); ``--gui`` abre la ventana y
  ``--tui`` la interfaz de terminal.
- Sin argumentos con doble clic (Windows) o desde el menú/escritorio: interfaz gráfica.
- ``web-book-archiver-gui.exe`` (Windows, sin consola): siempre la interfaz gráfica.
"""

import os
import sys


def _argv() -> list[str]:
    argv = sys.argv[1:]
    exe = os.path.splitext(os.path.basename(sys.executable))[0].lower()
    if getattr(sys, "frozen", False) and exe.endswith("-gui"):
        return ["--gui"]
    if argv:
        return argv
    from src.launch import gui_available, hide_own_console, launched_alone_on_windows
    if launched_alone_on_windows():
        hide_own_console()
        return ["--gui"]
    interactive = sys.stdin is not None and sys.stdin.isatty()
    if not interactive and not sys.platform.startswith("win") and gui_available():
        return ["--gui"]  # abierto desde el menú o el gestor de archivos
    return argv


if __name__ == "__main__":
    from src.cli import main
    sys.exit(main(_argv()))
