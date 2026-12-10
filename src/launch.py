"""Arranque de las interfaces gráfica (GUI) y de terminal (TUI)."""

from __future__ import annotations

import os
import sys


def _say(msg: str) -> None:
    if sys.stderr is not None:
        try:
            print(msg, file=sys.stderr, flush=True)
        except Exception:
            pass


def hide_own_console() -> None:
    """Windows: si la consola la creó este programa (doble clic en el .exe), se
    oculta y se suelta para que solo quede la ventana."""
    if not sys.platform.startswith("win"):
        return
    try:
        import ctypes
        k32 = ctypes.windll.kernel32  # type: ignore[attr-defined]
        hwnd = k32.GetConsoleWindow()
        if hwnd:
            ctypes.windll.user32.ShowWindow(hwnd, 0)  # type: ignore[attr-defined]
            k32.FreeConsole()
    except Exception:
        pass


def launched_alone_on_windows() -> bool:
    """True si el .exe de consola se abrió con doble clic (nadie más usa su consola)."""
    if not (sys.platform.startswith("win") and getattr(sys, "frozen", False)):
        return False
    try:
        import ctypes
        buf = (ctypes.c_uint * 8)()
        n = ctypes.windll.kernel32.GetConsoleProcessList(buf, 8)  # type: ignore[attr-defined]
    except Exception:
        return False
    # En el .exe único hay dos procesos (cargador y Python); en la carpeta, uno.
    onefile = os.path.dirname(os.path.abspath(sys.executable)) != os.path.abspath(getattr(sys, "_MEIPASS", ""))
    return 0 < n <= (2 if onefile else 1)


def gui_available() -> bool:
    if sys.platform.startswith("win") or sys.platform == "darwin":
        return True
    return bool(os.environ.get("DISPLAY") or os.environ.get("WAYLAND_DISPLAY"))


def run_interface(kind: str) -> int:
    if kind == "gui":
        if not gui_available():
            _say("error: no hay entorno gráfico (DISPLAY). Prueba la interfaz de terminal: web-book-archiver --tui")
            return 1
        try:
            from .gui import run_gui
        except ImportError as exc:  # p. ej. Python sin tkinter
            _say(f"error: la interfaz gráfica no está disponible ({exc}). Usa --tui o la línea de comandos.")
            return 1
        return run_gui()
    try:
        from .tui import run_tui
    except ImportError as exc:
        _say(f"error: la interfaz de terminal no está disponible ({exc}). Instala 'textual'.")
        return 1
    return run_tui()
