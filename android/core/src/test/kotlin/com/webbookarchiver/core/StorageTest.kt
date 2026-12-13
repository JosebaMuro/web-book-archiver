package com.webbookarchiver.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StorageTest {
    private val gb = 1L shl 30

    @Test fun fullLimitWhenThereIsRoom() {
        assertNull(Storage.reducedLimitMb(5120.0, 20 * gb, 64 * gb))
    }

    @Test fun usesWhatIsPossibleKeepingTheMargin() {
        // 64 GB de disco -> margen 6,4 GB; con 9 GB libres quedan ~2,6 GB para trabajar.
        val mb = Storage.reducedLimitMb(5120.0, 9 * gb, 64 * gb)!!
        assertEquals(kotlin.math.floor((9 * gb - 64 * gb / 10) / 1048576.0), mb)
        // Lo que ya ocupa la carpeta de la web cuenta como disponible.
        assertNull(Storage.reducedLimitMb(5120.0, 5 * gb, 16 * gb, usedBytes = 2 * gb))
        // Sin llegar al mínimo, no se puede.
        assertEquals(0.0, Storage.reducedLimitMb(5120.0, gb + 100L * 1048576, 8 * gb))
    }

    @Test fun smallerVolumesWithLessSpace() {
        assertEquals(341.0, Storage.volumeMbFor(2048.0, 500.0))
        assertEquals(500.0, Storage.volumeMbFor(5120.0, 500.0))
        assertEquals(100.0, Storage.volumeMbFor(600.0, 0.0))
    }
}
