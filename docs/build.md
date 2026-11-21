# Build environment

This document describes the current local build path. The implementation now
also includes the embedded X11 bridge, the 57-package Debian ARM64 X11 rootfs,
and the Android service-side PRoot launch path. The historical implementation
plan remains in `docs/superpowers/plans/`; its older "not yet verified" wording
does not override the evidence in `docs/progress-summary-2026-11-21.md` and
`docs/handoff-2026-11-21.md`.

The Linux build environment is installed in WSL 2. The project source remains on
Windows, while the Linux mirror used for builds is `/home/antigravity/work/antigravity-mobile`.

Installed components:

- WSL `3.0.5.0`, kernel `6.18.58.1-1`.
- Ubuntu `26.04.1 LTS`, default WSL user `antigravity`.
- OpenJDK/Javac `21.0.13.1`.
- Gradle `9.7.1` at `/home/antigravity/tools/gradle-current`.
- Android SDK at `/home/antigravity/sdk`.
- Android platform `37`, Build Tools `37.0.0`, Platform Tools `37.0.3`.
- Android NDK `29.0.14206865` and CMake `3.22.1`.

Open the build shell with:

```powershell
wsl -d Ubuntu
```

The WSL profile exports `JAVA_HOME`, `ANDROID_SDK_ROOT`, `ANDROID_NDK_ROOT`,
`GRADLE_HOME`, and the SDK tool directories. The project host check can be run
from the Linux mirror:

```bash
cd /home/antigravity/work/antigravity-mobile
python3 tools/check_host.py --lock config/toolchain.lock.json \
  --report out/host-check-linux.json
```

`native_build` and `android_build` are ready. `device_access` stays unavailable
until a phone with USB debugging enabled is connected and its RSA prompt is
accepted. Windows `adb.exe` is also installed at
`.tools/android-sdk/platform-tools/adb.exe` and that directory is on the user
PATH.

The Android SDK CMake binary reports `3.22.1-g37088a8`; the host checker compares
the package's three-part revision while retaining the full banner in its report.
No Windows reboot was performed during setup.

## Android host skeleton

The first Android module is under `android/`. It contains a native Activity,
the authoritative installation/runtime state machine, and a deliberately
small screen for install, start, stop, display, and diagnostics actions. The
screen reports its current boundary and does not claim that a guest process
started. The installer package includes a tested pure-Java transaction core
under `io.github.antigravitymobile.install`: it keeps HOME/projects outside
version directories, verifies every allowlisted file digest, writes an atomic
journal, and switches version pointers only after verification.

The packaged debug bundle carries the native runtime, the Debian rootfs, and
the guest scripts; the reviewed bundle also includes the X11 JNI library when
`-PantigravityX11Jni` is supplied. `RuntimeBundlePackageInstaller` extracts
and verifies both manifests before committing; if the rootfs half fails after
the native half was published, it rolls the native version back. Guest scripts
are installed under the rootfs version's `guest/` directory. APK assets whose
guest name ends in `.gz` receive a neutral `.antigravity-gzip` asset suffix so
Android packaging does not transparently expand them and invalidate their
digest. The default APK remains intentionally small and contains no runtime
assets.
The runtime package also includes a tested pure-Java `GuestLauncher`,
  `GuestLaunchSpec`, `RuntimeState`, and `RuntimeController` boundary. It uses an
  argument array, clears inherited environment variables, tracks display
  attachment separately from process liveness, and ignores stale callbacks from
  older sessions. The Android foreground service, X11 bridge, and PRoot
  execution path now consume this boundary; official-client readiness remains
  a separate open check.
`RuntimeServiceCoordinator` provides the serialized service-side command
boundary, bounded recent log retention, and process output monitoring.
`RuntimeService` owns the Android foreground notification, local Binder,
bounded session log file, and `ProotLaunchSpecBuilder`. When
`-PantigravityNativeRuntime` is supplied, Gradle packages the five
`arm64-v8a/lib*.so` binaries into both `assets/runtime/` (for install
verification) and `jniLibs/arm64-v8a/` with `useLegacyPackaging = true` and
`keepDebugSymbols += ['**/*.so']` so Android 13 extracts them into
  `nativeLibraryDir` for `untrusted_app` execution. `ProotLaunchSpecBuilder`
  verifies those extracted libraries bit-for-bit against the active installed
  native runtime version, refreshes `runtime/lib-alias/libtalloc.so.2`, and
  launches PRoot (`--kill-on-exit --link2symlink --sysvipc`) into the installed
  Debian rootfs. On the OnePlus 8T, the existing validation record confirms
  `probe-runtime.sh`, `start-session.sh`, diagnostics output, clean SIGTERM
  reaping/restart, the embedded X11 server, and an `xterm` window on
  `DISPLAY=:2`. The official Antigravity client is still static-inspected only.

Build and test from the Linux mirror so Gradle and the Android toolchain stay
on the WSL filesystem:

```bash
cd /home/antigravity/work/antigravity-mobile/android
gradle testDebugUnitTest --no-daemon
gradle -PantigravityNativeRuntime=/home/antigravity/work/antigravity-mobile/out/native/runtime \
  -PantigravityX11Jni=/home/antigravity/work/antigravity-mobile/out/native/x11 \
  -PantigravityRootfsAssets=/home/antigravity/work/antigravity-mobile/out/rootfs-assets \
  assembleDebug --no-daemon
```

