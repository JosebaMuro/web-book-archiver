#!/usr/bin/env bash
# Construye los paquetes Linux dentro de Ubuntu 22.04 (glibc 2.35) para que
# funcionen en la mayoría de distribuciones actuales.
# Uso: packaging/linux/build_linux_docker.sh <salida>
# Requiere docker, appimagetool y el runtime de AppImage descargados de
#   https://github.com/AppImage/appimagetool/releases (appimagetool-x86_64.AppImage)
#   https://github.com/AppImage/type2-runtime/releases (runtime-x86_64)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT="$(mkdir -p "$1" && cd "$1" && pwd)"
APPIMAGETOOL="${APPIMAGETOOL:?Indica la ruta de appimagetool en APPIMAGETOOL}"
APPIMAGE_RUNTIME="${APPIMAGE_RUNTIME:?Indica la ruta de runtime-x86_64 en APPIMAGE_RUNTIME}"

docker run --rm --network host -e HTTPS_PROXY="${HTTPS_PROXY:-}" -e DEBIAN_FRONTEND=noninteractive \
  -e APPIMAGE_RUNTIME=/rt -v "$APPIMAGE_RUNTIME":/rt:ro -v "$APPIMAGETOOL":/usr/local/bin/appimagetool:ro \
  -v "$ROOT":/src:ro -v "$OUT":/out ubuntu:22.04 sh -c '
    set -e
    apt-get update -qq
    apt-get install -y -qq --no-install-recommends python3 python3-venv python3-dev python3-tk binutils \
        libpango-1.0-0 libpangoft2-1.0-0 libharfbuzz0b fonts-dejavu-core fontconfig file \
        ca-certificates makeself dpkg-dev fakeroot >/dev/null
    python3 -m venv /opt/venv
    /opt/venv/bin/pip install -q -r /src/requirements.txt pyinstaller
    cp -r /src /tmp/w && rm -rf /tmp/w/.venv
    PYTHON=/opt/venv/bin/python /tmp/w/packaging/linux/build_linux.sh /out'
