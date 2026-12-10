#!/usr/bin/env bash
# Descarga geckodriver (motor Firefox) en packaging/geckodriver/ para incluirlo en los paquetes.
# Uso: tools/fetch_geckodriver.sh linux|windows [versión, p. ej. v0.36.0; por defecto la última]
# Requiere gh (GitHub CLI) con sesión o GH_TOKEN.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OS="${1:?linux o windows}"; TAG="${2:-}"
DEST="$ROOT/packaging/geckodriver"; TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
mkdir -p "$DEST"
case "$OS" in
  linux) PAT='*linux64.tar.gz' ;;
  windows) PAT='*win64.zip' ;;
  *) echo "sistema desconocido: $OS" >&2; exit 1 ;;
esac
gh release download $TAG --repo mozilla/geckodriver --pattern "$PAT" --dir "$TMP"
F="$(ls "$TMP"/*)"
case "$F" in
  *.tar.gz) tar -xzf "$F" -C "$DEST" geckodriver; chmod +x "$DEST/geckodriver" ;;
  *.zip) python3 -c "import zipfile,sys; zipfile.ZipFile(sys.argv[1]).extract('geckodriver.exe', sys.argv[2])" "$F" "$DEST" ;;
esac
echo "geckodriver listo en $DEST ($(basename "$F"))"
