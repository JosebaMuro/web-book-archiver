@echo off
python -m venv .venv
call .venv\Scripts\activate.bat
python -m pip install --upgrade pip
pip install -r requirements.txt
playwright install chromium
echo [OK] Entorno listo. Activa con: .venv\Scripts\activate.bat
