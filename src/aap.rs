// SPDX-License-Identifier: GPL-3.0-or-later
// This file is new (not from Honeydew upstream): the Rust side of the AAP (Android Audio Plugin) bridge.
//
// Two directions meet here:
//   * the **audio thread calls Kotlin** — `process(float[], …)` once a block per handle, which is the hot path;
//   * the **engine calls Kotlin** — `AapRegistry.openByPluginId` to start a plugin when a module is added, and
//     `AapRegistry.close` when it is removed. Both of those run on the main thread, never on the audio path.
//
// Kotlin passes the app's `Context` in with `AapBridge.nativeInit`; without it the open direction cannot work
// (Android needs a Context to query packages and bind services).

//! The bridge between Honeydew's audio engine and the AAP plugins running in other apps.

#![cfg(target_os = "android")]

use std::collections::BTreeMap;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Mutex, OnceLock};

use jni::objects::{GlobalRef, JObject, JValue};
use jni::sys::{jboolean, jint, jlong, JNI_FALSE, JNI_TRUE};
use jni::{JNIEnv, JavaVM};

/// The attached instances, by handle: what the audio thread walks.
static INSTANCES: OnceLock<Mutex<BTreeMap<i64, GlobalRef>>> = OnceLock::new();
/// How many are attached: read every block as a fast path, so an empty chain costs one atomic load.
static COUNT: AtomicUsize = AtomicUsize::new(0);
/// The JVM, for attaching the audio thread; set on the first attach.
static VM: OnceLock<JavaVM> = OnceLock::new();
/// Why the bridge last failed to start, for the module browser to show. Empty once it works.
static LAST_ERROR: Mutex<String> = Mutex::new(String::new());

/// Remembers why the bridge failed, so the UI can say more than "it did not start".
fn note(message: impl Into<String>) {
    if let Ok(mut slot) = LAST_ERROR.lock() {
        *slot = message.into();
    }
}

/// The last failure's message, or "" when nothing failed.
pub fn last_error() -> String {
    LAST_ERROR.lock().map(|m| m.clone()).unwrap_or_default()
}

/// `name` through the class loader of `context`, not through JNI's `FindClass`.
///
/// `FindClass` on a thread the VM did not start (every `native-activity` thread) searches the system class
/// loader, which never sees the app's own classes. The Activity's loader does, and it is the documented way.
fn app_class<'local>(
    env: &mut JNIEnv<'local>,
    context: &JObject<'_>,
    name: &str,
) -> Result<jni::objects::JClass<'local>, jni::errors::Error> {
    let context_class = env.get_object_class(context)?;
    let loader = env
        .call_method(context_class, "getClassLoader", "()Ljava/lang/ClassLoader;", &[])?
        .l()?;
    let jname = env.new_string(name)?;
    env.call_method(
        loader,
        "loadClass",
        "(Ljava/lang/String;)Ljava/lang/Class;",
        &[JValue::Object(&jname.into())],
    )?
    .l()
    .map(|c| jni::objects::JClass::from(c))
}
/// The app context, for the open/close direction.
static CONTEXT: OnceLock<GlobalRef> = OnceLock::new();

/// Kotlin's class and the method the audio thread calls on it.
const CLASS: &str = "dev/dajiro/honeydew/aap/AapPluginInstance";
/// The Kotlin bridge object, loaded through the Activity's class loader ([`app_class`]).
const BRIDGE: &str = "dev.dajiro.honeydew.aap.AapBridge";
const METHOD: &str = "process";
/// `boolean process(float[], float[], float[], float[], int)`.
const SIGNATURE: &str = "([F[F[F[FI)Z";

/// `AapRegistry`, for the main-thread direction.
const REGISTRY: &str = "dev.dajiro.honeydew.aap.AapRegistry";

fn instances() -> &'static Mutex<BTreeMap<i64, GlobalRef>> {
    INSTANCES.get_or_init(|| Mutex::new(BTreeMap::new()))
}

