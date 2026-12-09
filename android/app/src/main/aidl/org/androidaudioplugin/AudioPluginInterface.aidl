// SPDX-License-Identifier: MIT
// The AAP host-to-plugin AIDL, copied from aap-core's docs/DEVELOPERS.md (matches AAP v4). Declaring it here
// makes Honeydew a host without depending on aap-core's aar: Gradle generates the Stub from this file, and the
// binder interface is stable enough to be transcribed (aap-core keeps it for backward compatibility).
//
// Audio and MIDI live in shared memory: the host calls prepare() with the frame count and port count, then
// prepareMemory() once per shared memory index, then activate() and process() from the audio thread.

package org.androidaudioplugin;

interface AudioPluginInterface {
    int beginCreate(String pluginId, int sampleRate);
    void addExtension(int instanceID, String uri, in ParcelFileDescriptor sharedMemoryFD, int size);
    void endCreate(int instanceID);

    boolean isPluginAlive(int instanceID);

    void prepare(int instanceID, int frameCount, int portCount);
    void prepareMemory(int instanceID, int shmFDIndex, in ParcelFileDescriptor sharedMemoryFD);
    void activate(int instanceID);
    void process(int instanceID, int timeoutInNanoseconds);
    void deactivate(int instanceID);

    void destroy(int instanceID);
}
