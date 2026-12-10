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
    private val options: BrowserOptions = BrowserOptions(),
    private val log: (String) -> Unit = {},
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
    @Volatile private var retryAfter: Int? = null
    /** El proceso de Chromium de la página se cerró (casi siempre por falta de memoria). */
    @Volatile private var rendererGone = false
    private val lastRequestAt = AtomicLong(0)
    private val sniffed = Collections.synchronizedList(mutableListOf<String>())

    /** Descargas de medios y robots.txt: HTTP directo con las cookies y el agente del WebView. */
    private val http by lazy {
        object : StaticFetcher(timeoutMs, ignoreHttpsErrors, userAgent) {
            override val acceptLanguage = BrowserProfile.acceptLanguage()
            override fun extraHeaders(url: String): Map<String, String> {
                val cookie = try { CookieManager.getInstance().getCookie(url) } catch (_: Exception) { null }
                return if (cookie.isNullOrEmpty()) emptyMap() else mapOf("Cookie" to cookie)
            }
        }
    }

    companion object {
        private val MEDIA_EXTS = listOf(".mp3", ".m4a", ".aac", ".ogg", ".oga", ".opus", ".wav", ".flac",
            ".mp4", ".webm", ".m4v", ".mov", ".ogv")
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
            userAgent = BrowserProfile.configure(context, wv, options)
            wv.settings.setSupportMultipleWindows(false)
            wv.settings.javaScriptCanOpenWindowsAutomatically = false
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
            pageFinished = false
            lastRequestAt.set(SystemClock.uptimeMillis())
        }

        override fun onPageFinished(view: WebView, url: String?) {
            pageFinished = true
        }

        /**
         * Una página enorme puede agotar la memoria del proceso de Chromium. Sin esto
         * Android cierra la app entera; así solo se pierde esa página, se descarta el
         * WebView y la siguiente se carga en uno nuevo.
         */
        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
            rendererGone = true
            mainError = if (detail.didCrash()) "el navegador falló con esta página"
            else "el navegador se quedó sin memoria con esta página (se omite)"
            pageFinished = true
            if (webView === view) webView = null
            try { view.destroy() } catch (_: Exception) {}
            return true
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
            if (request.isForMainFrame) {
                mainStatus = errorResponse.statusCode
                retryAfter = com.webbookarchiver.core.RenderResult.parseRetryAfter(
                    errorResponse.responseHeaders?.entries?.firstOrNull { it.key.equals("Retry-After", true) }?.value)
            }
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

    private fun waitUntil(maxMs: Long, cond: () -> Boolean): Boolean {
        val t0 = SystemClock.uptimeMillis()
        while (SystemClock.uptimeMillis() - t0 < maxMs) {
            if (cond()) return true
            Thread.sleep(150)
        }
        return cond()
    }

    /** "networkidle": [quietMs] sin peticiones nuevas, como mucho [maxMs]. */
    private fun waitNetworkIdle(quietMs: Long = 1000, maxMs: Long = 7000) {
        waitUntil(maxMs) { SystemClock.uptimeMillis() - lastRequestAt.get() >= quietMs }
    }

    private fun title(): String = decodeJsString(evaluate(PageScripts.TITLE, 3000)) ?: ""

    override fun render(url: String): RenderResult {
        val wv = ensureWebView()
        pageFinished = false
        mainStatus = null
        mainError = null
        nonHtmlType = null
        retryAfter = null
        rendererGone = false
        sniffed.clear()
        lastRequestAt.set(SystemClock.uptimeMillis())
        onMain {
            wv.stopLoading()
            wv.loadUrl(url, mapOf("Accept-Language" to BrowserProfile.acceptLanguage()))
        }

        // 1) Espera al evento de carga (equivale a "domcontentloaded" con tiempo límite).
        if (!waitUntil(timeoutMs.toLong()) { pageFinished }) {
            onMain { wv.stopLoading() }
            return RenderResult(null, url, error = "tiempo de espera agotado (${timeoutMs / 1000} s)")
        }
        nonHtmlType?.let { return RenderResult(null, url, error = "contenido no HTML ($it)") }
        mainError?.let { return RenderResult(null, url, status = mainStatus, error = it) }

        // 2) Páginas de comprobación anti-bots que se resuelven solas en un navegador
        //    (unos segundos de JavaScript): se espera a que redirijan al contenido.
        if (PageScripts.CHALLENGE_TITLE.containsMatchIn(title())) {
            log("[i] La web está comprobando el navegador; esperando…")
            mainStatus = null
            val passed = waitUntil(30000) { !PageScripts.CHALLENGE_TITLE.containsMatchIn(title()) }
            if (!passed) {
                return RenderResult(null, onMain { wv.url } ?: url, status = mainStatus,
                    error = "la web pide una verificación (captcha). Ábrela en «Navegar e iniciar sesión», " +
                        "resuélvela tú y vuelve a archivar")
            }
            waitUntil(timeoutMs.toLong()) { pageFinished }
        }
        mainStatus?.let {
            if (it >= 400) return RenderResult(null, onMain { wv.url } ?: url, status = it, error = "HTTP $it", retryAfterSec = retryAfter)
        }

        // 3) Red en calma y espera extra opcional para webs lentas.
        waitNetworkIdle()
        if (options.extraWaitSec > 0) Thread.sleep(options.extraWaitSec * 1000L)

        // 4) Avisos de cookies y capas que tapan el contenido.
        if (options.dismissOverlays) {
            try {
                evaluate(PageScripts.DISMISS_OVERLAYS, 4000)
                Thread.sleep(700)
                evaluate(PageScripts.DISMISS_OVERLAYS, 4000) // segundo nivel (p. ej. «Guardar preferencias»)
            } catch (_: Exception) {
            }
        }

        // 5) Scroll para imágenes perezosas, scroll infinito y «Cargar más» (no es crítico si falla).
        try {
            val rounds = if (options.expandContent) 8 else 0
            val maxHeight = if (options.expandContent) 60000 else 15000
            evaluate(PageScripts.scroll(rounds, maxHeight))
            waitUntil(if (options.expandContent) 45000L else 8000L) {
                evaluate("window.__wbaScrollDone === true", 2000) == "true"
            }
            if (options.expandContent) waitNetworkIdle(800, 5000)
            if (options.dismissOverlays) evaluate(PageScripts.DISMISS_OVERLAYS, 4000)
        } catch (_: Exception) {
        }

        // 6) Shadow DOM, iframes del mismo origen e imágenes perezosas; después, el HTML.
        val html = decodeJsString(evaluate(PageScripts.SERIALIZE, 20000))
        if (rendererGone) return RenderResult(null, url, error = mainError ?: "el navegador se cerró")
        val finalUrl = onMain { if (rendererGone) null else wv.url } ?: url
        if (html.isNullOrEmpty()) return RenderResult(null, finalUrl, status = mainStatus, error = "no se pudo leer el HTML")
        return RenderResult("<!DOCTYPE html>$html", finalUrl, sniffedMedia = sniffed.toList(), status = mainStatus ?: 200)
    }

    override fun fetchBytes(url: String, maxBytes: Long?): BytesResult {
        ensureWebView() // fija el agente de usuario antes de crear el cliente HTTP
        return http.fetchBytes(url, maxBytes)
    }

    override fun fetchToFile(url: String, dest: java.io.File, maxBytes: Long?): String {
        ensureWebView()
        return http.fetchToFile(url, dest, maxBytes)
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
