#!/usr/bin/env bash
# Compila los binarios de Windows desde Linux con Wine (imagen docker tobix/pywine)
# y genera el .msi con msitools.
# Uso: packaging/windows/build_windows_wine.sh <carpeta_GTK_runtime> <salida>
#   carpeta_GTK_runtime: contenido extraído (7z x) de
#   https://github.com/tschoonj/GTK-for-Windows-Runtime-Environment-Installer/releases
#   (gtk3-runtime-3.24.31-2022-01-04-ts-win64.exe), con la carpeta de DLL renombrada a bin/.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
GTK="$(cd "$1" && pwd)"
OUT="$(mkdir -p "$2" && cd "$2" && pwd)"
IMAGE="${PYWINE_IMAGE:-tobix/pywine:3.12}"
VERSION="$(python3 -c "import sys; sys.path.insert(0, '$ROOT'); import src; print(src.__version__)")"

run_pyinstaller() {  # $1 = 0 (carpeta) | 1 (un solo .exe)
  docker run --rm --network host -e HTTPS_PROXY="${HTTPS_PROXY:-}" -e WBA_ONEFILE="$1" \
    -v "$ROOT":/src:ro -v "$GTK":/gtk:ro -v "$OUT":/out "$IMAGE" sh -c '
      set -e
      cp -r /src /tmp/w && rm -rf /tmp/w/.venv && cd /tmp/w
      wine python -m pip install -q -r requirements.txt pyinstaller >/dev/null 2>&1
      export WINEPATH="Z:\\gtk\\bin"
      wine python -m PyInstaller packaging/web-book-archiver.spec --noconfirm \
           --distpath Z:\\tmp\\dist --workpath Z:\\tmp\\bld >/tmp/pi.log 2>&1 || { tail -40 /tmp/pi.log; exit 1; }
      cp -a /tmp/dist/. /out/'
}

run_pyinstaller 0
run_pyinstaller 1
mv "$OUT/web-book-archiver.exe" "$OUT/web-book-archiver-${VERSION}-win64.exe"
"$HERE/build_msi.sh" "$OUT/web-book-archiver" "$OUT/web-book-archiver-${VERSION}-win64.msi"
(cd "$OUT" && zip -qr "web-book-archiver-${VERSION}-win64-portable.zip" web-book-archiver)
ls -la "$OUT"
