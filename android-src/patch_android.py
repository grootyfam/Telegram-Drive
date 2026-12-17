#!/usr/bin/env python3
"""Install the Rio Drive Android layer into a `tauri android init` project.

Run from the repository root after `npm run tauri -- android init` in app/:

    python3 android-src/patch_android.py

Idempotent: safe to run repeatedly. It
  1. copies android-src/com/grootyfam/riodrive/*.kt into the generated
     project, adapting the TauriActivity import from the generated
     MainActivity (its package varies by Tauri CLI version),
  2. copies res/xml/file_paths.xml for the FileProvider,
  3. patches AndroidManifest.xml: permissions, share intent filters,
     the UploadForegroundService (dataSync) and the FileProvider,
  4. installs the Rio Drive launcher icon (chosen by Rio 2026-12-17):
     decodes android-src/icon.png.b64 / icon_foreground.png.b64 (base64
     text because the GitHub connector snapshot push cannot carry PNG
     binaries) over every generated mipmap-*/ic_launcher*.png,
  5. packages libc++_shared.so from the NDK into jniLibs for arm64-v8a
     (Rio's phone) and x86_64 (emulator smoke test) (build.rs links
     c++_shared, which is not an Android system library; without it the
     app dies on launch with UnsatisfiedLinkError) and adds Gradle
     pickFirsts rules so duplicate copies cannot fail packaging,
  6. puts Google's Maven Central mirror first in every generated Gradle
     repositories block (Maven Central rate-limits GitHub-hosted runner
     IPs with HTTP 429; the mirror serves the same artifacts and Gradle
     still falls back to mavenCentral()/gradlePluginPortal() on a 404).

Unlike upstream, this Android source is part of the fork's Corresponding
Source under GPL-3.0 and is meant to be committed (see RIO-DRIVE.md).
Only the generated project under app/src-tauri/gen/android stays ignored.
"""

from __future__ import annotations

import base64
import os
import re
import shutil
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ANDROID_SRC = ROOT / "android-src"
GEN = ROOT / "app" / "src-tauri" / "gen" / "android"
APP_MAIN = GEN / "app" / "src" / "main"
PACKAGE_PATH = Path("com/grootyfam/riodrive")

PERMISSIONS = [
    "android.permission.INTERNET",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.WAKE_LOCK",
]

SHARE_FILTER = """            <intent-filter>
                <action android:name="android.intent.action.SEND" />
                <action android:name="android.intent.action.SEND_MULTIPLE" />
                <category android:name="android.intent.category.DEFAULT" />
                <data android:mimeType="*/*" />
            </intent-filter>
"""

SERVICE_AND_PROVIDER = """        <service
            android:name="com.grootyfam.riodrive.UploadForegroundService"
            android:exported="false"
            android:foregroundServiceType="dataSync" />
        <provider
            android:name="androidx.core.content.FileProvider"
            android:authorities="${applicationId}.fileprovider"
            android:exported="false"
            android:grantUriPermissions="true">
            <meta-data
                android:name="android.support.FILE_PROVIDER_PATHS"
                android:resource="@xml/file_paths" />
        </provider>
"""


def fail(message: str) -> "SystemExit":
    return SystemExit(f"patch_android: {message}")


def find_generated_main_activity() -> Path | None:
    java_root = APP_MAIN / "java"
    if not java_root.is_dir():
        return None
    for candidate in java_root.rglob("MainActivity.kt"):
        return candidate
    return None


def tauri_imports(generated: Path | None) -> str:
    """Imports the generated MainActivity used for TauriActivity etc."""
    if generated is None:
        return ""
    imports = []
    for line in generated.read_text(encoding="utf-8").splitlines():
        stripped = line.strip()
        if stripped.startswith("import ") and "TauriActivity" in stripped:
            imports.append(stripped)
    return "\n".join(imports)


def copy_kotlin_sources() -> None:
    generated = find_generated_main_activity()
    imports = tauri_imports(generated)
    target_dir = APP_MAIN / "java" / PACKAGE_PATH
    target_dir.mkdir(parents=True, exist_ok=True)
    for source in sorted((ANDROID_SRC / PACKAGE_PATH).glob("*.kt")):
        text = source.read_text(encoding="utf-8")
        text = text.replace("// __TAURI_IMPORTS__", imports)
        (target_dir / source.name).write_text(text, encoding="utf-8")
        print(f"copied {source.name} -> {target_dir / source.name}")
    # Remove a stale generated MainActivity in a different package so the
    # manifest activity class resolves to ours only.
    if generated is not None and generated.parent != target_dir:
        generated.unlink()
        print(f"removed stale generated {generated}")


def copy_resources() -> None:
    target = APP_MAIN / "res" / "xml" / "file_paths.xml"
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(ANDROID_SRC / "res" / "xml" / "file_paths.xml", target)
    print(f"copied file_paths.xml -> {target}")


