// SPDX-License-Identifier: GPL-3.0-or-later
// This file is new (not from Honeydew upstream): one AAP plugin instance — the bound service, the shared
// memory it processes in, and the calls the audio thread makes.
//
// The protocol (aap-core's own AudioPluginInterface.aidl, not the out-of-date DEVELOPERS.md): bind the service,
// `beginCreate(pluginId)` for an instance id, `beginPrepare` then `prepareMemory(index, fd)` per port and
// `endPrepare(frames, rate)`, `activate()`, then one `process(id, frames, timeout)` per audio block. `destroy()`
// releases it. The audio thread only ever touches the shared memory and the one binder call.

package dev.dajiro.honeydew.aap

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Build
import android.os.MemoryFile
import android.os.SharedMemory
import android.os.ParcelFileDescriptor
import android.util.Log
import org.androidaudioplugin.AudioPluginExtensionCallback
import org.androidaudioplugin.AudioPluginInterface
import org.androidaudioplugin.AudioPluginInterfaceCallback
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Why an AAP instance could not be brought up. */
class AapException(message: String) : Exception(message)

/**
 * One running AAP plugin.
 *
 * Construction binds the service and creates the plugin instance; [activate] then prepares the shared memory
 * and starts processing. All methods are called from the audio thread except [connect]/[close], which the
 * engine calls when a module is added or removed.
 */
