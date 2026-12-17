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

/// Set by the WebView-thread setup callback once it has confirmed
/// `ndk-context` initialization (tao's Rust.onCreate does the actual
/// init; seeding it ourselves first aborts in Rust.onCreate, run #10).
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
