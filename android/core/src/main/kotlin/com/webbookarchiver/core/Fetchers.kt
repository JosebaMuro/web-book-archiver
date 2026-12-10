package com.webbookarchiver.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

const val USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/131.0.0.0 Mobile Safari/537.36 WebBookArchiver/1.1"

open class FetchException(message: String) : IOException(message)
class MediaTooLargeException(message: String) : FetchException(message)

data class RenderResult(
    val html: String?,
    val finalUrl: String,
    val sniffedMedia: List<String> = emptyList(),
    val status: Int? = null,
    val error: String? = null,
    /** Segundos que pide esperar el servidor (cabecera Retry-After) en un 429/503. */
    val retryAfterSec: Int? = null,
) {
    /** Fallo pasajero que merece otro intento: saturación, mantenimiento o tiempo agotado. */
    val isTransient: Boolean
        get() = html == null && (status in TRANSIENT_STATUS ||
            (status == null && error != null && TRANSIENT_ERROR.containsMatchIn(error)))

    companion object {
        val TRANSIENT_STATUS = setOf(408, 425, 429, 500, 502, 503, 504, 520, 521, 522, 523, 524)
        private val TRANSIENT_ERROR = Regex("tiempo|timed? ?out|timeout|reset|refused|unreachable|ERR_", RegexOption.IGNORE_CASE)

        /** Interpreta Retry-After: segundos o fecha HTTP. */
        fun parseRetryAfter(value: String?): Int? {
            val v = value?.trim().orEmpty()
            if (v.isEmpty()) return null
            v.toIntOrNull()?.let { return it.coerceAtLeast(0) }
            return try {
                val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
                val ms = fmt.parse(v)!!.time - System.currentTimeMillis()
                (ms / 1000).toInt().coerceAtLeast(0)
            } catch (_: Exception) {
                null
            }
        }
    }
}

class BytesResult(val body: ByteArray, val contentType: String)

/**
 * Motor de descarga. En Android hay dos: el navegador (WebView, ejecuta JavaScript)
 * y el estático ([StaticFetcher], solo HTTP).
 */
interface Fetcher : AutoCloseable {
    /** "browser" o "static". */
    val name: String
    fun render(url: String): RenderResult
    @Throws(FetchException::class)
    fun fetchBytes(url: String, maxBytes: Long? = null): BytesResult
    /**
     * Descarga [url] directamente al fichero [dest] (sin pasar entero por la
     * memoria) y devuelve el content-type. Si falla, [dest] puede quedar a medias.
     */
    @Throws(FetchException::class)
    fun fetchToFile(url: String, dest: java.io.File, maxBytes: Long? = null): String {
        val r = fetchBytes(url, maxBytes)
        dest.writeBytes(r.body)
        return r.contentType
    }
    fun fetchText(url: String): String? = try {
        String(fetchBytes(url, 512L * 1024).body, Charsets.UTF_8)
    } catch (_: FetchException) {
        null
    }
    override fun close() {}
}

internal fun isHtmlContentType(ct: String?): Boolean {
    val c = (ct ?: "").lowercase()
    return c.isEmpty() || "html" in c
}

/**
 * Motor estático: HttpURLConnection, sin JavaScript. Sirve también para las
 * descargas de medios y de robots.txt del motor con navegador.
 */
