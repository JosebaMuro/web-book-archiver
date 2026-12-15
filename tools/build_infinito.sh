#!/usr/bin/env bash
# Compila Infinito Avatares (versión ligera, sin FreeLLMAPI) desde el repositorio
# de Joseba (github.com/JosebaMuro/9000-tokens, licencia MIT) para meterlo
# dentro de Web Book Archiver.
#
#   tools/build_infinito.sh linux     -> packaging/infinito/infinito-avatares
#   tools/build_infinito.sh windows   -> packaging/infinito/infinito-avatares.exe
#   tools/build_infinito.sh android   -> android/build/jniLibs/arm64-v8a/libinfinitoavatares.so
#
# Necesita Go (cualquier versión reciente: GOTOOLCHAIN=auto baja la que pida go.mod)
# y git. INFINITO_SRC=<carpeta> usa una copia local en vez de clonar.
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
TARGET="${1:?uso: build_infinito.sh linux|windows|android}"
REPO="${INFINITO_REPO:-https://github.com/JosebaMuro/9000-tokens}"
# Versión fijada: Infinito 1.10.0 / Infinito Avatares 1.10.0.a.
REF="${INFINITO_REF:-deebcac8fad4dddbea59b1900389be963c865843}"

SRC="${INFINITO_SRC:-}"
if [ -z "$SRC" ]; then
  SRC="$(mktemp -d)/9000-tokens"
  git clone -q --filter=blob:none "$REPO" "$SRC"
  git -C "$SRC" checkout -q "$REF"
fi

case "$TARGET" in
  linux)   GOOS=linux;   GOARCH=amd64; OUT="$HERE/packaging/infinito/infinito-avatares" ;;
  windows) GOOS=windows; GOARCH=amd64; OUT="$HERE/packaging/infinito/infinito-avatares.exe" ;;
  # GOOS=android (no linux): así Go no usa llamadas al sistema que Android prohíbe.
  android) GOOS=android; GOARCH=arm64; OUT="$HERE/android/build/jniLibs/arm64-v8a/libinfinitoavatares.so" ;;
  *) echo "destino desconocido: $TARGET" >&2; exit 2 ;;
esac
mkdir -p "$(dirname "$OUT")"
VERSION="$(sed -n 's/^var version = "\(.*\)"/\1/p' "$SRC/main.go")"
( cd "$SRC" && GOTOOLCHAIN=auto CGO_ENABLED=0 GOOS=$GOOS GOARCH=$GOARCH \
    go build -trimpath -ldflags "-s -w -X main.version=$VERSION" -o "$OUT" . )
cp "$SRC/LICENSE" "$HERE/packaging/infinito/LICENSE-Infinito.txt" 2>/dev/null || {
  mkdir -p "$HERE/packaging/infinito"; cp "$SRC/LICENSE" "$HERE/packaging/infinito/LICENSE-Infinito.txt"; }
echo "Infinito Avatares $(sed -n 's/^var avatarVersion = "\(.*\)"/\1/p' "$SRC/avatar.go") -> $OUT ($(du -h "$OUT" | cut -f1))"
