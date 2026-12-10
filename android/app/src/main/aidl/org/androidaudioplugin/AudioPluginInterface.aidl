// SPDX-License-Identifier: MIT
// The AAP host-to-plugin AIDL, transcribed from aap-core's own file (androidaudioplugin/src/main/aidl).
//
// This is NOT the interface in aap-core's DEVELOPERS.md: that document is out of date. The real one has
// `beginCreate(pluginId)` without a sample rate, `beginPrepare` / `endPrepare` instead of `prepare`, and a
// `process(instanceID, frameCount, timeoutInNanoseconds)` with a frame count. Passing the documented signatures
// made the plugin service read the parcel one field off and throw IllegalArgumentException.

package org.androidaudioplugin;

import org.androidaudioplugin.AudioPluginInterfaceCallback;
import org.androidaudioplugin.AudioPluginExtensionCallback;

interface AudioPluginInterface {
    const int AAP_BINDER_ERROR_UNEXPECTED_INSTANCE_ID = 1;
    const int AAP_BINDER_ERROR_CREATE_INSTANCE_FAILED = 2;
    const int AAP_BINDER_ERROR_UNEXPECTED_FEATURE_URI = 3;
    const int AAP_BINDER_ERROR_SHARED_MEMORY_EXTENSION = 10;
    const int AAP_BINDER_ERROR_MMAP_FAILED = 11;
    const int AAP_BINDER_ERROR_MMAP_NULL_RETURN = 12;
    const int AAP_BINDER_ERROR_INVALID_SHARED_MEMORY_FD = 20;
    const int AAP_BINDER_ERROR_CALLBACK_ALREADY_SET = 30;
    const int AAP_BINDER_ERROR_NULL_CALLBACK = 31;

    void setCallback(in AudioPluginInterfaceCallback callback);

    int beginCreate(String pluginId);
    void addExtension(int instanceID, String uri, in ParcelFileDescriptor sharedMemoryFD, int size);
    void endCreate(int instanceID);

    boolean isPluginAlive(int instanceID);

    oneway void extension(int instanceID, String uri, int opcode, int requestId, in AudioPluginExtensionCallback callback);

    void beginPrepare(int instanceID);
    void prepareMemory(int instanceID, int shmFDIndex, in ParcelFileDescriptor sharedMemoryFD);
    void endPrepare(int instanceID, int frameCount, int sampleRate);
    void activate(int instanceID);
    void process(int instanceID, int frameCount, int timeoutInNanoseconds);
    void deactivate(int instanceID);

    void destroy(int instanceID);
}
