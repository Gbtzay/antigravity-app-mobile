#!/usr/bin/env bash
# Build Android ARM64 Termux:X11 (libXlorie.so) reproducibly in Linux /var/tmp.
#
# Output layout:
#   <output>/arm64-v8a/libXlorie.so   (stripped ELF64 AArch64 JNI library)
#   <parent>/x11-evidence/            (ELF report, exported symbols, build logs,
#                                      unstripped debug copy, Termux-X11 LICENSE,
#                                      x11-manifest.json)
#
# Existing non-empty output is never overwritten.
set -euo pipefail

repo=$(cd "$(dirname "$0")/../.." && pwd)
lock="$repo/config/toolchain.lock.json"
source_root=""
output="$repo/out/native/x11"
ndk=${ANDROID_NDK_HOME:-/home/antigravity/sdk/ndk/29.0.14206865}
ndk_archive=${ANTIGRAVITY_NDK_ARCHIVE:-/home/antigravity/downloads/sdk/android-ndk-r29-linux.zip}
bison_root=${ANTIGRAVITY_BISON_ROOT:-/home/antigravity/tools/bison-root}

ndk_revision=29.0.14206865
ndk_hash=4abbbcdc842f3d4879206e9695d52709603e52dd68d3c1fff04b3b5e7a308ecf
expected_ref_commit=0f33100cce568926ddf9f887bb4ac8890a35e43f

usage() {
    cat <<'EOF'
Usage: build_x11.sh [--lock PATH] [--source PATH] [--output PATH]
                    [--ndk PATH] [--ndk-archive PATH] [--bison-root PATH]

Cross-compiles libXlorie.so for arm64-v8a with the pinned Android NDK and CMake
toolchain in a fresh /var/tmp directory, verifies ELF properties, and publishes
only <output>/arm64-v8a/libXlorie.so plus sibling x11-evidence/.
EOF
}

while (($#)); do
    case "$1" in
        --lock) lock=$2; shift 2 ;;
        --source) source_root=$2; shift 2 ;;
        --output) output=$2; shift 2 ;;
        --ndk) ndk=$2; shift 2 ;;
        --ndk-archive) ndk_archive=$2; shift 2 ;;
        --bison-root) bison_root=$2; shift 2 ;;
        -h|--help) usage; exit 0 ;;
        *) echo "unknown argument: $1" >&2; usage >&2; exit 2 ;;
    esac
done

export LC_ALL=C
export TZ=UTC

case "$(uname -s):$(uname -m)" in
    Linux:x86_64) ;;
    *) echo "native X11 build requires Linux x86_64 (use WSL Ubuntu)" >&2; exit 2 ;;
esac

if [ -z "$source_root" ]; then
    for candidate in \
        "$repo/downloads/sources/codex-desktop-android/vendor/termux-x11/lorie/src/main/cpp" \
        "/mnt/g/antigravity mobile/downloads/sources/codex-desktop-android/vendor/termux-x11/lorie/src/main/cpp"; do
        if [ -d "$candidate" ]; then
            source_root="$candidate"
            break
        fi
    done
fi

if [ -z "$source_root" ] || [ ! -d "$source_root" ]; then
    echo "Termux:X11 C++ source directory not found (pass --source)" >&2
    exit 2
fi

if ! command -v bison >/dev/null 2>&1 && [ -x "$bison_root/usr/bin/bison" ]; then
    export PATH="$bison_root/usr/bin:$PATH"
    export M4="$bison_root/usr/bin/m4"
    export BISON_PKGDATADIR="$bison_root/usr/share/bison"
fi

for cmd in cmake ninja python3 bison gcc patch sha256sum tar; do
    command -v "$cmd" >/dev/null 2>&1 || {
        echo "missing required build tool: $cmd" >&2
        exit 2
    }
done

python3 - "$lock" "$ndk_revision" <<'PY'
import json
import sys
from pathlib import Path

lock = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
if lock.get("schema") != 1:
    raise SystemExit("unsupported toolchain lock schema")
if lock.get("ndk_version") != sys.argv[2]:
    raise SystemExit("toolchain lock NDK revision does not match the pinned build")
PY

