#!/usr/bin/env bash
# Compila libwbllama.so (llama.cpp + puente JNI) para Android con el NDK.
# Resultado: android/build/jniLibs/<abi>/*.so, que build_apk.sh mete en el APK.
#
# Uso: tools/build_native.sh [ruta/llama.cpp]
#   Sin ruta, clona llama.cpp en build/llama.cpp en la versión fijada abajo.
#   Requiere ANDROID_NDK (o ANDROID_HOME/ndk/<versión>) y cmake + ninja.
#   Sin NDK en el equipo: WBA_NDK_DOCKER=cimg/android:2026.11.4-ndk tools/build_native.sh
set -euo pipefail

HERE="$(cd "$(dirname "$0")/.." && pwd)"
LLAMA_REPO="https://github.com/ggml-org/llama.cpp"
LLAMA_COMMIT="dd3417bdc5072487e8d3b2e2e631de29eefd3c23"   # versión probada
ABIS="${WBA_ABIS:-arm64-v8a x86_64}"
LLAMA_SRC="${1:-$HERE/build/llama.cpp}"
OUT="$HERE/build/jniLibs"

if [[ ! -d "$LLAMA_SRC/ggml" ]]; then
  git clone --filter=blob:none "$LLAMA_REPO" "$LLAMA_SRC"
  git -C "$LLAMA_SRC" checkout -q "$LLAMA_COMMIT"
fi

# KleidiAI (núcleos optimizados de ARM) se descarga aquí y no dentro de CMake, para
# que la compilación funcione también en contenedores sin acceso directo a internet.
KAI_TAG="$(grep -oP 'set\(KLEIDIAI_COMMIT_TAG "\K[^"]+' "$LLAMA_SRC/ggml/src/ggml-cpu/CMakeLists.txt" || true)"
KAI_DIR="$HERE/build/deps/kleidiai-$KAI_TAG"
if [[ -n "$KAI_TAG" && ! -d "$KAI_DIR" ]]; then
  mkdir -p "$KAI_DIR"
  curl -fsSL "https://github.com/ARM-software/kleidiai/releases/download/$KAI_TAG/kleidiai-$KAI_TAG-src.tar.gz" \
    | tar -xz -C "$KAI_DIR" --strip-components=1
fi

if [[ -n "${WBA_NDK_DOCKER:-}" ]]; then
  # Repite la compilación dentro de una imagen con el NDK.
  docker run --rm -u "$(id -u):$(id -g)" -e HOME=/tmp -e WBA_ABIS="$ABIS" \
    -v "$HERE:/work/android" -v "$LLAMA_SRC:/work/llama.cpp" "$WBA_NDK_DOCKER" \
    bash -c 'export ANDROID_NDK=$(ls -d $ANDROID_HOME/ndk/* | sort -V | tail -1);
             export PATH=$(ls -d $ANDROID_HOME/cmake/*/bin | sort -V | tail -1):$PATH;
             /work/android/tools/build_native.sh /work/llama.cpp'
  exit 0
fi

NDK="${ANDROID_NDK:-$(ls -d "${ANDROID_HOME:-/opt/android-sdk}"/ndk/* 2>/dev/null | sort -V | tail -1)}"
[[ -f "$NDK/build/cmake/android.toolchain.cmake" ]] || { echo "No encuentro el NDK (ANDROID_NDK)" >&2; exit 1; }
echo "NDK: $NDK"

for ABI in $ABIS; do
  B="$HERE/build/native-$ABI"
  cmake -S "$HERE/native" -B "$B" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$ABI" -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_shared \
    -DCMAKE_BUILD_TYPE=Release -DLLAMA_SRC="$LLAMA_SRC" \
    ${KAI_TAG:+-DFETCHCONTENT_SOURCE_DIR_KLEIDIAI="$KAI_DIR"} >/dev/null
  cmake --build "$B" -j"$(nproc)"
  mkdir -p "$OUT/$ABI"
  rm -f "$OUT/$ABI"/*.so
  find "$B" -name "*.so" -exec cp {} "$OUT/$ABI/" \;
  # libc++_shared.so del NDK
  TRIPLE=$([[ "$ABI" == arm64-v8a ]] && echo aarch64-linux-android || echo x86_64-linux-android)
  cp "$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/$TRIPLE/libc++_shared.so" "$OUT/$ABI/"
  # libomp.so (OpenMP) si alguna biblioteca la necesita.
  if grep -q "libomp.so" <(for f in "$OUT/$ABI"/*.so; do readelf -d "$f" 2>/dev/null || "$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf" -d "$f"; done); then
    ARCHDIR=$([[ "$ABI" == arm64-v8a ]] && echo aarch64 || echo x86_64)
    cp "$(ls "$NDK"/toolchains/llvm/prebuilt/linux-x86_64/lib/clang/*/lib/linux/$ARCHDIR/libomp.so | tail -1)" "$OUT/$ABI/"
  fi
  STRIP="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
  "$STRIP" --strip-unneeded "$OUT/$ABI"/*.so
  echo "== $ABI"; ls -la "$OUT/$ABI"
done
