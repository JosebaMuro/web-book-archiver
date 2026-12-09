# LiteRT-LM (Google, Apache 2.0)

Motor de los modelos `.litertlm` (Gemma 4) en la GPU/NPU del móvil. Copiado del
Maven de Google (`com.google.ai.edge.litertlm:litertlm-android:0.20.1` y
`com.google.ai.edge.litert:litert{,-api,-gpu}:2.4.1`) por el workflow
`.github/workflows/vendor-litertlm.yml` de la rama `vendor/litertlm`, porque el
Maven de Google no es accesible desde todos los entornos de compilación.

`tools/build_apk.sh` extrae de los `.aar` el `classes.jar` (para compilar y para
R8) y las bibliotecas nativas `arm64-v8a` (`liblitertlm_jni.so`, `libLiteRt.so`,
`libLiteRtClGlAccelerator.so`, `liblitert_jni.so`). Para actualizar: ejecuta el
workflow, cambia las versiones aquí y en `app/build.gradle.kts`.

Dependencias de Maven Central que se resuelven con Gradle: gson 2.14.0,
kotlin-reflect 2.4.0 y kotlinx-coroutines-android 1.11.0.
