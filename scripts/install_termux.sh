#!/data/data/com.termux/files/usr/bin/bash
# Instalación en Android mediante Termux (https://termux.dev), SIN probar en dispositivo real.
# En Android no existe Chromium para Playwright: solo funciona el motor estático
# (sin JavaScript). El PDF necesita el paquete pango de Termux.
set -e
cd "$(dirname "$0")/.."
pkg update -y
pkg install -y python libxml2 libxslt pango libjpeg-turbo
pip install beautifulsoup4 lxml ebooklib
pip install weasyprint || echo "[!] WeasyPrint no se pudo instalar: usa --format epub"
echo "[OK] Uso: python main.py https://ejemplo.com --engine static --format epub -o ~/storage/downloads/libro"
echo "     (ejecuta antes 'termux-setup-storage' para poder guardar en Descargas)"
