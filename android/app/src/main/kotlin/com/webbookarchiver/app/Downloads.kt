package com.webbookarchiver.app

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/** Copia los libros generados a la carpeta pública Descargas/WebBookArchiver. */
object Downloads {
    const val FOLDER = "WebBookArchiver"

    /** Devuelve true si se copió. En Android 9 o anterior no se copia (usa "Guardar como…"). */
    fun copy(context: Context, file: File, mime: String): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        return try {
            val resolver = context.contentResolver
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val relative = Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER
            // Si ya existe un fichero con el mismo nombre de una ejecución anterior, se sustituye.
            resolver.query(
                collection, arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?",
                arrayOf(file.name, "$relative/"), null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    resolver.delete(android.content.ContentUris.withAppendedId(collection, id), null, null)
                }
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values) ?: return false
            resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                ?: return false
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } catch (e: Exception) {
            ArchiveJob.log("[!] No se pudo copiar ${file.name} a Descargas: ${e.message}")
            false
        }
    }
}
