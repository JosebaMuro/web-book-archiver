package com.webbookarchiver.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.webbookarchiver.core.AdCleaner
import com.webbookarchiver.core.BytesResult
import com.webbookarchiver.core.Fetcher
import com.webbookarchiver.core.RenderResult
import com.webbookarchiver.core.StaticFetcher
import com.webbookarchiver.core.Urls
import org.json.JSONArray
import java.io.ByteArrayInputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Motor con navegador para Android: sustituye a Playwright/Chromium. Carga cada
 * página en un WebView invisible (que ejecuta JavaScript, así que sirve para
 * webs SPA), espera a que la red se calme, hace scroll para el lazy-loading y
 * devuelve el HTML renderizado. Las peticiones a redes publicitarias se bloquean.
 *
 * Se usa desde el hilo del rastreo: cada llamada bloquea ese hilo mientras el
 * WebView trabaja en el hilo principal.
 */
class WebViewFetcher(
    private val context: Context,
    private val timeoutMs: Int = 25000,
    private val blockAds: Boolean = true,
    private val ignoreHttpsErrors: Boolean = false,
) : Fetcher {

    override val name = "browser"

    private val main = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var userAgent: String = com.webbookarchiver.core.USER_AGENT

    // Estado de la página en curso (se reinicia en cada render).
    @Volatile private var pageFinished = false
    @Volatile private var mainStatus: Int? = null
    @Volatile private var mainError: String? = null
    @Volatile private var nonHtmlType: String? = null
    private val lastRequestAt = AtomicLong(0)
    private val sniffed = Collections.synchronizedList(mutableListOf<String>())

    /** Descargas de medios y robots.txt: HTTP directo con las cookies y el agente del WebView. */
    private val http by lazy {
        object : StaticFetcher(timeoutMs, ignoreHttpsErrors, userAgent) {
            override fun extraHeaders(url: String): Map<String, String> {
                val cookie = try { CookieManager.getInstance().getCookie(url) } catch (_: Exception) { null }
                return if (cookie.isNullOrEmpty()) emptyMap() else mapOf("Cookie" to cookie)
            }
        }
    }

    companion object {
        private val MEDIA_EXTS = listOf(".mp3", ".m4a", ".aac", ".ogg", ".oga", ".opus", ".wav", ".flac",
            ".mp4", ".webm", ".m4v", ".mov", ".ogv")
        private const val SCROLL_JS = """
(function () {
  window.__wbaScrollDone = false;
  if (!document.body) { window.__wbaScrollDone = true; return; }
  var step = Math.max(350, Math.floor((window.innerHeight || 900) * 0.85));
  var maxScroll = Math.min(document.body.scrollHeight, 15000);
  var y = 0;
  function next() {
    if (y >= maxScroll) { window.scrollTo(0, 0); setTimeout(function () { window.__wbaScrollDone = true; }, 350); return; }
    window.scrollTo(0, y); y += step; setTimeout(next, 110);
  }
  next();
})();
"""
    }

    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var result: Result<T>? = null
        val latch = CountDownLatch(1)
        main.post {
            result = runCatching(block)
            latch.countDown()
        }
        latch.await()
        return result!!.getOrThrow()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(): WebView {
        webView?.let { return it }
        return onMain {
            val wv = WebView(context)
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                loadsImagesAutomatically = true
                mediaPlaybackRequiresUserGesture = true
                cacheMode = WebSettings.LOAD_DEFAULT
                allowFileAccess = false
                allowContentAccess = false
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = false
                // Vista de escritorio ancha: más contenido en el HTML y menos menús móviles.
                useWideViewPort = true
                loadWithOverviewMode = true
            }
            userAgent = wv.settings.userAgentString + " WebBookArchiver/1.1"
            wv.settings.userAgentString = userAgent
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(wv, false)
            wv.webViewClient = Client()
            wv.setDownloadListener { _, _, _, mimetype, _ ->
                nonHtmlType = mimetype ?: "desconocido"
                pageFinished = true
            }
            // El WebView no se muestra, pero necesita un tamaño para maquetar
            // (window.innerHeight, imágenes perezosas, etc.).
            val w = 1280
            val h = 2000
            wv.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            wv.layout(0, 0, w, h)
            wv.onResume()
            wv.resumeTimers()
            webView = wv
            wv
        }
    }

    private inner class Client : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url.toString()
            lastRequestAt.set(SystemClock.uptimeMillis())
            if (blockAds && !request.isForMainFrame && AdCleaner.isAdUrlStatic(url)) {
                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            }
            val path = Urls.parse(url).path.lowercase()
            if (MEDIA_EXTS.any { path.endsWith(it) } && url !in sniffed) sniffed.add(url)
            return null
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val scheme = request.url.scheme?.lowercase()
            // Solo se navega por http(s); intent://, market://, etc. se ignoran.
            return scheme != "http" && scheme != "https"
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            lastRequestAt.set(SystemClock.uptimeMillis())
        }

        override fun onPageFinished(view: WebView, url: String?) {
            pageFinished = true
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
            if (request.isForMainFrame) mainStatus = errorResponse.statusCode
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) {
                mainError = error.description?.toString() ?: "error de red (${error.errorCode})"
                pageFinished = true
            }
        }

        @SuppressLint("WebViewClientOnReceivedSslError")
        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            if (ignoreHttpsErrors) {
                handler.proceed()
            } else {
                handler.cancel()
                if (error.url == view.url || mainStatus == null) mainError = "certificado HTTPS no válido"
            }
        }
    }

    private fun evaluate(script: String, waitMs: Long = 10000): String? {
        val latch = CountDownLatch(1)
        var value: String? = null
        main.post {
            val wv = webView
            if (wv == null) latch.countDown() else wv.evaluateJavascript(script) { v ->
                value = v
                latch.countDown()
            }
        }
        latch.await(waitMs, TimeUnit.MILLISECONDS)
        return value
    }

    /** Convierte el resultado de evaluateJavascript (un literal JSON) en texto. */
    private fun decodeJsString(raw: String?): String? {
        if (raw == null || raw == "null" || raw == "undefined") return null
        return try { JSONArray("[$raw]").getString(0) } catch (_: Exception) { null }
    }

    override fun render(url: String): RenderResult {
        val wv = ensureWebView()
        pageFinished = false
        mainStatus = null
        mainError = null
        nonHtmlType = null
        sniffed.clear()
        lastRequestAt.set(SystemClock.uptimeMillis())
        onMain {
            wv.stopLoading()
            wv.loadUrl(url)
        }

        // 1) Espera al evento de carga (equivale a "domcontentloaded" con tiempo límite).
        val start = SystemClock.uptimeMillis()
        while (!pageFinished) {
            if (SystemClock.uptimeMillis() - start > timeoutMs) {
                onMain { wv.stopLoading() }
                return RenderResult(null, url, error = "tiempo de espera agotado (${timeoutMs / 1000} s)")
            }
            Thread.sleep(100)
        }
        nonHtmlType?.let { return RenderResult(null, url, error = "contenido no HTML ($it)") }
        mainError?.let { return RenderResult(null, url, status = mainStatus, error = it) }
        mainStatus?.let { if (it >= 400) return RenderResult(null, onMain { wv.url } ?: url, status = it, error = "HTTP $it") }

        // 2) "networkidle": 1 s sin peticiones nuevas, como mucho 7 s.
        val idleStart = SystemClock.uptimeMillis()
        while (SystemClock.uptimeMillis() - idleStart < 7000 &&
            SystemClock.uptimeMillis() - lastRequestAt.get() < 1000
        ) Thread.sleep(150)

        // 3) Scroll para activar imágenes perezosas (no es crítico si falla).
        try {
            evaluate(SCROLL_JS)
            val scrollStart = SystemClock.uptimeMillis()
            while (SystemClock.uptimeMillis() - scrollStart < 8000) {
                if (evaluate("window.__wbaScrollDone === true", 2000) == "true") break
                Thread.sleep(150)
            }
        } catch (_: Exception) {
        }

        val html = decodeJsString(evaluate("document.documentElement ? document.documentElement.outerHTML : ''", 20000))
        val finalUrl = onMain { wv.url } ?: url
        if (html.isNullOrEmpty()) return RenderResult(null, finalUrl, status = mainStatus, error = "no se pudo leer el HTML")
        return RenderResult("<!DOCTYPE html>$html", finalUrl, sniffedMedia = sniffed.toList(), status = mainStatus ?: 200)
    }

    override fun fetchBytes(url: String, maxBytes: Long?): BytesResult {
        ensureWebView() // fija el agente de usuario antes de crear el cliente HTTP
        return http.fetchBytes(url, maxBytes)
    }

    override fun fetchText(url: String): String? {
        ensureWebView()
        return http.fetchText(url)
    }

    override fun close() {
        val wv = webView ?: return
        webView = null
        main.post {
            try {
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.destroy()
            } catch (_: Exception) {
            }
        }
    }
}
