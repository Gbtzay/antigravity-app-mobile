#!/usr/bin/env bash
# Build Android PRoot runtime candidates without using ADB, Termux, or an APK.
#
# The command intentionally builds in a fresh Linux /var/tmp directory and
# publishes only after all static ELF checks pass. Existing output is never
# removed or overwritten.
set -euo pipefail

repo=$(cd "$(dirname "$0")/../.." && pwd)
lock="$repo/config/toolchain.lock.json"
output="$repo/out/native/runtime"
ndk=${ANDROID_NDK_HOME:-/home/antigravity/sdk/ndk/29.0.14206865}
ndk_archive=${CODEX_NDK_ARCHIVE:-/home/antigravity/downloads/sdk/android-ndk-r29-linux.zip}
proot_source=${CODEX_PROOT_SOURCE:-https://github.com/termux/proot.git}
talloc_archive=${CODEX_TALLOC_ARCHIVE:-/home/antigravity/downloads/native/talloc-2.4.3.tar.gz}
shmem_archive=${CODEX_SHMEM_ARCHIVE:-/home/antigravity/downloads/native/android-shmem-0.7.tar.gz}

proot_commit=7266fb3e8516535682f5a9c8f3a7e70f6506eddb
shmem_commit=7f0bd7e25dbdd146265aff7c6a890029e374622d
ndk_revision=29.0.14206865
ndk_hash=4abbbcdc842f3d4879206e9695d52709603e52dd68d3c1fff04b3b5e7a308ecf
talloc_hash=dc46c40b9f46bb34dd97fe41f548b0e8b247b77a918576733c528e83abd854dd
shmem_hash=1e5ff8459bc0a8c229dd8a94b27d119987e09ef3414331c2b5ebfff20b98e867

usage() {
    cat <<'EOF'
Usage: build_runtime.sh [--lock PATH] [--output PATH] [--ndk PATH]
                        [--ndk-archive PATH] [--proot-source URL_OR_PATH]
                        [--talloc-archive PATH] [--shmem-archive PATH]

The output is normally out/native/runtime. The script writes the complete
candidate under its parent (runtime/, debug/, build/, sources/, notices/) and
creates out/native/manifest.json after static verification.
EOF
}

while (($#)); do
    case "$1" in
        --lock) lock=$2; shift 2 ;;
        --output) output=$2; shift 2 ;;
        --ndk) ndk=$2; shift 2 ;;
        --ndk-archive) ndk_archive=$2; shift 2 ;;
        --proot-source) proot_source=$2; shift 2 ;;
        --talloc-archive) talloc_archive=$2; shift 2 ;;
        --shmem-archive) shmem_archive=$2; shift 2 ;;
        -h|--help) usage; exit 0 ;;
        *) echo "unknown argument: $1" >&2; usage >&2; exit 2 ;;
    esac
done

export LC_ALL=C
export TZ=UTC

case "$(uname -s):$(uname -m)" in
    Linux:x86_64) ;;
    *) echo "native runtime build requires Linux x86_64 (use WSL Ubuntu)" >&2; exit 2 ;;
esac

for command in git make python3 curl tar sha256sum patch; do
    command -v "$command" >/dev/null || {
        echo "missing required command: $command" >&2
        exit 2
    }
done

python3 - "$lock" "$ndk_revision" <<'PY'
import json
import sys
from pathlib import Path

lock = json.loads(Path(sys.argv[1]).read_text())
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
if [[ "$(basename "$output")" == runtime ]]; then
    artifact=$(dirname "$output")
else
    artifact="$output"
    output="$artifact/runtime"
fi
artifact=$(python3 -c 'import os,sys; print(os.path.abspath(sys.argv[1]))' "$artifact")
if [ -e "$artifact" ] && [ -n "$(find "$artifact" -mindepth 1 -print -quit 2>/dev/null)" ]; then
    echo "refusing to overwrite non-empty output: $artifact" >&2
    exit 2
fi

