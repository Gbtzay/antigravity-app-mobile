"""离线小型 tar.gz/ELF 夹具测试，不执行归档成员，不安装、不联网、不调用 Git。

运行：python -B -m unittest discover -s tests/host -p test_client_inspection.py -v
"""

from __future__ import annotations

import contextlib
import gzip
import hashlib
import io
import json
from pathlib import Path
import struct
import subprocess
import sys
import tarfile
import tempfile
import unittest
from unittest import mock

from tools.client import inspect_client as client


_BASE = 0x400000
_MAIN = "bundle/bin/Antigravity"
_SCRIPT = Path(__file__).resolve().parents[2] / "tools" / "client" / "inspect_client.py"


def elf64(*, machine: int = 183, kind: int = 3, entry: int = _BASE + 120, dynamic: bool = False) -> bytes:
    """生成有真实程序头与文件内范围的小 ELF，仅用于静态格式测试。"""
    count = 3 if dynamic else 1
    payload_offset = 64 + count * 56
    if dynamic:
        interpreter = b"/lib/ld-linux-aarch64.so.1\0"
        strings = b"\0libc.so.6\0$ORIGIN/lib\0$ORIGIN/run\0"
        string_offset = payload_offset + len(interpreter)
        dynamic_offset = (string_offset + len(strings) + 7) & ~7
        dynamic_data = b"".join(struct.pack("<qQ", tag, value) for tag, value in (
            (5, _BASE + string_offset), (10, len(strings)),
            (1, strings.index(b"libc")), (15, strings.index(b"$ORIGIN/lib")),
            (29, strings.index(b"$ORIGIN/run")), (0, 0),
        ))
        padding = b"\0" * (dynamic_offset - string_offset - len(strings))
        payload = interpreter + strings + padding + dynamic_data
    else:
        payload = b"\0\0\0\0"
    total = payload_offset + len(payload)
    ident = b"\x7fELF" + bytes((2, 1, 1, 0)) + b"\0" * 8
    header = ident + struct.pack(
        "<HHIQQQIHHHHHH", kind, machine, 1, entry, 64, 0, 0, 64, 56, count, 0, 0, 0,
    )
    headers = struct.pack("<IIQQQQQQ", 1, 5, 0, _BASE, _BASE, total, total, 0x1000)
    if dynamic:
        headers += struct.pack(
            "<IIQQQQQQ", 3, 4, payload_offset, _BASE + payload_offset, 0,
            len(interpreter), len(interpreter), 1,
        )
        headers += struct.pack(
            "<IIQQQQQQ", 2, 6, dynamic_offset, _BASE + dynamic_offset, 0,
            len(dynamic_data), len(dynamic_data), 8,
        )
    return header + headers + payload


def other_elf(*, bits: int, little: bool, machine: int, entry: int = 0x1234) -> bytes:
    ident = b"\x7fELF" + bytes((2 if bits == 64 else 1, 1 if little else 2, 1, 0)) + b"\0" * 8
    size = 64 if bits == 64 else 52
    body = "HHIQQQIHHHHHH" if bits == 64 else "HHIIIIIHHHHHH"
    return ident + struct.pack(
        ("<" if little else ">") + body, 2, machine, 1, entry, 0, 0, 0, size, 0, 0, 0, 0, 0,
    )


def patched(data: bytes, offset: int, fmt: str, value: int) -> bytes:
    result = bytearray(data)
    struct.pack_into(fmt, result, offset, value)
    return bytes(result)


def regular(name: str = _MAIN, data: bytes | None = None) -> tuple[tarfile.TarInfo, bytes]:
    if data is None:
        data = elf64()
    info = tarfile.TarInfo(name)
    info.size = len(data)
    info.mode = 0o755
    return info, data


def directory(name: str) -> tuple[tarfile.TarInfo, bytes]:
    info = tarfile.TarInfo(name)
    info.type = tarfile.DIRTYPE
    info.mode = 0o755
    return info, b""


def link(name: str, target: str, *, hard: bool = False) -> tuple[tarfile.TarInfo, bytes]:
    info = tarfile.TarInfo(name)
    info.type = tarfile.LNKTYPE if hard else tarfile.SYMTYPE
    info.linkname = target
    return info, b""


