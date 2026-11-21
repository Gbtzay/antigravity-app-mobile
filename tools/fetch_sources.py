#!/usr/bin/env python3
"""Fetch only explicitly locked Git commits, without modifying existing sources.

API: load_lock(path) -> tuple[SourceSpec, ...];
fetch_sources(lock_path, output, source_ids=None, *, runner=None)
    -> list[FetchResult].
An injected runner accepts an argv sequence plus keyword-only cwd and timeout,
and returns subprocess.CompletedProcess[str]. The production runner permits
HTTPS only; there is deliberately no CLI switch for local/file transports.

Receipts are unsigned local records, not authenticated origin attestations.
A Git SHA identifies content; it is NOT evidence of copyright/license review.
Receipts stay uncommitted, and this tool never resolves or updates a "latest" lock.
"""

from __future__ import annotations

import argparse
import ctypes
import errno
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from dataclasses import dataclass
from typing import Protocol, Sequence
from urllib.parse import urlsplit


FETCH_TIMEOUT = 180
GIT_TIMEOUT = 30
RECEIPT_NAME = "source-receipt.json"
RECEIPT_NOTICE = (
    "Unsigned local fetch record, not an authenticated origin attestation. "
    "A Git SHA identifies content, not evidence of copyright or license review."
)
_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,63}\Z")
_SHA = re.compile(r"[0-9a-fA-F]{40}\Z")
_HOST = re.compile(
    r"(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}\Z"
)
_RESERVED_IDS = {"con", "prn", "aux", "nul", "conin$", "conout$"} | {
    f"{prefix}{number}" for prefix in ("com", "lpt") for number in range(1, 10)
}
_GIT_PREFIX = (
    "git", "--no-optional-locks", "--no-replace-objects",
    "-c", "core.fsmonitor=false",
    "-c", "protocol.allow=never", "-c", "protocol.https.allow=always",
    "-c", "http.followRedirects=false",
)


class FetchSourcesError(RuntimeError):
    """A validation/acquisition failure, optionally identifying retained staging."""

    def __init__(self, message: str, *, stage: Path | None = None) -> None:
        self.stage = stage
        if stage is not None:
            message += f"; failed staging preserved at: {stage}"
        super().__init__(message)


@dataclass(frozen=True)
class SourceSpec:
    id: str
    kind: str
    url: str
    revision: str
    role: str


@dataclass(frozen=True)
class FetchResult:
    id: str
    path: Path
    actual_revision: str
    reused: bool


class Runner(Protocol):
    def __call__(
        self, argv: Sequence[str], *, cwd: Path, timeout: int
    ) -> subprocess.CompletedProcess[str]: ...


def subprocess_runner(
    argv: Sequence[str], *, cwd: Path, timeout: int
) -> subprocess.CompletedProcess[str]:
    """Run Git noninteractively, without ambient Git routing/config overrides."""
    env = {k: v for k, v in os.environ.items() if not k.upper().startswith("GIT_")}
    env.update({
        "GIT_CONFIG_NOSYSTEM": "1",
        "GIT_CONFIG_GLOBAL": os.devnull,
        "GIT_TERMINAL_PROMPT": "0",
        "GIT_ASKPASS": "",
        "GIT_ALLOW_PROTOCOL": "https",
        "GIT_OPTIONAL_LOCKS": "0",
        "GIT_NO_REPLACE_OBJECTS": "1",
    })
    return subprocess.run(
        list(argv), cwd=cwd, timeout=timeout, env=env, stdin=subprocess.DEVNULL,
        capture_output=True, text=True, encoding="utf-8", errors="replace",
        check=False, shell=False,
    )


