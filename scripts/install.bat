@echo off
setlocal
rem Instalador de Web Book Archiver para Windows (desde el codigo fuente).
cd /d "%~dp0\.."

where py >nul 2>&1 && (set "PY=py -3") || (set "PY=python")
%PY% -c "import sys; sys.exit(0 if sys.version_info >= (3, 10) else 1)" >nul 2>&1
if errorlevel 1 (
  echo [!] Se necesita Python 3.10 o superior: https://www.python.org/downloads/
  exit /b 1
)

%PY% -m venv .venv || exit /b 1
call .venv\Scripts\activate.bat
python -m pip install --upgrade pip
python -m pip install -r requirements.txt || exit /b 1
python -m playwright install chromium
if errorlevel 1 echo [!] No se pudo descargar Chromium: usa --engine static o reintenta "python -m playwright install chromium"

python -c "import weasyprint" >nul 2>&1
if errorlevel 1 (
  echo [!] WeasyPrint necesita las librerias GTK/Pango para generar PDF en Windows.
  echo     Instala MSYS2 y ejecuta: pacman -S mingw-w64-x86_64-pango
  echo     o usa el ejecutable/instalador .exe/.msi, que ya las incluye.
)

echo [OK] Entorno listo. Activa con: .venv\Scripts\activate.bat
echo      Uso: python main.py https://ejemplo.com -n 20
endlocal
