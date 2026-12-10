#!/bin/sh
# Instalador del paquete .run de Web Book Archiver.
#   ./web-book-archiver-X.Y.Z-linux-x86_64.run                -> instala
#   ./web-book-archiver-X.Y.Z-linux-x86_64.run -- --uninstall -> desinstala
set -e
APP=web-book-archiver
if [ "$(id -u)" = "0" ]; then
  PREFIX=/opt/$APP; BIN=/usr/local/bin; APPS=/usr/share/applications; ICONS=/usr/share/icons/hicolor/256x256/apps
else
  PREFIX="$HOME/.local/opt/$APP"; BIN="$HOME/.local/bin"
  APPS="$HOME/.local/share/applications"; ICONS="$HOME/.local/share/icons/hicolor/256x256/apps"
fi

if [ "${1:-}" = "--uninstall" ]; then
  rm -rf "$PREFIX" "$BIN/$APP" "$APPS/$APP.desktop" "$APPS/$APP-tui.desktop" "$ICONS/$APP.png"
  echo "Web Book Archiver desinstalado de $PREFIX"
  exit 0
fi

echo "Instalando Web Book Archiver en $PREFIX ..."
rm -rf "$PREFIX"
mkdir -p "$PREFIX" "$BIN" "$APPS" "$ICONS"
cp -a "$APP/." "$PREFIX/"
ln -sf "$PREFIX/$APP" "$BIN/$APP"
cp "$APP.desktop" "$APP-tui.desktop" "$APPS/"
sed -i "s|^Exec=$APP|Exec=$PREFIX/$APP|" "$APPS/$APP.desktop" "$APPS/$APP-tui.desktop"
cp icon.png "$ICONS/$APP.png"
echo "[OK] Instalado. Ábrelo desde el menú de aplicaciones o ejecuta: $APP --gui (ventana), $APP --tui (terminal) o $APP --help"
case ":$PATH:" in
  *":$BIN:"*) ;;
  *) echo "     (Añade $BIN a tu PATH, p. ej.: echo 'export PATH=\"$BIN:\$PATH\"' >> ~/.bashrc)";;
esac
echo "     Para webs con JavaScript ejecuta una vez: $APP --install-browser"
