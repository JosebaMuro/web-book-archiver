#!/usr/bin/env bash
# Compila, prueba y empaqueta Web Book Archiver para Android SIN el Android Gradle
# Plugin: Gradle compila el Kotlin (contra android.jar) y las herramientas del SDK
# hacen el resto: aapt2 (recursos) -> R8 (dex reducido) -> zipalign -> apksigner.
#
# Requisitos: JDK 17+, Gradle 8.x, Android SDK con platforms;android-35 y
# build-tools;35.0.1 (ANDROID_HOME o /opt/android-sdk).
#
# Firma: define WBA_KEYSTORE, WBA_KEYSTORE_PASS y WBA_KEY_ALIAS para usar tu
# almacén de claves. Si no, se crea uno local en android/build/ (solo pruebas:
# un APK firmado con otra clave no puede actualizar al anterior).
set -euo pipefail

HERE="$(cd "$(dirname "$0")/.." && pwd)"          # .../android
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
PLATFORM="${WBA_COMPILE_SDK:-35}"
BT_VER="${WBA_BUILD_TOOLS:-35.0.1}"
BT="$SDK/build-tools/$BT_VER"
ANDROID_JAR="$SDK/platforms/android-$PLATFORM/android.jar"
MIN_SDK=26
TARGET_SDK=35
VERSION_NAME="$(grep '^wba.versionName=' "$HERE/gradle.properties" | cut -d= -f2)"
VERSION_CODE="$(grep '^wba.versionCode=' "$HERE/gradle.properties" | cut -d= -f2)"
OUT="$HERE/build/apk"
APK_NAME="web-book-archiver-${VERSION_NAME}-android.apk"
GRADLE="${GRADLE:-gradle}"

for f in "$ANDROID_JAR" "$BT/aapt2" "$BT/zipalign" "$BT/apksigner" "$BT/lib/d8.jar"; do
  [[ -e "$f" ]] || { echo "Falta $f (instala platforms;android-$PLATFORM y build-tools;$BT_VER)" >&2; exit 1; }
done

echo "==> 0/6 Bibliotecas de vendor/ (LiteRT-LM)"
bash "$HERE/tools/extract_vendor.sh"

echo "==> 1/6 Pruebas y compilación Kotlin (Gradle)"
TASKS=(":app:jar")
[[ "${WBA_SKIP_TESTS:-0}" == "1" ]] || TASKS=(":core:test" "${TASKS[@]}")
(cd "$HERE" && "$GRADLE" --no-daemon -q "${TASKS[@]}")

rm -rf "$OUT" && mkdir -p "$OUT/res-flat" "$OUT/dex"

echo "==> 2/6 Recursos y manifiesto (aapt2)"
"$BT/aapt2" compile --dir "$HERE/app/src/main/res" -o "$OUT/res-flat/res.zip"
"$BT/aapt2" link -o "$OUT/base.apk" -I "$ANDROID_JAR" \
  --manifest "$HERE/app/src/main/AndroidManifest.xml" \
  --min-sdk-version "$MIN_SDK" --target-sdk-version "$TARGET_SDK" \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
  "$OUT/res-flat/res.zip"

echo "==> 3/6 Dex reducido con R8"
LIBS=()
for j in "$HERE/app/build/apk-libs/"*.jar; do LIBS+=("$j"); done
java -cp "$BT/lib/d8.jar" com.android.tools.r8.R8 --release \
  --min-api "$MIN_SDK" --lib "$ANDROID_JAR" \
  --pg-conf "$HERE/app/proguard-rules.pro" \
  --pg-map-output "$OUT/mapping.txt" \
  --output "$OUT/dex" \
  "$HERE/app/build/libs/app.jar" "${LIBS[@]}"

