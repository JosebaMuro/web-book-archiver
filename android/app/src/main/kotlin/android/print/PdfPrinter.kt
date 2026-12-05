package android.print

import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import java.io.File

/**
 * Escribe un PrintDocumentAdapter (p. ej. el de un WebView) en un fichero PDF sin
 * pasar por el diálogo de impresión.
 *
 * Está en el paquete android.print porque los constructores de
 * LayoutResultCallback y WriteResultCallback solo son visibles desde ese paquete.
 * Es la misma técnica que usan bibliotecas de conversión HTML a PDF muy extendidas.
 */
class PdfPrinter(private val attributes: PrintAttributes) {

    fun interface Callback {
        fun onFinished(error: String?)
    }

    fun print(adapter: PrintDocumentAdapter, output: File, callback: Callback) {
        adapter.onStart()
        adapter.onLayout(null, attributes, CancellationSignal(), object : PrintDocumentAdapter.LayoutResultCallback() {
            override fun onLayoutFinished(info: PrintDocumentInfo?, changed: Boolean) {
                val fd = try {
                    ParcelFileDescriptor.open(
                        output,
                        ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE,
                    )
                } catch (e: Exception) {
                    adapter.onFinish()
                    callback.onFinished("no se pudo crear el fichero: ${e.message}")
                    return
                }
                adapter.onWrite(arrayOf(PageRange.ALL_PAGES), fd, CancellationSignal(),
                    object : PrintDocumentAdapter.WriteResultCallback() {
                        override fun onWriteFinished(pages: Array<out PageRange>?) {
                            closeQuietly(fd)
                            adapter.onFinish()
                            callback.onFinished(null)
                        }

                        override fun onWriteFailed(error: CharSequence?) {
                            closeQuietly(fd)
                            adapter.onFinish()
                            callback.onFinished(error?.toString() ?: "fallo al escribir el PDF")
                        }

                        override fun onWriteCancelled() {
                            closeQuietly(fd)
                            adapter.onFinish()
                            callback.onFinished("impresión cancelada")
                        }
                    })
            }

            override fun onLayoutFailed(error: CharSequence?) {
                adapter.onFinish()
                callback.onFinished(error?.toString() ?: "fallo al maquetar el PDF")
            }

            override fun onLayoutCancelled() {
                adapter.onFinish()
                callback.onFinished("maquetación cancelada")
            }
        }, null)
    }

    private fun closeQuietly(fd: ParcelFileDescriptor) {
        try { fd.close() } catch (_: Exception) {}
    }
}
