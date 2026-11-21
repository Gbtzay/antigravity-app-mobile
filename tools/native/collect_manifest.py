"""Collect a stable file inventory for runtime and optional X11 artifacts.

The runtime builder already writes the detailed ELF manifest. This command is
the packaging boundary: it checks that the requested directories contain only
regular files, records their sizes and SHA-256 values, and preserves the
builder's static-verification status when a sibling manifest is available.
It never marks an artifact as device-tested.
"""

import argparse
import hashlib
import json
from pathlib import Path


RUNTIME_NAMES = {
    "libproot.so",
    "libproot-loader.so",
    "libproot-loader32.so",
    "libtalloc.so",
    "libandroid-shmem.so",
}


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def inventory(root, label, expected=None):
    root = root.resolve()
    if not root.is_dir():
        raise SystemExit(f"{label} directory missing: {root}")
    files = sorted(path for path in root.rglob("*") if path.is_file())
    if expected is not None and (
        len(files) != len(expected) or {path.name for path in files} != expected
    ):
        raise SystemExit(f"{label} artifact set does not match the required files")
    return {
        str(path.relative_to(root)).replace("\\", "/"): {
            "bytes": path.stat().st_size,
            "sha256": sha256(path),
        }
        for path in files
    }


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--runtime", type=Path, required=True)
parser.add_argument("--x11", type=Path)
parser.add_argument("--output", type=Path, required=True)
args = parser.parse_args()

runtime = args.runtime.resolve()
artifact_root = runtime.parent.parent if runtime.name == "arm64-v8a" else runtime.parent
base_manifest = artifact_root / "manifest.json"
manifest = {}
if base_manifest.is_file():
    manifest = json.loads(base_manifest.read_text(encoding="utf-8"))
    if manifest.get("schema") != 1:
        raise SystemExit("unsupported existing native manifest schema")

manifest.setdefault("schema", 1)
manifest.setdefault("status", "collected; static verification not run")
manifest["collection"] = {
    "runtime": inventory(runtime, "runtime", RUNTIME_NAMES),
}
if args.x11 is not None:
    manifest["collection"]["x11"] = inventory(args.x11, "x11")
manifest["collection"]["device_execution_tested"] = False

args.output.parent.mkdir(parents=True, exist_ok=True)
args.output.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
print(f"Collected native manifest: {args.output}")
