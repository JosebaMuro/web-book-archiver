# Motor local de IA (llama.cpp + JNI)

`wbllama_jni.cpp` es el puente entre Kotlin (`core/.../llm/LlamaNative.kt`) y
[llama.cpp](https://github.com/ggml-org/llama.cpp) (licencia MIT), fijado en el
commit que indica `tools/build_native.sh`.

## Para Android

```bash
android/tools/build_native.sh                     # con ANDROID_NDK instalado
WBA_NDK_DOCKER=cimg/android:2026.11.4-ndk android/tools/build_native.sh   # sin NDK local
```

Deja en `android/build/jniLibs/<abi>/` `libwbllama.so`, `libllama.so`, `libggml*.so`
(una variante de CPU por microarquitectura: llama.cpp elige la mejor al arrancar),
`libc++_shared.so` y, en arm64, `libomp.so`. `build_apk.sh` las mete en el APK.

## Para el ordenador (pruebas)

```bash
git clone https://github.com/ggml-org/llama.cpp ~/llama.cpp   # mismo commit
cmake -S android/native -B ~/nb-host -G Ninja -DCMAKE_BUILD_TYPE=Release -DLLAMA_SRC=$HOME/llama.cpp
ninja -C ~/nb-host
# Modelo diminuto con pesos aleatorios (solo comprueba que todo funciona):
python3 -I android/native/make_tiny_model.py ~/llama.cpp ~/tiny-qwen2.gguf
cd android && WBA_LLAMA_LIB=~/nb-host/libwbllama.so WBA_LLAMA_MODEL=~/tiny-qwen2.gguf gradle :core:test
```

Sin esas dos variables, las pruebas del motor local se saltan y el resto se ejecuta igual.