def _unique_object(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result: dict[str, object] = {}
    for key, value in pairs:
        if key in result:
            raise FetchSourcesError("Duplicate JSON object key")
        result[key] = value
    return result


def _read_json(path: Path, label: str) -> object:
    try:
        with path.open(encoding="utf-8") as stream:
            return json.load(stream, object_pairs_hook=_unique_object)
    except (OSError, ValueError, UnicodeError) as exc:
        # Do not echo potentially credential-bearing input into diagnostics.
        raise FetchSourcesError(f"Cannot read valid {label} JSON at: {path}") from exc


def _valid_id(value: object) -> bool:
    return (
        isinstance(value, str) and _ID.fullmatch(value) is not None
        and not value.endswith(".") and ".." not in value
        and value.split(".", 1)[0].casefold() not in _RESERVED_IDS
    )


def _valid_url(value: object) -> bool:
    """Accept ordinary anonymous HTTPS repository URLs, not transport syntax.

    This is structural validation, not DNS/public-ownership authentication.
    Credentials, query strings (including tokens), encoded paths, redirects,
    IP literals, local hostnames and nonstandard ports are deliberately excluded.
    """
    if not isinstance(value, str) or not value.startswith("https://"):
        return False
    if any(ord(char) < 33 or ord(char) > 126 for char in value):
        return False
    if any(char in value for char in ("@", "?", "#", "\\", "%")):
        return False
    try:
        parts = urlsplit(value)
        host = parts.hostname or ""
        if parts.username is not None or parts.password is not None:
            return False
        if parts.port not in (None, 443):
            return False
    except ValueError:
        return False
    if len(host) > 253 or _HOST.fullmatch(host) is None:
        return False
    for suffix in (
        "localhost", "local", "internal", "invalid", "test", "example",
        "lan", "home", "home.arpa", "onion",
    ):
        if host == suffix or host.endswith("." + suffix):
            return False
    if parts.netloc.lower() not in (host, host + ":443"):
        return False
    if not parts.path.startswith("/"):
        return False
    return all(
        segment not in ("", ".", "..")
        and re.fullmatch(r"[A-Za-z0-9._~-]+", segment) is not None
        for segment in parts.path[1:].split("/")
    )


def load_lock(path: str | os.PathLike[str]) -> tuple[SourceSpec, ...]:
    """Validate the entire schema-1 lock, including unselected entries.

    IDs are portable single directory components; case-only collisions are
    rejected even on case-sensitive hosts. Receipt requests retain the input hex
    spelling; verification compares the entire canonical lowercase SHA.
    """
    document = _read_json(Path(path), "source lock")
    if not isinstance(document, dict) or set(document) != {"schema", "sources"}:
        raise FetchSourcesError("Lock must contain exactly schema and sources")
    if type(document["schema"]) is not int or document["schema"] != 1:
        raise FetchSourcesError("Unsupported source lock schema (expected integer 1)")
    entries = document["sources"]
    if not isinstance(entries, list):
        raise FetchSourcesError("Lock sources must be an array")
    sources: list[SourceSpec] = []
    seen: set[str] = set()
    for index, entry in enumerate(entries):
        label = f"Source entry {index + 1}"
        if not isinstance(entry, dict) or set(entry) != {
            "id", "kind", "url", "revision", "role"
        }:
            raise FetchSourcesError(f"{label} has missing or unsupported fields")
        if not _valid_id(entry["id"]):
            raise FetchSourcesError(f"{label} has an unsafe id")
        key = entry["id"].casefold()
        if key in seen:
            raise FetchSourcesError(f"{label} has a duplicate/case-colliding id")
        seen.add(key)
        if entry["kind"] != "git":
            raise FetchSourcesError(f"{label} kind must be git")
        if entry["role"] not in ("reference", "runtime"):
            raise FetchSourcesError(f"{label} role must be reference or runtime")
        if not _valid_url(entry["url"]):
            raise FetchSourcesError(f"{label} requires a credential-free public HTTPS Git URL")
        revision = entry["revision"]
        if not isinstance(revision, str) or _SHA.fullmatch(revision) is None:
            raise FetchSourcesError(f"{label} revision must be a full 40-hex Git SHA")
        sources.append(SourceSpec(
            id=entry["id"], kind="git", url=entry["url"],
            revision=revision, role=entry["role"],
        ))
    return tuple(sources)


def _git(
    runner: Runner, directory: Path, *args: str, timeout: int = GIT_TIMEOUT,
    allowed_codes: tuple[int, ...] = (0,),
) -> subprocess.CompletedProcess[str]:
    try:
        result = runner([*_GIT_PREFIX, *args], cwd=directory, timeout=timeout)
    except subprocess.TimeoutExpired as exc:
        raise FetchSourcesError(f"git {args[0]} timed out after {timeout} seconds") from exc
    except OSError as exc:
        raise FetchSourcesError(f"Could not execute git {args[0]}: {exc.strerror}") from exc
    if result.returncode not in allowed_codes:
        # Git/server stderr is untrusted and can contain credentials. Keep it out
        # of reports/receipts; the retained repository identifies the failed step.
        raise FetchSourcesError(f"git {args[0]} failed (exit {result.returncode})")
    return result


def _revision(runner: Runner, directory: Path, name: str, source: SourceSpec) -> str:
    actual = _git(runner, directory, "rev-parse", "--verify", name).stdout.strip()
    if actual != source.revision.lower():
        raise FetchSourcesError(f"{name} does not exactly match the locked 40-hex revision")
    return actual


def _receipt(source: SourceSpec, actual_revision: str) -> dict[str, object]:
    return {
        "schema": 1, "id": source.id, "kind": source.kind, "role": source.role,
        "url": source.url, "requested_revision": source.revision,
        "actual_revision": actual_revision, "notice": RECEIPT_NOTICE,
    }


def _plain_directory(path: Path) -> bool:
    return not (path.is_symlink() or path.is_junction()) and path.is_dir()


def _verify_source(directory: Path, source: SourceSpec, runner: Runner) -> str:
    if not _plain_directory(directory) or not _plain_directory(directory / ".git"):
        raise FetchSourcesError("Source must be an isolated directory with its own .git directory")
    receipt_path = directory / RECEIPT_NAME
    if receipt_path.is_symlink() or receipt_path.is_junction() or not receipt_path.is_file():
        raise FetchSourcesError("Source receipt is missing or is not a regular local file")
    receipt = _read_json(receipt_path, "source receipt")
    if (
        not isinstance(receipt, dict) or type(receipt.get("schema")) is not int
        or receipt != _receipt(source, source.revision.lower())
    ):
        raise FetchSourcesError("Source receipt does not match the lock")
    root = _git(runner, directory, "rev-parse", "--show-toplevel").stdout.strip()
    git_dir = _git(runner, directory, "rev-parse", "--absolute-git-dir").stdout.strip()
    if (
        Path(root).resolve() != directory.resolve()
        or Path(git_dir).resolve() != (directory / ".git").resolve()
    ):
        raise FetchSourcesError("Git worktree/git directory is not isolated within the source")
    raw_url = _git(
        runner, directory, "config", "--local", "--no-includes", "--get-all", "remote.origin.url"
    ).stdout.splitlines()
    effective_url = _git(runner, directory, "remote", "get-url", "--all", "origin").stdout.splitlines()
    if raw_url != [source.url] or effective_url != [source.url]:
        raise FetchSourcesError("Git origin URL does not match the lock")
    actual = _revision(runner, directory, "HEAD", source)
    symbolic = _git(runner, directory, "symbolic-ref", "--quiet", "HEAD", allowed_codes=(0, 1))
    if symbolic.returncode != 1:
        raise FetchSourcesError("Source HEAD must remain detached")
    tracked_receipt = _git(runner, directory, "ls-files", "-z", "--", RECEIPT_NAME).stdout
    if tracked_receipt:
        raise FetchSourcesError("Source receipt must not be tracked/committed")
    entries = _git(runner, directory, "ls-files", "-v", "-z").stdout.split("\0")
    if any(entry and (entry[0].islower() or entry[0] == "S") for entry in entries):
        raise FetchSourcesError("Cannot verify clean worktree with assume-unchanged/skip-worktree entries")
    status = _git(
        runner, directory, "status", "--porcelain=v1", "--untracked-files=all",
        "--ignore-submodules=none",
    ).stdout
    if status:
        raise FetchSourcesError("Source worktree is dirty (tracked, staged or untracked changes)")
    return actual


def _write_receipt(stage: Path, source: SourceSpec, actual_revision: str) -> None:
    receipt_path = stage / RECEIPT_NAME
    if os.path.lexists(receipt_path):
        raise FetchSourcesError("Checked-out source collides with reserved source receipt path")
    info = stage / ".git" / "info"
    info.mkdir(exist_ok=True)
    with (info / "exclude").open("a", encoding="utf-8", newline="\n") as stream:
        stream.write(f"\n/{RECEIPT_NAME}\n")
    with receipt_path.open("x", encoding="utf-8", newline="\n") as stream:
        json.dump(_receipt(source, actual_revision), stream, indent=2, sort_keys=True)
        stream.write("\n")
        stream.flush()
        os.fsync(stream.fileno())


def _rename_no_replace(stage: Path, target: Path) -> None:
    """Atomically publish, refusing even an empty target created concurrently.

    POSIX os.rename can replace existing empty directories. Use the native
    exclusive-rename operation instead; fail closed where it is unavailable.
    Windows os.rename already refuses any existing destination.
    """
    if os.name == "nt":
        os.rename(stage, target)
        return
    libc = ctypes.CDLL(None, use_errno=True)
    if sys.platform.startswith("linux"):
        rename = getattr(libc, "renameat2", None)
        if rename is not None:
            rename.argtypes = (
                ctypes.c_int, ctypes.c_char_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_uint,
            )
            rename.restype = ctypes.c_int
            # AT_FDCWD, RENAME_NOREPLACE; both paths are absolute.
            result = rename(-100, os.fsencode(stage), -100, os.fsencode(target), 1)
    elif sys.platform == "darwin":
        rename = getattr(libc, "renamex_np", None)
        if rename is not None:
            rename.argtypes = (ctypes.c_char_p, ctypes.c_char_p, ctypes.c_uint)
            rename.restype = ctypes.c_int
            result = rename(os.fsencode(stage), os.fsencode(target), 4)  # RENAME_EXCL
    else:
        rename = None
    if rename is None:
        raise OSError(errno.ENOTSUP, "Atomic no-replace directory rename is unavailable")
    if result != 0:
        error = ctypes.get_errno()
        raise OSError(error, os.strerror(error), str(target))


def _fetch_one(source: SourceSpec, output: Path, runner: Runner) -> FetchResult:
    target = output / source.id
    if os.path.lexists(target):
        try:
            actual = _verify_source(target, source, runner)
        except Exception as exc:
            raise FetchSourcesError(f"Existing source {source.id} at {target} left untouched: {exc}") from exc
        return FetchResult(source.id, target, actual, True)
    try:
        stage = Path(tempfile.mkdtemp(prefix=f".{source.id}.staging-", dir=output))
    except OSError as exc:
        raise FetchSourcesError(f"Cannot create staging for {source.id} under: {output}") from exc
    try:
        _git(runner, stage, "init", "--quiet", "--template=", "--object-format=sha1")
        _git(runner, stage, "remote", "add", "origin", source.url)
        _git(
            runner, stage, "fetch", "--no-tags", "--no-recurse-submodules",
            "--depth", "1", "origin", source.revision, timeout=FETCH_TIMEOUT,
        )
        actual = _revision(runner, stage, "FETCH_HEAD", source)
        _git(runner, stage, "checkout", "--detach", "--no-recurse-submodules", actual)
        actual = _revision(runner, stage, "HEAD", source)
        _write_receipt(stage, source, actual)
        actual = _verify_source(stage, source, runner)
        _rename_no_replace(stage, target)
    except Exception as exc:
        # Never clean up a failed stage, and never mutate/reset an existing target.
        raise FetchSourcesError(f"Source {source.id} acquisition failed: {exc}", stage=stage) from exc
    return FetchResult(source.id, target, actual, False)


def fetch_sources(
    lock_path: str | os.PathLike[str], output: str | os.PathLike[str],
    source_ids: Sequence[str] | None = None, *, runner: Runner | None = None,
) -> list[FetchResult]:
    """Validate first, then fetch/reuse requested IDs in lock order.

    None/an empty selection means all sources. Repeated IDs are deduplicated.
    Failure leaves earlier successes and all failed staging directories intact;
    only fully verified sources are atomically published under their target ID.
    """
    sources = load_lock(lock_path)
    if isinstance(source_ids, (str, bytes)):
        raise FetchSourcesError("source_ids must be a sequence of IDs, not a string")
    requested = set(source_ids) if source_ids else {source.id for source in sources}
    if requested - {source.id for source in sources}:
        raise FetchSourcesError("Unknown --source ID; no sources were fetched")
    output_path = Path(output).resolve()
    try:
        output_path.mkdir(parents=True, exist_ok=True)
    except OSError as exc:
        raise FetchSourcesError(f"Cannot create source output directory: {output_path}") from exc
    command_runner = subprocess_runner if runner is None else runner
    return [
        _fetch_one(source, output_path, command_runner)
        for source in sources if source.id in requested
    ]


def main(argv: Sequence[str] | None = None, *, runner: Runner | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n", 1)[0], epilog=RECEIPT_NOTICE)
    parser.add_argument("--lock", type=Path, default=Path("config/sources.lock.json"))
    parser.add_argument("--output", type=Path, default=Path("downloads/sources"))
    parser.add_argument("--source", action="append", metavar="ID", help="fetch only this ID (repeatable)")
    args = parser.parse_args(argv)
    try:
        results = fetch_sources(args.lock, args.output, args.source, runner=runner)
    except FetchSourcesError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1
    for result in results:
        action = "reused" if result.reused else "ready"
        print(f"{action}: {result.id} {result.actual_revision} {result.path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