work=$(mktemp -d /var/tmp/antigravity-native-XXXXXXXX)
stage="$work/artifact"
mkdir -p "$stage/runtime/arm64-v8a" "$stage/sources" "$stage/notices" "$stage/build"
mkdir -p "$work/deps/include/sys" "$work/deps/lib"
printf '%s\n' "$work" > "$stage/build/native-directory.txt"
printf 'Native build directory: %s\n' "$work"

cp "$ndk/source.properties" "$stage/build/ndk-source.properties"
printf '%s  android-ndk-r29-linux.zip\n' "$ndk_hash" > "$stage/build/ndk-archive.sha256"
"$toolchain/clang" --version > "$stage/build/compiler-version.txt"
sha256sum "$toolchain/clang" > "$stage/build/compiler.sha256"

fetch_archive() {
    local expected=$1
    local path=$2
    local url=$3
    if [ ! -f "$path" ]; then
        mkdir -p "$(dirname "$path")"
        curl -fL --retry 2 "$url" -o "$path"
    fi
    printf '%s  %s\n' "$expected" "$path" | sha256sum -c -
}

git init -q "$work/proot-upstream"
printf '%s\n' "$proot_source" > "$stage/build/proot-fetch-source.txt"
git -C "$work/proot-upstream" remote add origin "$proot_source"
git -C "$work/proot-upstream" fetch --depth 1 origin "$proot_commit"
[ "$(git -C "$work/proot-upstream" rev-parse FETCH_HEAD)" = "$proot_commit" ] || {
    echo "PRoot source did not resolve to the pinned commit" >&2
    exit 2
}
source_date_epoch=$(git -C "$work/proot-upstream" show -s --format=%ct FETCH_HEAD)
export SOURCE_DATE_EPOCH="$source_date_epoch"
git -C "$work/proot-upstream" archive FETCH_HEAD > "$stage/sources/proot-$proot_commit.tar"

fetch_archive "$talloc_hash" "$talloc_archive" \
    https://www.samba.org/ftp/talloc/talloc-2.4.3.tar.gz
fetch_archive "$shmem_hash" "$shmem_archive" \
    https://codeload.github.com/termux/libandroid-shmem/tar.gz/refs/tags/v0.7
cp "$talloc_archive" "$stage/sources/talloc-2.4.3.tar.gz"
cp "$shmem_archive" "$stage/sources/android-shmem-0.7.tar.gz"

mkdir "$work/proot"
tar -xf "$stage/sources/proot-$proot_commit.tar" -C "$work/proot"
tar -xf "$stage/sources/talloc-2.4.3.tar.gz" -C "$work"
tar -xf "$stage/sources/android-shmem-0.7.tar.gz" -C "$work"

cp -a "$repo/tools/native" "$stage/build/recipe"
patch -p1 --fuzz=0 -d "$work/libandroid-shmem-0.7" < "$repo/tools/native/android-shmem-tmpdir.patch"
patch -p1 --fuzz=0 -d "$work/proot" < "$repo/tools/native/proot-string-header.patch"
patch -p1 --fuzz=0 -d "$work/proot" < "$repo/tools/native/proot-shmat-errno.patch"
patch -p1 --fuzz=0 -d "$work/proot" < "$repo/tools/native/proot-kill-on-exit-sigterm.patch"
patch -p1 --fuzz=0 -d "$work/proot" < "$repo/tools/native/proot-strict-sandbox.patch"

cp "$work/proot/COPYING" "$stage/notices/PRoot-COPYING"
cp "$work/talloc-2.4.3/LICENSE" "$stage/notices/talloc-LGPL-3.0"
cp "$work/libandroid-shmem-0.7/LICENSE" "$stage/notices/android-shmem-BSD-3-Clause"
[ -f /usr/share/common-licenses/GPL-3 ] && cp /usr/share/common-licenses/GPL-3 "$stage/notices/GPL-3.0"

cat > "$work/cc" <<EOF
#!/usr/bin/env bash
set -euo pipefail
for argument in "\$@"; do
  case "\$argument" in -c|-E|-S|-fsyntax-only) exec "$toolchain/aarch64-linux-android30-clang" "\$@";; esac