[ -f "$ndk/source.properties" ] || {
    echo "NDK source.properties not found: $ndk" >&2
    exit 2
}
grep -qx "Pkg.Revision = $ndk_revision" "$ndk/source.properties" || {
    echo "unexpected NDK revision in $ndk/source.properties" >&2
    exit 2
}
[ -f "$ndk_archive" ] || {
    echo "verified NDK archive is required: $ndk_archive" >&2
    exit 2
}
printf '%s  %s\n' "$ndk_hash" "$ndk_archive" | sha256sum -c -

toolchain="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
[ -x "$toolchain/clang" ] || {
    echo "NDK clang is missing: $toolchain/clang" >&2
    exit 2
}

if [[ "$output" != /* ]]; then
    output="$repo/$output"
fi
output=$(python3 -c 'import os,sys; print(os.path.abspath(sys.argv[1]))' "$output")
evidence="$(dirname "$output")/x11-evidence"

if [ -e "$output" ] && [ -n "$(find "$output" -mindepth 1 -print -quit 2>/dev/null)" ]; then
    echo "refusing to overwrite non-empty output: $output" >&2
    exit 2
fi
if [ -e "$evidence" ] && [ -n "$(find "$evidence" -mindepth 1 -print -quit 2>/dev/null)" ]; then
    echo "refusing to overwrite non-empty evidence directory: $evidence" >&2
    exit 2
fi

termux_x11_root=$(cd "$source_root/../../../.." && pwd)
license_file="$termux_x11_root/LICENSE"
[ -f "$license_file" ] || {
    echo "Termux:X11 LICENSE not found at: $license_file" >&2
    exit 2
}

work=$(mktemp -d /var/tmp/antigravity-x11-XXXXXXXX)
stage_out="$work/x11"
stage_evidence="$work/x11-evidence"
mkdir -p "$work/source" "$stage_out/arm64-v8a" "$stage_evidence"
printf 'X11 build directory: %s\n' "$work"

cp "$license_file" "$stage_evidence/Termux-X11-LICENSE"
cp "$ndk/source.properties" "$stage_evidence/ndk-source.properties"
"$toolchain/clang" --version > "$stage_evidence/compiler-version.txt"
sha256sum "$toolchain/clang" > "$stage_evidence/compiler.sha256"

# Copy source tree onto Linux ext4 and normalize CRLF -> LF so GNU patch and
# case-sensitive header lookups (<xlocale.h> vs Xlocale.h) work reliably.
python3 - "$source_root" "$work/source" "$stage_evidence/normalized-text-files.json" <<'PY'
import json
import pathlib
import shutil
import sys

src = pathlib.Path(sys.argv[1])
dst = pathlib.Path(sys.argv[2])
report = pathlib.Path(sys.argv[3])

shutil.copytree(
    src,
    dst,
    symlinks=True,
    dirs_exist_ok=True,
    ignore=shutil.ignore_patterns(".git"),
)
normalized = []
for path in sorted(dst.rglob("*")):
    if path.is_symlink() or not path.is_file():
        continue
    data = path.read_bytes()
    if b"\0" in data or b"\r\n" not in data:
        continue
    try:
        data.decode("utf-8")
    except UnicodeDecodeError:
        continue
    path.write_bytes(data.replace(b"\r\n", b"\n"))
    normalized.append(path.relative_to(dst).as_posix())
report.write_text(json.dumps(normalized, indent=2) + "\n", encoding="utf-8")
print(f"Copied X11 sources ({len(normalized)} CRLF files normalized)")
PY

cmake -S "$work/source" -B "$work/build" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM=android-24 \
    "-DCMAKE_C_FLAGS=-ffile-prefix-map=$work=/antigravity-x11-build" \
    "-DCMAKE_CXX_FLAGS=-ffile-prefix-map=$work=/antigravity-x11-build" \
    "-DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384,-z,common-page-size=16384" \
    2>&1 | tee "$stage_evidence/configure.log"

while IFS=$'\t' read -r directory patch_file; do
    patch -p1 -R --dry-run -d "$work/source/$directory" \
        -i "$work/source/patches/$patch_file" >/dev/null
done <<'PATCHES'
libxtrans	Xtrans.patch
pixman	pixman.patch
xkbcomp	xkbcomp.patch
libxkbfile	xkbfile.patch
libx11	x11.patch
xserver	xserver.patch
libepoxy	libepoxy.patch
PATCHES

jobs=${ANTIGRAVITY_BUILD_JOBS:-$(nproc)}
cmake --build "$work/build" --target Xlorie --parallel "$jobs" \
    2>&1 | tee "$stage_evidence/build.log"

cp "$work/build/libXlorie.so" "$stage_evidence/libXlorie.unstripped.so"
"$toolchain/llvm-strip" --strip-unneeded "$work/build/libXlorie.so" \
    -o "$stage_out/arm64-v8a/libXlorie.so"
"$toolchain/llvm-readelf" -h -l -d -n "$stage_out/arm64-v8a/libXlorie.so" \
    > "$stage_evidence/elf-report.txt"
"$toolchain/llvm-nm" -D --defined-only "$stage_out/arm64-v8a/libXlorie.so" \
    > "$stage_evidence/exported-symbols.txt"

python3 - "$stage_out/arm64-v8a/libXlorie.so" "$stage_evidence" "$ndk_revision" "$ndk_hash" "$expected_ref_commit" <<'PY'
import hashlib
import json
import pathlib
import re
import struct
import sys

lib_path = pathlib.Path(sys.argv[1])
evidence = pathlib.Path(sys.argv[2])
ndk_rev, ndk_hash, ref_commit = sys.argv[3:6]

data = lib_path.read_bytes()
assert len(data) >= 64 and data[:6] == b"\x7fELF\x02\x01", "Not little-endian ELF64"
kind, machine = struct.unpack_from("<HH", data, 16)
assert kind == 3, f"Expected ET_DYN (3), got {kind}"
assert machine == 183, f"Expected AArch64 (183), got {machine}"

phoff = struct.unpack_from("<Q", data, 32)[0]
phsize, phnum = struct.unpack_from("<HH", data, 54)
loads = []
stacks = []
for i in range(phnum):
    typ, flags, offset, vaddr, _, filesz, memsz, align = struct.unpack_from(
        "<IIQQQQQQ", data, phoff + phsize * i
    )
    if typ == 1:
        assert align >= 16384 and offset % 16384 == vaddr % 16384, "Bad 16 KiB load alignment"
        assert not (flags & 1 and flags & 2), "Writable executable LOAD segment"
        loads.append({
            "offset": offset, "vaddr": vaddr, "filesz": filesz,
            "memsz": memsz, "flags": flags, "align": align,
        })
    elif typ == 0x6474E551:
        stacks.append(flags)

assert loads and stacks and all(not (f & 1) for f in stacks), "Missing or executable PT_GNU_STACK"

report = (evidence / "elf-report.txt").read_text(encoding="utf-8")
assert "libc.so.6" not in report and "ld-linux" not in report, "Unexpected GNU libc dependency"
needed = re.findall(r"\(NEEDED\).*\[(.*?)\]", report)
allowed_system = {
    "libandroid.so", "libmediandk.so", "liblog.so", "libm.so", "libz.so",
    "libEGL.so", "libGLESv2.so", "libdl.so", "libc.so",
}
unexpected = [n for n in needed if n not in allowed_system]
assert not unexpected, f"Unexpected dynamic dependencies: {unexpected}"

symbols = (evidence / "exported-symbols.txt").read_text(encoding="utf-8")
assert re.search(r"\bT JNI_OnLoad\s*$", symbols, re.M), "Missing JNI_OnLoad export"

manifest = {
    "schema": 1,
    "status": "cross-compiled and statically verified; Android execution not tested",
    "library": "arm64-v8a/libXlorie.so",
    "abi": "arm64-v8a",
    "api": 24,
    "ndk_revision": ndk_rev,
    "ndk_archive_sha256": ndk_hash,
    "reference_source_commit": ref_commit,
    "bytes": len(data),
    "sha256": hashlib.sha256(data).hexdigest(),
    "needed": needed,
    "loads": loads,
    "jni_entrypoint": "JNI_OnLoad",
    "non_executable_stack": True,
    "device_execution_tested": False,
}
(evidence / "x11-manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
print(json.dumps(manifest, indent=2))
PY

mkdir -p "$(dirname "$output")"
cp -a "$stage_out" "$output"
cp -a "$stage_evidence" "$evidence"
printf 'Verified X11 native library: %s\nNo Android execution performed.\n' "$output/arm64-v8a/libXlorie.so"