/// Whether any AAP plugin is in the chain.
pub fn attached() -> bool {
    COUNT.load(Ordering::Acquire) != 0
}

/// How many are in the chain.
pub fn attached_count() -> usize {
    COUNT.load(Ordering::Acquire)
}

/// Whether the open direction is ready (the Context arrived).
pub fn ready() -> bool {
    CONTEXT.get().is_some()
}

/// Keeps the app's context. Called from `AapBridge.nativeInit` on the main thread.
pub fn set_context(env: &mut JNIEnv, context: &JObject) -> bool {
    if let Ok(vm) = env.get_java_vm() {
        let _ = VM.set(vm);
    }
    match env.new_global_ref(context) {
        Ok(reference) => {
            let _ = CONTEXT.set(reference);
            true
        }
        Err(_) => false,
    }
}

/// Registers an instance Kotlin built. Called from `AapBridge.nativeAttach` on the main thread.
pub fn attach(env: &mut JNIEnv, handle: i64, instance: &JObject) -> bool {
    if let Ok(vm) = env.get_java_vm() {
        let _ = VM.set(vm);
    }
    let Ok(reference) = env.new_global_ref(instance) else {
        return false;
    };
    let Ok(mut map) = instances().lock() else {
        return false;
    };
    map.insert(handle, reference);
    COUNT.store(map.len(), Ordering::Release);
    true
}

/// Forgets a handle. Called from `AapBridge.nativeDetach`.
pub fn detach(handle: i64) {
    if let Ok(mut map) = instances().lock() {
        map.remove(&handle);
        COUNT.store(map.len(), Ordering::Release);
    }
}

/// Starts a plugin by its `unique-id`, for a module the song added.
///
/// Runs on the caller's thread (the UI thread), never on the audio path: it binds a service and waits for it.
/// Returns the handle, or 0 when the plugin is not installed or could not start.
pub fn open(plugin_id: &str, sample_rate: i32, block_size: i32) -> i64 {
    if !ensure_ready() {
        return 0;
    }
    let (Some(vm), Some(context)) = (VM.get(), CONTEXT.get()) else {
        return 0;
    };
    let Ok(mut env) = vm.attach_current_thread_permanently() else {
        return 0;
    };
    let Ok(class) = app_class(&mut env, context.as_obj(), REGISTRY) else {
        return 0;
    };
    let Ok(id) = env.new_string(plugin_id) else {
        return 0;
    };
    // Three arguments, not four: `openByPluginId(pluginId, sampleRate, blockSize)`. Passing the context too made
    // the JNI lookup fail with NoSuchMethodError, which is a pending exception nobody cleared — the process died
    // before the Kotlin side ever ran (and before it could leave a trace).
    let call = env.call_static_method(
        class,
        "openByPluginId",
        "(Ljava/lang/String;II)J",
        &[
            JValue::Object(&id.into()),
            JValue::Int(sample_rate),
            JValue::Int(block_size),
        ],
    );
    // A pending exception here would take the process down on the next JNI call; clear it and report 0.
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_describe();
        let _ = env.exception_clear();
        return 0;
    }
    match call {
        Ok(value) => value.j().unwrap_or(0),
        Err(_) => 0,
    }
}

/// Stops a plugin: out of the audio thread, then deactivate/destroy/unbind. Runs on the caller's thread.
pub fn close(handle: i64) {
    let (Some(vm), Some(context)) = (VM.get(), CONTEXT.get()) else {
        return;
    };
    let Ok(mut env) = vm.attach_current_thread_permanently() else {
        return;
    };
    let Ok(class) = app_class(&mut env, context.as_obj(), REGISTRY) else {
        return;
    };
    let _ = env.call_static_method(class, "close", "(J)V", &[JValue::Long(handle)]);
}

