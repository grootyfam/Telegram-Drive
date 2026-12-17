#!/usr/bin/env bash
# Rio Drive Android smoke test.
#
# Installs the debug APK on an already-running emulator/device, launches
# the app, waits, and fails (exit non-zero) if the process does not stay
# alive. On failure it prints the relevant logcat so the crash reason is
# visible in CI instead of only on Rio's phone.
#
# Usage:
#   android-src/smoke-test.sh [path-to-apk]
#   APK_PATH=path/to/app.apk android-src/smoke-test.sh
#
# Environment:
#   APK_PATH        APK to install (or pass as first argument)
#   PACKAGE         app package (default com.grootyfam.riodrive)
#   ACTIVITY        launcher activity (default .MainActivity)
#   WAIT_SECONDS    seconds to wait after launch (default 20)
#   ANDROID_SERIAL  adb serial, when several devices are attached
#
# The script expects adb on PATH and a booted emulator/device. In GitHub
# Actions, run it inside reactivecircus/android-emulator-runner via its
# `script:` input, or after booting an emulator manually.

set -u

APK_PATH="${1:-${APK_PATH:-}}"
PACKAGE="${PACKAGE:-com.grootyfam.riodrive}"
ACTIVITY="${ACTIVITY:-.MainActivity}"
WAIT_SECONDS="${WAIT_SECONDS:-20}"

