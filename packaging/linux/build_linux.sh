#!/usr/bin/env bash
# Construye los paquetes Linux de Web Book Archiver:
#   - binario PyInstaller (carpeta) + tar.gz
#   - .deb (Debian/Ubuntu)
#   - .run (instalador autoextraíble, makeself)
#   - .AppImage
# Uso: packaging/linux/build_linux.sh <directorio_salida>
# Requisitos: python3 (>=3.10) con requirements + pyinstaller, dpkg-deb, fakeroot,
#             makeself, appimagetool (variable APPIMAGETOOL) y binutils.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT="$(mkdir -p "${1:-$ROOT/dist-packages}" && cd "${1:-$ROOT/dist-packages}" && pwd)"
PY="${PYTHON:-python3}"
APPIMAGETOOL="${APPIMAGETOOL:-appimagetool}"
APP="web-book-archiver"
VERSION="$("$PY" -c "import sys; sys.path.insert(0, '$ROOT'); import src; print(src.__version__)")"
ARCH_DEB="amd64"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

echo "==> Versión $VERSION, salida en $OUT"

# 1) Binario con PyInstaller --------------------------------------------------
"$PY" -m PyInstaller "$ROOT/packaging/$APP.spec" --noconfirm \
    --distpath "$WORK/dist" --workpath "$WORK/build" >"$WORK/pyinstaller.log" 2>&1 \
    || { tail -40 "$WORK/pyinstaller.log"; exit 1; }
BIN_DIR="$WORK/dist/$APP"
"$BIN_DIR/$APP" --version
"$PY" - "$BIN_DIR" <<'CHECK'
import pathlib, sys
lib = pathlib.Path(sys.argv[1], "_internal")
assert list(lib.rglob("libtk8*.so*")), "falta Tk (instala python3-tk): sin GUI"
assert list(lib.rglob("textual")), "falta textual: sin TUI"
CHECK
tar -C "$WORK/dist" -czf "$OUT/${APP}-${VERSION}-linux-x86_64.tar.gz" "$APP"

# 2) .deb -------------------------------------------------------------------
DEB="$WORK/deb"
mkdir -p "$DEB/DEBIAN" "$DEB/opt" "$DEB/usr/bin" "$DEB/usr/share/doc/$APP" \
         "$DEB/usr/share/applications" "$DEB/usr/share/icons/hicolor/256x256/apps"
cp -a "$BIN_DIR" "$DEB/opt/$APP"
ln -s "/opt/$APP/$APP" "$DEB/usr/bin/$APP"
cp "$ROOT/README.md" "$ROOT"/docs/*.md "$DEB/usr/share/doc/$APP/"
cp "$ROOT"/docs/pdf/*.pdf "$DEB/usr/share/doc/$APP/"
cp "$ROOT/packaging/icon.png" "$DEB/usr/share/icons/hicolor/256x256/apps/$APP.png"
cp "$ROOT/packaging/linux/$APP.desktop" "$ROOT/packaging/linux/$APP-tui.desktop" "$DEB/usr/share/applications/"
INSTALLED_KB="$(du -sk "$DEB" | cut -f1)"
cat > "$DEB/DEBIAN/control" <<CTRL
Package: $APP
Version: $VERSION
Section: web
Priority: optional
Architecture: $ARCH_DEB
Maintainer: Joseba <noreply@users.noreply.github.com>
Installed-Size: $INSTALLED_KB
Depends: libc6 (>= 2.35), fontconfig, libx11-6, libxft2, libxss1
Recommends: espeak-ng, fonts-dejavu-core, libnss3, libnspr4, libatk1.0-0, libatk-bridge2.0-0, libcups2, libdrm2, libxkbcommon0, libxcomposite1, libxdamage1, libxfixes3, libxrandr2, libgbm1, libasound2 | libasound2t64
Homepage: https://github.com/JosebaMuro
Description: Archiva sitios web en EPUB y PDF para lectura offline
 Web Book Archiver rastrea sitios web clásicos o modernos (SSR, SPA,
 JavaScript), elimina publicidad y ruido visual, descarga imágenes, audio
 y vídeo, y encuaderna el contenido limpio en EPUB y PDF.
 .
 El motor con navegador necesita Chromium: ejecute una vez
 "web-book-archiver --install-browser". Sin él se usa el motor estático.
CTRL
cat > "$DEB/DEBIAN/postinst" <<'POST'
#!/bin/sh
set -e
echo "Web Book Archiver instalado. Para webs con JavaScript ejecute una vez:"
echo "  web-book-archiver --install-browser"
exit 0
POST
chmod 755 "$DEB/DEBIAN/postinst"
cat > "$DEB/DEBIAN/postrm" <<'POSTRM'
#!/bin/sh
set -e
# fontconfig crea ficheros .uuid en la carpeta de fuentes incluida.
if [ "$1" = "remove" ] || [ "$1" = "purge" ]; then
  rm -rf /opt/web-book-archiver
fi
exit 0
POSTRM
chmod 755 "$DEB/DEBIAN/postrm"
fakeroot dpkg-deb --build -Zxz "$DEB" "$OUT/${APP}_${VERSION}_${ARCH_DEB}.deb" >/dev/null
echo "==> .deb listo"

# 3) .run (makeself) ----------------------------------------------------------
RUN="$WORK/run"
mkdir -p "$RUN"
cp -a "$BIN_DIR" "$RUN/$APP"
cp "$ROOT/packaging/linux/run_installer.sh" "$RUN/install.sh"
cp "$ROOT/packaging/icon.png" "$ROOT/packaging/linux/$APP.desktop" "$ROOT/packaging/linux/$APP-tui.desktop" "$RUN/"
chmod +x "$RUN/install.sh"
makeself --nox11 --xz --tar-quietly "$RUN" "$OUT/${APP}-${VERSION}-linux-x86_64.run" \
    "Web Book Archiver $VERSION" ./install.sh >/dev/null
echo "==> .run listo"

# 4) AppImage ---------------------------------------------------------------
APPDIR="$WORK/AppDir"
mkdir -p "$APPDIR/usr/lib" "$APPDIR/usr/share/applications" "$APPDIR/usr/share/icons/hicolor/256x256/apps"
cp -a "$BIN_DIR" "$APPDIR/usr/lib/$APP"
cp "$ROOT/packaging/linux/AppRun" "$APPDIR/AppRun"
chmod +x "$APPDIR/AppRun"
cp "$ROOT/packaging/linux/$APP.desktop" "$APPDIR/$APP.desktop"
cp "$ROOT/packaging/linux/$APP.desktop" "$APPDIR/usr/share/applications/"
cp "$ROOT/packaging/icon.png" "$APPDIR/$APP.png"
cp "$ROOT/packaging/icon.png" "$APPDIR/usr/share/icons/hicolor/256x256/apps/$APP.png"
ARCH=x86_64 "$APPIMAGETOOL" --appimage-extract-and-run --no-appstream ${APPIMAGE_RUNTIME:+--runtime-file "$APPIMAGE_RUNTIME"} "$APPDIR" \
    "$OUT/${APP}-${VERSION}-x86_64.AppImage" >"$WORK/appimage.log" 2>&1 \
    || { tail -30 "$WORK/appimage.log"; exit 1; }
echo "==> AppImage listo"

ls -la "$OUT"
