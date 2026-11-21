"""Statically validate the Android PRoot runtime candidate.

This checker never executes a target ELF. It verifies the exact artifact set,
machine/class/type, 16 KiB load alignment, stack permissions, interpreters,
SONAMEs, dependencies and build provenance, then writes manifest.json.
"""

import argparse
import hashlib
import json
from pathlib import Path
import re
import struct
import subprocess


def require(condition, message):
    if not condition:
        raise SystemExit(message)


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--artifact", type=Path, required=True)
parser.add_argument("--ndk", type=Path, required=True)
parser.add_argument("--proot", required=True)
parser.add_argument("--shmem", required=True)
parser.add_argument("--ndk-archive-sha", required=True)
args = parser.parse_args()

artifact = args.artifact.resolve()
runtime = artifact / "runtime" / "arm64-v8a"
build = artifact / "build"
readelf = args.ndk / "toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"
require(runtime.is_dir(), f"runtime directory missing: {runtime}")
require(build.is_dir(), f"build directory missing: {build}")

expected = {
    "libproot.so",
    "libproot-loader.so",
    "libproot-loader32.so",
    "libtalloc.so",
    "libandroid-shmem.so",
}
require({path.name for path in runtime.iterdir()} == expected, "unexpected native artifact set")
require(readelf.is_file(), f"llvm-readelf not found: {readelf}")

system_dependencies = {"libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so"}
packaged_dependencies = {"libtalloc.so.2", "libandroid-shmem.so"}
outputs = {}


def parse_elf(path):
    data = path.read_bytes()
    require(
        len(data) >= 64 and data[:4] == b"\x7fELF" and data[5] == 1,
        f"not a little-endian ELF: {path.name}",
    )
    elf_class = data[4]
    is_loader32 = path.name == "libproot-loader32.so"
    require(elf_class == (1 if is_loader32 else 2), f"wrong ELF class: {path.name}")
    header_format = "<HHIQQQIHHHHHH" if elf_class == 2 else "<HHIIIIIHHHHHH"
    header = struct.unpack_from(header_format, data, 16)
    kind, machine = header[0], header[1]
    entry, phoff, phsize, phnum = header[3], header[4], header[8], header[9]
    require(machine == (40 if is_loader32 else 183), f"wrong machine: {path.name}")
    loader = path.name.startswith("libproot-loader")
    require(kind == (2 if loader else 3), f"wrong ELF type: {path.name}")

    loads, interpreter, stacks = [], None, []
    for index in range(phnum):
        ph = struct.unpack_from(
            "<IIQQQQQQ" if elf_class == 2 else "<IIIIIIII",
            data,
            phoff + index * phsize,
        )
        if elf_class == 2:
            typ, flags, offset, address, _, filesz, memsz, align = ph
        else:
            typ, offset, address, _, filesz, memsz, flags, align = ph
        if typ == 1:  # PT_LOAD
            require(
                align >= 16384 and offset % 16384 == address % 16384,
                f"bad 16 KiB segment alignment: {path.name}",
            )
            require(not flags & 1 or not flags & 2, f"writable executable LOAD: {path.name}")
            loads.append(
                {
                    "offset": offset,
                    "vaddr": address,
                    "filesz": filesz,
                    "memsz": memsz,
                    "flags": flags,
                    "align": align,
                }
            )
        elif typ == 3:  # PT_INTERP
            interpreter = data[offset : offset + filesz].rstrip(b"\0").decode()
        elif typ == 0x6474E551:  # PT_GNU_STACK
            stacks.append(flags)

    require(loads and stacks and all(not flags & 1 for flags in stacks), f"missing/non-NX stack: {path.name}")
    if loader or path.name == "libproot.so":
        require(
            any(segment["vaddr"] <= entry < segment["vaddr"] + segment["memsz"] and segment["flags"] & 1
                for segment in loads),
            f"entrypoint outside executable LOAD: {path.name}",
        )
    require(
        interpreter == ("/system/bin/linker64" if path.name == "libproot.so" else None),
        f"unexpected interpreter: {path.name}",
    )
    return data, elf_class, machine, kind, interpreter, loads, loader


for path in sorted(runtime.iterdir()):
    data, elf_class, machine, kind, interpreter, loads, loader = parse_elf(path)
    dynamic = subprocess.check_output([str(readelf), "--dynamic", str(path)], text=True)
    (build / f"{path.name}.dynamic.txt").write_text(dynamic, encoding="utf-8")
    needed = re.findall(r"\(NEEDED\).*\[(.*?)\]", dynamic)
    soname = re.findall(r"\(SONAME\).*\[(.*?)\]", dynamic)
    require("(RUNPATH)" not in dynamic and "(RPATH)" not in dynamic, f"embedded runtime path: {path.name}")
    require(
        all(name in system_dependencies or name in packaged_dependencies for name in needed),
        f"unknown dependency: {path.name}: {needed}",
    )
    if loader:
        require(not needed, f"loader unexpectedly links libc: {path.name}")
    if path.name == "libproot.so":
        require({"libtalloc.so.2", "libandroid-shmem.so"}.issubset(needed), "missing required PRoot libraries")
        require(b"/antigravity/runtime" in data and args.proot.encode() in data, "missing PRoot build identity/options")
        require(b"--strict-sandbox" in data, "missing explicit PRoot strict mode")
    if path.name == "libtalloc.so":
        require(soname == ["libtalloc.so.2"], "incorrect talloc ABI soname")
    if path.name == "libandroid-shmem.so":
        require(soname == [path.name], "incorrect shmem soname")
    outputs[path.name] = {
        "sha256": hashlib.sha256(data).hexdigest(),
        "bytes": len(data),
        "elf_class": elf_class,
        "machine": machine,
        "type": kind,
        "interpreter": interpreter,
        "needed": needed,
        "soname": soname,
        "loads": loads,
        "non_executable_stack": True,
    }

source_hashes = {
    path.name: hashlib.sha256(path.read_bytes()).hexdigest()
    for path in sorted((artifact / "sources").iterdir())
    if path.is_file()
}
provenance_paths = sorted((artifact / "build" / "recipe").glob("*")) + sorted(
    (artifact / "notices").glob("*")
)
provenance_hashes = {
    str(path.relative_to(artifact)): hashlib.sha256(path.read_bytes()).hexdigest()
    for path in provenance_paths
    if path.is_file()
}
manifest = {
    "schema": 1,
    "status": "cross-compiled and statically verified; Android execution not tested",
    "api": 30,
    "ndk_revision": "29.0.14206865",
    "ndk_archive_sha256": args.ndk_archive_sha,
    "proot_commit": args.proot,
    "talloc_version": "2.4.3",
    "android_shmem_version": "0.7",
    "android_shmem_commit": args.shmem,
    "required_runtime_alias": {"libtalloc.so.2": "libtalloc.so"},
    "sources": source_hashes,
    "recipe_and_notices": provenance_hashes,
    "artifacts": outputs,
}
(artifact / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
print("PASS: five Android ELF outputs statically verified; no target execution performed.")