done
exec "$toolchain/aarch64-linux-android30-clang" "\$@" -Wl,-z,max-page-size=16384,-z,common-page-size=16384
EOF
chmod 700 "$work/cc"

common="-O2 -fPIC -fstack-protector-strong -D_FORTIFY_SOURCE=2 -ffile-prefix-map=$work=/antigravity-native-build"
python3 "$repo/tools/native/configure_talloc.py" --cc "$work/cc" --out "$work/talloc-config" |
    tee "$stage/build/talloc-configure.log"
"$work/cc" $common -D_GNU_SOURCE -D__STDC_WANT_LIB_EXT1__=1 -fvisibility=hidden \
    -I"$work/talloc-config" -I"$work/talloc-2.4.3/lib/replace" -I"$work/talloc-2.4.3" \
    -shared "$work/talloc-2.4.3/talloc.c" -o "$work/deps/lib/libtalloc.so" \
    -Wl,-soname,libtalloc.so.2,--no-undefined,-z,relro,-z,now \
    > "$stage/build/talloc-build.log" 2>&1
cp "$work/talloc-2.4.3/talloc.h" "$work/deps/include/"
cp -a "$work/talloc-config" "$stage/build/"

make -C "$work/libandroid-shmem-0.7" CC="$work/cc" AR="$toolchain/llvm-ar" \
    CFLAGS="$common -std=c11 -Wall -Wextra" \
    LDFLAGS='-Wl,--version-script=exports.txt,-soname,libandroid-shmem.so,--no-undefined,-z,relro,-z,now' \
    libandroid-shmem.so > "$stage/build/android-shmem-build.log" 2>&1
cp "$work/libandroid-shmem-0.7/libandroid-shmem.so" "$work/deps/lib/"
cp "$work/libandroid-shmem-0.7/shm.h" "$work/deps/include/sys/shm.h"

printf '#define VERSION "%s"\n' "$proot_commit" > "$stage/build/proot-version.h"
export CFLAGS="$common"
export CPPFLAGS="-I$work/deps/include -include $stage/build/proot-version.h"
export LDFLAGS="-L$work/deps/lib -Wl,--no-undefined,-z,relro,-z,now"
make -C "$work/proot/src" -j"$(nproc)" CC="$work/cc" LD="$work/cc" GIT=false \
    STRIP="$toolchain/llvm-strip" OBJCOPY="$toolchain/llvm-objcopy" OBJDUMP="$toolchain/llvm-objdump" \
    PROOT_UNBUNDLE_LOADER=/antigravity/runtime PROOT_WITH_LIBANDROID_SHMEM=1 V=1 \
    > "$stage/build/proot-build.log" 2>&1

cp "$work/proot/src/proot" "$stage/runtime/arm64-v8a/libproot.so"
cp "$work/proot/src/loader/loader" "$stage/runtime/arm64-v8a/libproot-loader.so"
cp "$work/proot/src/loader/loader-m32" "$stage/runtime/arm64-v8a/libproot-loader32.so"
cp "$work/deps/lib/"*.so "$stage/runtime/arm64-v8a/"
mkdir "$stage/debug"
cp "$stage/runtime/arm64-v8a/"*.so "$stage/debug/"
"$toolchain/llvm-strip" --strip-unneeded "$stage/runtime/arm64-v8a/"*.so
cp "$work/proot/src/build.h" "$stage/build/proot-build.h"

python3 "$repo/tools/native/verify_elf.py" --artifact "$stage" --ndk "$ndk" \
    --proot "$proot_commit" --shmem "$shmem_commit" --ndk-archive-sha "$ndk_hash"

mkdir -p "$(dirname "$artifact")"
if [ -e "$artifact" ] && [ -n "$(find "$artifact" -mindepth 1 -print -quit 2>/dev/null)" ]; then
    echo "refusing to overwrite output created during build: $artifact" >&2
    exit 2
fi
cp -a "$stage" "$artifact"
printf 'Verified cross-build artifacts: %s\nNo Android execution performed.\n' "$artifact"