def tar_bytes(entries: list[tuple[tarfile.TarInfo, bytes]]) -> bytes:
    buffer = io.BytesIO()
    with tarfile.open(fileobj=buffer, mode="w", format=tarfile.PAX_FORMAT) as archive:
        for info, data in entries:
            archive.addfile(info, io.BytesIO(data) if info.isreg() else None)
    return buffer.getvalue()


class ClientInspectionTests(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory(prefix="client inspection with spaces ")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.archive = self.root / "source bundle.tar.gz"
        self.report_path = self.root / "reports" / "inspection.json"

    def write_archive(self, entries: list[tuple[tarfile.TarInfo, bytes]] | None = None) -> bytes:
        data = gzip.compress(tar_bytes(entries if entries is not None else [regular()]), mtime=0)
        self.archive.write_bytes(data)
        return data

    def inspect(self, entrypoint: str | None = None) -> dict:
        return client.inspect_archive(self.archive, entrypoint)

    def cli(self, entrypoint: str | None = None) -> tuple[int, dict]:
        args = [str(self.archive), "--report", str(self.report_path)]
        if entrypoint is not None:
            args.extend(["--entrypoint", entrypoint])
        code = client.main(args)
        return code, json.loads(self.report_path.read_text(encoding="utf-8"))

    def assert_failed(self, report: dict, code: str) -> None:
        self.assertEqual(report["status"], "failed")
        self.assertFalse(report["device_verified"])
        self.assertIn(code, {item["code"] for item in report["errors"]}, report["errors"])

    def test_valid_arm64_exec_and_dyn_with_canonical_names(self) -> None:
        for kind in (2, 3):
            with self.subTest(kind=kind):
                source = self.write_archive([
                    directory("./"), directory("./bundle/"), directory("bundle/bin"),
                    regular("./bundle/./bin//Antigravity", elf64(kind=kind)),
                ])
                code, report = self.cli()
                self.assertEqual(code, 0, report["errors"])
                self.assertEqual(report["status"], "static-inspected")
                self.assertFalse(report["device_verified"])
                self.assertEqual(report["errors"], [])
                self.assertEqual(report["entrypoint"], _MAIN)
                self.assertEqual(report["source"], {"sha256": hashlib.sha256(source).hexdigest(), "size": len(source)})
                self.assertEqual(report["files"][-1]["path"], _MAIN)
                self.assertEqual(report["files"][-1]["size"], len(elf64(kind=kind)))
                elf, = report["elfs"]
                self.assertEqual((elf["machine"], elf["arch"], elf["class"], elf["endianness"]), (183, "aarch64", 64, "little"))
                self.assertEqual(elf["type"], kind)
                self.assertNotEqual(elf["entry"], 0)
                self.assertEqual(elf["program_headers"][0]["type_name"], "PT_LOAD")
                self.assertEqual(elf["inspection"], "elf64-le-basic")
                self.assertEqual(elf["role"], "main")
                self.assertTrue(any(w["code"] == "static_only" for w in report["warnings"]))
                self.assertEqual(self.archive.read_bytes(), source)

    def test_real_cli_success_and_failed_report(self) -> None:
        for machine, expected in ((183, 0), (62, 1)):
            with self.subTest(machine=machine):
                self.write_archive([regular(data=elf64(machine=machine))])
                # 只启动本检查脚本，绝不启动夹具 ELF 或归档中的任何成员。
                result = subprocess.run(
                    [sys.executable, "-B", str(_SCRIPT), str(self.archive), "--report", str(self.report_path)],
                    cwd=self.root, stdin=subprocess.DEVNULL, capture_output=True,
                    text=True, timeout=30, check=False,
                )
                self.assertEqual(result.returncode, expected, result.stderr)
                report = json.loads(self.report_path.read_text(encoding="utf-8"))
                self.assertFalse(report["device_verified"])
                if expected:
                    self.assert_failed(report, "entrypoint_architecture")

    def test_entrypoint_format_type_and_nonzero_entry(self) -> None:
        cases = (
            (elf64(machine=62), "entrypoint_architecture"),
            (elf64(kind=1), "entrypoint_type"),
            (elf64(entry=0), "entrypoint_entry"),
            (other_elf(bits=32, little=True, machine=40), "entrypoint_format"),
            (other_elf(bits=64, little=False, machine=183), "entrypoint_format"),
            (b"#!/bin/sh\nexit 0\n", "entrypoint_not_elf"),
        )
        for data, error in cases:
            with self.subTest(error=error, length=len(data)):
                self.write_archive([regular(data=data)])
                code, report = self.cli()
                self.assertNotEqual(code, 0)
                self.assert_failed(report, error)

    def test_default_discovery_is_exact_unique_regular_basename(self) -> None:
        self.write_archive([
            regular("bundle/antigravity"), regular("bundle/Antigravity-helper"),
            regular("Antigravity-dir/launcher"),
            regular("notes.txt", b"Antigravity linux arm64 executable"),
            directory("directory/Antigravity"), link("link/Antigravity", "../bundle/antigravity"),
        ])
        self.assert_failed(self.inspect(), "entrypoint_missing")
        self.write_archive([regular("one/Antigravity"), regular("two/Antigravity")])
        code, report = self.cli()
        self.assertNotEqual(code, 0)
        self.assert_failed(report, "entrypoint_ambiguous")
        code, report = self.cli("./two/Antigravity")
        self.assertEqual(code, 0, report["errors"])
        self.assertEqual(report["entrypoint"], "two/Antigravity")
        self.write_archive([regular("odd/path/program")])
        self.assertEqual(self.inspect("odd/path/program")["status"], "static-inspected")

    def test_explicit_missing_invalid_and_link_entrypoints(self) -> None:
        self.write_archive([regular(), link("launcher", _MAIN), link("hard-launcher", _MAIN, hard=True), directory("empty")])
        for path, error in (
            ("missing/Antigravity", "entrypoint_missing"),
            ("launcher", "entrypoint_not_file"), ("hard-launcher", "entrypoint_not_file"),
            ("empty", "entrypoint_not_file"), ("../escape", "entrypoint_path"),
            ("/absolute", "entrypoint_path"), ("bundle\\bin", "entrypoint_path"),
            ("", "entrypoint_path"),
        ):
            with self.subTest(path=path):
                code, report = self.cli(path)
                self.assertNotEqual(code, 0)
                self.assert_failed(report, error)

    def test_heterogeneous_auxiliary_elfs_are_reported_not_rejected(self) -> None:
        self.write_archive([
            regular(), regular("helpers/x86", elf64(machine=62)),
            regular("helpers/arm32", other_elf(bits=32, little=True, machine=40)),
            regular("helpers/big-endian", other_elf(bits=64, little=False, machine=243)),
            regular("lib/libhelper.so", elf64(entry=0)),
        ])
        report = self.inspect()
        self.assertEqual(report["status"], "static-inspected", report["errors"])
        elfs = {elf["path"]: elf for elf in report["elfs"]}
        self.assertEqual(elfs["helpers/x86"]["arch"], "x86_64")
        self.assertEqual(elfs["helpers/arm32"]["entry"], 0x1234)
        self.assertEqual(elfs["helpers/big-endian"]["endianness"], "big")
        self.assertEqual(elfs["lib/libhelper.so"]["entry"], 0)
        reviews = {w["path"] for w in report["warnings"] if w["code"] == "auxiliary_elf_review"}
        self.assertEqual(reviews, set(elfs) - {_MAIN})

    def test_interp_needed_rpath_and_runpath_basics(self) -> None:
        self.write_archive([regular(data=elf64(dynamic=True))])
        report = self.inspect()
        self.assertEqual(report["status"], "static-inspected", report["errors"])
        elf, = report["elfs"]
        self.assertEqual(elf["interpreters"], ["/lib/ld-linux-aarch64.so.1"])
        self.assertEqual(elf["needed"], ["libc.so.6"])
        self.assertEqual(elf["rpath"], ["$ORIGIN/lib"])
        self.assertEqual(elf["runpath"], ["$ORIGIN/run"])
        self.assertEqual(len(elf["program_headers"]), 3)
        self.assertTrue(any(w["code"] == "inspection_scope" for w in report["warnings"]))

    def test_gzip_crc_isize_and_eof_after_tar_stop(self) -> None:
        # 大量零填充让 gzip 尾部远在 tar 的结束位置之后，防止误靠预读完成 CRC。
        raw = tar_bytes([regular()]) + b"\0" * (3 * client._CHUNK)
        good = gzip.compress(raw, mtime=0)
        crc = bytearray(good)
        crc[-8] ^= 1
        isize = bytearray(good)
        isize[-4] ^= 1
        later_member = bytearray(gzip.compress(b"\0" * (2 * client._CHUNK), mtime=0))
        later_member[-8] ^= 1
        variants = {
            "crc": bytes(crc), "isize": bytes(isize), "truncated-trailer": good[:-1],
            "missing-trailer": good[:-8], "not-gzip": raw, "trailing-junk": good + b"junk",
            "later-member-crc": good + bytes(later_member),
            "later-member-eof": good + gzip.compress(b"\0" * 100, mtime=0)[:-2],
        }
        for label, data in variants.items():
            with self.subTest(label=label):
                self.archive.write_bytes(data)
                code, report = self.cli()
                self.assertNotEqual(code, 0)
                self.assert_failed(report, "gzip_integrity")
                self.assertEqual(report["source"]["sha256"], hashlib.sha256(data).hexdigest())
                self.assertEqual(report["source"]["size"], len(data))
        self.archive.write_bytes(good + gzip.compress(b"\0" * 100, mtime=0))
        self.assertEqual(self.inspect()["status"], "static-inspected")

    def test_gzip_is_drained_even_when_tar_is_invalid(self) -> None:
        data = bytearray(gzip.compress(b"invalid tar" + b"\0" * (3 * client._CHUNK), mtime=0))
        data[-8] ^= 1
        self.archive.write_bytes(data)
        report = self.inspect()
        self.assert_failed(report, "tar_invalid")
        self.assert_failed(report, "gzip_integrity")

    def test_tar_end_blocks_bad_header_and_hidden_trailing_members(self) -> None:
        raw = tar_bytes([regular()])
        broken_header = bytearray(tar_bytes([regular(), regular("ignored", b"payload")]))
        broken_header[1024] ^= 1
        variants = (
            (raw[:1024], "tar_end"),
            (raw[:1536], "tar_end"),
            (raw[:1024] + b"\0" * 512 + b"X" * 512, "tar_end"),
            (bytes(broken_header), "tar_end"),
            (raw + tar_bytes([regular("../hidden", b"payload")]), "tar_trailing_data"),
        )
        for data, error in variants:
            with self.subTest(error=error, size=len(data)):
                self.archive.write_bytes(gzip.compress(data, mtime=0))
                self.assert_failed(self.inspect(), error)

    def test_unsafe_tar_names_and_pax_names(self) -> None:
        for name in ("/absolute", "../escape", "a/../escape", "./../escape", "a\\b", "C:/escape", "C:escape", "//server/share", "bad\nname", "a/" * 70 + "../escape"):
            with self.subTest(name=name):
                self.write_archive([regular(), regular(name, b"payload")])
                self.assert_failed(self.inspect(), "unsafe_path")
        info, data = regular("innocent", b"payload")
        info.pax_headers = {"path": "../pax-escape"}
        self.write_archive([regular(), (info, data)])
        self.assert_failed(self.inspect(), "unsafe_path")

    def test_canonical_duplicates_and_file_parent_collisions(self) -> None:
        for alias in ("a/b", "./a/b", "a/./b", "a//b", "a/b/"):
            with self.subTest(alias=alias):
                self.write_archive([regular(), regular("a/b", b"first"), regular(alias, b"second")])
                self.assert_failed(self.inspect(), "duplicate_path")
        self.write_archive([regular(), directory("./"), directory(".")])
        self.assert_failed(self.inspect(), "duplicate_path")
        self.write_archive([regular(), regular("file", b"payload"), regular("file/child", b"payload")])
        self.assert_failed(self.inspect(), "non_directory_parent")
        self.write_archive([regular(), regular("target", b"payload"), link("alias", "target"), link("./alias", "target", hard=True)])
        self.assert_failed(self.inspect(), "duplicate_path")

    def test_safe_internal_symlinks_and_hardlinks(self) -> None:
        self.write_archive([
            regular(), regular("bundle/lib/liba.so", b"library"),
            link("bundle/bin/liba", "../lib/liba.so"),
            link("launcher", "./bundle/bin/Antigravity"),
            link("launcher-chain", "launcher"),
            link("hard", "./bundle/bin/Antigravity", hard=True),
            link("hard-chain", "hard", hard=True),
            link("bundle/root", ".."), link("implicit-directory", "bundle/lib"),
        ])
        report = self.inspect()
        self.assertEqual(report["status"], "static-inspected", report["errors"])
        files = {item["path"]: item for item in report["files"]}
        self.assertEqual(files["bundle/bin/liba"]["resolved_target"], "bundle/lib/liba.so")
        self.assertEqual(files["launcher-chain"]["resolved_target"], _MAIN)
        self.assertEqual(files["hard-chain"]["resolved_target"], _MAIN)
        self.assertEqual(files["bundle/root"]["resolved_target"], ".")
        self.assertEqual(len(report["elfs"]), 1)

    def test_external_links_are_errors_for_both_link_types(self) -> None:
        for hard in (False, True):
            for target in ("/outside", "../../outside", "..\\outside", "C:/outside", "\\\\server\\outside"):
                with self.subTest(hard=hard, target=target):
                    self.write_archive([regular(), link("bundle/link", target, hard=hard)])
                    self.assert_failed(self.inspect(), "unsafe_link")
        info, data = link("bundle/link", "bin/Antigravity")
        info.pax_headers = {"linkpath": "/outside"}
        self.write_archive([regular(), (info, data)])
        self.assert_failed(self.inspect(), "unsafe_link")

    def test_links_are_resolved_before_parent_components(self) -> None:
        self.write_archive([
            regular(), link("bundle/up", ".."),
            link("bundle/escape", "up/../outside"),
        ])
        report = self.inspect()
        self.assert_failed(report, "unsafe_link")
        self.assertTrue(any(e.get("path") == "bundle/escape" for e in report["errors"]))

    def test_symlink_parent_writes_rejected_independent_of_member_order(self) -> None:
        for target in ("safe", "../outside"):
            for reversed_order in (False, True):
                with self.subTest(target=target, reversed_order=reversed_order):
                    entries = [link("parent", target), regular("parent/child", b"payload")]
                    if reversed_order:
                        entries.reverse()
                    self.write_archive([regular(), directory("safe"), *entries])
                    report = self.inspect()
                    self.assert_failed(report, "link_parent")
                    self.assertFalse((self.root / "outside").exists())
        self.write_archive([regular(), link("parent", _MAIN, hard=True), regular("parent/child", b"payload")])
        self.assert_failed(self.inspect(), "link_parent")

    def test_link_cycles_dangling_and_invalid_hardlink_targets(self) -> None:
        for hard in (False, True):
            with self.subTest(cycle=hard):
                self.write_archive([regular(), link("a", "b", hard=hard), link("b", "a", hard=hard)])
                self.assert_failed(self.inspect(), "link_cycle")
        for target in ("missing", "bundle", "sym"):
            with self.subTest(target=target):
                self.write_archive([regular(), directory("bundle"), link("sym", _MAIN), link("hard", target, hard=True)])
                self.assert_failed(self.inspect(), "hardlink_target")
        self.write_archive([regular(), link("bundle/optional", "missing")])
        report = self.inspect()
        self.assertEqual(report["status"], "static-inspected", report["errors"])
        self.assertTrue(any(w["code"] == "dangling_symlink" for w in report["warnings"]))

    def test_hardlink_to_symlink_is_not_treated_as_safe_relocated_target(self) -> None:
        self.write_archive([
            regular(), link("bundle/relative", ".."), link("relocated", "bundle/relative", hard=True),
        ])
        self.assert_failed(self.inspect(), "hardlink_target")

    def test_special_tar_members_are_rejected(self) -> None:
        for kind in (tarfile.FIFOTYPE, tarfile.CHRTYPE, tarfile.BLKTYPE):
            with self.subTest(kind=kind):
                info = tarfile.TarInfo("special")
                info.type = kind
                self.write_archive([regular(), (info, b"")])
                self.assert_failed(self.inspect(), "unsupported_member")

    def test_elf_header_and_program_header_bounds(self) -> None:
        valid = elf64()
        cases = (
            (b"\x7fELF", "elf_bounds"), (valid[:40], "elf_bounds"),
            (patched(valid, 5, "B", 0), "elf_header"),
            (patched(valid, 20, "<I", 0), "elf_header"),
            (patched(valid, 52, "<H", 63), "elf_header"),
            (patched(valid, 54, "<H", 55), "elf_header"),
            (patched(valid, 56, "<H", 0xFFFF), "elf_header"),
            (patched(valid, 32, "<Q", 32), "elf_header"),
            (patched(valid, 32, "<Q", (1 << 64) - 1), "elf_bounds"),
            (patched(valid, 56, "<H", 2), "elf_bounds"),
            (patched(valid, 72, "<Q", len(valid) + 1), "elf_bounds"),
            (patched(valid, 96, "<Q", len(valid) + 1), "elf_bounds"),
            (patched(valid, 104, "<Q", 1), "elf_bounds"),
            (patched(valid, 80, "<Q", (1 << 64) - 1), "elf_bounds"),
            (patched(valid, 112, "<Q", 3), "elf_header"),
        )
        for data, error in cases:
            with self.subTest(error=error, data=data[:64].hex()):
                # 邻接成员的数据不能用于补足入口 ELF 的任何越界读取。
                self.write_archive([regular(data=data), regular("neighbor", b"x" * 4096)])
                self.assert_failed(self.inspect(), error)

    def test_interp_bounds_and_termination(self) -> None:
        valid = elf64(dynamic=True)
        interp_header = 64 + 56
        offset = struct.unpack_from("<Q", valid, interp_header + 8)[0]
        size = struct.unpack_from("<Q", valid, interp_header + 32)[0]
        cases = (
            (patched(valid, interp_header + 8, "<Q", len(valid) - 1), "elf_bounds"),
            (patched(valid, interp_header + 32, "<Q", 0), "elf_string"),
            (patched(valid, offset + size - 1, "B", ord("x")), "elf_string"),
            (patched(valid, offset, "B", 0), "elf_string"),
            (patched(valid, 64 + 112, "<I", 3), "elf_header"),
        )
        for data, error in cases:
            with self.subTest(error=error):
                self.write_archive([regular(data=data)])
                self.assert_failed(self.inspect(), error)

    def test_dynamic_table_mapping_index_and_string_bounds(self) -> None:
        valid = elf64(dynamic=True)
        dynamic_header = 64 + 2 * 56
        offset = struct.unpack_from("<Q", valid, dynamic_header + 8)[0]
        string_va = struct.unpack_from("<Q", valid, offset + 8)[0]
        string_size = struct.unpack_from("<Q", valid, offset + 16 + 8)[0]
        unterminated = bytearray(valid)
        string_start = string_va - _BASE
        unterminated[string_start:string_start + string_size] = b"X" * string_size
        cases = (
            (patched(valid, dynamic_header + 32, "<Q", 95), "elf_dynamic"),
            (patched(valid, offset + 5 * 16, "<q", 21), "elf_dynamic"),
            (patched(valid, offset + 8, "<Q", (1 << 64) - 1), "elf_bounds"),
            (patched(valid, offset + 16 + 8, "<Q", len(valid) * 2), "elf_bounds"),
            (patched(valid, offset + 2 * 16 + 8, "<Q", string_size), "elf_bounds"),
            (patched(valid, offset, "<q", 21), "elf_dynamic"),
            (bytes(unterminated), "elf_string"),
            (patched(valid, dynamic_header + 8, "<Q", len(valid) - 1), "elf_bounds"),
            (patched(valid, 96, "<Q", 64), "elf_bounds"),
        )
        for data, error in cases:
            with self.subTest(error=error):
                self.write_archive([regular(data=data), regular("neighbor", b"\0" * 4096)])
                self.assert_failed(self.inspect(), error)

    def test_member_reader_cannot_cross_boundaries_or_read_whole_elf(self) -> None:
        stream = io.BytesIO(b"prefixDATAsecret")
        reader = client._MemberReader(stream, 6, 4)
        self.assertEqual(reader.read_at(0, 4), b"DATA")
        for offset, size in ((-1, 1), (4, 1), (1, 4), (0, 5), (0, -1)):
            with self.subTest(offset=offset, size=size):
                with self.assertRaises(client.InspectionError):
                    reader.read_at(offset, size)
        truncated = client._MemberReader(io.BytesIO(b"x"), 0, 4)
        with self.assertRaises(client.InspectionError):
            truncated.read_at(0, 4)
        large = elf64(dynamic=True) + b"\0" * (3 * client._CHUNK)
        self.write_archive([regular(data=large)])
        reads = []
        original = client._MemberReader.read_at

        def tracked(instance: client._MemberReader, offset: int, size: int) -> bytes:
            reads.append((offset, size))
            self.assertGreaterEqual(offset, 0)
            self.assertLessEqual(offset + size, instance.size)
            self.assertLessEqual(size, client._CHUNK)
            return original(instance, offset, size)

        with mock.patch.object(client._MemberReader, "read_at", tracked):
            report = self.inspect()
        self.assertEqual(report["status"], "static-inspected", report["errors"])
        self.assertLess(sum(size for _, size in reads), len(large))

    def test_no_extraction_execution_download_or_account_payload_in_report(self) -> None:
        marker = b"account-content-must-never-be-saved-9e125"
        self.write_archive([regular(), regular("profile/account.json", marker)])
        before = {p.relative_to(self.root): p.read_bytes() for p in self.root.rglob("*") if p.is_file()}
        with contextlib.ExitStack() as stack:
            for attribute in ("extract", "extractall", "extractfile"):
                stack.enter_context(mock.patch.object(tarfile.TarFile, attribute, side_effect=AssertionError("禁止提取接口")))
            stack.enter_context(mock.patch("subprocess.Popen", side_effect=AssertionError("禁止启动进程")))
            stack.enter_context(mock.patch("os.system", side_effect=AssertionError("禁止执行命令")))
            stack.enter_context(mock.patch("socket.socket", side_effect=AssertionError("禁止网络")))
            stack.enter_context(mock.patch("urllib.request.urlopen", side_effect=AssertionError("禁止下载")))
            code, report = self.cli()
        self.assertEqual(code, 0, report["errors"])
        after = {p.relative_to(self.root): p.read_bytes() for p in self.root.rglob("*") if p.is_file()}
        self.assertEqual(set(after) - set(before), {self.report_path.relative_to(self.root)})
        self.assertEqual(after[self.archive.relative_to(self.root)], before[self.archive.relative_to(self.root)])
        self.assertNotIn(marker, self.report_path.read_bytes())
        self.assertFalse((self.root / "bundle").exists())
        self.assertFalse((self.root / "profile").exists())

    def test_unreadable_archive_still_has_failed_report(self) -> None:
        code, report = self.cli()
        self.assertNotEqual(code, 0)
        self.assert_failed(report, "archive_io")
        self.assertEqual(report["source"], {"sha256": None, "size": None})

    def test_report_cannot_overwrite_archive_and_falls_back_to_stderr(self) -> None:
        original = self.write_archive()
        error_stream = io.StringIO()
        with contextlib.redirect_stderr(error_stream):
            code = client.main([str(self.archive), "--report", str(self.archive)])
        self.assertNotEqual(code, 0)
        self.assertEqual(self.archive.read_bytes(), original)
        self.assert_failed(json.loads(error_stream.getvalue()), "report_io")


if __name__ == "__main__":
    unittest.main()