open class StaticFetcher(
    timeoutMs: Int = 25000,
    private val ignoreHttpsErrors: Boolean = false,
    private val userAgent: String = USER_AGENT,
) : Fetcher {
    override val name = "static"
    private val timeout = maxOf(timeoutMs, 1000)

    /** Idiomas preferidos que se envían a la web. */
    open val acceptLanguage: String = "es-ES,es;q=0.9,en;q=0.8"

    /** Cabeceras extra (p. ej. cookies del WebView). */
    open fun extraHeaders(url: String): Map<String, String> = emptyMap()

    private fun open(url: String, accept: String): HttpURLConnection {
        var current = url
        // Redirecciones manuales: HttpURLConnection no sigue http -> https.
        repeat(8) {
            val conn = URL(current).openConnection() as HttpURLConnection
            conn.connectTimeout = timeout
            conn.readTimeout = timeout
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", userAgent)
            conn.setRequestProperty("Accept", accept)
            conn.setRequestProperty("Accept-Language", acceptLanguage)
            conn.setRequestProperty("Accept-Encoding", "gzip, deflate")
            extraHeaders(current).forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (ignoreHttpsErrors && conn is HttpsURLConnection) trustAll(conn)
            val code = conn.responseCode
            if (code in 300..399 && code != 304) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrEmpty()) throw FetchException("HTTP $code sin Location")
                current = Urls.join(current, location) ?: throw FetchException("redirección no válida")
                return@repeat
            }
            return conn
        }
        throw FetchException("demasiadas redirecciones")
    }

    private fun readBody(conn: HttpURLConnection, maxBytes: Long?): ByteArray {
        val out = ByteArrayOutputStream()
        copyBody(conn, out, maxBytes)
        return out.toByteArray()
    }

    private fun copyBody(conn: HttpURLConnection, out: java.io.OutputStream, maxBytes: Long?) {
        val length = conn.contentLengthLong
        if (maxBytes != null && length > maxBytes) {
            throw MediaTooLargeException("${length / (1024 * 1024)} MB > límite")
        }
        val raw: InputStream = conn.inputStream
        val stream: InputStream = when (conn.contentEncoding?.lowercase()) {
            "gzip" -> GZIPInputStream(raw)
            "deflate" -> {
                // Algunos servidores envían deflate "crudo" sin cabecera zlib (0x78 ..).
                val buffered = raw.buffered()
                buffered.mark(2)
                val first = buffered.read()
                buffered.reset()
                InflaterInputStream(buffered, Inflater(first != 0x78))
            }
            else -> raw
        }
        stream.use { input ->
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (maxBytes != null && total > maxBytes) throw MediaTooLargeException("supera el límite de tamaño")
                out.write(buf, 0, n)
            }
        }
    }

    override fun render(url: String): RenderResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = open(url, "text/html,application/xhtml+xml,*/*;q=0.8")
            val status = conn.responseCode
            val finalUrl = conn.url.toString()
            if (status >= 400) {
                return RenderResult(null, finalUrl, status = status, error = "HTTP $status",
                    retryAfterSec = RenderResult.parseRetryAfter(conn.getHeaderField("Retry-After")))
            }
            val ct = conn.contentType
            if (!isHtmlContentType(ct)) {
                return RenderResult(null, finalUrl, status = status, error = "contenido no HTML ($ct)")
            }
            val body = readBody(conn, 20L * 1024 * 1024)
            RenderResult(decodeHtml(body, ct), finalUrl, status = status)
        } catch (e: Exception) {
            RenderResult(null, url, error = e.message ?: e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    override fun fetchBytes(url: String, maxBytes: Long?): BytesResult {
        var conn: HttpURLConnection? = null
        try {
            conn = open(url, "*/*")
            val status = conn.responseCode
            if (status >= 400) throw FetchException("HTTP $status")
            return BytesResult(readBody(conn, maxBytes), (conn.contentType ?: "").lowercase())
        } catch (e: FetchException) {
            throw e
        } catch (e: Exception) {
            throw FetchException(e.message ?: e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    override fun fetchToFile(url: String, dest: java.io.File, maxBytes: Long?): String {
        var conn: HttpURLConnection? = null
        try {
            conn = open(url, "*/*")
            val status = conn.responseCode
            if (status >= 400) throw FetchException("HTTP $status")
            dest.outputStream().buffered(256 * 1024).use { copyBody(conn, it, maxBytes) }
            return (conn.contentType ?: "").lowercase()
        } catch (e: FetchException) {
            throw e
        } catch (e: Exception) {
            throw FetchException(e.message ?: e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    companion object {
        private val META_CHARSET_RE = Regex(
            "<meta[^>]+charset\\s*=\\s*[\"']?([a-zA-Z0-9_\\-]+)",
            RegexOption.IGNORE_CASE,
        )

        /** Decodifica el HTML según la cabecera, la etiqueta <meta charset> o UTF-8. */
        fun decodeHtml(body: ByteArray, contentType: String?): String {
            val fromHeader = contentType?.let {
                Regex("charset=([^;\\s]+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)?.trim('"', '\'')
            }
            val fromMeta = META_CHARSET_RE.find(String(body, 0, minOf(body.size, 4096), Charsets.ISO_8859_1))
                ?.groupValues?.get(1)
            for (name in listOfNotNull(fromHeader, fromMeta)) {
                try {
                    return String(body, Charset.forName(name))
                } catch (_: Exception) {
                }
            }
            return String(body, Charsets.UTF_8)
        }

        private fun trustAll(conn: HttpsURLConnection) {
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(c: Array<java.security.cert.X509Certificate>?, a: String?) {}
                override fun checkServerTrusted(c: Array<java.security.cert.X509Certificate>?, a: String?) {}
                override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
            }
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf<TrustManager>(tm), java.security.SecureRandom())
            conn.sslSocketFactory = ctx.socketFactory
            conn.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
        }
    }
}
