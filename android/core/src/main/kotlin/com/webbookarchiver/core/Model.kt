package com.webbookarchiver.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Bloque de contenido extraído de una página. Mismos tipos que la versión de
 * escritorio: heading, text, code, table, image, audio, video.
 */
data class Block(
    val type: String,
    val text: String? = null,
    /** heading: h1..h4 */
    val level: String? = null,
    /** text: p, li, blockquote, dt, dd */
    val tag: String? = null,
    /** text/li: nivel de anidamiento */
    val depth: Int = 0,
    /** table: filas de celdas */
    val rows: List<List<String>>? = null,
    /** image/audio/video: ruta local relativa (media/xxx.ext) o null */
    val path: String? = null,
    val alt: String? = null,
    val url: String? = null,
    /** image: miniatura de una tarjeta o galería enlazada (se pinta pequeña, en rejilla). */
    val thumb: Boolean = false,
) {
    /** JSON con claves ordenadas; [withPath]=false sirve para la huella de duplicados. */
    fun toJson(withPath: Boolean = true): JSONObject {
        val o = JSONObject()
        o.put("type", type)
        text?.let { o.put("text", it) }
        level?.let { o.put("level", it) }
        tag?.let { o.put("tag", it) }
        if (tag == "li") o.put("depth", depth)
        rows?.let { r -> o.put("rows", JSONArray().apply { r.forEach { put(JSONArray(it)) } }) }
        if (withPath && (type == "image" || type == "audio" || type == "video")) {
            o.put("path", path ?: JSONObject.NULL)
        }
        alt?.let { o.put("alt", it) }
        url?.let { o.put("url", it) }
        if (thumb) o.put("thumb", true)
        return o
    }

    companion object {
        fun fromJson(o: JSONObject): Block {
            val rows = o.optJSONArray("rows")?.let { arr ->
                (0 until arr.length()).map { i ->
                    val row = arr.getJSONArray(i)
                    (0 until row.length()).map { j -> row.getString(j) }
                }
            }
            return Block(
                type = o.getString("type"),
                text = o.optStringOrNull("text"),
                level = o.optStringOrNull("level"),
                tag = o.optStringOrNull("tag"),
                depth = o.optInt("depth", 0),
                rows = rows,
                path = o.optStringOrNull("path"),
                alt = o.optStringOrNull("alt"),
                url = o.optStringOrNull("url"),
                thumb = o.optBoolean("thumb", false),
            )
        }
    }
}

internal fun JSONObject.optStringOrNull(key: String): String? =
    if (!has(key) || isNull(key)) null else getString(key)

/** Una página archivada (un capítulo del libro). */
data class Page(
    val url: String,
    val depth: Int,
    val title: String,
    val blocks: List<Block>,
    /** Enlaces de la página dentro del ámbito del rastreo (para el grafo de conocimiento). */
    val links: List<String> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("url", url)
        .put("depth", depth)
        .put("title", title)
        .put("blocks", JSONArray().apply { blocks.forEach { put(it.toJson()) } })
        .apply { if (links.isNotEmpty()) put("links", JSONArray(links)) }

    companion object {
        fun fromJson(o: JSONObject): Page {
            val arr = o.getJSONArray("blocks")
            return Page(
                url = o.getString("url"),
                depth = o.optInt("depth", 0),
                title = o.optString("title", o.getString("url")),
                blocks = (0 until arr.length()).map { Block.fromJson(arr.getJSONObject(it)) },
                links = o.optJSONArray("links")?.let { l -> (0 until l.length()).map { l.getString(it) } } ?: emptyList(),
            )
        }
    }
}

/** Resultado de la extracción de una página. */
data class ExtractedPage(
    val title: String,
    val blocks: List<Block>,
    val links: List<String>,
)