def patch_manifest() -> None:
    manifest_path = APP_MAIN / "AndroidManifest.xml"
    if not manifest_path.is_file():
        raise fail(f"{manifest_path} not found; run `tauri android init` first")
    text = manifest_path.read_text(encoding="utf-8")
    original = text

    # 1. Permissions, inserted right after the <manifest ...> opening tag.
    missing = [p for p in PERMISSIONS if f'android:name="{p}"' not in text]
    if missing:
        block = "".join(
            f'    <uses-permission android:name="{p}" />\n' for p in missing
        )
        text, count = re.subn(r"(<manifest\b[^>]*>\n)", r"\1" + block, text, count=1)
        if count == 0:
            raise fail("could not find <manifest> opening tag")

    # 2. Share intent filter inside the MainActivity <activity> element.
    if "android.intent.action.SEND" not in text:
        activity = re.search(
            r"(<activity\b[^>]*android:name=\"[^\"]*MainActivity\"[^>]*>)", text
        )
        if activity is None:
            raise fail("MainActivity <activity> not found in manifest")
        if activity.group(1).rstrip().endswith("/>"):
            raise fail("MainActivity activity is self-closing; cannot add intent filter")
        text = text[: activity.end()] + "\n" + SHARE_FILTER + text[activity.end() :]

    # 3. Foreground service + FileProvider before </application>.
    additions = ""
    if "UploadForegroundService" not in text:
        additions += SERVICE_AND_PROVIDER.split("<provider")[0]
    if "androidx.core.content.FileProvider" not in text:
        additions += "<provider" + SERVICE_AND_PROVIDER.split("<provider", 1)[1]
    if additions:
        if "</application>" not in text:
            raise fail("</application> not found in manifest")
        text = text.replace("</application>", additions + "    </application>", 1)

    if text != original:
        manifest_path.write_text(text, encoding="utf-8")
        print(f"patched {manifest_path}")
    else:
        print(f"manifest already patched: {manifest_path}")


def install_icons() -> None:
    """Overwrite generated launcher icons with the Rio Drive icon.

    The same 512px PNG goes into every mipmap density (Android scales
    it); the adaptive-icon foreground uses a padded 432px variant so
    the cloud/cat/folder stay inside the adaptive safe zone.
    """
    main_png = base64.b64decode(
        (ANDROID_SRC / "icon.png.b64").read_text(encoding="ascii")
    )
    foreground_png = base64.b64decode(
        (ANDROID_SRC / "icon_foreground.png.b64").read_text(encoding="ascii")
    )
    res_dir = APP_MAIN / "res"
    targets = sorted(res_dir.glob("mipmap-*/ic_launcher*.png"))
    if not targets:
        # No generated icons found; create the highest density so the
        # manifest @mipmap/ic_launcher reference still resolves.
        fallback = res_dir / "mipmap-xxxhdpi"
        fallback.mkdir(parents=True, exist_ok=True)
        targets = [fallback / "ic_launcher.png", fallback / "ic_launcher_round.png"]
    for target in targets:
        data = foreground_png if "foreground" in target.name else main_png
        target.write_bytes(data)
        print(f"installed icon -> {target}")



# jniLibs ABI directory -> NDK sysroot triple. arm64-v8a is Rio's phone
# (required); x86_64 is for the emulator smoke test build.
LIBCPP_ABIS = {
    "arm64-v8a": "aarch64-linux-android",
    "x86_64": "x86_64-linux-android",
}


def find_libcpp_shared(triple: str) -> Path | None:
    """Locate the NDK's libc++_shared.so for one target triple."""
    candidates: list[Path] = []
    for var in ("NDK_HOME", "ANDROID_NDK_HOME", "ANDROID_NDK_ROOT"):
        value = os.environ.get(var)
        if value:
            candidates.append(Path(value))
    for var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        value = os.environ.get(var)
        if value:
            candidates.extend(sorted((Path(value) / "ndk").glob("*"), reverse=True))
    for ndk in candidates:
        matches = sorted(
            ndk.glob(
                "toolchains/llvm/prebuilt/*/sysroot/usr/lib/"
                f"{triple}/libc++_shared.so"
            )
        )
        if matches:
            return matches[0]
    return None


