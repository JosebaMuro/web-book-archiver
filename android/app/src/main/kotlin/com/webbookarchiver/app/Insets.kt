package com.webbookarchiver.app

import android.app.Activity
import android.os.Build
import android.view.View
import android.view.WindowInsets

/**
 * Evita que las barras del sistema (estado, título, navegación, recorte de la
 * cámara) y el teclado tapen el contenido cuando Android dibuja de borde a borde
 * (Android 15+). Si el sistema ya deja hueco, los márgenes recibidos son 0.
 */
object Insets {
    fun apply(activity: Activity) {
        if (Build.VERSION.SDK_INT < 35) return
        val content = activity.findViewById<View>(android.R.id.content) ?: return
        content.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime(),
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        content.requestApplyInsets()
    }
}
