// SPDX-License-Identifier: GPL-3.0-or-later
// This file is new (not from Honeydew upstream): the plugin editor Honeydew can offer without aap-core's aar.
//
// An AAP plugin's own UI lives in another process and reaches the host as a `SurfacePackage` over
// `AudioPluginViewService`; that client is `AudioPluginSurfaceControlClient` in `androidaudioplugin.aar`, and
// rewriting it means copying 30 KB and tracking a private Message protocol. So this panel shows what the
// metadata already describes — the plugin's parameters — with plain Android views, and says plainly that it is
// read-only: changing a value goes through the parameter extension (MIDI 2.0 properties), which the host has
// not implemented.
//
// No androidx: Honeydew has no AppCompat, so this is a plain `Dialog` with a `ScrollView`.

package dev.dajiro.honeydew.aap

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.util.Log

/** The parameters of an installed AAP plugin, as a dialog. */
object AapEditorPanel {
    private const val TAG = "HoneydewAap"

    private const val BG = 0xFF1B1F26.toInt()
    private const val INK = 0xFFD8DDE5.toInt()
    private const val DIM = 0xFF8B93A1.toInt()
    private const val ACCENT = 0xFF2FD4E0.toInt()

    /** Shows the panel for `pluginId`, or a one-line dialog when the plugin is not installed any more. */
    fun show(context: Context, pluginId: String) {
        val host = AapHost(context)
        val plugin = host.find(pluginId)
        if (plugin == null) {
            simple(context, "Not installed", pluginId).show()
            return
        }
        val dialog = Dialog(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 14))
        }

        root.addView(title(context, plugin.name))
        root.addView(detail(context, "${plugin.developer.ifEmpty { "unknown developer" }}  ·  ${plugin.category}  ·  v${plugin.version.ifEmpty { "?" }}"))
        root.addView(detail(context, plugin.pluginId))

        val body = ScrollView(context)
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        body.addView(list)

        if (plugin.parameters.isEmpty()) {
            list.addView(detail(context, "This plugin declares no parameters."))
        } else {
            list.addView(section(context, "PARAMETERS (${plugin.parameters.size})"))
            for (p in plugin.parameters) {
                list.addView(row(context, p))
            }
        }

        list.addView(
            detail(
                context,
                "Read-only: changing a value goes through AAP's parameter extension, which this host does not " +
                    "implement yet. The plugin's own editor needs aap-core's aar (SurfaceControlViewHost).",
            ),
        )

        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val close = Button(context).apply {
            text = "Close"
            setTextColor(ACCENT)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(close)

        dialog.setContentView(root)
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        dialog.show()
        Log.i(TAG, "editor panel for $pluginId (${plugin.parameters.size} parameters)")
    }

    /** A dialog with one message: for a plugin that vanished between the module list and the tap. */
    private fun simple(context: Context, heading: String, message: String): Dialog {
        val dialog = Dialog(context)
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 14))
        }
        layout.addView(title(context, heading))
        layout.addView(detail(context, message))
        layout.addView(Button(context).apply {
            text = "Close"
            setTextColor(ACCENT)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { dialog.dismiss() }
        })
        dialog.setContentView(layout)
        return dialog
    }

    private fun title(context: Context, text: String): TextView =
        TextView(context).apply {
            this.text = text
            setTextColor(INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(context, 4))
        }

    private fun section(context: Context, text: String): TextView =
        TextView(context).apply {
            this.text = text
            setTextColor(ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(context, 14), 0, dp(context, 4))
        }

    private fun detail(context: Context, text: String): TextView =
        TextView(context).apply {
            this.text = text
            setTextColor(DIM)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(context, 2), 0, dp(context, 2))
        }

    /** One parameter: its name on the left, its default value and range on the right. */
    private fun row(context: Context, p: AapParam): View {
        val line = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(context, 3), 0, dp(context, 3))
        }
        val name = TextView(context).apply {
            text = p.name
            setTextColor(INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        val value = TextView(context).apply {
            // An integer parameter reads as an integer; a float keeps three decimals, as AAP's own UIs do.
            text = if (p.integer) {
                "${p.default.toInt()}  [${p.minimum.toInt()}..${p.maximum.toInt()}]"
            } else {
                String.format("%.3f  [%.3f..%.3f]", p.default, p.minimum, p.maximum)
            }
            setTextColor(DIM)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = android.view.Gravity.END
        }
        line.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        line.addView(value, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return line
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