/// Initializes the Kotlin side on first use: `AapBridge.init(context)` remembers the app context and calls
/// back into `nativeInit`, which stores it here.
///
/// This used to run from `android_main` right after the Activity was stored, but the Activity's JNI handles are
/// not ready that early and the failure is silent (the app keeps running with no plugins). Doing it on the first
/// call gives the Activity time to exist, and every entry point pays nothing once `CONTEXT` is set.
fn ensure_ready() -> bool {
    if CONTEXT.get().is_some() {
        return true;
    }
    let result = crate::android::with_activity(|env, activity| {
        let class = app_class(env, activity, BRIDGE)?;
        env.call_static_method(
            class,
            "init",
            "(Landroid/content/Context;)V",
            &[JValue::Object(activity)],
        )?;
        Ok(())
    });
    if let Err(error) = result {
        note(format!("bridge init: {error}"));
        return false;
    }
    if CONTEXT.get().is_none() {
        // The call went through, so `AapBridge.init` ran but did not get as far as `nativeInit`: on the Kotlin
        // side that is either `System.loadLibrary` failing or the registry refusing the context.
        note("AapBridge.init ran but nativeInit never did");
    }
    CONTEXT.get().is_some()
}

/// The same as [`ensure_ready`], for the caller that only wants to know.
pub fn install() -> bool {
    ensure_ready()
}

/// Stops the plugin with this `unique-id`, when a module of it is removed.
///
/// The module keeps the id, not the handle (a song is saved and reloaded), so the handle is looked up on the other
/// side: `AapRegistry.closeByPluginId`.
pub fn close_by_plugin_id(plugin_id: &str) {
    if !ensure_ready() {
        return;
    }
    let (Some(vm), Some(context)) = (VM.get(), CONTEXT.get()) else {
        return;
    };
    let Ok(mut env) = vm.attach_current_thread_permanently() else {
        return;
    };
    let Ok(class) = app_class(&mut env, context.as_obj(), REGISTRY) else {
        return;
    };
    let _ = env.exception_clear();
    let Ok(id) = env.new_string(plugin_id) else {
        return;
    };
    let _ = env.call_static_method(
        class,
        "closeByPluginId",
        "(Ljava/lang/String;)V",
        &[JValue::Object(&id.into())],
    );
}

/// Why the last `open` failed, from `AapRegistry.getLastError`; "" when it did not fail.
///
/// `open` returns 0 for several reasons and Rust cannot tell them apart, so the Kotlin side keeps the reason.
pub fn last_open_error() -> String {
    if !ensure_ready() {
        return last_error();
    }
    let (Some(vm), Some(context)) = (VM.get(), CONTEXT.get()) else {
        return String::new();
    };
    let Ok(mut env) = vm.attach_current_thread_permanently() else {
        return String::new();
    };
    let Ok(class) = app_class(&mut env, context.as_obj(), REGISTRY) else {
        return String::new();
    };
    let Ok(value) = env.call_static_method(class, "getLastError", "()Ljava/lang/String;", &[]) else {
        return String::new();
    };
    let Ok(text) = value.l() else {
        return String::new();
    };
    env.get_string(&text.into())
        .map(|s| s.into())
        .unwrap_or_default()
}

