package com.webbookarchiver.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.File

/**
 * Visor del grafo de conocimiento dentro de la app: abre el .grafo.html desde su
 * carpeta, así las imágenes, el audio y el vídeo de media/ se ven y se reproducen.
 */
class GraphActivity : Activity() {
    companion object {
        private const val EXTRA_FILE = "file"
        fun open(context: Context, file: File) {
            context.startActivity(Intent(context, GraphActivity::class.java).putExtra(EXTRA_FILE, file.absolutePath))
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = intent.getStringExtra(EXTRA_FILE)
        val file = path?.let { File(it) }
        val root = ArchiveService.archivesRoot(this).canonicalFile
        if (file == null || !file.isFile || !file.canonicalPath.startsWith(root.path + File.separator)) {
            finish()
            return
        }
        title = "Grafo de conocimiento"
        val wv = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.allowFileAccess = true // solo para los ficheros del propio archivo (media/)
            settings.domStorageEnabled = false
            settings.mediaPlaybackRequiresUserGesture = true
            webViewClient = object : WebViewClient() {
                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    // Página demasiado pesada para la memoria: se cierra esta pantalla, no la app.
                    android.widget.Toast.makeText(this@GraphActivity, "La página era demasiado pesada y el navegador se cerró.", android.widget.Toast.LENGTH_LONG).show()
                    (view.parent as? android.view.ViewGroup)?.removeView(view)
                    try { view.destroy() } catch (_: Exception) {}
                    finish()
                    return true
                }
                override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean {
                    val u = request.url
                    if (u.scheme == "http" || u.scheme == "https") {
                        // Los enlaces a la web original se abren en el navegador.
                        try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (_: Exception) {}
                        return true
                    }
                    return false
                }
            }
        }
        setContentView(wv)
        Insets.apply(this)
        wv.loadUrl("file://" + file.canonicalPath)
    }
}
