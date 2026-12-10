package com.webbookarchiver.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import com.webbookarchiver.core.Urls

/**
 * Navegador visible que comparte cookies y agente de usuario con el rastreo.
 * Sirve para iniciar sesión en tus cuentas, aceptar avisos o resolver un captcha
 * a mano: después, «Archivar esta página» vuelve a la pantalla principal con la
 * dirección puesta y el archivado usa esa misma sesión.
 */
class BrowserActivity : Activity() {

    companion object {
        const val EXTRA_URL = "url"
        const val RESULT_URL = "result_url"
    }

    private lateinit var webView: WebView
    private lateinit var address: EditText
    private lateinit var progress: ProgressBar

    private fun dp(v: Int): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Navegar e iniciar sesión"

        address = EditText(this).apply {
            hint = "https://…"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                    go(text.toString()); true
                } else false
            }
        }
        val goButton = Button(this, null, android.R.attr.buttonStyleSmall).apply {
            text = "Ir"
            setOnClickListener { go(address.text.toString()) }
        }
        val useButton = Button(this, null, android.R.attr.buttonStyleSmall).apply {
            text = "Archivar esta"
            setOnClickListener { useCurrent() }
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(4), dp(8), 0)
            addView(address, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(goButton)
            addView(useButton)
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }

        webView = WebView(this)
        val opts = BrowserProfile.load(this)
        BrowserProfile.configure(this, webView, opts)
        webView.settings.builtInZoomControls = true
        webView.settings.displayZoomControls = false
        webView.webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                // Página demasiado pesada para la memoria: se cierra esta pantalla, no la app.
                android.widget.Toast.makeText(this@BrowserActivity, "La página era demasiado pesada y el navegador se cerró.", android.widget.Toast.LENGTH_LONG).show()
                (view.parent as? android.view.ViewGroup)?.removeView(view)
                try { view.destroy() } catch (_: Exception) {}
                finish()
                return true
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme?.lowercase()
                return scheme != "http" && scheme != "https"
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (!address.hasFocus()) address.setText(url)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (!address.hasFocus()) address.setText(url)
                CookieManager.getInstance().flush() // la sesión queda guardada aunque se cierre la app
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                handler.cancel()
                Toast.makeText(this@BrowserActivity, "Certificado HTTPS no válido en ${error.url}", Toast.LENGTH_LONG).show()
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress >= 100) View.INVISIBLE else View.VISIBLE
            }

            override fun onReceivedTitle(view: WebView, title: String?) {
                if (!title.isNullOrBlank()) this@BrowserActivity.title = title
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar)
            addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)))
            addView(webView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
        Insets.apply(this)

        val start = savedInstanceState?.getString(EXTRA_URL) ?: intent.getStringExtra(EXTRA_URL)
        if (!start.isNullOrBlank()) go(start) else address.requestFocus()
    }

    private fun go(raw: String) {
        val text = raw.trim()
        if (text.isEmpty()) return
        val url = try {
            Urls.ensureScheme(text)
        } catch (_: Exception) {
            text
        }
        address.clearFocus()
        address.setText(url)
        webView.loadUrl(url, mapOf("Accept-Language" to BrowserProfile.acceptLanguage()))
    }

    private fun useCurrent() {
        val url = webView.url ?: address.text.toString()
        if (url.isBlank() || url == "about:blank") return
        CookieManager.getInstance().flush()
        setResult(RESULT_OK, Intent().putExtra(RESULT_URL, url))
        finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.url?.let { outState.putString(EXTRA_URL, it) }
    }

    @Deprecated("API de Activity; basta para volver atrás en el historial del WebView")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Recargar")
        menu.add(0, 2, 1, "Archivar esta página")
        menu.add(0, 3, 2, "Cerrar todas las sesiones (borrar cookies)")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            1 -> webView.reload()
            2 -> useCurrent()
            3 -> AlertDialog.Builder(this)
                .setTitle("¿Cerrar todas las sesiones?")
                .setMessage("Se borran las cookies, el almacenamiento y la caché del navegador integrado. Tendrás que volver a iniciar sesión en las webs.")
                .setPositiveButton("Borrar") { _, _ ->
                    BrowserProfile.clearSession(this) {
                        runOnUiThread {
                            Toast.makeText(this, "Sesiones cerradas", Toast.LENGTH_SHORT).show()
                            webView.reload()
                        }
                    }
                }
                .setNegativeButton("Cancelar", null)
                .show()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    override fun onPause() {
        CookieManager.getInstance().flush()
        webView.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onDestroy() {
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }
}