/// Every installed plugin's id, for the module browser: `AapRegistry.installedPlugins()`.
///
/// Returns the ids only; names and parameter lists are the UI's business, and it can ask again.
pub fn installed_ids() -> Vec<String> {
    if !ensure_ready() {
        return Vec::new();
    }
    let (Some(vm), Some(context)) = (VM.get(), CONTEXT.get()) else {
        return Vec::new();
    };
    let Ok(mut env) = vm.attach_current_thread_permanently() else {
        return Vec::new();
    };
    let Ok(class) = app_class(&mut env, context.as_obj(), REGISTRY) else {
        return Vec::new();
    };
    let Ok(list) = env.call_static_method(class, "installedPlugins", "()Ljava/util/List;", &[]) else {
        return Vec::new();
    };
    let Ok(list) = list.l() else {
        return Vec::new();
    };
    let Ok(size) = env.call_method(&list, "size", "()I", &[]) else {
        return Vec::new();
    };
    let n = size.i().unwrap_or(0);
    let mut out = Vec::with_capacity(n.max(0) as usize);
    for i in 0..n {
        let Ok(element) = env.call_method(&list, "get", "(I)Ljava/lang/Object;", &[JValue::Int(i)]) else {
            continue;
        };
        let Ok(element) = element.l() else {
            continue;
        };
        // `getPluginId()` on the data class.
        let Ok(id) = env.call_method(&element, "getPluginId", "()Ljava/lang/String;", &[]) else {
            continue;
        };
        let Ok(id) = id.l() else {
            continue;
        };
        if let Ok(text) = env.get_string(&id.into()) {
            out.push(text.into());
        }
    }
    out
}

/// Processes one block through every attached plugin, in turn (a chain).
///
/// `left` and `right` are the output buffers: each plugin is an effect, so they are read as its input and
/// written with its output. Returns false when nothing is attached or no plugin took the block.
pub fn process(left: &mut [f32], right: &mut [f32]) -> bool {
    if !attached() {
        return false;
    }
    let Some(vm) = VM.get() else {
        return false;
    };
    let frames = left.len().min(right.len());
    if frames == 0 {
        return false;
    }
    // The audio thread is attached once, then reused: `permanently` keeps it attached for the thread's life.
    let Ok(mut env) = vm.attach_current_thread_permanently() else {
        return false;
    };

    // Copy the handles out under the lock, then release it: `process` must not run while the map is held.
    let handles: Vec<i64> = match instances().lock() {
        Ok(map) => map.keys().copied().collect(),
        Err(_) => return false,
    };
    let mut any = false;
    for handle in handles {
        // Looked up per handle: Kotlin may detach one between two blocks.
        let reference = match instances().lock() {
            Ok(map) => match map.get(&handle) {
                Some(r) => r.clone(),
                None => continue,
            },
            Err(_) => continue,
        };
        match run_one(&mut env, reference.as_obj(), left, right, frames) {
            Ok(()) => any = true,
            Err(_) => {
                // A dead binder is not coming back within this block; drop it and let the host re-attach.
                detach(handle);
            }
        }
    }
    any
}

/// One plugin's block: four arrays in and out, one binder call.
fn run_one(
    env: &mut JNIEnv,
    instance: &JObject,
    left: &mut [f32],
    right: &mut [f32],
    frames: usize,
) -> Result<(), jni::errors::Error> {
    let left_in = env.new_float_array(frames as i32)?;
    let right_in = env.new_float_array(frames as i32)?;
    let left_out = env.new_float_array(frames as i32)?;
    let right_out = env.new_float_array(frames as i32)?;
    env.set_float_array_region(&left_in, 0, left)?;
    env.set_float_array_region(&right_in, 0, right)?;
    let ok = env
        .call_method(
            instance,
            METHOD,
            SIGNATURE,
            &[
                JValue::Object(&left_in),
                JValue::Object(&right_in),
                JValue::Object(&left_out),
                JValue::Object(&right_out),
                JValue::Int(frames as jint),
            ],
        )?
        .z()?;
    if ok {
        env.get_float_array_region(&left_out, 0, left)?;
        env.get_float_array_region(&right_out, 0, right)?;
    }
    Ok(())
}

// ---------------------------------------------------------------------------------------------
// The JNI entry points Kotlin calls. Their names must match `dev.dajiro.honeydew.aap.AapBridge`.
// ---------------------------------------------------------------------------------------------

/// `AapBridge.nativeInit(context: Context)`
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_dajiro_honeydew_aap_AapBridge_nativeInit<'local>(
    mut env: JNIEnv<'local>,
    _class: JObject<'local>,
    context: JObject<'local>,
) {
    set_context(&mut env, &context);
}

