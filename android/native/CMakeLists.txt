# Puente JNI entre la app y llama.cpp (inferencia local de modelos GGUF).
# Se compila con tools/build_native.sh (NDK) o, para las pruebas en el ordenador,
# con el compilador del sistema.
cmake_minimum_required(VERSION 3.22)
project(wbllama C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(NOT DEFINED LLAMA_SRC)
    message(FATAL_ERROR "Indica -DLLAMA_SRC=/ruta/a/llama.cpp")
endif()

set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)

if(ANDROID)
    # Igual que el ejemplo oficial llama.android: una variante de CPU por familia
    # de procesador (ARMv8.0 ... ARMv9.2) que se elige al arrancar.
    set(BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
    set(GGML_BACKEND_DL ON CACHE BOOL "" FORCE)
    set(GGML_CPU_ALL_VARIANTS ON CACHE BOOL "" FORCE)
    if(ANDROID_ABI STREQUAL "arm64-v8a")
        set(GGML_OPENMP ON CACHE BOOL "" FORCE)
        set(GGML_CPU_KLEIDIAI ON CACHE BOOL "" FORCE)
    else()
        set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
    endif()
else()
    set(BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
endif()

add_subdirectory(${LLAMA_SRC} build-llama)

find_package(JNI QUIET)
add_library(wbllama SHARED wbllama_jni.cpp)
target_include_directories(wbllama PRIVATE ${LLAMA_SRC}/include ${LLAMA_SRC}/ggml/include)
if(NOT ANDROID AND JNI_FOUND)
    target_include_directories(wbllama PRIVATE ${JNI_INCLUDE_DIRS})
endif()
target_link_libraries(wbllama llama ggml)
if(ANDROID)
    target_link_libraries(wbllama android log)
    target_link_options(wbllama PRIVATE "-Wl,-z,max-page-size=16384")
endif()
