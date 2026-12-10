// SPDX-License-Identifier: GPL-3.0-or-later
// This file is new (not from Honeydew upstream): the AAP side of Honeydew's Android build — plugin discovery.
//
// AAP plugins are Android services: an app declares `org.androidaudioplugin.AudioPluginService` with the intent
// filter `org.androidaudioplugin.AudioPluginService.V4` and a metadata resource listing its plugins. Honeydew
// finds them with PackageManager, reads each one's metadata XML, and binds the service on first use, so the
// plugin list can be built without connecting to anything (a bound plugin process is expensive).

package dev.dajiro.honeydew.aap

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Resources
import android.util.Log
import org.xmlpull.v1.XmlPullParser

/** One parameter a plugin declares, from `<parameters>/<parameter>`. */
data class AapParam(
    /** The plugin's own parameter id (0..65535); it is stable across sessions. */
    val id: Int,
    val name: String,
    val default: Float,
    val minimum: Float,
    val maximum: Float,
    val integer: Boolean,
) {
    /** `value` as 0..1 over the declared range. */
    fun normalize(value: Float): Float =
        if (maximum <= minimum) 0f else ((value - minimum) / (maximum - minimum)).coerceIn(0f, 1f)

    /** A 0..1 value back to the plugin's own domain. */
    fun denormalize(normalized: Float): Float {
        val v = minimum + normalized.coerceIn(0f, 1f) * (maximum - minimum)
        return if (integer) Math.round(v).toFloat() else v
    }
}

/** One plugin a package offers, from its `aap_metadata.xml`. */
data class AapPluginInfo(
    /** The plugin's `unique-id`, e.g. `urn:org.androidaudioplugin/lv2/...`. */
    val pluginId: String,
    /** Its `name`. */
    val name: String,
    /** Its `developer`. */
    val developer: String,
    /** Its `version`. */
    val version: String,
    /**
     * Its `category`: `"Instrument"` or `"Effect"`. AAP v4 defaults the buses from it — an Effect gets stereo
     * in and out, an Instrument only stereo out — so the host needs it before it can size the shared memory.
     */
    val category: String,
    /** The parameter groups, flattened: what the host shows and automates. */
    val parameters: List<AapParam>,
    /** The package (application) that hosts it. */
    val packageName: String,
    /** Its service, bound on first instance. */
    val service: ComponentName,
) {
    /** Whether it makes sound by itself (no audio input). */
    val isInstrument: Boolean get() = category.equals("Instrument", ignoreCase = true)
}

/** One app that declares an AAP service. */
private data class AapPackage(
    val packageName: String,
    val service: ComponentName,
    /** The plugins that package declares, read lazily from its metadata. */
    val plugins: List<AapPluginInfo>,
)

/**
 * Finds AAP plugins installed on the device.
 *
 * Discovery never binds: it queries services (which Android 11+ answers only for packages named in the
 * manifest's `<queries>`, so the manifest must list the AAP intent filter) and parses each package's metadata
 * resource. Binding happens in [AapPluginInstance].
 */
class AapHost(private val context: Context) {
    private var scanned: List<AapPackage>? = null

    /** Why the last scan found nothing, for the module browser to show instead of an empty list. */
    var diagnostic: String = ""
        private set

    private fun diag(message: String) {
        diagnostic = if (diagnostic.isEmpty()) message else "$diagnostic; $message"
        Log.w(TAG, message)
    }

    /** Every plugin installed, in package order. A failed package is skipped, not fatal. */
    fun plugins(): List<AapPluginInfo> {
        scanned?.let { return it.flatMap { p -> p.plugins } }
        val found = mutableListOf<AapPackage>()
        val pm = context.packageManager
        val intent = Intent(ACTION_AAP_SERVICE)
        val services = try {
            pm.queryIntentServices(intent, PackageManager.GET_META_DATA)
        } catch (e: Exception) {
            Log.w(TAG, "queryIntentServices failed: $e")
            emptyList()
        }
        if (services.isEmpty()) {
            diag("no service matched $ACTION_AAP_SERVICE")
        }
        for (info in services) {
            val serviceInfo = info.serviceInfo ?: continue
            val packageName = serviceInfo.packageName ?: continue
            val plugins = try {
                val metaData = serviceInfo.metaData
                if (metaData == null) {
                    diag("$packageName: the service has no metadata")
                    emptyList()
                } else {
                    // `android:resource` lands in the bundle as an int resource id; only `android:value` is a
                    // string. AAP's own manifest uses `android:resource`, which `getString` reads as null.
                    val resId = metaData.getInt(KEY_PLUGINS, 0)
                    val resPath = if (resId == 0) metaData.getString(KEY_PLUGINS) else null
                    if (resId == 0 && resPath == null) {
                        diag("$packageName: no $KEY_PLUGINS in its metadata")
                    }
                    readMetadata(pm, packageName, resId, resPath)
                }
            } catch (e: Exception) {
                diag("$packageName: metadata unreadable: ${e.message}")
                emptyList()
            }
            if (plugins.isEmpty()) continue
            found += AapPackage(
                packageName = packageName,
                service = ComponentName(packageName, serviceInfo.name),
                plugins = plugins,
            )
        }
        scanned = found
        return found.flatMap { p -> p.plugins }
    }

    /** Forgets the scanned list, so the next [plugins] queries again (after an install). */
    fun rescan() {
        scanned = null
    }

