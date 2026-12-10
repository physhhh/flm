// SPDX-License-Identifier: MIT
// From aap-core: the plugin service's side of the connection. The host must pass one to `setCallback`.
package org.androidaudioplugin;

import org.androidaudioplugin.AudioPluginExtensionCallback;

oneway interface AudioPluginInterfaceCallback {
    void hostExtension(int instanceId, String uri, int opcode, int requestId, in AudioPluginExtensionCallback callback);
    void requestProcess(int instanceId);
}
