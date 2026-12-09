package com.webbookarchiver.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Proveedor mínimo (solo lectura) para abrir y compartir los libros generados con
 * otras apps (lectores de EPUB, visores de PDF, correo…). Solo sirve ficheros de
 * la carpeta de archivos de la app.
 */
class ArchiveFileProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.webbookarchiver.app.files"

        fun uriFor(context: Context, file: File): Uri {
            val root = ArchiveService.archivesRoot(context).canonicalFile
            val rel = file.canonicalFile.relativeTo(root).invariantSeparatorsPath
            return Uri.Builder().scheme("content").authority(AUTHORITY).encodedPath("/")
                .apply { rel.split('/').forEach { appendPath(it) } }.build()
        }

        fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
            "epub" -> "application/epub+zip"
            "pdf" -> "application/pdf"
            "json" -> "application/json"
            "html", "htm" -> "text/html"
            "zip" -> "application/zip"
            "graphml" -> "application/xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            else -> "application/octet-stream"
        }
    }

    private fun fileFor(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException()
        val root = ArchiveService.archivesRoot(ctx).canonicalFile
        val f = File(root, uri.pathSegments.joinToString("/")).canonicalFile
        if (!f.path.startsWith(root.path + File.separator) || !f.isFile) throw FileNotFoundException(uri.toString())
        return f
    }

    override fun onCreate() = true

    override fun getType(uri: Uri): String = mimeOf(uri.lastPathSegment ?: "")

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("solo lectura")
        return ParcelFileDescriptor.open(fileFor(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val f = fileFor(uri)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val row = cols.map { c ->
            when (c) {
                OpenableColumns.DISPLAY_NAME -> f.name
                OpenableColumns.SIZE -> f.length()
                else -> null
            }
        }
        return MatrixCursor(cols, 1).apply { addRow(row.toTypedArray()) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
