# -*- mode: python ; coding: utf-8 -*-
# Especificación de PyInstaller para Web Book Archiver (Linux y Windows).
#   pyinstaller packaging/web-book-archiver.spec --noconfirm
# Variable de entorno WBA_ONEFILE=1 -> un único ejecutable (por defecto, carpeta).
import glob
import os
import sys
from PyInstaller.utils.hooks import collect_data_files, collect_submodules

ROOT = os.path.abspath(os.path.join(SPECPATH, ".."))
ONEFILE = os.environ.get("WBA_ONEFILE") == "1"

datas = []
datas += collect_data_files("playwright")          # driver Node.js + paquete JS
datas += collect_data_files("ebooklib")
datas += collect_data_files("textual")            # interfaz de terminal (--tui)
# Selenium (motor Firefox): solo el selenium-manager de esta plataforma; descarga geckodriver.
_sm_other = ["windows", "macos", "linux-arm64"] if not sys.platform.startswith("win") else ["linux-x86_64", "macos", "linux-arm64"]
_sel = [d for d in collect_data_files("selenium") if not any(f"/{o}/" in d[0].replace("\\", "/") for o in _sm_other)]
_is_sm = lambda d: os.path.basename(d[0]).startswith("selenium-manager") and not d[0].endswith((".json", ".txt"))
datas += [d for d in _sel if not _is_sm(d)]
sel_binaries = [d for d in _sel if _is_sm(d)]  # ejecutable: va como binario (conserva el permiso +x)
# geckodriver para el motor Firefox: tools/fetch_geckodriver.sh lo deja en packaging/geckodriver/.
_gd = os.path.join(SPECPATH, "geckodriver", "geckodriver.exe" if sys.platform.startswith("win") else "geckodriver")
if os.path.isfile(_gd):
    sel_binaries.append((_gd, "geckodriver"))
elif os.environ.get("WBA_REQUIRE_GECKODRIVER") == "1":
    raise SystemExit(f"falta {_gd}: ejecuta tools/fetch_geckodriver.sh")
# Infinito Avatares (editor de avatares animados, tools/build_infinito.sh) y el motor local de
# imágenes para sus poses (stable-diffusion.cpp, tools/build_sdcpp.sh). WBA_REQUIRE_AVATARES=1 los exige.
_exe = ".exe" if sys.platform.startswith("win") else ""
for _dir, _name in (("infinito", "infinito-avatares"), ("sdcpp", "sd-server")):
    _p = os.path.join(SPECPATH, _dir, _name + _exe)
    if os.path.isfile(_p):
        sel_binaries.append((_p, _dir))
        datas += [(f, _dir) for f in glob.glob(os.path.join(SPECPATH, _dir, "LICENSE-*.txt"))]
    elif os.environ.get("WBA_REQUIRE_AVATARES") == "1":
        raise SystemExit(f"falta {_p}: ejecuta tools/build_{'infinito' if _dir == 'infinito' else 'sdcpp'}.sh")
datas += [(os.path.join(SPECPATH, "icon.png"), ".")]  # icono de la ventana (--gui)
datas += [(os.path.join(ROOT, "docs"), "docs"), (os.path.join(ROOT, "README.md"), ".")]
datas += [(os.path.join(SPECPATH, "fonts"), "fonts")]
datas += [(os.path.join(ROOT, "src", "grafo_viewer.html"), "src")]  # visor del grafo   # DejaVu: PDF sin fuentes del sistema
hiddenimports = collect_submodules("playwright") + collect_submodules("textual") + [
    "selenium.webdriver", "selenium.webdriver.firefox.webdriver",
    "src.cli", "src.launch", "src.runner", "src.gui", "src.tui", "tkinter", "tkinter.ttk",
    "tkinter.filedialog", "tkinter.messagebox", "tkinter.simpledialog",
    # Avatar lector (--avatar y menú Herramientas): Pillow con Tk y la voz del sistema.
    "src.avatar", "src.avatar_render", "src.avatar_gui", "src.tts", "PIL.ImageTk", "PIL._tkinter_finder"]

a = Analysis(
    [os.path.join(ROOT, "main.py")],
    pathex=[ROOT],
    binaries=sel_binaries,
    datas=datas,
    hiddenimports=hiddenimports,
    hookspath=[os.path.join(SPECPATH, "hooks")],
    excludes=["pytest", "IPython", "matplotlib", "numpy"],
    noarchive=False,
)
pyz = PYZ(a.pure)

icon = os.path.join(SPECPATH, "icon.ico") if sys.platform.startswith("win") else None

if ONEFILE:
    exe = EXE(pyz, a.scripts, a.binaries, a.datas, [],
              name="web-book-archiver", console=True, upx=False, icon=icon,
              version=os.path.join(SPECPATH, "version_info.txt") if sys.platform.startswith("win") else None)
else:
    exe = EXE(pyz, a.scripts, [], exclude_binaries=True,
              name="web-book-archiver", console=True, upx=False, icon=icon,
              version=os.path.join(SPECPATH, "version_info.txt") if sys.platform.startswith("win") else None)
    exes = [exe]
    if sys.platform.startswith("win"):
        # Lanzador de la ventana sin consola (accesos del menú Inicio y del escritorio).
        exes.append(EXE(pyz, a.scripts, [], exclude_binaries=True,
                        name="web-book-archiver-gui", console=False, upx=False, icon=icon,
                        version=os.path.join(SPECPATH, "version_info.txt")))
    coll = COLLECT(*exes, a.binaries, a.datas, name="web-book-archiver", upx=False)
