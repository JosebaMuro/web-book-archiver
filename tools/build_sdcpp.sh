#!/usr/bin/env bash
# Compila el motor local de imágenes, stable-diffusion.cpp (sd-server, licencia
# MIT, github.com/leejet/stable-diffusion.cpp), para las poses de los avatares.
#
#   tools/build_sdcpp.sh linux     -> packaging/sdcpp/sd-server
#   tools/build_sdcpp.sh windows   -> packaging/sdcpp/sd-server.exe   (en Windows, con MSVC)
#   tools/build_sdcpp.sh android   -> android/build/jniLibs/arm64-v8a/libsdserver.so (NDK)
#
# Solo CPU, sin OpenMP ni dependencias del sistema (un único ejecutable). En el
# PC usa AVX2 (procesadores de 2013 en adelante). En Android hace falta API 28
# (posix_spawn); la app solo lo ofrece en Android 9 o superior.
# SDCPP_SRC=<carpeta> usa una copia local en vez de clonar.
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
TARGET="${1:?uso: build_sdcpp.sh linux|windows|android}"
REPO="${SDCPP_REPO:-https://github.com/leejet/stable-diffusion.cpp}"
REF="${SDCPP_REF:-bb5af6a8ae0eb55b76586a1b0874e11dfdd701b3}"
JOBS="${JOBS:-$(nproc 2>/dev/null || echo 4)}"

SRC="${SDCPP_SRC:-}"
if [ -z "$SRC" ]; then
  SRC="$(mktemp -d)/sdcpp"
  git clone -q "$REPO" "$SRC"
  git -C "$SRC" checkout -q "$REF"
  git -C "$SRC" submodule update -q --init --recursive --depth 1
fi

COMMON=(-DSD_BUILD_SHARED_LIBS=OFF -DSD_BUILD_SHARED_GGML_LIB=OFF -DGGML_OPENMP=OFF -DGGML_NATIVE=OFF
        -DSD_SERVER_BUILD_FRONTEND=OFF -DSD_OPENSSL=OFF -DSD_BUILD_BORINGSSL=OFF -DSD_BUILD_PCH=OFF)
B="$SRC/build-wba-$TARGET"
case "$TARGET" in
  linux)
    cmake -S "$SRC" -B "$B" -DCMAKE_BUILD_TYPE=Release "${COMMON[@]}" -DGGML_AVX2=ON -DGGML_FMA=ON -DGGML_F16C=ON
    OUT="$HERE/packaging/sdcpp/sd-server"; BIN="$B/bin/sd-server" ;;
  windows)
    cmake -S "$SRC" -B "$B" "${COMMON[@]}" -DGGML_AVX2=ON -DGGML_FMA=ON -DGGML_F16C=ON \
          -DCMAKE_MSVC_RUNTIME_LIBRARY=MultiThreaded
    OUT="$HERE/packaging/sdcpp/sd-server.exe"; BIN="$B/bin/Release/sd-server.exe" ;;
  android)
    NDK="${ANDROID_NDK:-$(ls -d "${ANDROID_HOME:-/opt/android-sdk}"/ndk/* | sort -V | tail -1)}"
    cmake -S "$SRC" -B "$B" -DCMAKE_BUILD_TYPE=MinSizeRel "${COMMON[@]}" \
          -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28
    OUT="$HERE/android/build/jniLibs/arm64-v8a/libsdserver.so"; BIN="$B/bin/sd-server" ;;
  *) echo "destino desconocido: $TARGET" >&2; exit 2 ;;
esac
cmake --build "$B" --config Release --target sd-server -j "$JOBS"
mkdir -p "$(dirname "$OUT")" "$HERE/packaging/sdcpp"
cp "$BIN" "$OUT"
if [ "$TARGET" = android ]; then
  "$NDK"/toolchains/llvm/prebuilt/*/bin/llvm-strip "$OUT"
elif [ "$TARGET" = linux ]; then
  strip "$OUT"
fi
cp "$SRC/LICENSE" "$HERE/packaging/sdcpp/LICENSE-stable-diffusion.cpp.txt"
echo "stable-diffusion.cpp ${REF:0:7} -> $OUT ($(du -h "$OUT" | cut -f1))"
