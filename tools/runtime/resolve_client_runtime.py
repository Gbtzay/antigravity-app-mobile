#!/usr/bin/env python3
"""Resolve a locked Debian ARM64 runtime profile for the Linux client.

The resolver consumes the already verified Debian snapshot indexes used by the
base rootfs build. It does not download packages and never executes guest
binaries. The output is a normal build_rootfs.py lock with an explicit client
profile and a deterministic dependency closure.
"""

from __future__ import annotations

import argparse
import json
import lzma
from pathlib import Path
import re
from typing import Any


PACKAGE_NAME = re.compile(r"^([A-Za-z0-9][A-Za-z0-9+.-]*)")
MAX_INDEX_BYTES = 128 * 1024 * 1024

CLIENT_ROOTS = (
    "libasound2",
    "libatk1.0-0",
    "libatk-bridge2.0-0",
    "libatspi2.0-0",
    "libcairo2",
    "libcups2",
    "libdbus-1-3",
    "libgbm1",
    "libglib2.0-0",
    "libgtk-3-0",
    "libnspr4",
    "libnss3",
    "libpango-1.0-0",
    "libsecret-1-0",
    "libudev1",
    "libxcomposite1",
    "libxdamage1",
    "libxfixes3",
    "libxkbcommon0",
    "libxkbcommon-x11-0",
    "libxrandr2",
    "libxss1",
    "libwayland-client0",
    "libwayland-cursor0",
    "libwayland-egl1",
    "libdrm2",
    "libepoxy0",
    "libcolord2",
    "libdatrie1",
    "libfribidi0",
    "libthai0",
    "libharfbuzz0b",
    "libjpeg62-turbo",
    "libxinerama1",
    "libxcursor1",
    "libxi6",
    "libxtst6",
    "libxrender1",
    "libxshmfence1",
    "libx11-xcb1",
    "libpulse0",
    "libnotify4",
    "dbus",
    "dbus-x11",
    "xdg-utils",
    "locales",
    "ca-certificates",
    "openbox",
    "wmctrl",
)

CLIENT_REQUIRED_PATHS = (
    "usr/lib/aarch64-linux-gnu/libgtk-3.so.0",
    "usr/lib/aarch64-linux-gnu/libnss3.so",
    "lib/aarch64-linux-gnu/libdbus-1.so.3",
    "usr/lib/aarch64-linux-gnu/libasound.so.2",
    "usr/bin/openbox",
    "usr/bin/wmctrl",
)

# GTK's Debian snapshot closure allows either the modern dconf backend or the
# legacy gconf backend. The dconf choice pulls in dbus-user-session and a full
# systemd tree, including filenames that are not portable through the Android
# asset pipeline. Prefer the standalone gconf backend for this client profile.
PREFERRED_PROVIDERS = {
    "gsettings-backend": "gconf-gsettings-backend",
}


class RuntimeResolutionError(ValueError):
    """Raised when the package indexes cannot produce a safe closure."""


def _parse_index(path: Path) -> list[dict[str, str]]:
    if not path.is_file():
        raise RuntimeResolutionError(f"package index missing: {path}")
    if path.stat().st_size > MAX_INDEX_BYTES:
        raise RuntimeResolutionError(f"package index is too large: {path}")
    try:
        text = lzma.open(path, "rt", encoding="utf-8", errors="strict").read()
    except (OSError, UnicodeError, lzma.LZMAError) as error:
        raise RuntimeResolutionError(f"cannot read package index {path}: {error}") from error

    records: list[dict[str, str]] = []
    for stanza in re.split(r"\n\n+", text):
        fields: dict[str, str] = {}
        current: str | None = None
        for line in stanza.splitlines():
            if line.startswith((" ", "\t")) and current is not None:
                fields[current] += line.strip()
            elif ": " in line:
                current, value = line.split(": ", 1)
                fields[current] = value
            else:
                current = None
        if fields.get("Package") and fields.get("Architecture") in {"arm64", "all"}:
            records.append(fields)
    return records


def _package_table(index_paths: list[Path]) -> dict[str, dict[str, str]]:
    table: dict[str, dict[str, str]] = {}
    for path in index_paths:
        for record in _parse_index(path):
            name = record["Package"]
            # Prefer the architecture-specific record when both an `all` and an
            # arm64 record expose the same package name.
            if name not in table or (
                table[name].get("Architecture") == "all"
                and record.get("Architecture") == "arm64"
            ):
                table[name] = record
    return table


def _parse_names(value: str | None) -> list[str]:
    if not value:
        return []
    names: list[str] = []
    for clause in value.split(","):
        for alternative in clause.split("|"):
            match = PACKAGE_NAME.match(alternative.strip())
            if match:
                names.append(match.group(1))
                break
    return names


def _providers(table: dict[str, dict[str, str]]) -> dict[str, str]:
    result: dict[str, str] = {}
    for name, record in table.items():
        for provided in _parse_names(record.get("Provides")):
            result.setdefault(provided, name)
    return result