if [ -z "$APK_PATH" ]; then
    # reactivecircus/android-emulator-runner runs each line of its script:
    # input in a separate shell, so a variable assigned on a previous line
    # (APK=$(ls dist-apk-x86/*.apk)) never reaches this script and "$APK"
    # expands to an empty argument. Fall back to the APK the workflow
    # collected, x86_64 first because that is the emulator build.
    for candidate in dist-apk-x86/*.apk dist-apk/*.apk; do
        if [ -f "$candidate" ]; then
            APK_PATH="$candidate"
            break
        fi
    done
fi

fail() {
    echo "SMOKE TEST FAILED: $*" >&2
    exit 1
}

command -v adb >/dev/null 2>&1 || fail "adb not found on PATH"
[ -n "$APK_PATH" ] || fail "no APK path given (argument or APK_PATH env)"
[ -f "$APK_PATH" ] || fail "APK not found: $APK_PATH"

ADB=(adb)
if [ -n "${ANDROID_SERIAL:-}" ]; then
    ADB=(adb -s "$ANDROID_SERIAL")
fi

echo "== Waiting for device =="
"${ADB[@]}" wait-for-device || fail "no device/emulator available"
# Wait until Android has finished booting (emulator-runner usually already
# guarantees this, but a manual boot may not).
for _ in $(seq 1 60); do
    booted="$("${ADB[@]}" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')"
    [ "$booted" = "1" ] && break
    sleep 2
done
echo "Device: $("${ADB[@]}" shell getprop ro.product.model 2>/dev/null | tr -d '\r') / Android $("${ADB[@]}" shell getprop ro.build.version.release 2>/dev/null | tr -d '\r')"

dump_logs() {
    echo "== logcat (AndroidRuntime / libc / app) =="
    # Full dump first (bounded), then the crash-focused slice.
    "${ADB[@]}" logcat -d -t 400 2>/dev/null | tail -n 200 || true
    echo "== logcat crash slice =="
    "${ADB[@]}" logcat -d 2>/dev/null \
        | grep -E "AndroidRuntime|FATAL EXCEPTION|libc|DEBUG|${PACKAGE}|UnsatisfiedLinkError|dlopen|panic|Rio Drive" \
        | tail -n 200 || true
    echo "== crash file written by the app (if any) =="
    "${ADB[@]}" shell run-as "$PACKAGE" cat files/crash-terakhir.txt 2>/dev/null \
        || echo "(no crash-terakhir.txt or run-as unavailable)"
}

echo "== Installing $APK_PATH =="
"${ADB[@]}" install -r "$APK_PATH" || fail "adb install failed"

echo "== Clearing logcat and launching $PACKAGE/$ACTIVITY =="
"${ADB[@]}" logcat -c || true
"${ADB[@]}" shell am force-stop "$PACKAGE" || true
# MainActivity requests POST_NOTIFICATIONS on cold start; on a fresh
# install the system permission dialog steals the foreground and the
# activity never reports as resumed (run #11: process alive, frontend
# running, but "activity not in foreground"). Pre-grant it so the smoke
# test measures the app, not the permission dialog.
"${ADB[@]}" shell pm grant "$PACKAGE" android.permission.POST_NOTIFICATIONS || true
"${ADB[@]}" shell am start -n "$PACKAGE/$ACTIVITY" || fail "am start failed"

echo "== Waiting ${WAIT_SECONDS}s =="
sleep "$WAIT_SECONDS"

pid="$("${ADB[@]}" shell pidof "$PACKAGE" 2>/dev/null | tr -d '\r' | awk '{print $1}')"
if [ -z "$pid" ]; then
    echo "Process $PACKAGE is not running after ${WAIT_SECONDS}s."
    dump_logs
    fail "app died during startup"
fi

# Also make sure the activity is actually in the foreground, not a
# zombie process behind a crash dialog. Android 15's
# `dumpsys window windows` no longer prints mCurrentFocus/mFocusedApp
# (run #8: process alive, frontend polling, but Focus was empty), so
# ask several dumpsys services and accept any of them naming the
# package as resumed/focused/top. Poll for a while first: a slow
# emulator can still be showing the splash screen at this point.
focus_info() {
    {
        "${ADB[@]}" shell dumpsys window windows 2>/dev/null \
            | grep -E 'mCurrentFocus|mFocusedApp' | head -n 2
        "${ADB[@]}" shell dumpsys activity activities 2>/dev/null \
            | grep -E 'topResumedActivity|ResumedActivity' | head -n 4
        "${ADB[@]}" shell dumpsys activity top 2>/dev/null \
            | grep -E '^  ACTIVITY ' | head -n 2
    } | tr -d '\r'
}
focus=""
for _ in $(seq 1 15); do
    focus="$(focus_info)"
    case "$focus" in
        *"$PACKAGE"*) break ;;
    esac
    sleep 2
done
echo "Process alive: pid=$pid"
echo "Focus:"
echo "$focus"
case "$focus" in
    *"$PACKAGE"*) ;;
    *)
        echo "WARNING: $PACKAGE is running but not focused."
        dump_logs
        fail "app process alive but activity not in foreground"
        ;;
esac

# Process-alive is not enough: a white/blank WebView also stays alive.
# Verify the first-run setup/login screen actually rendered. On a fresh
# install the frontend shows AuthWizard's setup step: title "Rio Drive"
# (common.app_title) with "API ID" / "API Hash" fields (auth.api_id /
# auth.api_hash; Indonesian locale: "ID API" / "Hash API"). Evidence:
# a screenshot (saved as smoke-screenshot.png in the working directory)
# plus the uiautomator hierarchy dump, whose visible texts are printed
# to the CI log. Poll, because the frontend may still be loading.
verify_login_screen() {
    local dump_texts=""
    for attempt in $(seq 1 15); do
        "${ADB[@]}" shell uiautomator dump /sdcard/window_dump.xml >/dev/null 2>&1 || true
        dump_texts="$("${ADB[@]}" shell cat /sdcard/window_dump.xml 2>/dev/null | tr -d '\r' \
            | grep -oE 'text="[^"]+"' | sed 's/^text="//; s/"$//' | grep -v '^$' | sort -u)"
        if printf '%s\n' "$dump_texts" | grep -qE '^(API ID|ID API)$' \
            && printf '%s\n' "$dump_texts" | grep -qE '^(API Hash|Hash API)$'; then
            echo "Login/setup screen verified on attempt $attempt. Visible UI texts:"
            printf '%s\n' "$dump_texts" | sed 's/^/  UI: /'
            return 0
        fi
        sleep 2
    done
    echo "Login/setup screen NOT verified. Last visible UI texts:"
    printf '%s\n' "$dump_texts" | sed 's/^/  UI: /'
    return 1
}

echo "== Verifying login/setup screen rendered =="
"${ADB[@]}" exec-out screencap -p > smoke-screenshot.png 2>/dev/null || true
if [ -s smoke-screenshot.png ]; then
    echo "Screenshot saved: smoke-screenshot.png ($(wc -c < smoke-screenshot.png) bytes)"
else
    echo "WARNING: screenshot capture produced no file"
fi
if ! verify_login_screen; then
    # Refresh the screenshot at the failing state for the record.
    "${ADB[@]}" exec-out screencap -p > smoke-screenshot.png 2>/dev/null || true
    dump_logs
    fail "app alive but login/setup screen (API ID / API Hash) not shown"
fi

echo "SMOKE TEST PASSED: $PACKAGE stayed alive for ${WAIT_SECONDS}s (pid=$pid) and login/setup screen rendered"
exit 0
