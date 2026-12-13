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

    /** Espacio que se deja siempre libre en el disco para que el sistema siga estable. */
    fun safetyMargin(totalBytes: Long): Long = maxOf(1L shl 30, totalBytes / 10)

    /** Por debajo de esto no merece la pena archivar (MB). */
    const val MIN_WORK_MB = 512.0

    /**
     * Si el disco no tiene libres los [limitMb] del espacio de trabajo, el mayor espacio
     * que se puede usar dejando el margen de seguridad (MB): la misma lógica que la
     * reserva de RAM. Devuelve null si cabe entero y 0.0 si no llega ni al mínimo.
     * [usedBytes]: lo que ya ocupa la carpeta de la web (cuenta dentro del límite).
     */
    fun reducedLimitMb(limitMb: Double, freeBytes: Long, totalBytes: Long, usedBytes: Long = 0L): Double? {
        val limit = (limitMb * 1024 * 1024).toLong()
        if (freeBytes + usedBytes >= limit + safetyMargin(totalBytes)) return null
        val possible = (freeBytes + usedBytes - safetyMargin(totalBytes)) / (1024.0 * 1024.0)
        return if (possible < MIN_WORK_MB) 0.0 else kotlin.math.floor(possible)
    }

    /** Volúmenes con un espacio de trabajo reducido: que quepan varios en lo que queda. */
    fun volumeMbFor(limitMb: Double, volumeMb: Double): Double {
        val cap = maxOf(50.0, kotlin.math.floor(limitMb / 6))
        return if (volumeMb <= 0) cap else minOf(volumeMb, cap)
    }
}