    /** The plugin with this `unique-id`, or null when it is not installed any more. */
    fun find(pluginId: String): AapPluginInfo? =
        plugins().firstOrNull { it.pluginId == pluginId }

    /** The service that owns a plugin, or null when it is not installed any more. */
    fun serviceFor(pluginId: String): ComponentName? =
        plugins().firstOrNull { it.pluginId == pluginId }?.service

    /**
     * Reads a package's `aap_metadata.xml`:
     * `<plugins><plugin unique-id="..." name="..." developer="..." version="..." category="...">`.
     *
     * `resource` is the metadata's `@xml/...` value as the PackageManager hands it back — a string like
     * `res/xml/aap_metadata.xml` — which is opened through the package's resources.
     *
     * The attribute names are aap-core's: `unique-id`, not `id`; `developer`, not `manufacturer`. Reading the
     * wrong ones yields no plugins at all, silently.
     */
    private fun readMetadata(
        pm: PackageManager,
        packageName: String,
        resourceId: Int,
        resourcePath: String?,
    ): List<AapPluginInfo> {
        val res: Resources = try {
            pm.getResourcesForApplication(packageName)
        } catch (e: PackageManager.NameNotFoundException) {
            diag("$packageName: not readable: ${e.message}")
            return emptyList()
        }
        // `res/xml/aap_metadata.xml`, `@xml/aap_metadata` and the bare name all reach the same resource.
        val id = when {
            resourceId != 0 -> resourceId
            resourcePath == null -> return emptyList()
            else -> {
                val bare = resourcePath.removePrefix("@xml/").substringBeforeLast('.')
                val byPath = res.getIdentifier(resourcePath, null, packageName)
                if (byPath != 0) byPath
                else res.getIdentifier(resourcePath.removePrefix("@xml/"), null, packageName)
                    .takeIf { it != 0 }
                    ?: res.getIdentifier(bare, "xml", packageName)
            }
        }
        if (id == 0) {
            diag("$packageName: metadata resource $resourcePath not found")
            return emptyList()
        }
        val parser = res.getXml(id)
        val out = mutableListOf<AapPluginInfo>()
        var params = mutableListOf<AapParam>()
        var firstTag: String? = null
        // Attributes of the plugin being read; a plugin ends when the next one starts, so no END_TAG matching is
        // needed (the metadata's element names carry a default namespace and are not reliable to match on).
        var pending: MutableMap<String, String>? = null

        fun flush() {
            val attrs = pending ?: return
            pending = null
            val pluginId = attrs["unique-id"] ?: return
            out += AapPluginInfo(
                pluginId = pluginId,
                name = attrs["name"] ?: pluginId,
                developer = attrs["developer"] ?: "",
                version = attrs["version"] ?: "",
                category = attrs["category"] ?: "Effect",
                parameters = params.toList(),
                packageName = packageName,
                service = ComponentName(packageName, SERVICE_CLASS),
            )
        }

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                if (firstTag == null) firstTag = parser.name
                if (attribute(parser, "unique-id") != null) {
                    flush()
                    pending = mutableMapOf()
                    for (key in ATTRIBUTES) attribute(parser, key)?.let { pending?.put(key, it) }
                    params = mutableListOf()
                } else if (pending != null && attribute(parser, "id") != null) {
                    // A `<parameter>` inside the plugin being read.
                    readParameter(parser)?.let { params += it }
                }
            }
            event = parser.next()
        }
        flush()
        parser.close()
        if (out.isEmpty()) {
            diag("$packageName: no <plugin> in its metadata (first tag: ${firstTag ?: "none"})")
        }
        return out
    }

    /** The value of attribute `name`, matched by its local name so a namespace prefix does not hide it. */
    private fun attribute(parser: XmlPullParser, name: String): String? {
        for (i in 0 until parser.attributeCount) {
            if (parser.getAttributeName(i) == name) return parser.getAttributeValue(i)
        }
        return null
    }

    /** One `<parameter>` element, or null when its id is unreadable (a malformed one is skipped). */
    private fun readParameter(parser: XmlPullParser): AapParam? {
        val id = attribute(parser, "id")?.toIntOrNull() ?: return null
        val name = attribute(parser, "name") ?: "Parameter $id"
        val min = attribute(parser, "minimum")?.toFloatOrNull() ?: 0f
        val max = attribute(parser, "maximum")?.toFloatOrNull() ?: 1f
        val default = attribute(parser, "default")?.toFloatOrNull() ?: min
        val integer = attribute(parser, "type")?.equals("integer", ignoreCase = true) == true
        return AapParam(id, name, default, min, max, integer)
    }

    companion object {
        private const val TAG = "HoneydewAap"

        /// The attributes a `<plugin>` carries that the host uses.
        private val ATTRIBUTES = listOf("unique-id", "name", "developer", "version", "category")

        /** The intent filter an AAP service declares (AAP v4). */
        const val ACTION_AAP_SERVICE = "org.androidaudioplugin.AudioPluginService.V4"

        /** The metadata key that names the plugin list resource. */
        const val KEY_PLUGINS = "org.androidaudioplugin.AudioPluginService.V4#Plugins"

        /** The service class every AAP declares (aap-core's own). */
        const val SERVICE_CLASS = "org.androidaudioplugin.AudioPluginService"
    }
}
