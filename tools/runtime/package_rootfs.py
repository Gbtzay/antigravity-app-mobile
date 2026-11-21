#!/usr/bin/env python3
"""Package an audited rootfs as APK-friendly assets.

Only regular files are copied. Directories and symbolic links remain metadata
entries so a device-side installer can recreate them without letting Gradle or
Windows follow a guest link into the host filesystem.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import stat
import tempfile
from typing import Any
from urllib.parse import quote


MAX_MANIFEST_BYTES = 16 * 1024 * 1024
HEX64 = set("0123456789abcdef")


class PackageError(ValueError):
    """Raised when the audited rootfs cannot be packaged safely."""


def _sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def _relative_path(value: Any, label: str) -> str:
    if (
        not isinstance(value, str)
        or not value
        or "\x00" in value
        or "\\" in value
        or value.startswith("/")
    ):
        raise PackageError(f"{label} is not a portable relative path")
    parts = value.split("/")
    if any(part in ("", ".", "..") for part in parts):
        raise PackageError(f"{label} contains a path traversal component")
    return value


def _sha256_value(value: Any, label: str) -> str:
    if (
        not isinstance(value, str)
        or len(value) != 64
        or any(character not in HEX64 for character in value.lower())
    ):
        raise PackageError(f"{label} must be a 64-character SHA-256")
    return value.lower()


def _contained(root: Path, relative: str) -> Path:
    # The relative path has already rejected absolute and traversal
    # components. Do not call resolve() here: a Debian guest symlink such as
    # /bin/mt is rooted inside the guest, not at the host's /bin.
    return root.joinpath(*relative.split("/"))


def _asset_path(path: str) -> str:
    # aapt2 transparently expands gzip-looking asset names and drops the
    # ".gz" suffix. Keep the guest path unchanged in the manifest, but use
    # percent-escaped asset components for non-ASCII names and a neutral
    # suffix for gzip content so Android AssetManager returns the exact bytes
    # that the rootfs digest was computed over.
    encoded_path = quote(path, safe="/-._~+=@")
    return (
        f"rootfs/{encoded_path}.antigravity-gzip"
        if path.endswith(".gz")
        else f"rootfs/{encoded_path}"
    )


def _casefold_asset_collisions(entries: dict[str, Any]) -> list[tuple[str, str]]:
    seen: dict[str, str] = {}
    collisions: list[tuple[str, str]] = []
    for raw_path, raw_entry in sorted(entries.items()):
        if not isinstance(raw_entry, dict) or raw_entry.get("type") != "file":
            continue
        path = _relative_path(raw_path, "rootfs entry")
        asset = _asset_path(path)
        key = asset.casefold()
        previous = seen.get(key)
        if previous is not None and previous != asset:
            collisions.append((previous, asset))
        else:
            seen[key] = asset
    return collisions


def _filesystem_is_case_sensitive(directory: Path) -> bool:
    probe = Path(tempfile.mkdtemp(prefix=".antigravity-case-probe-", dir=directory))
    try:
        first = probe / "Aa"
        first.write_bytes(b"probe")
        return not (probe / "aa").exists()
    finally:
        shutil.rmtree(probe, ignore_errors=True)


def _validate_symlink(path: str, target: Any) -> str:
    if not isinstance(target, str) or not target or "\x00" in target:
        raise PackageError(f"invalid symlink target: {path}")
    if "\\" in target:
        raise PackageError(f"symlink target is not POSIX: {path}")
    components = [] if target.startswith("/") else path.split("/")[:-1]
    for component in target.split("/"):
        if component in ("", "."):
            continue
        if component == "..":
            if not components:
                raise PackageError(f"symlink escapes root: {path}")
            components.pop()
        else:
            components.append(component)
    return target


def _load_manifest(root: Path) -> dict[str, Any]:
    manifest_path = root / "metadata" / "manifest.json"
    if not manifest_path.is_file():
        raise PackageError(f"rootfs manifest missing: {manifest_path}")
    if manifest_path.stat().st_size > MAX_MANIFEST_BYTES:
        raise PackageError("rootfs manifest is too large")
    try:
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError) as error:
        raise PackageError(f"invalid rootfs manifest: {error}") from error
    if not isinstance(manifest, dict):
        raise PackageError("rootfs manifest must be an object")
    if manifest.get("schema") != 1:
        raise PackageError("unsupported rootfs manifest schema")
    if not str(manifest.get("status", "")).startswith("rootfs assembled"):
        raise PackageError("rootfs manifest is not an audited build")
    if manifest.get("architecture") != "arm64":
        raise PackageError("rootfs manifest architecture must be arm64")
    if manifest.get("device_execution_tested") is not False:
        raise PackageError("rootfs manifest must keep device execution unverified")
    entries = manifest.get("rootfs")
    if not isinstance(entries, dict) or not entries:
        raise PackageError("rootfs manifest has no entries")
    return manifest


def _inventory_paths(rootfs: Path) -> set[str]:
    paths: set[str] = set()
    for current, directories, files in os.walk(rootfs, followlinks=False):
        current_path = Path(current)
        for name in directories + files:
            path = current_path / name
            paths.add(path.relative_to(rootfs).as_posix())
    return paths


def _copy_rootfs(root: Path, stage: Path, manifest: dict[str, Any]) -> dict[str, Any]:
    rootfs = root / "rootfs"
    if not rootfs.is_dir():
        raise PackageError(f"rootfs directory missing: {rootfs}")
    entries = manifest["rootfs"]
    if set(entries) != _inventory_paths(rootfs):
        raise PackageError("rootfs manifest does not match the filesystem inventory")
    collisions = _casefold_asset_collisions(entries)
    if collisions and not _filesystem_is_case_sensitive(stage.parent):
        first, second = collisions[0]
        raise PackageError(
            "asset output filesystem is case-insensitive; "
            f"case-distinct assets collide: {first} and {second}; "
            "build the asset package on a case-sensitive filesystem"
        )

    packaged: dict[str, Any] = {}
    for raw_path, raw_entry in sorted(entries.items()):
        path = _relative_path(raw_path, "rootfs entry")
        if not isinstance(raw_entry, dict):
            raise PackageError(f"rootfs entry must be an object: {path}")
        kind = raw_entry.get("type")
        source = _contained(rootfs, path)
        if kind == "directory":
            if not source.is_dir() or source.is_symlink():
                raise PackageError(f"rootfs directory entry is not a directory: {path}")
            packaged[path] = {"type": "directory"}
        elif kind == "symlink":
            if not source.is_symlink():
                raise PackageError(f"rootfs symlink entry is not a symlink: {path}")
            target = _validate_symlink(path, os.readlink(source))
            packaged[path] = {"type": "symlink", "target": target}
        elif kind == "file":
            if not source.is_file() or source.is_symlink():
                raise PackageError(f"rootfs file entry is not a regular file: {path}")
            expected_bytes = raw_entry.get("bytes")
            expected_sha = _sha256_value(raw_entry.get("sha256"), path)
            actual_bytes = source.stat().st_size
            actual_sha = _sha256(source)
            if actual_bytes != expected_bytes or actual_sha != expected_sha:
                raise PackageError(f"rootfs file digest mismatch: {path}")
            asset_path = _asset_path(path)
            destination = _contained(stage, asset_path)
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, destination)
            mode = stat.S_IMODE(source.stat().st_mode)
            packaged[path] = {
                "type": "file",
                "asset": asset_path,
                "bytes": actual_bytes,
                "sha256": actual_sha,
                "mode": mode,
            }
        else:
            raise PackageError(f"unsupported rootfs entry type: {path}")
    return packaged


def _copy_guest_scripts(
    guest_dir: Path | None,
    stage: Path,
    include_guest_scripts: bool,
) -> dict[str, Any]:
    if not include_guest_scripts:
        return {}
    if guest_dir is None or not guest_dir.is_dir():
        raise PackageError(f"guest script directory missing: {guest_dir}")
    result: dict[str, Any] = {}
    for source in sorted(guest_dir.iterdir()):
        if not source.is_file() or source.is_symlink() or source.suffix != ".sh":
            continue
        name = _relative_path(source.name, "guest script")
        destination = stage / "guest" / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, destination)
        result[name] = {
            "type": "file",
            "asset": f"guest/{name}",
            "bytes": destination.stat().st_size,
            "sha256": _sha256(destination),
            "mode": stat.S_IMODE(source.stat().st_mode),
        }
    if not result:
        raise PackageError("no guest scripts found")
    return result


def package(
    root: Path,
    output: Path,
    version: str,
    guest_dir: Path | None,
    include_guest_scripts: bool,
) -> Path:
    root = root.resolve()
    if not root.is_dir():
        raise PackageError(f"rootfs build directory missing: {root}")
    if output.exists():
        if not output.is_dir():
            raise PackageError(f"asset output is not a directory: {output}")
        if any(output.iterdir()):
            raise PackageError(f"refusing to overwrite non-empty asset output: {output}")
    output.parent.mkdir(parents=True, exist_ok=True)
    manifest = _load_manifest(root)
    stage = Path(tempfile.mkdtemp(prefix=".antigravity-rootfs-assets-", dir=output.parent))
    try:
        rootfs_entries = _copy_rootfs(root, stage, manifest)
        guest_entries = _copy_guest_scripts(
            guest_dir,
            stage,
            include_guest_scripts,
        )
        package_manifest = {
            "schema": 1,
            "status": "rootfs asset package; Android execution not tested",
            "version": version,
            "architecture": "arm64",
            "required_paths": manifest.get("required_paths", []),
            "rootfs": rootfs_entries,
            "guest": guest_entries,
            "source": manifest.get("source", {}),
        }
        (stage / "rootfs-manifest.json").write_text(
            json.dumps(package_manifest, indent=2, sort_keys=True) + "\n",
            encoding="utf-8",
        )
        if output.exists():
            output.rmdir()
        os.replace(stage, output)
        return output
    except Exception:
        shutil.rmtree(stage, ignore_errors=True)
        raise


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--rootfs", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--guest-dir", type=Path)
    parser.add_argument("--no-guest-scripts", action="store_true")
    args = parser.parse_args()
    guest_dir = args.guest_dir
    if guest_dir is None and not args.no_guest_scripts:
        guest_dir = Path(__file__).resolve().parents[2] / "runtime" / "guest"
    try:
        packaged = package(
            args.rootfs,
            args.output,
            args.version,
            guest_dir,
            not args.no_guest_scripts,
        )
    except (OSError, PackageError) as error:
        print(f"ERROR: {error}")
        return 2
    print(f"Packaged rootfs assets: {packaged}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
