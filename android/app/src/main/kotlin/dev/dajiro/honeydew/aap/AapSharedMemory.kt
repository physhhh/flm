// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dajiro.honeydew.aap

import java.nio.ByteBuffer

/**
 * The shared memory blocks the audio ports live in, created by the NDK rather than by Java.
 *
 * No Java wrapper produces a descriptor an AAP plugin will map: `SharedMemory` has no descriptor accessor at all,
 * and `MemoryFile`'s hidden one yields a block the plugin answers with "failed to allocate shared memory". aap-core
 * itself calls `ASharedMemory_create`, so the block is created in native code and mapped there; Kotlin gets the
 * descriptor, to hand to binder, and a direct ByteBuffer over the same pages.
 */
internal object AapSharedMemory {
    init {
        System.loadLibrary("honeydew")
    }

    /** A block of [size] bytes; -1 when the platform refuses. */
    @JvmStatic
    external fun nativeCreate(size: Int): Int

    /** The same block as a writable direct buffer, or null when it cannot be mapped. */
    @JvmStatic
    external fun nativeMap(fd: Int, size: Int): ByteBuffer?
}
