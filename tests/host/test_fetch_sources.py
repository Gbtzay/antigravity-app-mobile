"""Offline tests: only the injected fixture runner can fetch local Git data.

Run from the repository root:
    python -B -m unittest discover -s tests/host -p test_fetch_sources.py -v
"""

from __future__ import annotations

import contextlib
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock

from tools import fetch_sources as fs


PUBLIC_URL = "https://github.com/antigravity-fixtures/reference.git"
OTHER_URL = "https://github.com/antigravity-fixtures/runtime.git"


def fixture_env() -> dict[str, str]:
    env = {k: v for k, v in os.environ.items() if not k.upper().startswith("GIT_")}
    env.update({
        "GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": os.devnull,
        "GIT_ALLOW_PROTOCOL": "file", "GIT_TERMINAL_PROMPT": "0",
        "GIT_OPTIONAL_LOCKS": "0",
    })
    return env


def fixture_git(directory: Path, *args: str) -> str:
    """Fixture setup/inspection only; this runner cannot use network transports."""
    result = subprocess.run(
        [
            "git", "--no-optional-locks", "-c", "protocol.allow=never",
            "-c", "protocol.file.allow=always", "-c", "core.autocrlf=false",
            "-c", "user.name=Offline Fixture", "-c", "user.email=fixture@localhost",
            "-c", "commit.gpgsign=false", *args,
        ],
        cwd=directory, env=fixture_env(), timeout=30, stdin=subprocess.DEVNULL,
        capture_output=True, text=True, encoding="utf-8", errors="replace",
        shell=False, check=False,
    )
    if result.returncode:
        raise AssertionError(f"Fixture git {args[0]} failed: {result.stderr}")
    return result.stdout.strip()


class FixtureRunner:
    """Record production argv, substituting a local transport ONLY in this test."""

    def __init__(
        self, repository: Path, *, fail_fetch_number: int | None = None,
        timeout_command: str | None = None, wrong_fetch_head: str | None = None,
        dirty_checkout: bool = False,
    ) -> None:
        self.repository = repository
        self.fail_fetch_number = fail_fetch_number
        self.timeout_command = timeout_command
        self.wrong_fetch_head = wrong_fetch_head
        self.dirty_checkout = dirty_checkout
        self.fetch_count = 0
        self.calls: list[tuple[list[str], Path, int]] = []

    def __call__(
        self, argv: list[str], *, cwd: Path, timeout: int,
    ) -> subprocess.CompletedProcess[str]:
        if not isinstance(argv, list) or argv[:len(fs._GIT_PREFIX)] != list(fs._GIT_PREFIX):
            raise AssertionError("Git must be called with an argv list, not a shell string")
        args = argv[len(fs._GIT_PREFIX):]
        self.calls.append((args.copy(), cwd, timeout))
        if args[0] not in {
            "init", "remote", "fetch", "rev-parse", "checkout", "config",
            "symbolic-ref", "ls-files", "status",
        }:
            raise AssertionError(f"Unexpected/potentially destructive command: {args[0]}")
        if args[0] == self.timeout_command:
            raise subprocess.TimeoutExpired(argv, timeout, stderr="synthetic-private-diagnostic")
        if args[0] == "fetch":
            self.fetch_count += 1
            if self.fetch_count == self.fail_fetch_number:
                return subprocess.CompletedProcess(argv, 128, "", "synthetic-private-diagnostic")
            if args != [
                "fetch", "--no-tags", "--no-recurse-submodules", "--depth", "1",
                "origin", args[-1],
            ]:
                raise AssertionError("Expected an explicit, shallow SHA fetch")
            if len(args[-1]) != 40:
                raise AssertionError("Fixture fetch must request a full locked SHA")
            # HTTPS origin remains in .git/config and in the receipt. Only this
            # injected runner replaces the transport operand; production has no
            # local transport option or environment-variable escape hatch.
            local_args = [*args[:-2], str(self.repository), args[-1]]
            return subprocess.run(
                [*fs._GIT_PREFIX, "-c", "protocol.file.allow=always", *local_args],
                cwd=cwd, env=fixture_env(), timeout=timeout, stdin=subprocess.DEVNULL,
                capture_output=True, text=True, encoding="utf-8", errors="replace",
                shell=False, check=False,
            )
        if args == ["rev-parse", "--verify", "FETCH_HEAD"] and self.wrong_fetch_head is not None:
            return subprocess.CompletedProcess(argv, 0, self.wrong_fetch_head + "\n", "")
        result = fs.subprocess_runner(argv, cwd=cwd, timeout=timeout)
        if args[0] == "checkout" and result.returncode == 0 and self.dirty_checkout:
            (cwd / "unexpected untracked file.txt").write_text("dirty\n", encoding="utf-8")
        return result