class AapPluginInstance(
    private val context: Context,
    private val plugin: AapPluginInfo,
    /** The sample rate the engine runs at. */
    private val sampleRate: Int,
    /** Frames per [process] call: the engine's block size. */
    private val blockSize: Int,
    /**
     * The plugin's audio ports, in its own order.
     *
     * AAP v4 does not list buses in the metadata: an `Effect` has stereo in and out, an `Instrument` only
     * stereo out. A plugin with other buses declares the buses extension, which this host does not implement —
     * such a plugin is refused rather than fed the wrong layout.
     */
    private val inputPorts: Int = if (plugin.isInstrument) 0 else 2,
    private val outputPorts: Int = 2,
) {
    /**
     * One audio port's shared memory.
     *
     * `SharedMemory` (API 27) is what the plugin expects: it hands over a real `ParcelFileDescriptor` and maps the
     * same pages here, so the buffer *is* the shared memory and no copy happens per block. `MemoryFile` and its
     * hidden `getFileDescriptor` are the API 26 fallback — the reflection there is why the plugin first answered
     * "failed to allocate shared memory": it got a descriptor it could not map.
     */
    private class Port(
        val shared: SharedMemory?,
        val memory: MemoryFile?,
        val bytes: ByteArray?,
        val buffer: ByteBuffer,
        val descriptor: ParcelFileDescriptor,
    )

    /** Its `unique-id`: what a module stores in the song, since the handle does not survive a save. */
    val pluginId: String get() = plugin.pluginId

    /** See `AapRegistry.trace`: the file is the only diary a native crash leaves. */
    private fun trace(message: String) {
        try {
            java.io.File("/sdcard/Download/DSH-Go/aap-debug.log")
                .appendText("${System.currentTimeMillis()} [instance] $message\n")
        } catch (_: Throwable) {
        }
    }

    @Volatile
    private var service: AudioPluginInterface? = null
    private var instanceId = -1
    private val inputs = mutableListOf<Port>()
    private val outputs = mutableListOf<Port>()
    private var midi: Port? = null
    @Volatile
    private var connected = false
    @Volatile
    private var active = false

    /** The service's side channel: it asks the host to run a block, and (in future) answers extensions. */
    private val pluginCallback = object : AudioPluginInterfaceCallback.Stub() {
        override fun hostExtension(
            instanceId: Int,
            uri: String?,
            opcode: Int,
            requestId: Int,
            callback: AudioPluginExtensionCallback?,
        ) {
            trace("  hostExtension($uri, $opcode) ignored")
        }

        override fun requestProcess(instanceId: Int) {
            // The audio thread already runs a block every callback; nothing to do.
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            trace("  onServiceConnected binder=${binder != null}")
            service = AudioPluginInterface.Stub.asInterface(binder)
            synchronized(this@AapPluginInstance) {
                connected = true
                (this@AapPluginInstance as java.lang.Object).notifyAll()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            trace("  onServiceDisconnected")
            service = null
            connected = false
        }
    }

    /**
     * Binds the plugin's service and waits for it, up to `timeoutMs`. Called off the audio thread.
     *
     * Android's `bindService` is asynchronous; blocking here is what AAP hosts do, because a module cannot make
     * sound before its service answers.
     */
    fun connect(timeoutMs: Long = 2000) {
        trace("connect(${plugin.pluginId}) bind ${plugin.service.flattenToShortString()}")
        // `bindService` returns false without saying why. Look the service up first: not found is a visibility
        // problem (`<queries>`), `exported=false` or a permission is the plugin's, and neither is the transport.
        try {
            val info = context.packageManager.getServiceInfo(plugin.service, 0)
            trace("  service: exported=${info.exported} enabled=${info.enabled} permission=${info.permission} process=${info.processName}")
        } catch (e: Throwable) {
            trace("  service lookup failed: ${e.javaClass.simpleName}: ${e.message}")
        }
        // An explicit intent: the component alone names the service. Adding the action on top made the framework
        // refuse the bind (`bindService -> false`) even though the service is exported, enabled and permission-free.
        val intent = Intent().setComponent(plugin.service)
        var bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        trace("  bindService -> $bound")
        if (!bound) {
            // Android 12+ refuses to bind a package it considers stopped (installed but not launched since the
            // last reboot or force stop). Starting it once is the documented way out, and the user just tapped
            // this plugin, so the app is in the foreground and allowed to launch it.
            trace("  refused; starting ${plugin.packageName} and retrying")
            val launch = context.packageManager.getLaunchIntentForPackage(plugin.packageName)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    context.startActivity(launch)
                    Thread.sleep(1200)
                    bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
                    trace("  retry bindService -> $bound")
                } catch (e: Exception) {
                    trace("  starting it failed: ${e.javaClass.simpleName}: ${e.message}")
                }
            } else {
                trace("  no launch intent for ${plugin.packageName}")
            }
        }
        if (!bound) {
            throw AapException(
                "bindService refused for ${plugin.packageName}: open that app once, then try again",
            )
        }
        synchronized(this) {
            trace("  waiting for the service, ${timeoutMs}ms")
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!connected) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) {
                    trace("  timed out waiting for the service")
                    throw AapException("${plugin.packageName} service did not answer in ${timeoutMs}ms")
                }
                try {
                    (this as java.lang.Object).wait(left)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw AapException("interrupted while binding ${plugin.packageName}")
                }
            }
        }
        val svc = service ?: throw AapException("no service for ${plugin.packageName}")
        try {
            svc.setCallback(pluginCallback)
            trace("  setCallback ok")
        } catch (e: Exception) {
            trace("  setCallback threw: ${e.javaClass.simpleName}: ${e.message}")
        }
        trace("  connected, beginCreate(${plugin.pluginId})")
        instanceId = try {
            svc.beginCreate(plugin.pluginId)
        } catch (e: Exception) {
            trace("  beginCreate threw: ${e.javaClass.simpleName}: ${e.message}")
            throw AapException("beginCreate failed: $e")
        }
        trace("  beginCreate -> $instanceId")
        if (instanceId <= 0) throw AapException("beginCreate returned $instanceId")
        // `endCreate` closes the create stage. Without it the service still believes the instance is being
        // created and refuses `beginPrepare` with "unexpected state for prepare".
        try {
            svc.endCreate(instanceId)
            trace("  endCreate ok")
        } catch (e: Exception) {
            trace("  endCreate threw: ${e.javaClass.simpleName}: ${e.message}")
            throw AapException("endCreate failed: $e")
        }
    }

    /**
     * Prepares the shared memory and activates. `ports` counts the plugin's audio ports (in + out) plus its MIDI
     * port; the order is the plugin's own, so the caller must pass it from the metadata.
     */
    fun activate(portCount: Int = inputPorts + outputPorts + 1) {
        trace("activate: ports=$portCount block=$blockSize rate=$sampleRate")
        val svc = service ?: throw AapException("not connected")
        // The real protocol has no `prepare(id, frames, ports)`: it brackets the port setup with beginPrepare and
        // endPrepare, and hands over one shared memory descriptor per port in between.
        try {
            svc.beginPrepare(instanceId)
        } catch (e: Exception) {
            trace("  beginPrepare threw: ${e.javaClass.simpleName}: ${e.message}")
            throw AapException("beginPrepare failed: $e")
        }
        // The audio ports, then one MIDI port (not audio, so its block is a single small page).
        var index = 0
        for (i in 0 until inputPorts) {
            val p = allocate(blockSize * FRAME_BYTES)
            inputs += p
            attach(svc, index++, p)
        }
        for (i in 0 until outputPorts) {
            val p = allocate(blockSize * FRAME_BYTES)
            outputs += p
            attach(svc, index++, p)
        }
        val m = allocate(MIDI_BYTES)
        midi = m
        attach(svc, index, m)
        try {
            svc.endPrepare(instanceId, blockSize, sampleRate)
        } catch (e: Exception) {
            trace("  endPrepare threw: ${e.javaClass.simpleName}: ${e.message}")
            throw AapException("endPrepare failed: $e")
        }
        try {
            svc.activate(instanceId)
        } catch (e: Exception) {
            trace("  activate threw: ${e.javaClass.simpleName}: ${e.message}")
            throw AapException("activate failed: $e")
        }
        trace("  activated")
        active = true
    }

    /** A port's shared memory of `size` bytes: `SharedMemory` where the platform has it, `MemoryFile` otherwise. */
    private fun allocate(size: Int): Port {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            val shared = SharedMemory.create("honeydew-aap", size)
            val buffer = shared.mapReadWrite() ?: throw AapException("cannot map a ${size}B shared block")
            // `SharedMemory.getFileDescriptor()` is @UnsupportedAppUsage: present, not in the SDK stubs. Reflecting
            // it is the documented-enough way hosts hand an ashmem block to a plugin over binder.
            val getter = SharedMemory::class.java.getDeclaredMethod("getFileDescriptor")
            getter.isAccessible = true
            val descriptor = getter.invoke(shared) as ParcelFileDescriptor
            return Port(shared, null, null, buffer.order(ByteOrder.nativeOrder()), descriptor)
        }
        val memory = MemoryFile(null, size)
        val bytes = ByteArray(size)
        val method = MemoryFile::class.java.getDeclaredMethod("getFileDescriptor")
        method.isAccessible = true
        val fd = ParcelFileDescriptor.dup(method.invoke(memory) as java.io.FileDescriptor)
        return Port(null, memory, bytes, ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()), fd)
    }

    /**
     * Hands one port's memory to the plugin. `MemoryFile`'s descriptor is dup'd by binder; the host keeps the
     * buffer it writes into, so the two sides share the same pages.
     */
    private fun attach(svc: AudioPluginInterface, index: Int, port: Port) {
        try {
            // Binder duplicates the descriptor into the plugin's process; the host keeps its own.
            svc.prepareMemory(instanceId, index, port.descriptor)
            trace("  prepareMemory($index, ${port.buffer.capacity()}B) ok")
        } catch (e: Exception) {
            trace("  prepareMemory($index) threw: ${e.javaClass.simpleName}: ${e.message}")
            throw AapException("prepareMemory($index) failed: $e")
        }
    }

    /**
     * Processes one block: copies `inLeft`/`inRight` into the input ports, calls `process`, and copies the
     * output ports back out. Called on the audio thread.
     */
    fun process(
        inLeft: FloatArray,
        inRight: FloatArray,
        outLeft: FloatArray,
        outRight: FloatArray,
        frames: Int,
    ): Boolean {
        if (!active) return false
        val svc = service ?: return false
        val n = minOf(frames, blockSize)

        // Input: interleaved stereo from the two arrays. An instrument has no audio input, so nothing is written.
        inputs.firstOrNull()?.let { input ->
            input.buffer.clear()
            for (i in 0 until n) {
                input.buffer.putFloat(inLeft[i])
                input.buffer.putFloat(inRight[i])
            }
            // `SharedMemory`'s buffer is the shared memory itself; the API 26 path has to copy.
            val staging = input.bytes
            if (staging != null) {
                try {
                    input.memory?.writeBytes(staging, 0, 0, n * FRAME_BYTES)
                } catch (e: Exception) {
                    Log.w(TAG, "writing the input port failed: $e")
                    return false
                }
            }
        }

        return try {
            svc.process(instanceId, n, PROCESS_TIMEOUT_NS)
            // Output: de-interleave.
            val output = outputs.firstOrNull()
            if (output != null) {
                val staging = output.bytes
                if (staging != null) {
                    try {
                        output.memory?.readBytes(staging, 0, 0, n * FRAME_BYTES)
                    } catch (e: Exception) {
                        Log.w(TAG, "reading the output port failed: $e")
                        return false
                    }
                }
                output.buffer.clear()
                for (i in 0 until n) {
                    outLeft[i] = output.buffer.getFloat()
                    outRight[i] = output.buffer.getFloat()
                }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "process failed: $e")
            active = false
            false
        }
    }

    /** Deactivates and destroys the instance, then unbinds. Called off the audio thread. */
    fun close() {
        val svc = service
        if (svc != null && instanceId > 0) {
            try {
                if (active) svc.deactivate(instanceId)
            } catch (e: Exception) {
                Log.w(TAG, "deactivate failed: $e")
            }
            try {
                svc.destroy(instanceId)
            } catch (e: Exception) {
                Log.w(TAG, "destroy failed: $e")
            }
        }
        active = false
        instanceId = -1
        for (port in inputs + outputs + listOfNotNull(midi)) {
            runCatching { port.shared?.close() }
            runCatching { port.memory?.close() }
            runCatching { port.descriptor.close() }
        }
        inputs.clear()
        outputs.clear()
        midi = null
        if (connected) {
            runCatching { context.unbindService(connection) }
        }
        connected = false
        service = null
    }

    /** Whether the plugin is still processing. */
    fun isAlive(): Boolean = active && (service?.let { runCatching { it.isPluginAlive(instanceId) }.getOrDefault(false) } ?: false)

    companion object {
        private const val TAG = "HoneydewAap"

        /** Interleaved stereo, one float per sample. */
        private const val CHANNELS = 2
        private const val FLOATS_PER_SAMPLE = 1
        private const val BYTES_PER_FLOAT = 4
        /** One frame across both channels: what one interleaved stereo sample takes. */
        private const val FRAME_BYTES = CHANNELS * BYTES_PER_FLOAT

        /** A MIDI block: 3-byte messages, one page is plenty for a block. */
        private const val MIDI_BYTES = 4096

        /**
         * The binder call's timeout in nanoseconds: one block at 48 kHz is ~2.7 ms at 128 frames, so 5 ms is
         * generous. An `Int` because the AIDL takes `int timeoutInNanoseconds`.
         */
        private const val PROCESS_TIMEOUT_NS = 5_000_000
    }
}