def _select_dependency(
    alternatives: list[str],
    table: dict[str, dict[str, str]],
    providers: dict[str, str],
) -> str | None:
    for virtual, preferred in PREFERRED_PROVIDERS.items():
        if virtual in alternatives and preferred in table:
            return preferred
    for name in alternatives:
        if name in table:
            return name
        if name in providers:
            return providers[name]
    return None


def _dependency_names(record: dict[str, str]) -> list[list[str]]:
    groups: list[list[str]] = []
    for field in ("Pre-Depends", "Depends"):
        if not record.get(field):
            continue
        for clause in record[field].split(","):
            alternatives: list[str] = []
            for alternative in clause.split("|"):
                match = PACKAGE_NAME.match(alternative.strip())
                if match:
                    alternatives.append(match.group(1))
            if alternatives:
                groups.append(alternatives)
    return groups


def _resolve_names(
    roots: tuple[str, ...],
    table: dict[str, dict[str, str]],
) -> list[str]:
    providers = _providers(table)
    resolved: set[str] = set()
    pending = list(roots)
    missing: set[str] = set()
    while pending:
        name = pending.pop()
        if name in resolved:
            continue
        selected = _select_dependency([name], table, providers)
        if selected is None:
            missing.add(name)
            continue
        resolved.add(selected)
        for alternatives in _dependency_names(table[selected]):
            dependency = _select_dependency(alternatives, table, providers)
            if dependency is None:
                missing.add("|".join(alternatives))
            elif dependency not in resolved:
                pending.append(dependency)
    if missing:
        raise RuntimeResolutionError(
            "unresolved Debian dependencies: " + ", ".join(sorted(missing))
        )
    return sorted(resolved)


def _package_record(record: dict[str, str], base_url: str) -> dict[str, Any]:
    filename = record.get("Filename")
    for field in ("Package", "Version", "Architecture", "Size", "SHA256", "Filename"):
        if not record.get(field):
            raise RuntimeResolutionError(
                f"package index record is missing {field}: {record.get('Package', '<unknown>')}"
            )
    if not filename or "/" not in filename:
        raise RuntimeResolutionError(f"invalid package filename: {filename}")
    return {
        "name": record["Package"],
        "version": record["Version"],
        "archive": Path(filename).name,
        "bytes": int(record["Size"]),
        "sha256": record["SHA256"].lower(),
        "url": base_url.rstrip("/") + "/" + filename,
    }


def build_lock(
    base_lock_path: Path,
    index_paths: list[Path],
    output_path: Path,
) -> dict[str, Any]:
    base_lock = json.loads(base_lock_path.read_text(encoding="utf-8"))
    if base_lock.get("schema") != 1 or base_lock.get("status") != "ready":
        raise RuntimeResolutionError("base rootfs lock must be a ready schema-1 lock")
    table = _package_table(index_paths)
    names = _resolve_names(CLIENT_ROOTS, table)
    base_packages = {package["name"]: package for package in base_lock["packages"]}
    all_names = sorted(set(base_packages) | set(names))
    packages: list[dict[str, Any]] = []
    for name in all_names:
        if name in base_packages:
            packages.append(base_packages[name])
        else:
            packages.append(_package_record(table[name], base_lock["source"]["base_url"]))

    installed_bytes = sum(
        int(table[name].get("Installed-Size", "0")) * 1024
        for name in names
    )
    package_bytes = sum(package["bytes"] for package in packages)
    new_package_names = set(names) - set(base_packages)
    new_package_bytes = sum(
        package["bytes"]
        for package in packages
        if package["name"] in new_package_names
    )
    new_installed_bytes = sum(
        int(table[name].get("Installed-Size", "0")) * 1024
        for name in new_package_names
    )
    lock = {
        "schema": 1,
        "status": "ready",
        "profile": "client-runtime",
        "base_profile": "debian-bookworm-20250101-x11",
        "distribution": base_lock["distribution"],
        "suite": base_lock["suite"],
        "architecture": base_lock["architecture"],
        "source": base_lock["source"],
        "packages": packages,
        "size_report": {
            "download_bytes": package_bytes,
            "new_download_bytes": new_package_bytes,
            "installed_bytes": installed_bytes,
            "new_installed_bytes": new_installed_bytes,
            "new_package_count": len(new_package_names),
        },
        "layout": base_lock["layout"],
        "required_paths": sorted(
            set(base_lock["required_paths"]) | set(CLIENT_REQUIRED_PATHS)
        ),
        "notes": [
            "This profile extends the verified Debian ARM64 X11 rootfs for the official Linux client.",
            "The client archive, credentials, and user projects remain outside this rootfs.",
            "Dependency versions and sizes are resolved from the locked Debian snapshot indexes.",
        ],
    }
    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_text(
        json.dumps(lock, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    return lock


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-lock", type=Path, required=True)
    parser.add_argument("--index", type=Path, action="append", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    try:
        lock = build_lock(args.base_lock, args.index, args.output)
    except (OSError, json.JSONDecodeError, RuntimeResolutionError) as error:
        print(f"ERROR: {error}")
        return 2
    report = lock["size_report"]
    print(
        "Resolved client runtime: "
        f"{len(lock['packages'])} packages, "
        f"{report['download_bytes']} download bytes, "
        f"{report['installed_bytes']} installed bytes"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
