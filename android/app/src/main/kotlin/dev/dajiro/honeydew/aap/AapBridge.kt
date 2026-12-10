// SPDX-License-Identifier: GPL-3.0-or-later
// This file is new (not from Honeydew upstream): the Kotlin side of the AAP bridge — the calls into
// `libhoneydew.so` that hand running plugins to the audio thread.
//
// A song can carry more than one AAP module, so the bridge is keyed: each instance gets a handle from
// `AapRegistry`, and the audio thread runs every attached handle in turn.

package dev.dajiro.honeydew.aap

import android.util.Log

/**
 * Hands [AapPluginInstance]s to Honeydew's audio thread, and takes them back.
 *
 * The audio thread calls back into [AapPluginInstance.process] once a block per handle; nothing here is on that
 * path.
 */
object AapBridge {
    private const val TAG = "HoneydewAap"

    private external fun nativeAttach(handle: Long, instance: AapPluginInstance): Boolean
    private external fun nativeDetach(handle: Long)
    private external fun nativeAttached(): Int
    private external fun nativeInit(context: android.content.Context)

    @Volatile
    private var loaded = false

    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        loaded = try {
            System.loadLibrary("honeydew")
            true
        } catch (e: UnsatisfiedLinkError) {
            Log.w(TAG, "libhoneydew.so has no AAP bridge: $e")
            false
        }
        return loaded
    }

    /**
     * Hands the app's context to the Rust side, which needs it to call back into [AapRegistry] when the engine
     * wants to open a plugin. Call once, from the activity, after the library is loaded.
     */
    @JvmStatic
    fun init(context: android.content.Context) {
        AapRegistry.init(context)
        if (!ensureLoaded()) return
        try {
            nativeInit(context)
        } catch (e: Throwable) {
            Log.w(TAG, "init failed: $e")
        }
    }

    /** Makes `instance` the effect behind `handle`. The caller keeps it alive and closes it itself. */
    fun attach(handle: Long, instance: AapPluginInstance): Boolean {
        if (!ensureLoaded()) return false
        return try {
            nativeAttach(handle, instance).also { ok -> Log.i(TAG, "attach($handle) -> $ok") }
        } catch (e: Throwable) {
            Log.w(TAG, "attach($handle) failed: $e")
            false
        }
    }

    /** Removes `handle` from the audio thread. It does not close the instance: `AapRegistry` does. */
    fun detach(handle: Long) {
        if (!loaded) return
        try {
            nativeDetach(handle)
        } catch (e: Throwable) {
            Log.w(TAG, "detach($handle) failed: $e")
        }
    }

    /** How many handles the audio thread is running. */
    fun attachedCount(): Int {
        if (!loaded) return 0
        return try {
            nativeAttached()
        } catch (e: Throwable) {
            0
        }
    }
}
