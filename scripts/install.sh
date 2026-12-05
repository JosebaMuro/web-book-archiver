#!/usr/bin/env bash
set -e
python3 -m venv .venv
source .venv/bin/activate
pip install --upgrade pip
pip install -r requirements.txt
playwright install chromium
echo "[OK] Entorno listo. Activa con: source .venv/bin/activate"
