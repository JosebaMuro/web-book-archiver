#!/usr/bin/env bash
# Extrae de los .aar de vendor/ el classes.jar (build/vendor-jars) y las
# bibliotecas nativas arm64-v8a (build/vendor-jni) para compilar el APK sin AGP.
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
JARS="$HERE/build/vendor-jars"; JNI="$HERE/build/vendor-jni"
rm -rf "$JARS" "$JNI" && mkdir -p "$JARS" "$JNI"
shopt -s nullglob
for aar in "$HERE"/vendor/*/*.aar; do
  n="$(basename "$aar" .aar)"
  tmp="$(mktemp -d)"
  unzip -q -o "$aar" 'classes.jar' 'jni/arm64-v8a/*' -d "$tmp" 2>/dev/null || true
  [[ -f "$tmp/classes.jar" ]] && python3 "$HERE/tools/retarget_jar.py" "$tmp/classes.jar" "$JARS/$n.jar"
  if [[ -d "$tmp/jni/arm64-v8a" ]]; then mkdir -p "$JNI/arm64-v8a" && cp "$tmp"/jni/arm64-v8a/*.so "$JNI/arm64-v8a/"; fi
  rm -rf "$tmp"
done
ls "$JARS" "$JNI"/* 2>/dev/null | sed 's/^/    /'
