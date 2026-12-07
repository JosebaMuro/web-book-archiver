package com.webbookarchiver.core.llm

/** Recibe la salida de [LlamaNative.nativeGenerate] trozo a trozo. */
interface NativeGenerationCallback {
    /** Trozo de texto en UTF-8 (puede partir un carácter). Devuelve false para parar. */
    fun onPiece(bytes: ByteArray): Boolean
    fun onPromptTokens(count: Int)
}

/**
 * Funciones de la biblioteca nativa libwbllama (llama.cpp). Ver native/wbllama_jni.cpp.
 * En Android la biblioteca va dentro del APK; en las pruebas del ordenador se
 * compila para el sistema y se indica con -Dwba.llama.lib.
 */
object LlamaNative {
    @Volatile private var loaded = false

    /**
     * Carga la biblioteca e inicializa los backends de CPU. [backendDir] es la
     * carpeta con las variantes libggml-cpu-*.so (nativeLibraryDir en Android).
     */
    @Synchronized
    fun ensureLoaded(backendDir: String? = null) {
        if (loaded) return
        val explicit = System.getProperty("wba.llama.lib")
        if (explicit != null) System.load(explicit) else System.loadLibrary("wbllama")
        nativeInit(backendDir ?: "")
        loaded = true
    }

    val isLoaded: Boolean get() = loaded

    @JvmStatic external fun nativeInit(backendDir: String)
    @JvmStatic external fun nativeSystemInfo(): String
    @JvmStatic external fun nativeLoad(path: String, nCtx: Int, nThreads: Int): Long
    @JvmStatic external fun nativeFree(handle: Long)
    @JvmStatic external fun nativeContextSize(handle: Long): Int
    @JvmStatic external fun nativeApplyTemplate(handle: Long, roles: Array<String>, contents: Array<ByteArray>, addAssistant: Boolean): ByteArray?
    @JvmStatic external fun nativeCountTokens(handle: Long, text: ByteArray): Int
    @JvmStatic external fun nativeGenerate(
        handle: Long, prompt: ByteArray, maxTokens: Int, temperature: Float, topP: Float, topK: Int,
        minP: Float, repeatPenalty: Float, seed: Int, callback: NativeGenerationCallback,
    ): Int
}
