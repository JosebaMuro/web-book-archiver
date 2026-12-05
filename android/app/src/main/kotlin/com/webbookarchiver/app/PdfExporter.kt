package com.webbookarchiver.app

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.print.PdfPrinter
import android.print.PrintAttributes
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.webbookarchiver.core.Books
import com.webbookarchiver.core.Page
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Genera el PDF con el motor de impresión de Android (el mismo Chromium del
 * WebView): sustituye a WeasyPrint. Texto seleccionable, enlaces del índice y
 * saltos de página controlados por CSS.
 */
object PdfExporter {

    /** Bloquea el hilo que llama (nunca el principal) hasta que el PDF está escrito. */
    @SuppressLint("SetJavaScriptEnabled")
    fun export(context: Context, pages: List<Page>, title: String, outputDir: File, pdfFile: File, timeoutMs: Long = 10 * 60_000L) {
        require(Looper.myLooper() != Looper.getMainLooper()) { "export() no puede llamarse desde el hilo principal" }
        require(pages.isNotEmpty()) { "No hay páginas que encuadernar." }

        // El HTML se escribe junto a media/ para que las imágenes relativas se resuelvan.
        val htmlFile = File(outputDir, ".libro_pdf.html")
        htmlFile.writeText(Books.buildPdfHtml(pages, title), Charsets.UTF_8)
        val tmpPdf = File(pdfFile.path + ".tmp")

        val latch = CountDownLatch(1)
        var error: String? = null
        val main = Handler(Looper.getMainLooper())
        var webView: WebView? = null

        main.post {
            try {
                val wv = WebView(context)
                webView = wv
                wv.settings.javaScriptEnabled = false
                wv.settings.allowFileAccess = true
                wv.settings.blockNetworkLoads = true // el libro es local: nada de red
                wv.webViewClient = object : WebViewClient() {
                    private var printed = false
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                    override fun onPageFinished(view: WebView, url: String?) {
                        if (printed || url == null || !url.startsWith("file:")) return
                        printed = true
                        // Margen para que terminen de decodificarse las imágenes.
                        main.postDelayed({
                            val attrs = PrintAttributes.Builder()
                                .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                                .setResolution(PrintAttributes.Resolution("pdf", "pdf", 600, 600))
                                .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                                .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
                                .build()
                            val adapter = view.createPrintDocumentAdapter(title)
                            PdfPrinter(attrs).print(adapter, tmpPdf) { err ->
                                error = err
                                latch.countDown()
                            }
                        }, 800)
                    }
                }
                wv.loadUrl(android.net.Uri.fromFile(htmlFile).toString())
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
                latch.countDown()
            }
        }

        val done = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        main.post { webView?.destroy() }
        htmlFile.delete()
        if (!done) error = "tiempo de espera agotado al generar el PDF"
        error?.let {
            tmpPdf.delete()
            throw RuntimeException("No se pudo generar el PDF: $it")
        }
        if (!tmpPdf.exists() || tmpPdf.length() == 0L) throw RuntimeException("El PDF generado está vacío")
        if (pdfFile.exists()) pdfFile.delete()
        if (!tmpPdf.renameTo(pdfFile)) throw RuntimeException("No se pudo guardar ${pdfFile.name}")
    }
}
