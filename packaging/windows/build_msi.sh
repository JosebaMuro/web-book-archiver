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
# wixl-heat da a cada componente un GUID fijo según su ruta. En una actualización
# (MajorUpgrade) Windows Installer calcula qué instalar ANTES de quitar la versión vieja
# y, con los mismos GUID, deja sin copiar parte de los ficheros (faltaban los .exe o
# python312.dll: «Failed to load Python DLL»). GUID distintos en cada versión.
python3 - "$WORK/files.wxs" "$VERSION" <<'PY'
import re, sys, uuid
path, version = sys.argv[1], sys.argv[2]
text = open(path, encoding="utf-8").read()
ns = uuid.uuid5(uuid.NAMESPACE_URL, "web-book-archiver/" + version)
text, n = re.subn(r'Id="(cmp[0-9A-Fa-f]+)" Guid="\*"',
                  lambda m: 'Id="%s" Guid="{%s}"' % (m.group(1), str(uuid.uuid5(ns, m.group(1))).upper()), text)
assert n > 0, "no se encontraron componentes con Guid='*'"
open(path, "w", encoding="utf-8").write(text)
print(f"{n} componentes con GUID de la versión {version}")
PY
wixl -a x64 -D Win64=yes -D Version="$VERSION" -D SourceDir="$SRC" -D IconFile="$ROOT/packaging/icon.ico" \
     -o "$OUT" "$HERE/web-book-archiver.wxs" "$WORK/files.wxs"
echo "MSI generado: $OUT"
