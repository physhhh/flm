// SPDX-License-Identifier: GPL-3.0-or-later
// This file is new (not from Honeydew upstream): every live AAP instance Honeydew holds.
//
// A song can carry more than one AAP module, so more than one instance can run: this registry hands each a
// handle (the Rust side's key) and owns the lifecycle — connect, activate, detach, close. Built on the main
// thread; the audio thread never touches it (it calls the handle through `AapBridge`).

package dev.dajiro.honeydew.aap

import android.content.ComponentName
import android.content.Context
import android.util.Log

/**
 * The running AAP instances, by handle.
 *
 * A handle is `1, 2, 3, …` and never reused within a session: the Rust side keys its table by it, and a reused
 * number would let a closed module's audio reach a new one.
 */
object AapRegistry {
    private const val TAG = "HoneydewAap"

    /** Writes a line to a file on the phone: the only way to see where a native-side crash happened. */
    private fun trace(message: String) {
        try {
            java.io.File("/sdcard/Download/DSH-Go/aap-debug.log")
                .appendText("${System.currentTimeMillis()} $message\n")
        } catch (_: Throwable) {
        }
    }


    /** The activity's context, handed in once by `AapBridge.init`; discovery needs it, nothing else does. */
    @Volatile
    private var appContext: Context? = null

    /** Remembers the context and lets the Rust side know it can open plugins. */
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * Opens a plugin by its `unique-id`, for the Rust engine: it knows the id, not the [AapPluginInfo].
     *
     * Returns the handle, or 0 when the plugin is gone or could not start.
     */
    @JvmStatic
    fun openByPluginId(pluginId: String, sampleRate: Int, blockSize: Int): Long {
        // Everything here crosses back into Rust through JNI: an exception escaping this method is not caught by
        // anyone, and takes the process with it. `Throwable`, not `Exception`: an `UnsatisfiedLinkError` or an OOM
        // is an `Error`.
        trace("openByPluginId($pluginId, $sampleRate, $blockSize) begin")
        return try {
            val context = appContext ?: run {
                trace("  no context")
                lastError = "the bridge has no context"
                return 0L
            }
            trace("  context ok, scanning")
            val plugin = AapHost(context).find(pluginId) ?: run {
                trace("  not installed")
                lastError = "$pluginId is not installed"
                return 0L
            }
            trace("  found ${plugin.pluginId}, opening")
            val handle = open(context, plugin, sampleRate, blockSize) ?: 0L
            trace("  open returned $handle")
            handle
        } catch (t: Throwable) {
            trace("  threw ${t.javaClass.simpleName}: ${t.message}")
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "openByPluginId($pluginId) failed", t)
            0L
        }
    }

    /** Why the last open failed, for the host to show instead of a bare "did not start". */
    @Volatile
    @JvmStatic
    var lastError: String = ""
        private set

    /** Shows a plugin's parameter panel. Called from the UI thread, from a rack card or the module browser. */
    fun showEditor(pluginId: String) {
        val context = appContext ?: run {
            Log.w(TAG, "showEditor before init")
            return
        }
        AapEditorPanel.show(context, pluginId)
    }

    /** Every installed plugin, for the module browser. */
    @JvmStatic
    fun installedPlugins(): List<AapPluginInfo> {
        val context = appContext ?: return emptyList()
        val host = AapHost(context)
        val plugins = host.plugins()
        if (plugins.isEmpty()) {
            // One row that says why, with a `#` id so the host shows it as a message and never as a plugin.
            val why = host.diagnostic.ifEmpty { "found no AAP plugins" }
            return listOf(
                AapPluginInfo(
                    pluginId = "#diag:$why",
                    name = why,
                    developer = "",
                    version = "",
                    category = "Effect",
                    parameters = emptyList(),
                    packageName = "",
                    service = ComponentName("", ""),
                ),
            )
        }
        return plugins
    }

    private val byHandle = LinkedHashMap<Long, AapPluginInstance>()
    private var nextHandle = 1L

    /** Opens a plugin: bind, create, prepare, activate, then hand it to the audio thread. */
    @Synchronized
    fun open(
        context: Context,
        plugin: AapPluginInfo,
        sampleRate: Int,
        blockSize: Int,
    ): Long? {
        val instance = AapPluginInstance(context, plugin, sampleRate, blockSize)
        try {
            instance.connect()
            instance.activate()
        } catch (t: Throwable) {
            trace("  open failed: ${t.javaClass.simpleName}: ${t.message}")
            lastError = "connect: ${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "cannot open ${plugin.pluginId}", t)
            runCatching { instance.close() }
            return null
        }
        val handle = nextHandle++
        if (!AapBridge.attach(handle, instance)) {
            lastError = "the audio thread refused the instance"
            Log.w(TAG, "attached to the audio thread failed for ${plugin.pluginId}")
            runCatching { instance.close() }
            return null
        }
        byHandle[handle] = instance
        Log.i(TAG, "opened ${plugin.name} as $handle")
        return handle
    }

    /** Closes a plugin: out of the audio thread first, then deactivate/destroy/unbind. */
    @Synchronized
    @JvmStatic
    fun close(handle: Long) {
        val instance = byHandle.remove(handle) ?: return
        AapBridge.detach(handle)
        runCatching { instance.close() }.onFailure { Log.w(TAG, "close of $handle failed: $it") }
    }

    /** Closes the plugin with this `unique-id`: a module stores the id, not the handle. */
    @Synchronized
    @JvmStatic
    fun closeByPluginId(pluginId: String) {
        val handle = byHandle.entries.firstOrNull { it.value.pluginId == pluginId }?.key ?: return
        close(handle)
    }

    /** Every open handle. */
    @Synchronized
    fun handles(): List<Long> = byHandle.keys.toList()

    /** The instance behind a handle, for the editor's own UI. */
    @Synchronized
    fun instance(handle: Long): AapPluginInstance? = byHandle[handle]

    /** Closes everything: a song closing, or the activity going away. */
    @Synchronized
    fun closeAll() {
        for (handle in byHandle.keys.toList()) {
            close(handle)
        }
    }
}
