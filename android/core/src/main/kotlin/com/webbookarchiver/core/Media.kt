package com.webbookarchiver.core

import java.net.URLDecoder
import java.util.Base64

/** Detección del tipo real de los medios descargados (traducción de crawler.py). */
object Media {

    private val CONTENT_TYPE_EXT = mapOf(
        "image/png" to ".png", "image/jpeg" to ".jpg", "image/jpg" to ".jpg", "image/gif" to ".gif",
        "image/webp" to ".webp", "image/avif" to ".avif",
        "audio/mpeg" to ".mp3", "audio/mp3" to ".mp3", "audio/ogg" to ".ogg", "audio/wav" to ".wav",
        "audio/x-wav" to ".wav", "audio/aac" to ".aac", "audio/mp4" to ".m4a", "audio/flac" to ".flac",
        "audio/webm" to ".weba", "audio/opus" to ".opus",
        "video/mp4" to ".mp4", "video/webm" to ".webm", "video/ogg" to ".ogv", "video/quicktime" to ".mov",
    )

    private val MEDIA_EXTS = mapOf(
        "image" to setOf(".png", ".jpg", ".jpeg", ".gif", ".webp", ".avif"),
        "audio" to setOf(".mp3", ".ogg", ".oga", ".wav", ".aac", ".m4a", ".flac", ".opus", ".weba"),
        "video" to setOf(".mp4", ".webm", ".ogv", ".mov", ".m4v", ".mkv"),
    )
    private val FALLBACK_EXT = mapOf("image" to ".jpg", "audio" to ".mp3", "video" to ".mp4")

    private fun ByteArray.startsWith(sig: ByteArray, offset: Int = 0): Boolean {
        if (size < offset + sig.size) return false
        for (i in sig.indices) if (this[offset + i] != sig[i]) return false
        return true
    }

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    fun sniffImageExt(data: ByteArray): String? = when {
        data.startsWith(bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)) -> ".png"
        data.startsWith(bytes(0xFF, 0xD8, 0xFF)) -> ".jpg"
        data.startsWith("GIF87a".toByteArray()) || data.startsWith("GIF89a".toByteArray()) -> ".gif"
        data.startsWith("RIFF".toByteArray()) && data.startsWith("WEBP".toByteArray(), 8) -> ".webp"
        data.startsWith("ftypavif".toByteArray(), 4) || data.startsWith("ftypavis".toByteArray(), 4) -> ".avif"
        else -> null
    }

    /**
     * Extensión final del fichero, o null si el recurso no es válido. Para las
     * imágenes manda la firma binaria (descarta páginas de error servidas con 200).
     */
    fun guessExt(url: String, contentType: String, mediaType: String, data: ByteArray): String? {
        val ct = contentType.substringBefore(';').trim().lowercase()
        if (mediaType == "image") {
            if ("svg" in ct || url.lowercase().substringBefore('?').endsWith(".svg")) return null
            return sniffImageExt(data)
        }
        if ("html" in ct) return null
        val allowed = MEDIA_EXTS[mediaType] ?: return null
        CONTENT_TYPE_EXT[ct]?.let { if (it in allowed) return it }
        val ext = Urls.extension(Urls.parse(url).path.lowercase())
        if (ext in allowed) return ext
        return FALLBACK_EXT[mediaType]
    }

    /** Decodifica `data:image/png;base64,...`. Devuelve (bytes, content-type). */
    fun decodeDataUri(uri: String): Pair<ByteArray, String>? {
        val comma = uri.indexOf(',')
        if (comma < 0 || !uri.startsWith("data:")) return null
        val meta = uri.substring(5, comma)
        val payload = uri.substring(comma + 1)
        val contentType = meta.substringBefore(';').ifEmpty { "text/plain" }
        return try {
            if (";base64" in meta) {
                Base64.getMimeDecoder().decode(payload.replace("%2B", "+").replace("%2F", "/").replace("%3D", "=")) to contentType
            } else {
                URLDecoder.decode(payload.replace("+", "%2B"), "ISO-8859-1").toByteArray(Charsets.ISO_8859_1) to contentType
            }
        } catch (_: Exception) {
            null
        }
    }
}
