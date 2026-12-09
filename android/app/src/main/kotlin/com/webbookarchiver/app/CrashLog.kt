package com.webbookarchiver.app

import android.content.Context
import android.os.Build
import com.webbookarchiver.core.Version
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Guarda el último fallo de la app (excepción no capturada o error al iniciar el
 * archivado) en un fichero, para enseñarlo al volver a abrirla. Así un fallo en
 * un móvil concreto deja rastro en vez de "no hacer nada".
 */
object CrashLog {
    @Volatile private var installed = false

    private fun file(context: Context) = File(context.filesDir, "ultimo_error.txt")

    fun install(context: Context) {
        if (installed) return
        installed = true
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try { record(app, "Fallo en el hilo «${thread.name}»", e) } catch (_: Throwable) {}
            previous?.uncaughtException(thread, e)
        }
    }

    fun record(context: Context, what: String, e: Throwable) {
        val sw = StringWriter()
        e.printStackTrace(PrintWriter(sw))
        val text = buildString {
            append(what).append('\n')
            append("Fecha: ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date())).append('\n')
            append("App: ").append(Version.NAME).append(" · Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(") · ")
                .append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append("\n\n")
            append(sw.toString().take(12000))
        }
        file(context).writeText(text)
    }

    /** Devuelve el informe pendiente (y lo borra), o null si no hubo fallos. */
    fun takePending(context: Context): String? {
        val f = file(context)
        if (!f.isFile) return null
        return try { f.readText() } catch (_: Exception) { null } finally { f.delete() }
    }
}
