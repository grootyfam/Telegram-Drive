//! Rio Drive JNI reference cache.
//!
//! Upstream does not publish this module (it lives in the maintainer's
//! private checkout). This implementation was written for the Rio Drive
//! fork from the call sites in `lib.rs` and the Android command modules:
//! during Tauri setup the WebView thread caches the app `ClassLoader` and
//! the `MainActivity` class as JNI global references, and background
//! threads later retrieve the class to call its `@JvmStatic` methods.
//!
//! The global references are kept alive for the whole process in
//! `OnceLock`s, which is what makes handing out `JClass<'static>` sound:
//! the underlying `jclass` can never be garbage-collected or invalidated
//! while the process runs.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::OnceLock;

/// Set once ndk-context initialization is confirmed: by the
/// MainActivity.onCreate JNI seeding (initNdkContext, after
/// super.onCreate so it cannot abort tao's Rust.onCreate like run #10),
/// or by the WebView-thread setup callback as fallback.
/// `ndk_context::android_context()` panics
/// before that, so startup callers must check this flag instead of calling
/// it and hoping initialization already happened.
static NDK_CONTEXT_READY: AtomicBool = AtomicBool::new(false);

pub(crate) fn mark_ndk_context_ready() {
    NDK_CONTEXT_READY.store(true, Ordering::SeqCst);
}

pub(crate) fn ndk_context_ready() -> bool {
    NDK_CONTEXT_READY.load(Ordering::SeqCst)
}

use jni::objects::{GlobalRef, JClass, JObject};

static CLASS_LOADER: OnceLock<GlobalRef> = OnceLock::new();
static MAIN_ACTIVITY_CLASS: OnceLock<GlobalRef> = OnceLock::new();
static CONTEXT_GLOBAL: OnceLock<GlobalRef> = OnceLock::new();

/// Keep the application-context global reference alive for the process
/// and return its raw pointer for `ndk_context::initialize_android_context`.
/// The pointer stored in ndk-context must never be a JNI local reference:
/// local refs are only valid on the thread/frame that created them, while
/// android_context() callers run on arbitrary background threads.
pub(crate) fn store_context_global(context: GlobalRef) -> *mut std::ffi::c_void {
    let stored = CONTEXT_GLOBAL.get_or_init(|| context);
    stored.as_obj().as_raw().cast()
}

/// JNI entry called from `MainActivity.onCreate` right after
/// `super.onCreate` (see MainActivity.kt for why after, not before).
///
/// tao may or may not have initialized ndk-context inside Rust.onCreate;
/// either way this leaves it initialized with a global-ref application
/// context before the frontend/background threads can call
/// `android_context()` (hickory-resolver panics on a DNS thread when it
/// was never initialized, emulator smoke test run #11). A double-init
/// assert from initialize_android_context is caught here: replace()
/// inside it has already stored our valid global-ref context by then.
#[cfg(target_os = "android")]
#[no_mangle]
pub extern "system" fn Java_com_grootyfam_riodrive_MainActivity_initNdkContext(
    mut env: jni::JNIEnv<'_>,
    _class: JClass<'_>,
    context: JObject<'_>,
) {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let vm = match env.get_java_vm() {
            Ok(vm) => vm,
            Err(error) => {
                log::error!("JNI: initNdkContext get_java_vm failed: {error}");
                let _ = env.exception_clear();
                return;
            }
        };
        let context_global = match env.new_global_ref(&context) {
            Ok(global) => global,
            Err(error) => {
                log::error!("JNI: initNdkContext global ref failed: {error}");
                let _ = env.exception_clear();
                return;
            }
        };
        let context_pointer = store_context_global(context_global);
        let init_result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| unsafe {
            ndk_context::initialize_android_context(
                vm.get_java_vm_pointer().cast(),
                context_pointer,
            )
        }));
        mark_ndk_context_ready();
        match init_result {
            Ok(()) => log::info!("JNI: ndk-context initialized from MainActivity."),
            Err(_) => log::warn!(
                "JNI: ndk-context was already initialized by tao; global-ref context kept."
            ),
        }

        // Cache the ClassLoader and MainActivity class now, on the UI
        // thread where find_class uses the app classloader, so guarded
        // commands work even if the WebView-thread setup callback is
        // delayed or the window is not available during setup.
        match env
            .call_method(&context, "getClassLoader", "()Ljava/lang/ClassLoader;", &[])
            .and_then(|value| value.l())
        {
            Ok(loader) => match env.new_global_ref(&loader) {
                Ok(global) => set_class_loader(global),
                Err(error) => {
                    log::error!("JNI: initNdkContext ClassLoader global ref failed: {error}");
                    let _ = env.exception_clear();
                }
            },
            Err(error) => {
                log::error!("JNI: initNdkContext getClassLoader failed: {error}");
                let _ = env.exception_clear();
            }
        }
        match env.find_class("com/grootyfam/riodrive/MainActivity") {
            Ok(main_class) => match env.new_global_ref(&main_class) {
                Ok(global) => {
                    set_main_activity_class(global);
                    log::info!("JNI: MainActivity class cached from MainActivity.onCreate.");
                }
                Err(error) => {
                    log::error!("JNI: initNdkContext MainActivity global ref failed: {error}");
                    let _ = env.exception_clear();
                }
            },
            Err(error) => {
                log::error!("JNI: initNdkContext find_class MainActivity failed: {error}");
                let _ = env.exception_clear();
            }
        }
    }));
    if result.is_err() {
        log::error!("JNI: initNdkContext panicked (caught); WebView setup remains fallback.");
        let _ = env.exception_clear();
    }
}

/// Cache the application `ClassLoader` global reference.
///
/// Called once from the Tauri setup callback. Later calls are ignored so
/// the first (WebView-thread) reference always wins.
pub(crate) fn set_class_loader(loader: GlobalRef) {
    let _ = CLASS_LOADER.set(loader);
}

/// Cache the `MainActivity` class global reference.
///
/// Called once from the Tauri setup callback, after `set_class_loader`.
/// Later calls are ignored.
pub(crate) fn set_main_activity_class(class: GlobalRef) {
    let _ = MAIN_ACTIVITY_CLASS.set(class);
}

/// The cached application `ClassLoader`, if setup has run.
///
/// No current call site reads this back; it is kept for parity with the
/// setup sequence and for future class lookups from background threads.
#[allow(dead_code)]
pub(crate) fn get_class_loader() -> Option<&'static GlobalRef> {
    CLASS_LOADER.get()
}

/// A fresh owned handle to the cached `MainActivity` class.
///
/// Returns `None` until the setup callback has cached the class; callers
/// surface that as a "still initializing" error. The returned `JClass`
/// borrows the process-lifetime global reference, hence `'static`.
pub(crate) fn get_main_activity_jclass() -> Option<JClass<'static>> {
    let global = MAIN_ACTIVITY_CLASS.get()?;
    // SAFETY: `global` is a JNI global reference stored in a `OnceLock`
    // for the lifetime of the process, so the raw `jclass` stays valid
    // forever. Wrapping it in a new `JObject`/`JClass` handle does not
    // create a new local reference and must not be deleted by callers;
    // `jni` 0.21 handles are plain pointer wrappers with no `Drop` that
    // would delete the reference.
    let object = unsafe { JObject::from_raw(global.as_obj().as_raw()) };
    Some(JClass::from(object))
}
