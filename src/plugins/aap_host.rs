// SPDX-License-Identifier: GPL-3.0-or-later
// This file is new (not from Honeydew upstream): AAP plugins as rack modules, Android only.
//
// The desktop hosts CLAP/VST2/VST3 through `host.rs`; on Android the platform's plugin format is AAP, whose plugin
// runs in another app's service (see `crate::aap`). A module of one is a plugin module like any other — type
// `PLUGIN_EFFECT`, its `PluginRef` keeps `format = "aap"` and the `unique-id` — so the song format, the rack and
// the saved state need no change: only the listing and the start/stop calls differ.

#![cfg(target_os = "android")]

use crate::song::plugin::{PLUGIN_EFFECT, PluginRef};
use crate::song::rack::Rack;

/// What the engine runs at when a plugin starts. The shared memory is sized from it and the block size, and
/// `AapPluginInstance.process` takes the smaller of the two per block.
const SAMPLE_RATE: i32 = 48_000;
const BLOCK_SIZE: i32 = 512;

/// One installed AAP plugin, ready for the module browser.
pub struct Available {
    /// `aap:<unique-id>`: what a [`PluginRef`]'s format and id make, and what the browser lists.
    pub uid: &'static str,
    pub name: &'static str,
    /// An AAP instrument makes sound by itself; an effect processes what it is given.
    pub instrument: bool,
}

/// The installed AAP plugins, in the order the device reports them.
///
/// Empty when the bridge is not ready (no Context yet) or nothing is installed, which is the normal case: Android
/// devices have no AAP plugins unless the user installed one.
pub fn available() -> Vec<Available> {
    crate::aap::installed_ids()
        .into_iter()
        .map(|plugin_id| {
            let uid = crate::song::plugin::intern(&format!("aap:{plugin_id}"));
            // A name the browser can show: the last path segment of the unique-id, which is what a plugin usually
            // names itself (`urn:.../mda/Delay` → `Delay`).
            let short = plugin_id
                .rsplit(['/', '#'])
                .find(|s| !s.is_empty())
                .unwrap_or(plugin_id.as_str());
            Available {
                uid,
                name: crate::song::plugin::intern(short),
                // AAP does not say in the listing; an instrument is the rarer case, so effects are the default.
                instrument: false,
            }
        })
        .collect()
}

/// Whether `uid` (a `format:id`) is an AAP plugin: the browser's rows for them start with `aap:`.
pub fn is_aap(uid: &str) -> bool {
    uid.starts_with("aap:")
}

/// The `unique-id` behind a `aap:<unique-id>` uid.
fn plugin_id(uid: &str) -> Option<&str> {
    uid.strip_prefix("aap:").filter(|s| !s.is_empty())
}

/// Adds a module hosting AAP plugin `uid` at `index`, starting it; its instance id or why it did not start.
///
/// The module exists before the plugin starts, and is removed again when the plugin does not: a card that cannot
/// make sound would only confuse.
pub fn add(rack: &mut Rack, channel_id: i32, uid: &str, index: usize) -> Result<i32, String> {
    let plugin_id = plugin_id(uid).ok_or_else(|| format!("{uid} is not an AAP plugin"))?;
    let handle = crate::aap::open(plugin_id, SAMPLE_RATE, BLOCK_SIZE);
    if handle == 0 {
        return Err(format!("{plugin_id} did not start"));
    }

    let id = rack.insert(index, PLUGIN_EFFECT);
    {
        let module = rack
            .get_mut(id)
            .ok_or_else(|| format!("module {id} vanished"))?;
        module.file.plugin = Some(Box::new(PluginRef {
            format: "aap".into(),
            id: plugin_id.to_string(),
            name: available()
                .into_iter()
                .find(|p| p.uid == uid)
                .map_or_else(|| plugin_id.to_string(), |p| p.name.to_string()),
            // AAP has no file or vendor in the listing: the plugin is an app, found by its unique-id.
            ..Default::default()
        }));
    }
    let _ = channel_id; // The module's channel is the rack's; AAP needs no id at start.
    Ok(id)
}

/// Stops the AAP plugin behind `module`, if it hosts one; called when its card is removed.
pub fn stop(module: &crate::song::rack::ModuleInstance) {
    let Some(plugin) = module.file.plugin.as_deref() else {
        return;
    };
    if plugin.format == "aap" {
        crate::aap::close_by_plugin_id(&plugin.id);
    }
}
