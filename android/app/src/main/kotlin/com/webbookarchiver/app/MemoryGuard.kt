package com.webbookarchiver.app

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.webbookarchiver.core.MemoryBudget
import java.io.File

/**
 * Gestión de memoria de la app: presupuesto calculado al arrancar según la RAM
 * libre del sistema y copias reducidas de las imágenes grandes (para el PDF y
 * para la visión de la IA), que se decodifican con muestreo para no cargar nunca
 * un bitmap enorme en memoria.
 */
object MemoryGuard {

    /**
     * Evalúa la RAM del sistema ahora mismo y fija la reserva de trabajo (como mucho
     * 3 GB, menos si el móvil va justo) y el presupuesto para el contenido.
     */
    fun configure(context: Context): String {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val lowRam = am.isLowRamDevice
        val budget = MemoryBudget.configure(info.availMem, lowRam, info.lowMemory)
        val reserve = MemoryBudget.reserve
        val mb = { b: Long -> b / (1024 * 1024) }
        return "reserva de trabajo ${mb(reserve)} MB (máx. 3072 MB; RAM libre del sistema: ${mb(info.availMem)} de " +
            "${mb(info.totalMem)} MB${if (lowRam) "; móvil con poca RAM" else ""}${if (info.lowMemory) "; Android avisa de memoria baja" else ""}); " +
            "${mb(budget)} MB para el contenido en la app (memoria máxima de la app: ${mb(Runtime.getRuntime().maxMemory())} MB)"
    }

    /**
     * Entre volúmenes: suelta la memoria del que acaba de terminar y vuelve a evaluar
     * la RAM libre. Si el sistema va más justo que al empezar, baja la reserva (y con
     * ella el tamaño de las cachés). Devuelve un aviso para el registro o null.
     */
    fun release(context: Context): String? {
        System.gc()
        val before = MemoryBudget.reserve
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val now = MemoryBudget.reserve(info.availMem, am.isLowRamDevice, info.lowMemory)
        if (now >= before) return null
        MemoryBudget.configure(info.availMem, am.isLowRamDevice, info.lowMemory)
        return "[i] El sistema tiene menos RAM libre (${info.availMem / (1024 * 1024)} MB): reserva de trabajo " +
            "reducida a ${now / (1024 * 1024)} MB."
    }

    /** Tamaño en píxeles de una imagen sin decodificarla, o null si Android no sabe leerla. */
    fun imageSize(file: File): Pair<Int, Int>? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, o)
        return if (o.outWidth > 0 && o.outHeight > 0) o.outWidth to o.outHeight else null
    }

    /**
     * Copia de [src] con el lado mayor de como mucho [maxDim] píxeles en [dest]
     * (sin extensión: se añade .jpg o .png). Devuelve null si no hace falta reducirla
     * o no se puede leer. Se decodifica ya muestreada (inSampleSize): nunca se carga
     * la imagen completa.
     */
    fun downscale(src: File, maxDim: Int, dest: File, maxBytes: Long = 1_500_000): File? {
        val (w, h) = imageSize(src) ?: return null
        if (maxOf(w, h) <= maxDim && src.length() <= maxBytes) return null
        var sample = 1
        while (maxOf(w, h) / (sample * 2) >= maxDim) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bmp = try { BitmapFactory.decodeFile(src.path, opts) } catch (_: OutOfMemoryError) { null } ?: return null
        try {
            val big = maxOf(bmp.width, bmp.height)
            if (big > maxDim) {
                val k = maxDim.toFloat() / big
                val scaled = Bitmap.createScaledBitmap(bmp, maxOf(1, (bmp.width * k).toInt()), maxOf(1, (bmp.height * k).toInt()), true)
                if (scaled !== bmp) { bmp.recycle(); bmp = scaled }
            }
            val png = bmp.hasAlpha()
            val out = File(dest.path + if (png) ".png" else ".jpg")
            out.parentFile?.mkdirs()
            out.outputStream().buffered().use { bmp.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 85, it) }
            return out
        } catch (_: OutOfMemoryError) {
            return null
        } finally {
            bmp.recycle()
        }
    }

    /**
     * Imagen apta para el modelo de visión: las grandes se reducen a 1024 px en la
     * caché (el codificador de Gemma trabaja a menos resolución). Si no se puede
     * reducir una imagen enorme, se omite (null) en vez de arriesgar la memoria.
     */
    fun forVision(dir: File, path: String): String? {
        val f = File(path)
        if (!f.isFile) return null
        dir.mkdirs()
        val key = com.webbookarchiver.core.Urls.sha256Hex(f.absolutePath + "|" + f.length() + "|" + f.lastModified()).take(24)
        dir.listFiles { x -> x.name.startsWith(key) }?.firstOrNull()?.let { return it.path }
        val small = downscale(f, 1024, File(dir, key), maxBytes = 2_000_000)
        if (small != null) {
            // Caché acotada: se borran las más antiguas.
            dir.listFiles()?.sortedBy { it.lastModified() }?.dropLast(60)?.forEach { it.delete() }
            return small.path
        }
        val size = imageSize(f)
        return if (size == null || maxOf(size.first, size.second) <= 4096) path else null
    }
}
