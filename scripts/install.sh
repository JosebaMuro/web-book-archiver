#!/usr/bin/env bash
# Instalador de Web Book Archiver para Linux / macOS (desde el código fuente).
set -euo pipefail
cd "$(dirname "$0")/.."

PY="${PYTHON:-python3}"
if ! command -v "$PY" >/dev/null 2>&1; then
  echo "[!] No se encontró $PY. Instala Python 3.10 o superior." >&2
  exit 1
fi
if ! "$PY" -c 'import sys; sys.exit(0 if sys.version_info >= (3, 10) else 1)'; then
  echo "[!] Se necesita Python 3.10 o superior (tienes $("$PY" -V 2>&1))." >&2
  exit 1
fi

"$PY" -m venv .venv
# shellcheck disable=SC1091
source .venv/bin/activate
python -m pip install --upgrade pip
python -m pip install -r requirements.txt

if ! python -m playwright install chromium; then
  echo "[!] No se pudo descargar Chromium. La herramienta funcionará con el motor"
  echo "    estático (--engine static) hasta que ejecutes: python -m playwright install chromium"
fi

if ! python -c "import weasyprint" >/dev/null 2>&1; then
  echo "[!] WeasyPrint no encuentra Pango: el PDF no funcionará hasta instalarlo."
  echo "    Debian/Ubuntu: sudo apt install libpango-1.0-0 libpangoft2-1.0-0 libharfbuzz0b"
  echo "    Fedora:        sudo dnf install pango"
  echo "    macOS:         brew install pango"
fi

echo "[OK] Entorno listo. Activa con: source .venv/bin/activate"
echo "     Uso: python main.py https://ejemplo.com -n 20"
