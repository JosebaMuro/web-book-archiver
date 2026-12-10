#!/usr/bin/env bash
# Genera la documentación en PDF (docs/pdf/) a partir de los .md de docs/.
# Requisitos: pandoc y Chromium/Chrome (CHROME=/ruta/al/chrome si no está en el PATH).
set -euo pipefail
export LANG=C.UTF-8 LC_ALL=C.UTF-8
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/docs/pdf"
CHROME="${CHROME:-$(command -v chromium || command -v chromium-browser || command -v google-chrome || true)}"
[[ -x "$CHROME" ]] || { echo "No encuentro Chromium: define CHROME=/ruta/al/chrome" >&2; exit 1; }
VERSION="$(cd "$ROOT" && python3 -c 'import src; print(src.__version__)')"
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
cp "$ROOT/tools/docs_pdf.css" "$WORK/style.css"
mkdir -p "$OUT"

pdf() { # pdf "<título>" <salida sin extensión> <md>...
  local title="$1" name="$2"; shift 2
  printf 'title: "%s"\ndate: "Versión %s · %s"\nlang: es\ntoc-title: "Índice"\n' "$title" "$VERSION" "$(date +%d/%m/%Y)" > "$WORK/meta.yaml"
  pandoc "$@" -f gfm -t html5 -s --toc --toc-depth=2 --metadata-file="$WORK/meta.yaml" -c style.css -o "$WORK/$name.html"
  "$CHROME" --headless=new --no-sandbox --disable-gpu --no-pdf-header-footer \
    --print-to-pdf="$OUT/$name.pdf" "file://$WORK/$name.html" 2>/dev/null
  echo "$OUT/$name.pdf"
}

pdf "Web Book Archiver — Manual de usuario" Manual_de_usuario "$ROOT/docs/MANUAL_USUARIO.md"
pdf "Web Book Archiver — Documentación técnica" Documentacion_tecnica "$ROOT/docs/DOCUMENTACION_TECNICA.md"
# Notas de versión, de la más reciente a la más antigua.
mapfile -t NOTAS < <(ls "$ROOT"/docs/notas/v*.md | sort -rV)
pdf "Web Book Archiver — Notas de versión" Notas_de_version "${NOTAS[@]}"