echo "    Comprobando niveles de API (equivale a la regla NewApi de Lint)"
NEW_API="$(python3 "$HERE/tools/check_api_level.py" "$SDK" "$PLATFORM" "$MIN_SDK" "$BT/dexdump" "$OUT/dex/classes.dex")"
UNREVIEWED="$(echo "$NEW_API" | grep -v '^$' | while read -r line; do
  key="$(echo "$line" | sed -E 's/^API [0-9]+: ([^ ]+).*/\1/')"
  grep -qxF "$key" "$HERE/tools/api-allowlist.txt" || echo "$line"
done)"
if [[ -n "$UNREVIEWED" ]]; then
  echo "APIs más nuevas que minSdk $MIN_SDK sin revisar:" >&2; echo "$UNREVIEWED" >&2; exit 1
fi

echo "==> 4/6 Empaquetado"
cp "$OUT/base.apk" "$OUT/unaligned.apk"
(cd "$OUT/dex" && zip -q -X "$OUT/unaligned.apk" classes*.dex)
# Motor local de IA (llama.cpp): bibliotecas nativas de tools/build_native.sh.
# Van comprimidas (extractNativeLibs="true": Android las extrae al instalar y
# llama.cpp elige en ese directorio la variante de CPU adecuada al móvil).
JNI="${WBA_JNI_LIBS:-$HERE/build/jniLibs}"
if compgen -G "$JNI/*/libwbllama.so" >/dev/null; then
  rm -rf "$OUT/native" && mkdir -p "$OUT/native/lib"
  for abi_dir in "$JNI"/*/; do
    abi="$(basename "$abi_dir")"
    mkdir -p "$OUT/native/lib/$abi" && cp "$abi_dir"*.so "$OUT/native/lib/$abi/"
  done
  # LiteRT-LM (Gemma 4 en GPU/NPU): solo arm64-v8a, la arquitectura de los móviles con Tensor o Snapdragon.
  for abi_dir in "$HERE/build/vendor-jni"/*/; do
    [[ -d "$abi_dir" ]] || continue
    abi="$(basename "$abi_dir")"
    mkdir -p "$OUT/native/lib/$abi" && cp "$abi_dir"*.so "$OUT/native/lib/$abi/"
  done
  (cd "$OUT/native" && zip -q -X -r "$OUT/unaligned.apk" lib)
  echo "    Bibliotecas nativas: $(cd "$OUT/native/lib" && echo *)"
elif [[ "${WBA_REQUIRE_NATIVE:-1}" == "1" ]]; then
  echo "Faltan las bibliotecas nativas en $JNI: ejecuta tools/build_native.sh (o WBA_REQUIRE_NATIVE=0)" >&2
  exit 1
fi
"$BT/zipalign" -f -p 4 "$OUT/unaligned.apk" "$OUT/aligned.apk"

echo "==> 5/6 Firma (apksigner, esquemas v1+v2+v3)"
KS="${WBA_KEYSTORE:-$HERE/build/local-test.keystore}"
KS_PASS="${WBA_KEYSTORE_PASS:-android}"
ALIAS="${WBA_KEY_ALIAS:-wba}"
if [[ ! -f "$KS" ]]; then
  echo "    (sin WBA_KEYSTORE: se crea un almacén de pruebas en $KS)"
  keytool -genkeypair -keystore "$KS" -storepass "$KS_PASS" -keypass "$KS_PASS" -alias "$ALIAS" \
    -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=Web Book Archiver (pruebas)" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass "pass:$KS_PASS" --ks-key-alias "$ALIAS" \
  --min-sdk-version "$MIN_SDK" --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --out "$OUT/$APK_NAME" "$OUT/aligned.apk"

echo "==> 6/6 Verificación"
"$BT/apksigner" verify --verbose --min-sdk-version "$MIN_SDK" "$OUT/$APK_NAME" | head -5 || true
"$BT/aapt2" dump badging "$OUT/$APK_NAME" | head -3 || true
ls -la "$OUT/$APK_NAME"
echo "APK: $OUT/$APK_NAME"
