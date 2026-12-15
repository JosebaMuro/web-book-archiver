package com.webbookarchiver.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import com.webbookarchiver.core.llm.ImageResult
import com.webbookarchiver.core.llm.LocalImageEngine
import com.webbookarchiver.core.llm.LocalSdServer
import com.webbookarchiver.core.llm.ModelDownloader
import com.webbookarchiver.core.llm.ProviderException
import com.webbookarchiver.core.llm.SdServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket

/**
 * Motor local de imágenes del móvil: stable-diffusion.cpp (sd-server, que va en
 * el APK como libsdserver.so) con SD-Turbo, descargado la primera vez (2 GB,
 * SHA-256 comprobado). Si el usuario pone la URL de su propio servidor local
 * (sd-server, LocalAI…, p. ej. en su PC), se usa ese en su lugar.
 */
class SdLocalEngine(private val ctx: Context, private val config: AiConfig) : LocalImageEngine {
    private val server = File(ctx.applicationInfo.nativeLibraryDir, "libsdserver.so")
    val modelsDir: File get() = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "modelos-imagen").apply { mkdirs() }
    val model: File get() = File(modelsDir, SdServer.MODEL_NAME)
    @Volatile private var proc: Process? = null
    @Volatile private var port = -1
    @Volatile var downloader: ModelDownloader? = null
        private set

    /** El APK lleva el motor y el móvil puede ejecutarlo (Android 9+). */
    val installed: Boolean get() = Build.VERSION.SDK_INT >= 28 && server.isFile

    private fun own(): LocalSdServer? = config.imagesLocalUrl.trim().takeIf { it.isNotEmpty() }?.let { LocalSdServer(it, ::square) }

    override val name: String get() = own()?.name ?: "Motor local (stable-diffusion.cpp · SD-Turbo)"

    override fun available(): Boolean = own() != null || (installed && model.isFile)

    override fun generate(prompt: String, image: ByteArray?, mime: String?): ImageResult {
        own()?.let { return it.generate(prompt, image, mime) }
        val base = start()
        return ImageResult(SdServer.request(base, prompt, image?.let(::square)), "image/png", name)
    }

    /** Descarga el modelo (se puede reanudar). Bloquea: llamar desde un hilo. */
    fun download(progress: (Long, Long) -> Unit) {
        val d = ModelDownloader().also { downloader = it }
        try {
            d.download(SdServer.MODEL_URL, model, SdServer.MODEL_SIZE, SdServer.MODEL_SHA256) { done, total -> progress(done, total) }
        } finally { downloader = null }
    }

    @Synchronized
    private fun start(): String {
        proc?.let { if (it.isAlive) return "http://127.0.0.1:$port" }
        if (!available()) throw ProviderException("motor local", 0, "falta el modelo SD-Turbo: descárgalo en Avatar lector › IA para las poses")
        port = ServerSocket(0).use { it.localPort }
        val cmd = listOf(server.path, "-m", model.path, "--listen-ip", "127.0.0.1", "--listen-port", "$port") + SdServer.SERVER_ARGS
        val p = ProcessBuilder(cmd).directory(modelsDir).redirectErrorStream(true)
            .redirectOutput(File(ctx.cacheDir, "sd-server.log")).start()
        proc = p
        val base = "http://127.0.0.1:$port"
        val end = System.currentTimeMillis() + 600_000
        while (System.currentTimeMillis() < end) { // cargar 2 GB en el móvil tarda
            if (!p.isAlive) { proc = null; throw ProviderException("motor local", 0, "sd-server se cerró al arrancar (código ${p.exitValue()})") }
            if (SdServer.ready(base)) return base
            Thread.sleep(1000)
        }
        stop()
        throw ProviderException("motor local", 0, "sd-server no terminó de cargar el modelo a tiempo")
    }

    fun stop() {
        proc?.destroy()
        proc = null
    }

    /** La imagen en 512×512, recortada al centro (lo que espera SD-Turbo). */
    private fun square(bytes: ByteArray): ByteArray {
        val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return bytes
        val s = minOf(src.width, src.height)
        val crop = Bitmap.createBitmap(src, (src.width - s) / 2, (src.height - s) / 2, s, s)
        val out = Bitmap.createScaledBitmap(crop, SdServer.SIDE, SdServer.SIDE, true)
        return ByteArrayOutputStream().also { out.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }
}
