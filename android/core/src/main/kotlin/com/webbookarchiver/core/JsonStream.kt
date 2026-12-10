package com.webbookarchiver.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.Reader

/**
 * Lector JSON por partes (sin cargar el fichero entero en memoria). Sirve para
 * leer crawl_state.json de versiones anteriores, que guardaban todas las páginas
 * dentro y en webs grandes ocupaban cientos de MB: se recorre clave a clave y
 * cada página se convierte en un JSONObject pequeño por separado.
 */
class JsonStream(reader: Reader) : AutoCloseable {
    private val r = if (reader is java.io.BufferedReader) reader else reader.buffered(64 * 1024)
    private var peeked = -2

    private fun peek(): Int {
        if (peeked == -2) peeked = r.read()
        return peeked
    }

    private fun next(): Int {
        val c = peek()
        peeked = -2
        return c
    }

    private fun skipWs() {
        while (true) {
            val c = peek()
            if (c == ' '.code || c == '\n'.code || c == '\r'.code || c == '\t'.code) next() else return
        }
    }

    private fun expect(ch: Char) {
        skipWs()
        val c = next()
        if (c != ch.code) throw org.json.JSONException("Se esperaba '$ch' y llegó ${if (c < 0) "el final" else "'${c.toChar()}'"}")
    }

    fun beginObject() = expect('{')
    fun beginArray() = expect('[')

    /** Siguiente clave del objeto abierto, o null al llegar a '}'. */
    fun nextKey(): String? {
        skipWs()
        when (peek()) {
            '}'.code -> { next(); return null }
            ','.code -> { next(); skipWs() }
        }
        if (peek() == '}'.code) { next(); return null }
        val key = readString()
        expect(':')
        return key
    }

    /** true si queda otro elemento en el array abierto (consume la coma). */
    fun hasNextElement(): Boolean {
        skipWs()
        when (peek()) {
            ']'.code -> { next(); return false }
            ','.code -> { next(); skipWs() }
        }
        if (peek() == ']'.code) { next(); return false }
        return true
    }

    private fun readString(): String {
        expect('"')
        val sb = StringBuilder()
        while (true) {
            val c = next()
            when {
                c < 0 -> throw org.json.JSONException("Cadena sin cerrar")
                c == '"'.code -> return sb.toString()
                c == '\\'.code -> when (val e = next()) {
                    'n'.code -> sb.append('\n'); 't'.code -> sb.append('\t'); 'r'.code -> sb.append('\r')
                    'b'.code -> sb.append('\b'); 'f'.code -> sb.append('\u000c')
                    'u'.code -> {
                        val hex = CharArray(4) { next().toChar() }
                        sb.append(String(hex).toInt(16).toChar())
                    }
                    else -> sb.append(e.toChar())
                }
                else -> sb.append(c.toChar())
            }
        }
    }

    /** Lee el valor siguiente completo (JSONObject, JSONArray, String, número, booleano o NULL). */
    fun readValue(): Any {
        skipWs()
        return when (val c = peek()) {
            '{'.code -> {
                next()
                val o = JSONObject()
                while (true) {
                    val k = nextKey() ?: break
                    o.put(k, readValue())
                }
                o
            }
            '['.code -> {
                next()
                val a = JSONArray()
                while (hasNextElement()) a.put(readValue())
                a
            }
            '"'.code -> readString()
            't'.code, 'f'.code, 'n'.code -> {
                val sb = StringBuilder()
                while (peek() in 'a'.code..'z'.code) sb.append(next().toChar())
                when (sb.toString()) {
                    "true" -> true
                    "false" -> false
                    "null" -> JSONObject.NULL
                    else -> throw org.json.JSONException("Valor no válido: $sb")
                }
            }
            else -> {
                if (c < 0) throw org.json.JSONException("Fin inesperado")
                val sb = StringBuilder()
                while (true) {
                    val d = peek()
                    if (d < 0 || !(d.toChar().isDigit() || d.toChar() in "+-.eE")) break
                    sb.append(next().toChar())
                }
                val s = sb.toString()
                if (s.isEmpty()) throw org.json.JSONException("Carácter inesperado '${c.toChar()}'")
                s.toLongOrNull()?.let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else it } ?: s.toDouble()
            }
        }
    }

    override fun close() = r.close()

    companion object {
        /** Escribe [s] como cadena JSON. */
        fun quote(s: String): String = JSONObject.quote(s)
    }
}
