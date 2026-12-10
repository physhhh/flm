// SPDX-License-Identifier: MIT
// The reply side of `AudioPluginInterface.extension`. Honeydew does not use extensions yet, so this is only a
// declaration the compiler needs; the signature follows aap-core's shape (request id plus an opaque payload).
package org.androidaudioplugin;

oneway interface AudioPluginExtensionCallback {
    void onExtensionResponse(int requestId, in byte[] data);
}