def snapshot(directory: Path) -> dict[str, bytes | None]:
    """Check that verification preserves all worktree and .git file contents."""
    return {
        str(path.relative_to(directory)): path.read_bytes() if path.is_file() else None
        for path in directory.rglob("*")
    }


class FetchSourcesTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.fixture_temp = tempfile.TemporaryDirectory(prefix="source fixture with spaces ")
        cls.addClassCleanup(cls.fixture_temp.cleanup)
        cls.repository = Path(cls.fixture_temp.name) / "local origin with spaces"
        cls.repository.mkdir()
        fixture_git(cls.repository, "init", "--quiet", "--template=", "--object-format=sha1")
        (cls.repository / "README.txt").write_text("first fixture revision\n", encoding="utf-8")
        fixture_git(cls.repository, "add", "README.txt")
        fixture_git(cls.repository, "commit", "--quiet", "-m", "first")
        cls.first_revision = fixture_git(cls.repository, "rev-parse", "HEAD")
        (cls.repository / "README.txt").write_text("second fixture revision\n", encoding="utf-8")
        fixture_git(cls.repository, "add", "README.txt")
        fixture_git(cls.repository, "commit", "--quiet", "-m", "second")
        cls.revision = fixture_git(cls.repository, "rev-parse", "HEAD")

    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory(prefix="fetch sources test with spaces ")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.lock = self.root / "config with spaces" / "sources.lock.json"
        self.output = self.root / "downloads with spaces" / "sources"
        self.runner = FixtureRunner(self.repository)
        self.write_lock([self.source()])

    def source(self, **changes: object) -> dict[str, object]:
        entry: dict[str, object] = {
            "id": "alpha", "kind": "git", "url": PUBLIC_URL,
            "revision": self.revision, "role": "reference",
        }
        entry.update(changes)
        return entry

    def write_document(self, document: object) -> None:
        self.lock.parent.mkdir(parents=True, exist_ok=True)
        self.lock.write_text(json.dumps(document), encoding="utf-8")

    def write_lock(self, entries: list[dict[str, object]]) -> None:
        self.write_document({"schema": 1, "sources": entries})

    def fetch(self, **kwargs: object) -> list[fs.FetchResult]:
        return fs.fetch_sources(self.lock, self.output, runner=self.runner, **kwargs)

    def assert_invalid_before_io(self, document: object, selection: list[str] | None = None) -> None:
        self.write_document(document)
        runner = mock.Mock(side_effect=AssertionError("Validation must precede Git"))
        with self.assertRaises(fs.FetchSourcesError):
            fs.fetch_sources(self.lock, self.output, selection, runner=runner)
        runner.assert_not_called()
        self.assertFalse(self.output.exists())

    def test_lock_schema_and_field_validation(self) -> None:
        entry = self.source()
        documents = [
            [], None, {}, {"schema": 1}, {"sources": []},
            {"schema": True, "sources": [entry]},
            {"schema": 1.0, "sources": [entry]},
            {"schema": 2, "sources": [entry]},
            {"schema": 1, "sources": {}},
            {"schema": 1, "sources": [entry], "latest": "main"},
            {"schema": 1, "sources": [None]},
            {"schema": 1, "sources": [{k: v for k, v in entry.items() if k != "revision"}]},
        ]
        documents.extend(
            {"schema": 1, "sources": [self.source(**change)]}
            for change in (
                {"kind": "archive"}, {"role": "other"}, {"extra": True},
                {"id": None}, {"url": None}, {"revision": None},
            )
        )
        for document in documents:
            with self.subTest(document=document):
                self.assert_invalid_before_io(document)

    def test_ids_reject_traversal_and_portable_path_hazards(self) -> None:
        for source_id in (
            "", ".", "..", "../escape", "dir/name", "dir\\name", "/absolute",
            "-option", "C:drive", "C:\\absolute", "with spaces", "trailing.",
            "a..b", "CON", "nul.txt", "AUX", "COM1", "lpt9.ext", "x" * 65,
            "new\nline", "源",
        ):
            with self.subTest(source_id=source_id):
                self.assert_invalid_before_io({"schema": 1, "sources": [self.source(id=source_id)]})
        for duplicate in ("alpha", "ALPHA"):
            with self.subTest(duplicate=duplicate):
                self.assert_invalid_before_io({
                    "schema": 1, "sources": [self.source(), self.source(id=duplicate)],
                })

    def test_only_ordinary_credential_free_public_https_urls(self) -> None:
        for url in (
            "http://github.com/o/r.git", "file:///tmp/repo", "/tmp/repo",
            "ssh://github.com/o/r.git", "git@github.com:o/r.git",
            "https://user@github.com/o/r.git",
            "https://user:synthetic-private-diagnostic@github.com/o/r.git",
            "https://github.com/o/r.git#fragment", "https://github.com/o/r.git#",
            "https://github.com/o/r.git?token=synthetic-private-diagnostic",
            "https://github.com/o/r.git?", "https://github.com/o/../r.git",
            "https://github.com/o/%2e%2e/r.git", "https://github.com/o//r.git",
            "https://github.com\\other/o/r.git", "https://github.com/o/r.git\n",
            "https://localhost/r.git", "https://127.0.0.1/r.git",
            "https://[::1]/r.git", "https://host.local/r.git",
            "https://github.com:22/o/r.git", "https://github.com:/o/r.git",
        ):
            with self.subTest(url=url):
                self.write_lock([self.source(url=url)])
                with self.assertRaises(fs.FetchSourcesError) as caught:
                    fs.load_lock(self.lock)
                self.assertNotIn("synthetic-private-diagnostic", str(caught.exception))
        for url in (PUBLIC_URL, "https://github.com:443/o/r.git", "https://gitlab.com/o/r"):
            with self.subTest(valid_url=url):
                self.write_lock([self.source(url=url, role="runtime")])
                self.assertEqual(fs.load_lock(self.lock)[0].url, url)

    def test_full_sha_and_unselected_entries_are_validated(self) -> None:
        for revision in ("main", "latest", "a" * 39, "b" * 41, "g" * 40, "a" * 40 + "\n", 123):
            with self.subTest(revision=revision):
                self.assert_invalid_before_io({
                    "schema": 1,
                    "sources": [self.source(), self.source(id="beta", revision=revision)],
                }, ["alpha"])

    def test_invalid_json_and_duplicate_keys_are_rejected(self) -> None:
        valid = self.lock.read_text(encoding="utf-8")
        for raw in (
            "{", '{"schema": 1, "schema": 1, "sources": []}',
            valid.replace('"id": "alpha"', '"id": "beta", "id": "alpha"'),
        ):
            with self.subTest(raw=raw):
                self.lock.write_text(raw, encoding="utf-8")
                with self.assertRaises(fs.FetchSourcesError):
                    self.fetch()
                self.assertFalse(self.runner.calls)
                self.assertFalse(self.output.exists())

    def test_unknown_selection_fails_before_creating_output(self) -> None:
        for selection in (["missing"], ["alpha", "../escape"], "alpha"):
            with self.subTest(selection=selection):
                with self.assertRaises(fs.FetchSourcesError):
                    self.fetch(source_ids=selection)
                self.assertFalse(self.runner.calls)
                self.assertFalse(self.output.exists())

    def test_empty_lock_needs_no_git(self) -> None:
        self.write_lock([])
        self.assertEqual(fs.load_lock(self.lock), ())
        self.assertEqual(self.fetch(), [])
        self.assertFalse(self.runner.calls)

    def test_partial_selection_deduplicates_in_lock_order_and_isolates_ids(self) -> None:
        self.write_lock([
            self.source(), self.source(id="beta", url=OTHER_URL, role="runtime"),
            self.source(id="gamma"),
        ])
        before = self.lock.read_bytes()
        results = self.fetch(source_ids=["gamma", "alpha", "alpha"])
        self.assertEqual([result.id for result in results], ["alpha", "gamma"])
        self.assertEqual(self.runner.fetch_count, 2)
        self.assertFalse((self.output / "beta").exists())
        self.assertEqual({path.name for path in self.output.iterdir()}, {"alpha", "gamma"})
        for result in results:
            self.assertFalse(result.reused)
            self.assertTrue((result.path / ".git").is_dir())
            self.assertEqual(json.loads((result.path / fs.RECEIPT_NAME).read_text())["id"], result.id)
        self.assertEqual(self.lock.read_bytes(), before)

    def test_new_source_verifies_detached_shallow_commit_and_uncommitted_receipt(self) -> None:
        before = self.lock.read_bytes()
        result, = self.fetch()
        self.assertEqual(result.path, (self.output / "alpha").resolve())
        self.assertEqual(result.actual_revision, self.revision)
        self.assertFalse(result.reused)
        self.assertEqual((result.path / ".git" / "HEAD").read_text().strip(), self.revision)
        self.assertEqual((result.path / ".git" / "shallow").read_text().strip(), self.revision)
        receipt = json.loads((result.path / fs.RECEIPT_NAME).read_text(encoding="utf-8"))
        self.assertEqual(receipt["requested_revision"], self.revision)
        self.assertEqual(receipt["actual_revision"], self.revision)
        self.assertEqual(receipt["url"], PUBLIC_URL)
        self.assertIn("Unsigned", receipt["notice"])
        self.assertIn("not an authenticated origin attestation", receipt["notice"])
        self.assertIn("not evidence of copyright or license review", receipt["notice"])
        self.assertEqual(fixture_git(result.path, "ls-files", "--", fs.RECEIPT_NAME), "")
        self.assertEqual(fixture_git(result.path, "status", "--porcelain", "--untracked-files=all"), "")
        commands = [args[0] for args, _, _ in self.runner.calls]
        fetch_index = commands.index("fetch")
        self.assertEqual(self.runner.calls[fetch_index][2], 180)
        self.assertEqual(self.runner.calls[fetch_index][0][-3:], ["1", "origin", self.revision])
        self.assertEqual(self.runner.calls[fetch_index + 1][0], ["rev-parse", "--verify", "FETCH_HEAD"])
        checkout_index = commands.index("checkout")
        self.assertGreater(checkout_index, fetch_index + 1)
        self.assertIn("--detach", self.runner.calls[checkout_index][0])
        self.assertTrue(all(" " in str(cwd) for _, cwd, _ in self.runner.calls))
        self.assertEqual([path.name for path in self.output.iterdir()], ["alpha"])
        self.assertEqual(self.lock.read_bytes(), before)

    def test_uppercase_hex_preserves_requested_spelling_and_records_actual_sha(self) -> None:
        self.write_lock([self.source(revision=self.revision.upper())])
        result, = self.fetch()
        receipt = json.loads((result.path / fs.RECEIPT_NAME).read_text(encoding="utf-8"))
        self.assertEqual(receipt["requested_revision"], self.revision.upper())
        self.assertEqual(receipt["actual_revision"], self.revision)
        self.assertTrue(self.fetch()[0].reused)

    def test_clean_existing_source_is_reused_read_only_without_fetch(self) -> None:
        result, = self.fetch()
        before = snapshot(result.path)
        self.runner.calls.clear()
        self.runner.fetch_count = 0
        reused, = self.fetch()
        self.assertTrue(reused.reused)
        self.assertEqual(snapshot(result.path), before)
        self.assertEqual(self.runner.fetch_count, 0)
        self.assertFalse({"init", "checkout", "fetch", "reset", "clean"} & {
            args[0] for args, _, _ in self.runner.calls
        })

    def test_existing_dirty_worktrees_are_rejected_without_any_mutation(self) -> None:
        for kind in ("modified", "staged", "untracked", "deleted"):
            with self.subTest(kind=kind):
                output = self.root / ("dirty " + kind)
                result, = fs.fetch_sources(self.lock, output, runner=self.runner)
                readme = result.path / "README.txt"
                if kind == "untracked":
                    (result.path / "user work.txt").write_text("keep this\n", encoding="utf-8")
                elif kind == "deleted":
                    readme.unlink()
                else:
                    readme.write_text("user modification, do not overwrite\n", encoding="utf-8")
                    if kind == "staged":
                        fixture_git(result.path, "add", "README.txt")
                before = snapshot(result.path)
                self.runner.calls.clear()
                with self.assertRaisesRegex(fs.FetchSourcesError, "dirty") as caught:
                    fs.fetch_sources(self.lock, output, runner=self.runner)
                self.assertIsNone(caught.exception.stage)
                self.assertEqual(snapshot(result.path), before)
                self.assertEqual([path.name for path in output.iterdir()], ["alpha"])
                self.assertFalse({"init", "checkout", "fetch", "reset", "clean"} & {
                    args[0] for args, _, _ in self.runner.calls
                })

    def test_index_flags_cannot_hide_modified_existing_content(self) -> None:
        for flag in ("--assume-unchanged", "--skip-worktree"):
            with self.subTest(flag=flag):
                output = self.root / ("index flag " + flag)
                result, = fs.fetch_sources(self.lock, output, runner=self.runner)
                fixture_git(result.path, "update-index", flag, "README.txt")
                (result.path / "README.txt").write_text("hidden change\n", encoding="utf-8")
                before = snapshot(result.path)
                with self.assertRaisesRegex(fs.FetchSourcesError, "assume-unchanged/skip-worktree"):
                    fs.fetch_sources(self.lock, output, runner=self.runner)
                self.assertEqual(snapshot(result.path), before)

    def test_existing_wrong_head_is_not_reset(self) -> None:
        result, = self.fetch()
        fixture_git(result.path, "commit", "--quiet", "--allow-empty", "-m", "local user commit")
        self.assertNotEqual(fixture_git(result.path, "rev-parse", "HEAD"), self.revision)
        before = snapshot(result.path)
        self.runner.calls.clear()
        with self.assertRaisesRegex(fs.FetchSourcesError, "HEAD does not exactly match"):
            self.fetch()
        self.assertEqual(snapshot(result.path), before)
        self.assertFalse(any(args[0] in ("checkout", "fetch", "reset", "clean") for args, _, _ in self.runner.calls))

    def test_existing_wrong_origin_url_is_not_repaired(self) -> None:
        result, = self.fetch()
        fixture_git(result.path, "remote", "set-url", "origin", OTHER_URL)
        before = snapshot(result.path)
        with self.assertRaisesRegex(fs.FetchSourcesError, "origin URL does not match"):
            self.fetch()
        self.assertEqual(snapshot(result.path), before)
        self.assertEqual(fixture_git(result.path, "remote", "get-url", "origin"), OTHER_URL)

    def test_existing_url_rewrite_cannot_disguise_a_different_origin(self) -> None:
        result, = self.fetch()
        fixture_git(result.path, "config", "url.https://gitlab.com/.insteadOf", "https://github.com/")
        before = snapshot(result.path)
        with self.assertRaisesRegex(fs.FetchSourcesError, "origin URL does not match"):
            self.fetch()
        self.assertEqual(snapshot(result.path), before)

    def test_existing_receipt_is_required_and_must_match_lock(self) -> None:
        result, = self.fetch()
        path = result.path / fs.RECEIPT_NAME
        original = json.loads(path.read_text(encoding="utf-8"))
        for change in (
            {"url": OTHER_URL}, {"requested_revision": self.first_revision},
            {"actual_revision": self.first_revision}, {"id": "beta"}, {"schema": True},
        ):
            with self.subTest(change=change):
                path.write_text(json.dumps({**original, **change}), encoding="utf-8")
                before = snapshot(result.path)
                with self.assertRaisesRegex(fs.FetchSourcesError, "receipt does not match"):
                    self.fetch()
                self.assertEqual(snapshot(result.path), before)
        path.unlink()
        before = snapshot(result.path)
        with self.assertRaisesRegex(fs.FetchSourcesError, "receipt is missing"):
            self.fetch()
        self.assertEqual(snapshot(result.path), before)

    def test_receipt_must_remain_untracked_and_head_detached(self) -> None:
        result, = self.fetch()
        fixture_git(result.path, "add", "--force", fs.RECEIPT_NAME)
        before = snapshot(result.path)
        with self.assertRaisesRegex(fs.FetchSourcesError, "receipt must not be tracked"):
            self.fetch()
        self.assertEqual(snapshot(result.path), before)
        output = self.root / "attached head output"
        result, = fs.fetch_sources(self.lock, output, runner=self.runner)
        fixture_git(result.path, "checkout", "--quiet", "-b", "user-branch")
        before = snapshot(result.path)
        with self.assertRaisesRegex(fs.FetchSourcesError, "HEAD must remain detached"):
            fs.fetch_sources(self.lock, output, runner=self.runner)
        self.assertEqual(snapshot(result.path), before)

    def test_existing_nonrepository_targets_are_never_overwritten(self) -> None:
        for kind in ("empty directory", "nonempty directory", "regular file"):
            with self.subTest(kind=kind):
                output = self.root / kind
                output.mkdir()
                target = output / "alpha"
                if kind == "regular file":
                    target.write_bytes(b"user-owned file")
                    before = target.read_bytes()
                else:
                    target.mkdir()
                    if kind == "nonempty directory":
                        (target / "keep.txt").write_bytes(b"user-owned directory")
                    before = snapshot(target)
                self.runner.calls.clear()
                with self.assertRaisesRegex(fs.FetchSourcesError, "left untouched"):
                    fs.fetch_sources(self.lock, output, runner=self.runner)
                self.assertEqual(target.read_bytes() if target.is_file() else snapshot(target), before)
                self.assertFalse(self.runner.calls)
                self.assertEqual([path.name for path in output.iterdir()], ["alpha"])

    def test_failed_fetch_preserves_stage_and_retry_uses_a_new_stage(self) -> None:
        self.runner.fail_fetch_number = 1
        with self.assertRaises(fs.FetchSourcesError) as caught:
            self.fetch()
        stage = caught.exception.stage
        self.assertIsNotNone(stage)
        self.assertTrue(stage.is_dir())
        self.assertEqual(stage.parent, self.output.resolve())
        self.assertIn(str(stage), str(caught.exception))
        self.assertNotIn("synthetic-private-diagnostic", str(caught.exception))
        self.assertTrue((stage / ".git").is_dir())
        self.assertFalse((stage / fs.RECEIPT_NAME).exists())
        self.assertFalse((self.output / "alpha").exists())
        before = snapshot(stage)
        self.runner = FixtureRunner(self.repository)
        result, = self.fetch()
        self.assertEqual(snapshot(stage), before)
        self.assertTrue(result.path.is_dir())
        self.assertNotEqual(self.runner.calls[0][1], stage)

    def test_fetch_and_verification_timeouts_name_the_preserved_stage(self) -> None:
        for command, seconds in (("fetch", 180), ("rev-parse", 30)):
            with self.subTest(command=command):
                runner = FixtureRunner(self.repository, timeout_command=command)
                output = self.root / ("timeout " + command)
                with self.assertRaisesRegex(fs.FetchSourcesError, f"timed out after {seconds} seconds") as caught:
                    fs.fetch_sources(self.lock, output, runner=runner)
                stage = caught.exception.stage
                self.assertTrue(stage.is_dir())
                self.assertIn(str(stage), str(caught.exception))
                self.assertNotIn("synthetic-private-diagnostic", str(caught.exception))
                self.assertFalse((output / "alpha").exists())
                self.assertFalse(any(args[0] == "checkout" for args, _, _ in runner.calls))

    def test_fetch_head_requires_exact_full_match_before_checkout(self) -> None:
        for revision in (self.first_revision, self.revision[:12], self.revision + "extra"):
            with self.subTest(revision=revision):
                self.runner = FixtureRunner(self.repository, wrong_fetch_head=revision)
                with self.assertRaisesRegex(fs.FetchSourcesError, "FETCH_HEAD does not exactly match") as caught:
                    self.fetch()
                self.assertTrue(caught.exception.stage.is_dir())
                self.assertFalse((caught.exception.stage / fs.RECEIPT_NAME).exists())
                self.assertFalse((self.output / "alpha").exists())
                self.assertFalse(any(args[0] == "checkout" for args, _, _ in self.runner.calls))
        self.assertEqual(len(list(self.output.iterdir())), 3)

    def test_post_checkout_verification_failure_never_publishes_ready(self) -> None:
        runner = FixtureRunner(self.repository, dirty_checkout=True)
        stdout, stderr = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            code = fs.main(["--lock", str(self.lock), "--output", str(self.output)], runner=runner)
        self.assertEqual(code, 1)
        self.assertEqual(stdout.getvalue(), "")
        self.assertIn("dirty", stderr.getvalue())
        stage, = self.output.iterdir()
        self.assertIn(str(stage), stderr.getvalue())
        self.assertTrue((stage / fs.RECEIPT_NAME).is_file())
        self.assertTrue((stage / "unexpected untracked file.txt").is_file())
        self.assertFalse((self.output / "alpha").exists())

    def test_atomic_publish_refuses_even_a_concurrently_created_empty_target(self) -> None:
        rename = fs._rename_no_replace
        created_targets: list[Path] = []

        def race(stage: Path, target: Path) -> None:
            target.mkdir()
            created_targets.append(target)
            rename(stage, target)

        with mock.patch.object(fs, "_rename_no_replace", side_effect=race):
            with self.assertRaises(fs.FetchSourcesError) as caught:
                self.fetch()
        target, = created_targets
        self.assertTrue(target.is_dir())
        self.assertEqual(list(target.iterdir()), [])
        self.assertTrue(caught.exception.stage.is_dir())
        self.assertTrue((caught.exception.stage / fs.RECEIPT_NAME).is_file())

    def test_partial_failure_preserves_success_and_never_reports_batch_ready(self) -> None:
        self.write_lock([self.source(), self.source(id="beta", url=OTHER_URL, role="runtime")])
        runner = FixtureRunner(self.repository, fail_fetch_number=2)
        stdout, stderr = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            code = fs.main(["--lock", str(self.lock), "--output", str(self.output)], runner=runner)
        self.assertEqual(code, 1)
        self.assertEqual(stdout.getvalue(), "")
        self.assertTrue((self.output / "alpha" / fs.RECEIPT_NAME).is_file())
        self.assertFalse((self.output / "beta").exists())
        stages = list(self.output.glob(".beta.staging-*"))
        self.assertEqual(len(stages), 1)
        self.assertIn(str(stages[0]), stderr.getvalue())
        before = snapshot(self.output / "alpha")
        self.runner.calls.clear()
        result, = self.fetch(source_ids=["alpha"])
        self.assertTrue(result.reused)
        self.assertEqual(snapshot(result.path), before)
        self.assertTrue(stages[0].is_dir())
        self.assertFalse(any(args[0] == "fetch" for args, _, _ in self.runner.calls))

    def test_cli_repeated_source_and_space_containing_paths(self) -> None:
        self.write_lock([self.source(), self.source(id="beta", url=OTHER_URL, role="runtime")])
        stdout, stderr = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            code = fs.main([
                "--lock", str(self.lock), "--output", str(self.output),
                "--source", "beta", "--source", "beta",
            ], runner=self.runner)
        self.assertEqual(code, 0)
        self.assertEqual(stderr.getvalue(), "")
        self.assertEqual(stdout.getvalue(), f"ready: beta {self.revision} {(self.output / 'beta').resolve()}\n")
        self.assertFalse((self.output / "alpha").exists())
        self.assertEqual(self.runner.fetch_count, 1)

    def test_cli_defaults_and_no_file_transport_switch(self) -> None:
        with mock.patch.object(fs, "fetch_sources", return_value=[]) as fetch:
            self.assertEqual(fs.main([]), 0)
        fetch.assert_called_once_with(
            Path("config/sources.lock.json"), Path("downloads/sources"), None, runner=None,
        )
        stderr = io.StringIO()
        with contextlib.redirect_stderr(stderr), self.assertRaises(SystemExit) as caught:
            fs.main(["--allow-file"])
        self.assertEqual(caught.exception.code, 2)

    def test_production_runner_has_timeouts_no_shell_and_https_only_environment(self) -> None:
        argv = [*fs._GIT_PREFIX, "fetch", "--depth", "1", "origin", self.revision]
        completed = subprocess.CompletedProcess(argv, 0, "", "")
        with mock.patch.dict(os.environ, {
            "GIT_DIR": "unrelated repository", "GIT_WORK_TREE": "unrelated worktree",
            "GIT_CONFIG_COUNT": "1", "GIT_CONFIG_KEY_0": "url.file:///tmp/.insteadOf",
            "GIT_CONFIG_VALUE_0": "https://github.com/", "GIT_ALLOW_PROTOCOL": "file",
        }), mock.patch.object(fs.subprocess, "run", return_value=completed) as run:
            result = fs.subprocess_runner(argv, cwd=self.root, timeout=180)
        self.assertIs(result, completed)
        self.assertEqual(run.call_args.args, (argv,))
        kwargs = run.call_args.kwargs
        self.assertIs(kwargs["shell"], False)
        self.assertEqual(kwargs["cwd"], self.root)
        self.assertEqual(kwargs["timeout"], 180)
        self.assertEqual(kwargs["env"]["GIT_ALLOW_PROTOCOL"], "https")
        self.assertEqual(kwargs["env"]["GIT_CONFIG_GLOBAL"], os.devnull)
        self.assertEqual(kwargs["env"]["GIT_CONFIG_NOSYSTEM"], "1")
        self.assertEqual(kwargs["env"]["GIT_TERMINAL_PROMPT"], "0")
        for name in ("GIT_DIR", "GIT_WORK_TREE", "GIT_CONFIG_COUNT", "GIT_CONFIG_KEY_0", "GIT_CONFIG_VALUE_0"):
            self.assertNotIn(name, kwargs["env"])


if __name__ == "__main__":
    unittest.main()
