#!/usr/bin/env python3
"""Assemble a locked Debian ARM64 rootfs without executing guest binaries.

The input lock is intentionally strict. A recipe-only lock is useful for
review, but it must fail before creating output. Once a package closure is
recorded with exact HTTPS URLs (or an explicitly supplied offline cache),
archives are verified, extracted with dpkg-deb, audited for path escapes, and
published atomically with a content manifest.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import posixpath
from pathlib import Path
import shutil
import subprocess
import tempfile
from typing import Any
from urllib.request import Request, urlopen


MAX_LOCK_BYTES = 4 * 1024 * 1024
HEX64 = set("0123456789abcdef")


class LockError(ValueError):
    """Raised when a rootfs lock is incomplete or unsafe."""


def _duplicate_keys(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise LockError(f"duplicate JSON key: {key}")
        result[key] = value
    return result


def load_lock(path: Path) -> dict[str, Any]:
    path = path.resolve()
    if not path.is_file():
        raise LockError(f"rootfs lock missing: {path}")
    if path.stat().st_size > MAX_LOCK_BYTES:
        raise LockError("rootfs lock is too large")
    try:
        value = json.loads(
            path.read_text(encoding="utf-8"),
            object_pairs_hook=_duplicate_keys,
        )
    except (OSError, UnicodeError, json.JSONDecodeError) as error:
        raise LockError(f"invalid rootfs lock: {error}") from error
    if not isinstance(value, dict):
        raise LockError("rootfs lock must be an object")
    validate_lock(value)
    return value


def validate_lock(lock: dict[str, Any]) -> None:
    if lock.get("schema") != 1:
        raise LockError("unsupported rootfs lock schema")
    if lock.get("status") != "ready":
        raise LockError(
            "rootfs lock is not buildable; record the verified package closure first"
        )
    if lock.get("distribution") != "debian":
        raise LockError("rootfs distribution must be debian")
    if not isinstance(lock.get("suite"), str) or not lock["suite"]:
        raise LockError("rootfs suite is required")
    if lock.get("architecture") != "arm64":
        raise LockError("rootfs architecture must be arm64")

    source = lock.get("source")
    if not isinstance(source, dict):
        raise LockError("rootfs source is required")
    if source.get("type") != "debian-snapshot":
        raise LockError("rootfs source type must be debian-snapshot")
    for field in ("base_url", "release_index"):
        value = source.get(field)
        if not isinstance(value, str) or not value.startswith("https://"):
            raise LockError(f"rootfs source {field} must be an HTTPS URL")
    index_sha = source.get("release_index_sha256")
    _validate_sha256(index_sha, "release_index_sha256")
    package_indexes = source.get("package_indexes")
    if not isinstance(package_indexes, list) or not package_indexes:
        raise LockError("rootfs package indexes are required")
    index_names: set[str] = set()
    for index in package_indexes:
        if not isinstance(index, dict):
            raise LockError("rootfs package index entry must be an object")
        name = index.get("name")
        if (
            not isinstance(name, str)
            or not name
            or name in index_names
            or "/" in name
            or "\\" in name
            or name in (".", "..")
        ):
            raise LockError(f"invalid or duplicate rootfs package index name: {name}")
        index_names.add(name)
        url = index.get("url")
        if not isinstance(url, str) or not url.startswith("https://"):
            raise LockError(f"rootfs package index URL must be HTTPS: {name}")
        _validate_sha256(index.get("sha256"), f"{name}.sha256")

    packages = lock.get("packages")
    if not isinstance(packages, list) or not packages:
        raise LockError("rootfs package closure is empty")
    names: set[str] = set()
    for package in packages:
        if not isinstance(package, dict):
            raise LockError("rootfs package entry must be an object")
        name = package.get("name")
        if not isinstance(name, str) or not name or name in names:
            raise LockError(f"invalid or duplicate rootfs package name: {name}")
        names.add(name)
        for field in ("version", "archive", "url"):
            if not isinstance(package.get(field), str) or not package[field]:
                raise LockError(f"rootfs package field is required: {field}")
        if not package["url"].startswith("https://"):
            raise LockError(f"rootfs package URL must be HTTPS: {name}")
        if not package["url"].startswith(source["base_url"].rstrip("/") + "/"):
            raise LockError(f"rootfs package URL is outside the locked source: {name}")
        _validate_relative_path(package["archive"], f"{name}.archive")
        if "/" in package["archive"]:
            raise LockError(f"{name}.archive must be a file name")
        size = package.get("bytes")
        if not isinstance(size, int) or size <= 0:
            raise LockError(f"rootfs package size is invalid: {name}")
        _validate_sha256(package.get("sha256"), f"{name}.sha256")

    layout = lock.get("layout")
    if not isinstance(layout, dict):
        raise LockError("rootfs layout is required")
    required_layout = {"rootfs", "home", "projects", "runtime", "metadata"}
    if set(layout) != required_layout:
        raise LockError("rootfs layout fields do not match the required set")
    for key, value in layout.items():
        _validate_relative_path(value, f"layout.{key}")
    required_paths = lock.get("required_paths")
    if not isinstance(required_paths, list) or not required_paths:
        raise LockError("rootfs required_paths is empty")
    for value in required_paths:
        _validate_relative_path(value, "required_paths entry")


def _validate_sha256(value: Any, label: str) -> None:
    if (
        not isinstance(value, str)
        or len(value) != 64
        or any(character not in HEX64 for character in value.lower())
    ):
        raise LockError(f"{label} must be a 64-character SHA-256")


def _validate_relative_path(value: Any, label: str) -> None:
    if not isinstance(value, str) or not value or "\\" in value:
        raise LockError(f"{label} is not a portable relative path")
    parts = value.split("/")
    if any(part in ("", ".", "..") for part in parts):
        raise LockError(f"{label} contains a path traversal component")


def _sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def _download(url: str, destination: Path) -> None:
    request = Request(url, headers={"User-Agent": "antigravity-mobile-rootfs/1"})
    with urlopen(request, timeout=60) as response, destination.open("wb") as output:
        final_url = response.geturl()
        if not final_url.startswith("https://"):
            raise RuntimeError(f"download redirected to a non-HTTPS URL: {final_url}")
        while True:
            block = response.read(1024 * 1024)
            if not block:
                return
            output.write(block)


def _verify_archive(path: Path, package: dict[str, Any]) -> None:
    expected_bytes = package["bytes"]
    actual_bytes = path.stat().st_size
    if actual_bytes != expected_bytes:
        raise RuntimeError(
            f"package size mismatch for {package['name']}: "
            f"{actual_bytes} != {expected_bytes}"
        )
    actual_sha = _sha256(path)
    if actual_sha != package["sha256"].lower():
        raise RuntimeError(
            f"package SHA-256 mismatch for {package['name']}: "
            f"{actual_sha} != {package['sha256']}"
        )


def _fetch_and_verify_index(
    url: str,
    expected_sha: str,
    destination: Path,
    label: str,
    package_cache: Path | None = None,
) -> None:
    if package_cache is not None:
        cached = (package_cache / destination.name).resolve()
        if cached.is_file():
            shutil.copy2(cached, destination)
        else:
            _download(url, destination)
    else:
        _download(url, destination)
    actual_sha = _sha256(destination)
    expected = expected_sha.lower()
    if actual_sha != expected:
        raise RuntimeError(
            f"{label} SHA-256 mismatch: {actual_sha} != {expected}"
        )


def _run_dpkg_extract(archive: Path, destination: Path) -> None:
    try:
        subprocess.run(
            ["dpkg-deb", "--extract", str(archive), str(destination)],
            check=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
    except FileNotFoundError as error:
        raise RuntimeError("dpkg-deb is required to assemble the rootfs") from error
    except subprocess.CalledProcessError as error:
        detail = (error.stderr or "").strip()
        raise RuntimeError(f"dpkg-deb extraction failed: {detail}") from error


def _resolve_guest_path(root: Path, relative: str) -> Path:
    """Resolve POSIX guest paths without treating / as the host root."""
    root = root.resolve()
    pending = list(Path(relative).as_posix().split("/"))
    current = root
    visited: set[tuple[str, tuple[str, ...]]] = set()
    steps = 0
    while pending:
        part = pending.pop(0)
        if part in ("", "."):
            continue
        if part == "..":
            current = current.parent
        else:
            candidate = current / part
            if candidate.is_symlink():
                state = (str(candidate), tuple(pending))
                if state in visited or steps >= 128:
                    raise RuntimeError(f"rootfs link cycle: {relative}")
                visited.add(state)
                steps += 1
                target = os.readlink(candidate)
                target_parts = posixpath.normpath(target).split("/")
                if target.startswith("/"):
                    current = root
                    pending = [part for part in target_parts if part] + pending
                else:
                    current = candidate.parent
                    pending = target_parts + pending
                continue
            current = candidate
        if current != root and root not in current.parents:
            raise RuntimeError(f"rootfs link escapes root: {relative}")
    if current != root and root not in current.parents:
        raise RuntimeError(f"rootfs link escapes root: {relative}")
    return current


def _audit_tree(root: Path) -> dict[str, dict[str, Any]]:
    root = root.resolve()
    inventory: dict[str, dict[str, Any]] = {}
    for current, directories, files in os.walk(root, followlinks=False):
        current_path = Path(current)
        for name in directories + files:
            path = current_path / name
            relative = path.relative_to(root).as_posix()
            _resolve_guest_path(root, relative)
            if path.is_symlink():
                inventory[relative] = {"type": "symlink", "target": os.readlink(path)}
            elif path.is_file():
                inventory[relative] = {
                    "type": "file",
                    "bytes": path.stat().st_size,
                    "sha256": _sha256(path),
                }
            elif path.is_dir():
                inventory[relative] = {"type": "directory"}
            else:
                raise RuntimeError(f"unsupported rootfs member: {relative}")
    return dict(sorted(inventory.items()))


def _write_manifest(stage: Path, lock: dict[str, Any], packages: list[dict[str, Any]]) -> None:
    rootfs = stage / lock["layout"]["rootfs"]
    metadata = stage / lock["layout"]["metadata"]
    metadata.mkdir(parents=True, exist_ok=True)
    manifest = {
        "schema": 1,
        "status": "rootfs assembled and statically audited; Android execution not tested",
        "distribution": lock["distribution"],
        "suite": lock["suite"],
        "architecture": lock["architecture"],
        "source": lock["source"],
        "packages": [
            {
                "name": package["name"],
                "version": package["version"],
                "archive": package["archive"],
                "bytes": package["bytes"],
                "sha256": package["sha256"].lower(),
            }
            for package in packages
        ],
        "layout": lock["layout"],
        "required_paths": lock["required_paths"],
        "rootfs": _audit_tree(rootfs),
        "device_execution_tested": False,
    }
    (metadata / "manifest.json").write_text(
        json.dumps(manifest, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )


def _check_required_paths(rootfs: Path, required_paths: list[str]) -> None:
    for relative in required_paths:
        path = _resolve_guest_path(rootfs, relative)
        if not path.exists():
            raise RuntimeError(f"required rootfs path missing: {relative}")


def build(lock_path: Path, output: Path, package_cache: Path | None) -> Path:
    lock = load_lock(lock_path)
    output = output.resolve()
    if output.exists():
        if not output.is_dir():
            raise RuntimeError(f"rootfs output is not a directory: {output}")
        if any(output.iterdir()):
            raise RuntimeError(f"refusing to overwrite non-empty rootfs output: {output}")
    output.parent.mkdir(parents=True, exist_ok=True)

    stage = Path(tempfile.mkdtemp(prefix=".antigravity-rootfs-", dir=output.parent))
    try:
        layout = lock["layout"]
        for relative in layout.values():
            (stage / relative).mkdir(parents=True, exist_ok=True)
        rootfs = stage / layout["rootfs"]
        downloads = stage / layout["metadata"] / "packages"
        downloads.mkdir(parents=True, exist_ok=True)
        indexes = stage / layout["metadata"] / "indexes"
        indexes.mkdir(parents=True, exist_ok=True)
        _fetch_and_verify_index(
            lock["source"]["release_index"],
            lock["source"]["release_index_sha256"],
            indexes / "Release",
            "Debian release index",
            package_cache,
        )
        for package_index in lock["source"]["package_indexes"]:
            _fetch_and_verify_index(
                package_index["url"],
                package_index["sha256"],
                indexes / package_index["name"],
                f"Debian package index {package_index['name']}",
                package_cache,
            )
        for package in lock["packages"]:
            archive = downloads / package["archive"]
            if package_cache is not None:
                cached = (package_cache / package["archive"]).resolve()
                if not cached.is_file():
                    raise RuntimeError(f"locked package missing from cache: {cached}")
                shutil.copy2(cached, archive)
            else:
                _download(package["url"], archive)
            _verify_archive(archive, package)
            _run_dpkg_extract(archive, rootfs)
        _check_required_paths(rootfs, lock["required_paths"])
        _write_manifest(stage, lock, lock["packages"])
        if output.exists():
            output.rmdir()
        os.replace(stage, output)
        return output
    except Exception:
        shutil.rmtree(stage, ignore_errors=True)
        raise


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--lock", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--package-cache", type=Path)
    args = parser.parse_args()
    try:
        built = build(args.lock, args.output, args.package_cache)
    except (LockError, OSError, RuntimeError) as error:
        print(f"ERROR: {error}")
        return 2
    print(f"Built rootfs candidate: {built}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