def install_libcpp_shared() -> None:
    """Package libc++_shared.so so the native library can load.

    app/src-tauri/build.rs links c++_shared on Android. libc++ is not
    part of the Android system image, so the .so must ship inside the
    APK; the generated Tauri project does not guarantee that, and a
    missing copy is a launch-time UnsatisfiedLinkError (force close
    before any UI). Fail the patch loudly instead of shipping that.
    The x86_64 copy (emulator smoke test) is best-effort: a missing
    x86_64 variant only logs, it must not block the arm64 build.
    """
    for abi, triple in LIBCPP_ABIS.items():
        source = find_libcpp_shared(triple)
        if source is None:
            if abi == "arm64-v8a":
                raise fail(
                    "libc++_shared.so (arm64) not found under "
                    "NDK_HOME/ANDROID_NDK_HOME/ANDROID_HOME; refusing to "
                    "build an APK that crashes on launch"
                )
            print(
                f"note: libc++_shared.so for {abi} not found in NDK; "
                "skipping (emulator build would need it)"
            )
            continue
        target_dir = APP_MAIN / "jniLibs" / abi
        target_dir.mkdir(parents=True, exist_ok=True)
        target = target_dir / "libc++_shared.so"
        shutil.copyfile(source, target)
        print(f"installed {source} -> {target}")
    patch_gradle_packaging()


def patch_gradle_packaging() -> None:
    """Add pickFirsts for libc++_shared.so to the app Gradle file.

    Another dependency may bundle the same library; without a rule,
    duplicate native libraries fail the packaging step.
    """
    for name in ("build.gradle.kts", "build.gradle"):
        gradle_file = GEN / "app" / name
        if not gradle_file.is_file():
            continue
        text = gradle_file.read_text(encoding="utf-8")
        missing = [
            abi
            for abi in LIBCPP_ABIS
            if f"lib/{abi}/libc++_shared.so" not in text
        ]
        if not missing:
            print(f"packaging rules already present in {gradle_file}")
            return
        quote = '"' if name.endswith(".kts") else "'"
        rules = "".join(
            f"            pickFirsts += {quote}lib/{abi}/libc++_shared.so{quote}\n"
            for abi in missing
        )
        block = (
            "    packaging {\n"
            "        jniLibs {\n"
            f"{rules}"
            "        }\n"
            "    }\n"
        )
        new_text, count = re.subn(
            r"(?m)^(android\s*\{\n)", r"\1" + block, text, count=1
        )
        if count == 0:
            raise fail(f"android {{ }} block not found in {gradle_file}")
        gradle_file.write_text(new_text, encoding="utf-8")
        print(f"patched packaging in {gradle_file}")
        return
    raise fail(f"no app build.gradle(.kts) under {GEN / 'app'}")

MAVEN_CENTRAL_MIRROR = "https://maven-central.storage-download.googleapis.com/maven2/"


def patch_gradle_repositories() -> None:
    """Insert the Maven Central mirror before mavenCentral()/portal.

    The mirror must come first: Gradle only falls through to the next
    repository on a missing artifact (404), while a 429 from Maven
    Central fails the whole resolution. gradlePluginPortal() also
    redirects many plugin artifacts to Maven Central, so the mirror
    goes before it too. One insertion per repositories block.
    """
    for gradle_file in sorted(GEN.rglob("*.gradle")) + sorted(
        GEN.rglob("*.gradle.kts")
    ):
        if "build" in gradle_file.relative_to(GEN).parts[:-1]:
            continue
        text = gradle_file.read_text(encoding="utf-8")
        if MAVEN_CENTRAL_MIRROR in text:
            continue
        if gradle_file.suffix == ".kts":
            mirror_line = f'maven {{ url = uri("{MAVEN_CENTRAL_MIRROR}") }}'
        else:
            mirror_line = f"maven {{ url '{MAVEN_CENTRAL_MIRROR}' }}"
        lines = text.splitlines(keepends=True)
        out: list[str] = []
        mirror_in_block = False
        changed = False
        for line in lines:
            stripped = line.strip()
            if re.search(r"\brepositories\s*\{", line) or re.search(
                r"\b(pluginManagement|dependencyResolutionManagement|buildscript)\s*\{",
                line,
            ):
                mirror_in_block = False
            if not mirror_in_block and (
                "mavenCentral()" in stripped or "gradlePluginPortal()" in stripped
            ):
                if re.search(r"\brepositories\s*\{", line):
                    # Single-line block: keep the mirror inside the braces.
                    line = re.sub(
                        r"(\brepositories\s*\{)",
                        r"\1 " + mirror_line + ";",
                        line,
                        count=1,
                    )
                else:
                    indent = line[: len(line) - len(line.lstrip())]
                    out.append(f"{indent}{mirror_line}\n")
                mirror_in_block = True
                changed = True
            out.append(line)
        if changed:
            gradle_file.write_text("".join(out), encoding="utf-8")
            print(f"patched repositories in {gradle_file}")


def main() -> int:
    if not GEN.is_dir():
        raise fail(
            f"{GEN} not found; run `npm run tauri -- android init` in app/ first"
        )
    copy_kotlin_sources()
    copy_resources()
    install_icons()
    install_libcpp_shared()
    patch_manifest()
    patch_gradle_repositories()
    print("Rio Drive Android layer installed.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
