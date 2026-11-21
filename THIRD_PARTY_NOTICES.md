# Third-party notices

The Android host and its build helpers are independent work. Their license
does not replace the notices of runtime or reference components.

| Component | Pinned source | License / current use |
| --- | --- | --- |
| PRoot | `https://github.com/termux/proot.git` at `7266fb3e8516535682f5a9c8f3a7e70f6506eddb` | GPL-3.0-or-later. The cross-build recipe applies the recorded local patches and retains the source archive and `COPYING` under the ignored native candidate. |
| libandroid-shmem | `https://github.com/termux/libandroid-shmem.git` at `7f0bd7e25dbdd146265aff7c6a890029e374622d` | BSD-style license. The source archive, patch, and `LICENSE` are retained with the ignored native candidate. |
| talloc | Samba `talloc-2.4.3` archive, SHA-256 `dc46c40b9f46bb34dd97fe41f548b0e8b247b77a918576733c528e83abd854dd` | LGPL-3.0-or-later for the built library and libreplace headers. The native candidate retains the archive and license text. |
| Termux:X11 | Audited library in `third_party/termux-x11` and native C++ sources in `downloads/sources/codex-desktop-android/vendor/termux-x11` (upstream base `9df8b767645aa0d0a2f2576767449df55b41962f`) | GPL-3.0-or-later with nested dependency notices. Manifest permissions/services audited to exclude `WRITE_SECURE_SETTINGS`, `KeyInterceptor`, and exported Termux receivers; `third_party/termux-x11/LICENSE` is retained. |
| codex-desktop-android | `https://github.com/JinShichang/codex-desktop-android.git` at `0f33100cce568926ddf9f887bb4ac8890a35e43f` | GPL-3.0-or-later reference material. No package name, login state, or proprietary binary is copied into the host. |
| dsh-Go | `https://github.com/ccch1mneyyy/dsh-Go.git` at `2e34b4c8c684e9ec549e518a0b9ec146c6e3b5c0` | Reference source only; no module is currently linked into the Android build. |

`config/sources.lock.json` records the requested revisions. The receipts in
`downloads/sources/` are local fetch records, not independent copyright
attestations. `tools/native/` contains the build recipe and five narrowly
scoped source patches; the recipe snapshot and applicable license texts are
also copied into the ignored `out/native/` candidate next to its manifest.
Before distributing a binary, copy the applicable upstream license files and
nested notices into the distribution source bundle and regenerate the native
build manifest.
