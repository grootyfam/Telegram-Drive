//! Tells the user why the application could not start instead of exiting
//! silently. Runs before any window exists, so it uses a native dialog and
//! plain English: the translated interface has not been loaded yet.
use std::path::{Path, PathBuf};
use std::sync::OnceLock;

/// File the Android activity reads on the next launch to show what failed.
/// Must match `CRASH_FILE` in MainActivity.kt.
pub const CRASH_FILE_NAME: &str = "crash-terakhir.txt";

static DATA_DIR: OnceLock<PathBuf> = OnceLock::new();

/// Remember where the app data directory is, as early in setup as possible,
/// so a later startup failure (or a Rust panic) can leave its message where
/// the Android activity will find and display it on the next launch.
/// On Android the Tauri app data directory is the activity's filesDir,
/// which is exactly where MainActivity looks for the crash file.
pub fn remember_data_dir(directory: &Path) {
    let _ = DATA_DIR.set(directory.to_path_buf());
}

/// Best-effort: persist a startup failure/panic message for the next launch.
/// Never panics and never sends anything anywhere.
pub fn record_for_next_launch(headline: &str, detail: &str) {
    let mut candidates: Vec<PathBuf> = Vec::new();
    if let Some(directory) = DATA_DIR.get() {
        candidates.push(directory.clone());
    }
    if let Some(log_file) = crate::app_log::file_path() {
        if let Some(directory) = log_file.parent() {
            candidates.push(directory.to_path_buf());
            if let Some(parent) = directory.parent() {
                candidates.push(parent.to_path_buf());
            }
        }
    }
    let body = format!(
        "{headline}\n\n{}\n",
        crate::app_log::redact(detail.trim())
    );
    for directory in candidates {
        if std::fs::create_dir_all(&directory).is_ok()
            && std::fs::write(directory.join(CRASH_FILE_NAME), &body).is_ok()
        {
            return;
        }
    }
}

/// Install a panic hook that records the panic for the next launch before
/// chaining to the previous hook. A Rust panic that crosses the JNI/FFI
/// boundary aborts the process without any Java exception, so without this
/// the app would white-screen and vanish with no trace Rio could screenshot.
pub fn install_panic_recorder() {
    static INSTALLED: OnceLock<()> = OnceLock::new();
    if INSTALLED.set(()).is_err() {
        return;
    }
    let previous = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        let location = info
            .location()
            .map(|location| format!("{}:{}", location.file(), location.line()))
            .unwrap_or_else(|| "unknown location".to_string());
        let payload = if let Some(message) = info.payload().downcast_ref::<&str>() {
            (*message).to_string()
        } else if let Some(message) = info.payload().downcast_ref::<String>() {
            message.clone()
        } else {
            "non-string panic payload".to_string()
        };
        // Caught ndk-context double-init asserts (MainActivity seeding
        // after tao already initialized it) are expected control flow,
        // not a crash: do not leave a crash file for the next launch.
        if !location.contains("ndk-context") {
            record_for_next_launch(
                "Rio Drive crash (Rust panic)",
                &format!("Location: {location}\nPanic: {payload}"),
            );
        }
        previous(info);
    }));
}

/// What to tell the user for a setup error. Kept separate from the dialog so
/// the same text reaches the log and can be checked without a display.
pub fn describe(error: &str, log_file: Option<&Path>) -> String {
    let reason = error
        .strip_prefix("error encountered during setup hook: ")
        .unwrap_or(error)
        .trim();
    let mut message = String::from(
        "Telegram Drive could not finish starting, so it closed before opening its window.\n\n",
    );
    message.push_str("Reason: ");
    message.push_str(&crate::app_log::redact(reason));
    message.push_str(
        "\n\nNothing was deleted. Your files are still in Telegram and the data on this device was left as it was.",
    );
    let lowered = reason.to_ascii_lowercase();
    // The database refuses to open data written by a later release.
    if lowered.contains("supports up to") || lowered.contains("newer version") {
        message.push_str(
            "\n\nThis usually means an older version was installed over a newer one. Install the latest release again; saved data cannot be opened by an older version.",
        );
    }
    if let Some(log_file) = log_file {
        message.push_str("\n\nDetails were written to:\n");
        message.push_str(&log_file.display().to_string());
    }
    message
}

#[cfg(not(any(target_os = "android", target_os = "ios")))]
fn open_folder(folder: &Path) {
    #[cfg(target_os = "macos")]
    let program = "open";
    #[cfg(target_os = "windows")]
    let program = "explorer";
    #[cfg(all(unix, not(target_os = "macos")))]
    let program = "xdg-open";
    let mut command = std::process::Command::new(program);
    command.arg(folder);
    crate::process_util::hide_console_blocking(&mut command);
    let _ = command.spawn();
}

/// Record the failure and show it. Returns after the user dismisses the
/// dialog; the caller then exits.
pub fn report(error: &str) {
    let log_file: Option<PathBuf> = crate::app_log::file_path();
    log::error!("Startup failed: {error}");
    log::logger().flush();
    let message = describe(error, log_file.as_deref());
    eprintln!("{message}");
    // Android has no native dialog here; without this record the process
    // would exit(1) after a white screen and Rio would have nothing to
    // screenshot. The activity shows this file on the next launch.
    #[cfg(target_os = "android")]
    record_for_next_launch("Rio Drive gagal start (startup error)", &message);

    #[cfg(not(any(target_os = "android", target_os = "ios")))]
    {
        let dialog = rfd::MessageDialog::new()
            .set_level(rfd::MessageLevel::Error)
            .set_title("Telegram Drive could not start")
            .set_description(message);
        match log_file.as_deref().and_then(Path::parent) {
            Some(folder) => {
                let open_logs = "Open log folder".to_string();
                let choice = dialog
                    .set_buttons(rfd::MessageButtons::OkCancelCustom(
                        open_logs.clone(),
                        "Quit".to_string(),
                    ))
                    .show();
                if matches!(choice, rfd::MessageDialogResult::Ok)
                    || matches!(&choice, rfd::MessageDialogResult::Custom(label) if *label == open_logs)
                {
                    open_folder(folder);
                }
            }
            None => {
                dialog.set_buttons(rfd::MessageButtons::Ok).show();
            }
        }
    }
}
