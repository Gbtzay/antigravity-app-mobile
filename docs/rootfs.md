# Debian ARM64 rootfs

The rootfs boundary is deliberately separate from the Android APK and the
official Antigravity archive. `config/rootfs.lock.json` now records a
57-package Debian bookworm ARM64 X11 closure from the Debian snapshot dated
January 1, 2025. The lock includes the Release index, both package indexes,
exact package sizes, and SHA-256 values. It contains the base filesystem,
minimal X11 libraries, XKB data, `xterm`, `xclip`, and fonts needed by the
current display probe; the official client, credentials, and user projects
are excluded.

Build from WSL with:

```bash
cd /home/antigravity/work/antigravity-mobile
bash tools/runtime/build_rootfs.sh \
  --lock config/rootfs.lock.json \
  --package-cache /home/antigravity/downloads/debian-arm64 \
  --output out/runtime
```

The package cache is optional. Omitting it downloads each locked package over
HTTPS and verifies its byte length and SHA-256 before extraction. Keeping the
cache makes the build repeatable when the network is unavailable:

```bash
bash tools/runtime/build_rootfs.sh \
  --lock config/rootfs.lock.json \
  --output out/runtime
```

The builder downloads and verifies the locked Debian Release and package
indexes into `metadata/indexes/`, then verifies every package before invoking
`dpkg-deb --extract`. It never executes an ARM64 guest binary. It audits
guest-absolute and relative symlinks without interpreting `/` as the host
root, checks required paths such as `/bin/sh` and the ARM64 glibc loader, and
writes `metadata/manifest.json` with a file inventory and
`device_execution_tested: false`. The current candidate contains 1,344 rootfs
entries (974 files, 67 symlinks, and 303 directories) and is about 58 MiB of
audited rootfs file content. The output contains separate `rootfs`, `home`,
`projects`, `runtime`, and `metadata` directories; user data and the official
client are not inserted by this recipe.

`runtime/guest/probe-runtime.sh` is a guest-side filesystem and shared-memory
probe. `runtime/guest/start-session.sh` only accepts a host-supplied client
command and directories; it does not contain a maintainer-specific absolute
path. The scripts have been executed under PRoot on the target phone; the
current `xterm` session uses `DISPLAY=:2` and the XKB data from this rootfs.

## Official client runtime profile

`config/client-runtime.lock.json` is an independent profile layered on the
57-package X11 rootfs. It records 210 locked packages: 153 new packages for
GTK/GLib/Pango/Cairo, NSS, D-Bus, audio, GBM/Wayland/X11, certificates, fonts,
and UTF-8 locale support. The client archive, credentials, and projects remain
outside this profile.

The current size report is 64,452,224 bytes (61.47 MiB) for new package
archives, 278,822,912 bytes (265.88 MiB) of new Debian `Installed-Size`, and
82,776,794 bytes (78.94 MiB) for the complete locked package set. The audited
asset package is built in a WSL ext4 directory such as
`/tmp/antigravity-client-runtime-assets` and is about 343.18 MiB. These
numbers describe the locked build inputs and generated assets; they do not
claim that the official client starts on Android.

Build the client profile in WSL using a case-sensitive ext4 temporary directory:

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
```

The ext4 requirement matters because Debian ships both `PAM.7.gz` and the
case-distinct `pam.7.gz` link. A Windows case-insensitive mount can turn that
valid guest link into a false cycle during host auditing, and can merge
case-distinct asset paths while Gradle packages the APK. The packager now
rejects a case-insensitive asset output when the profile contains such paths.
The package cache itself may remain on the Windows workspace; every archive is
still verified against the client lock before extraction.

Build the APK from the same WSL ext4 project mirror so Gradle's intermediate
asset tree remains case-sensitive:

```bash
cd /home/antigravity/work/antigravity-mobile/android
gradle \
  -PantigravityNativeRuntime=/home/antigravity/work/antigravity-mobile/out/native/runtime \
  -PantigravityX11Jni=/home/antigravity/work/antigravity-mobile/out/native/x11 \
  -PantigravityRootfsAssets=/tmp/antigravity-client-runtime-assets \
  :app:assembleDebug --no-daemon
```

Copy the resulting APK to the Windows workspace only after the build finishes;
the APK is a single file and does not carry the case-collision risk.

To prepare an APK asset directory, run the host-side packager after the rootfs
build:

```bash
python3 tools/runtime/package_rootfs.py \
  --rootfs out/runtime \
  --output out/rootfs-assets \
  --version debian-bookworm-20250101-x11
```

The packager copies regular files only. It records directories and symlinks in
`rootfs-manifest.json` so the Android installer can recreate them with guest
root semantics. Guest probe and session scripts are recorded separately and
are installed under the rootfs version's `guest/` directory. Android's asset
packaging expands names ending in `.gz`, so those asset names receive a
`.antigravity-gzip` suffix while the guest path and verified bytes remain
unchanged. The optional Gradle property
`-PantigravityRootfsAssets=/path/to/out/rootfs-assets` adds these assets to a
review APK; the default APK remains small and contains no rootfs. The
connected OnePlus 8T has completed the native/rootfs install and digest
checks, PRoot probe/session execution, and X11 `xterm` startup. Full touch,
Chinese IME, clipboard, rotation, and official-client validation remain
unverified.