The debug APK is written to
`app/build/outputs/apk/debug/app-debug.apk`. The repository includes the
Gradle 9.7.1 wrapper and pins its SHA-256 distribution checksum. The wrapper
uses the official Gradle distribution URL; the global Gradle executable above
was used for the local build when that URL was slow to reach from WSL.

## Debian ARM64 rootfs recipe

The rootfs boundary is documented in [rootfs.md](rootfs.md). The current
`config/rootfs.lock.json` is `status: "ready"` and contains a verified
57-package Debian bookworm ARM64 X11 closure from the January 1, 2025 Debian
snapshot. Release and Packages indexes, package sizes, and package SHA-256
values are pinned in the lock. Build it in WSL with the offline package cache
when available:

```bash
cd /home/antigravity/work/antigravity-mobile
bash tools/runtime/build_rootfs.sh \
  --lock config/rootfs.lock.json \
  --package-cache /home/antigravity/downloads/debian-arm64 \
  --output out/runtime
```

The resulting manifest is a packaging audit and still reports
`device_execution_tested: false`; the separate OnePlus 8T validation record
contains the actual Android/PRoot/X11 evidence. The rootfs remains separate
from the official client archive, credentials, HOME, and project data.

The official-client runtime is a separate, larger profile. Its lock and current
host-built asset package are described in [client-compatibility.md](client-compatibility.md).

The current profile is host-built and statically audited only. It is not the
rootfs version installed on the phone, and it is not included in the default
APK. The case-sensitive temporary directory is required because the Debian
closure contains both `PAM.7.gz` and `pam.7.gz`. The asset output and Gradle
project tree must also stay on WSL ext4: NTFS can merge paths such as
`Sys`/`sys` and `Pod`/`pod` while Gradle packages the APK.

Run the entire client APK build from the WSL project mirror:

```bash
cd /home/antigravity/work/antigravity-mobile
bash tools/runtime/build_rootfs.sh \
  --lock config/client-runtime.lock.json \
  --package-cache "/mnt/g/antigravity mobile/downloads/debian-arm64" \
  --output /tmp/antigravity-client-runtime
python3 tools/runtime/package_rootfs.py \
  --rootfs /tmp/antigravity-client-runtime \
  --output /tmp/antigravity-client-runtime-assets \
  --version debian-bookworm-20250101-client

cd android
gradle \
  -PantigravityNativeRuntime=/home/antigravity/work/antigravity-mobile/out/native/runtime \
  -PantigravityX11Jni=/home/antigravity/work/antigravity-mobile/out/native/x11 \
  -PantigravityRootfsAssets=/tmp/antigravity-client-runtime-assets \
  :app:assembleDebug --no-daemon
```

To include a reviewed rootfs asset package in an APK, create the asset
directory first and pass it explicitly to Gradle:

```bash
python3 tools/runtime/package_rootfs.py \
  --rootfs out/runtime \
  --output out/rootfs-assets \
  --version debian-bookworm-20250101-x11

cd android
gradle -PantigravityRootfsAssets=/home/antigravity/work/antigravity-mobile/out/rootfs-assets \
  -PantigravityX11Jni=/home/antigravity/work/antigravity-mobile/out/native/x11 \
  assembleDebug --no-daemon
```

The Android service joins the native runtime and rootfs install in one
operation and keeps guest launch blocked until a verified PRoot launch
specification is provided. The connected OnePlus 8T has completed the native
and rootfs install, PRoot probe/session, X11 socket, and `xterm` checks recorded
in the latest summary. Touch, Chinese IME, clipboard, rotation, and official
client validation remain open.

## Android native runtime candidate

The native build is separate from the APK. It cross-compiles PRoot, the matched
ARM64/ARM32 loaders, talloc, and libandroid-shmem with the pinned NDK r29/API
30 toolchain. The recipe builds in a new `/var/tmp` directory, retains source
archives and diagnostics, and refuses to overwrite an existing non-empty
output.

Run it from a Linux shell. The NDK archive is checked against the SHA-256
recorded in the script before compilation:

```bash
cd /home/antigravity/work/antigravity-mobile
bash tools/native/build_runtime.sh \
  --lock config/toolchain.lock.json \
  --output out/native/runtime
python3 tools/native/collect_manifest.py \
  --runtime out/native/runtime \
  --output out/native/manifest.json
```

The candidate files are under `out/native/runtime/arm64-v8a/`; the sibling
`debug/`, `sources/`, `notices/`, and `build/` directories retain the evidence
needed to review the build. `out/native/manifest.json` records static ELF
results and file digests. The separate X11 build writes
`out/native/x11/arm64-v8a/libXlorie.so`; a successful cross-build alone does not
establish the phone result, so the device evidence is kept in the validation
summary and handoff record.

To make a review APK that carries this candidate as private assets, pass the
runtime directory explicitly:

```bash
cd /home/antigravity/work/antigravity-mobile/android
gradle -PantigravityNativeRuntime="/mnt/g/antigravity mobile/out/native/runtime" \
  assembleDebug --no-daemon
```

The task copies `manifest.json` and `runtime/arm64-v8a/` into
`assets/`. It does not place them in `jniLibs` or claim that Android can
execute them; the installer service still needs to extract and launch them.