/// `AapBridge.nativeAttach(handle: Long, instance: AapPluginInstance): Boolean`
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_dajiro_honeydew_aap_AapBridge_nativeAttach<'local>(
    mut env: JNIEnv<'local>,
    _class: JObject<'local>,
    handle: jlong,
    instance: JObject<'local>,
) -> jboolean {
    if attach(&mut env, handle, &instance) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/// `AapBridge.nativeDetach(handle: Long)`
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_dajiro_honeydew_aap_AapBridge_nativeDetach<'local>(
    _env: JNIEnv<'local>,
    _class: JObject<'local>,
    handle: jlong,
) {
    detach(handle);
}

/// `AapBridge.nativeAttached(): Int`
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_dajiro_honeydew_aap_AapBridge_nativeAttached<'local>(
    _env: JNIEnv<'local>,
    _class: JObject<'local>,
) -> jint {
    attached_count() as jint
}

// ---------------------------------------------------------------------------------------------------------------
// Shared memory for the audio ports.
//
// Java cannot produce a descriptor a plugin will map. `SharedMemory` has no `getFileDescriptor()` at all, and
// `MemoryFile`'s hidden one yields a block the plugin answers with "failed to allocate shared memory". aap-core
// itself uses the NDK's `ASharedMemory_create`, so the block is created and mapped here: Kotlin only receives the
// descriptor (to hand to binder) and a direct ByteBuffer (to read and write the same pages).
// ---------------------------------------------------------------------------------------------------------------

#[link(name = "android")]
unsafe extern "C" {
    fn ASharedMemory_create(name: *const std::ffi::c_char, size: usize) -> i32;
    fn ASharedMemory_setProt(fd: i32, prot: i32) -> i32;
}

const PROT_READ: i32 = 1;
const PROT_WRITE: i32 = 2;

/// Creates an anonymous shared memory block of `size` bytes; returns its descriptor, or -1.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_dajiro_honeydew_aap_AapSharedMemory_nativeCreate(
    _env: jni::JNIEnv,
    _class: jni::objects::JClass,
    size: jni::sys::jint,
) -> jni::sys::jint {
    if size <= 0 {
        return -1;
    }
    // SAFETY: an anonymous block, so no name is needed; the returned fd is owned by the caller.
    let fd = unsafe { ASharedMemory_create(std::ptr::null(), size as usize) };
    if fd >= 0 {
        // SAFETY: `fd` was just created and is valid.
        unsafe {
            ASharedMemory_setProt(fd, PROT_READ | PROT_WRITE);
        }
    }
    fd
}

/// Maps a block as writable shared memory and wraps it in a direct ByteBuffer; null on failure.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_dajiro_honeydew_aap_AapSharedMemory_nativeMap<'local>(
    mut env: jni::JNIEnv<'local>,
    _class: jni::objects::JClass<'local>,
    fd: jni::sys::jint,
    size: jni::sys::jint,
) -> jni::sys::jobject {
    if fd < 0 || size <= 0 {
        return std::ptr::null_mut();
    }
    // SAFETY: `fd` and `size` describe the block created by nativeCreate; MAP_SHARED is what makes the plugin's
    // writes visible here and ours visible to it.
    let address = unsafe {
        libc::mmap(
            std::ptr::null_mut(),
            size as usize,
            libc::PROT_READ | libc::PROT_WRITE,
            libc::MAP_SHARED,
            fd,
            0,
        )
    };
    if address == libc::MAP_FAILED {
        return std::ptr::null_mut();
    }
    // SAFETY: `address` is a live MAP_SHARED mapping of `size` bytes; the buffer only wraps it.
    match unsafe { env.new_direct_byte_buffer(address as *mut u8, size as usize) } {
        Ok(buffer) => buffer.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}
