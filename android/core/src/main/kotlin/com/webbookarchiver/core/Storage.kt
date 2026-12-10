package com.webbookarchiver.core

import java.io.File

/** Utilidades de espacio en disco (límite de almacenamiento de cada archivo). */
object Storage {
    /** Bytes que ocupan los ficheros de [dir] (recursivo, sin seguir enlaces). */
    fun dirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        val stack = ArrayDeque<File>()
        stack.addLast(dir)
        while (stack.isNotEmpty()) {
            val f = stack.removeLast()
            if (f.isFile) total += f.length()
            else f.listFiles()?.forEach { stack.addLast(it) }
        }
        return total
    }

    fun mb(bytes: Long): Long = bytes / (1024 * 1024)
}
