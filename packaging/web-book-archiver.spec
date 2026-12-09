# -*- mode: python ; coding: utf-8 -*-
# Especificación de PyInstaller para Web Book Archiver (Linux y Windows).
#   pyinstaller packaging/web-book-archiver.spec --noconfirm
# Variable de entorno WBA_ONEFILE=1 -> un único ejecutable (por defecto, carpeta).
import os
import sys
from PyInstaller.utils.hooks import collect_data_files, collect_submodules

ROOT = os.path.abspath(os.path.join(SPECPATH, ".."))
ONEFILE = os.environ.get("WBA_ONEFILE") == "1"

datas = []
datas += collect_data_files("playwright")          # driver Node.js + paquete JS
datas += collect_data_files("ebooklib")
datas += [(os.path.join(ROOT, "docs"), "docs"), (os.path.join(ROOT, "README.md"), ".")]
datas += [(os.path.join(SPECPATH, "fonts"), "fonts")]
datas += [(os.path.join(ROOT, "src", "grafo_viewer.html"), "src")]  # visor del grafo   # DejaVu: PDF sin fuentes del sistema
hiddenimports = collect_submodules("playwright") + ["src.cli"]

a = Analysis(
    [os.path.join(ROOT, "main.py")],
    pathex=[ROOT],
    binaries=[],
    datas=datas,
    hiddenimports=hiddenimports,
    hookspath=[os.path.join(SPECPATH, "hooks")],
    excludes=["tkinter", "pytest", "IPython", "matplotlib", "numpy"],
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
    coll = COLLECT(exe, a.binaries, a.datas, name="web-book-archiver", upx=False)
