#!/usr/bin/env bash
# Genera el .msi a partir de la carpeta producida por PyInstaller en Windows.
# Uso: packaging/windows/build_msi.sh <carpeta dist/web-book-archiver> <salida.msi>
# Requiere msitools (wixl, wixl-heat) en Linux. En Windows puede usarse WiX 3 con el mismo .wxs.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
SRC="$(cd "$1" && pwd)"
OUT="$2"
VERSION="$(python3 -c "import sys; sys.path.insert(0, '$ROOT'); import src; print(src.__version__)")"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

(cd "$SRC" && find . -type f | sed 's|^\./||' | sort) | \
  wixl-heat --prefix "" --directory-ref INSTALLDIR --component-group AppFiles \
            --var var.SourceDir --win64 > "$WORK/files.wxs"
wixl -a x64 -D Win64=yes -D Version="$VERSION" -D SourceDir="$SRC" -D IconFile="$ROOT/packaging/icon.ico" \
     -o "$OUT" "$HERE/web-book-archiver.wxs" "$WORK/files.wxs"
echo "MSI generado: $OUT"
