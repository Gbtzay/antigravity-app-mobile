#!/usr/bin/env python3
"""仅静态检查 tar.gz 客户端归档，不落地成员、不执行程序、不访问网络。

用法：python -B tools/client/inspect_client.py ARCHIVE --report PATH
      [--entrypoint REL]
成功仅表示 static-inspected，绝不表示客户端已能运行或已通过设备验证。
"""

from __future__ import annotations

import argparse
from collections import deque
import gzip
import hashlib
import json
import os
from pathlib import Path
import struct
import sys
import tarfile
from typing import BinaryIO
import zlib


_CHUNK = 128 * 1024
_MAX_STRING = 64 * 1024
_MAX_DYNAMIC_ENTRIES = 65536
_MAX_DYNAMIC_TEXT = 1024 * 1024
_GZIP_ERRORS = (OSError, EOFError, zlib.error)
_ARCHES = {0: "none", 3: "x86", 40: "arm", 62: "x86_64", 183: "aarch64", 243: "riscv"}
_PH_TYPES = {0: "PT_NULL", 1: "PT_LOAD", 2: "PT_DYNAMIC", 3: "PT_INTERP", 4: "PT_NOTE", 6: "PT_PHDR", 7: "PT_TLS"}


class InspectionError(ValueError):
    """可写入报告的静态检查失败，不携带成员正文或底层异常正文。"""

    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code


def _issue(report: dict, category: str, code: str, message: str, path: str | None = None) -> None:
    item = {"code": code, "message": message}
    if path is not None:
        item["path"] = path
    report[category].append(item)


def _parts(name: str, *, parents: bool = False) -> list[str]:
    # 使用归档的 POSIX 命名空间，不让宿主的盘符、反斜线或路径规范化改变含义。
    if (
        not name or name.startswith("/") or "\\" in name or ":" in name
        or any(ord(char) < 32 or ord(char) == 127 for char in name)
    ):
        raise InspectionError("unsafe_path", "路径必须是无盘符、反斜线及控制字符的相对 POSIX 路径。")
    parts = [part for part in name.split("/") if part not in ("", ".")]
    if not parents and ".." in parts:
        raise InspectionError("unsafe_path", "归档成员名称不允许包含 .. 分量。")
    return parts


def _canonical(name: str, *, directory: bool = False) -> str:
    parts = _parts(name)
    if not parts and not directory:
        raise InspectionError("unsafe_path", "只有目录成员可以表示归档根目录 ./。")
    return "/".join(parts) or "."


def _resolve_link(parts: list[str], members: dict[str, tarfile.TarInfo], *, hard: bool = False) -> str:
    # 必须先展开符号链接再处理 ..，不能用 normpath 掩盖链接后的越界。
    pending = deque(parts)
    resolved: list[str] = []
    hops = 0
    while pending:
        part = pending.popleft()
        if part == "..":
            if not resolved:
                raise InspectionError("unsafe_link", "链接解析越过了归档根目录。")
            resolved.pop()
            continue
        key = "/".join([*resolved, part])
        target = members.get(key)
        if target is not None:
            if target.islnk() and pending:
                raise InspectionError("link_parent", "硬链接不能作为目录分量。")
            follow_sym = target.issym() and (bool(pending) or not hard)
            if follow_sym or target.islnk():
                hops += 1
                if hops > 128:
                    raise InspectionError("link_cycle", "链接存在循环或超过 128 层基础检查上限。")
                replacement = _parts(target.linkname, parents=True)
                if target.islnk():
                    resolved.clear()
                pending.extendleft(reversed(replacement))
                continue
            if pending and not target.isdir():
                raise InspectionError("link_parent", "链接路径经过了非目录成员。")
        resolved.append(part)
    return "/".join(resolved) or "."


def _validate_links(members: dict[str, tarfile.TarInfo], metadata: dict[str, dict], report: dict) -> None:
    implicit_dirs = {"."}
    for name in members:
        parts = name.split("/")
        implicit_dirs.update("/".join(parts[:index]) for index in range(1, len(parts)))

    for name, member in members.items():
        parts = name.split("/")
        for index in range(1, len(parts)):
            parent = members.get("/".join(parts[:index]))
            if parent is not None and not parent.isdir():
                # 保守拒绝所有链接父目录，避免归档顺序、别名覆盖改变潜在写入位置。
                code = "link_parent" if parent.issym() or parent.islnk() else "non_directory_parent"
                _issue(report, "errors", code, "成员的父路径必须是目录，不能通过链接父目录写入。", name)
                break
        if not (member.issym() or member.islnk()):
            continue
        try:
            target_parts = _parts(member.linkname, parents=True)
            if member.issym():
                target_parts = [*parts[:-1], *target_parts]
            target = _resolve_link(target_parts, members, hard=member.islnk())
            target_member = members.get(target)
            if member.islnk() and (
                target_member is None or not target_member.isreg() or target_member.issparse()
            ):
                # 不把指向符号链接 inode 的硬链接误当成其原位置的符号链接目标。
                raise InspectionError("hardlink_target", "硬链接必须最终指向归档内的普通文件，不能指向符号链接或目录。")
            metadata[name]["resolved_target"] = target
            if member.issym() and target_member is None and target not in implicit_dirs:
                _issue(report, "warnings", "dangling_symlink", "链接目标在归档内但不存在，需核查其运行时必需性。", name)
        except InspectionError as exc:
            code = "unsafe_link" if exc.code == "unsafe_path" else exc.code
            _issue(report, "errors", code, str(exc), name)


class _MemberReader:
    """仅在一个普通 tar 成员的逻辑边界内 seek/read，不使用提取接口。"""

    def __init__(self, stream: BinaryIO, base: int, size: int) -> None:
        self.stream = stream
        self.base = base
        self.size = size
        if base < 0 or size < 0:
            raise InspectionError("elf_bounds", "成员偏移或大小为负。")

    def check(self, offset: int, size: int) -> None:
        if offset < 0 or size < 0 or offset > self.size or size > self.size - offset:
            raise InspectionError("elf_bounds", "ELF 数据范围超出当前 tar 成员边界。")

    def read_at(self, offset: int, size: int) -> bytes:
        self.check(offset, size)
        if size > _CHUNK:
            raise InspectionError("elf_limit", "单次 ELF 读取超过基础检查上限。")
        self.stream.seek(self.base + offset)
        data = self.stream.read(size)
        if len(data) != size:
            raise InspectionError("elf_bounds", "ELF 成员数据被截断。")
        return data


def _string(reader: _MemberReader, offset: int, available: int) -> str:
    reader.check(offset, available)
    result = bytearray()
    limit = min(available, _MAX_STRING)
    while len(result) < limit:
        chunk = reader.read_at(offset + len(result), min(4096, limit - len(result)))
        end = chunk.find(b"\0")
        if end >= 0:
            result.extend(chunk[:end])
            return result.decode("utf-8", errors="replace")
        result.extend(chunk)
    if available > _MAX_STRING:
        raise InspectionError("elf_limit", "ELF 字符串超过 64 KiB 基础检查上限。")
    raise InspectionError("elf_string", "ELF 字符串在声明范围内缺少 NUL 结束符。")


def _dynamic(reader: _MemberReader, headers: list[dict], elf: dict) -> None:
    # 总预算跨越全部 PT_DYNAMIC，防止重复段放大字符串或表项处理量。
    total_entries = 0
    total_text = 0
    for header in headers:
        if header["type"] != 2:
            continue
        count, remainder = divmod(header["filesz"], 16)
        if remainder:
            raise InspectionError("elf_dynamic", "PT_DYNAMIC 大小不是 Elf64_Dyn 的整数倍。")
        strings: list[tuple[int, int]] = []
        strtab = None
        strsz = None
        terminated = False
        for index in range(min(count, _MAX_DYNAMIC_ENTRIES)):
            total_entries += 1
            if total_entries > _MAX_DYNAMIC_ENTRIES:
                raise InspectionError("elf_limit", "动态表项总量超过 65536 项基础检查上限。")
            tag, value = struct.unpack("<qQ", reader.read_at(header["offset"] + index * 16, 16))
            if tag == 0:
                terminated = True
                break
            if tag in (1, 15, 29):
                strings.append((tag, value))
            elif tag == 5:
                if strtab is not None and strtab != value:
                    raise InspectionError("elf_dynamic", "DT_STRTAB 存在冲突值。")
                strtab = value
            elif tag == 10:
                if strsz is not None and strsz != value:
                    raise InspectionError("elf_dynamic", "DT_STRSZ 存在冲突值。")
                strsz = value
        if not terminated:
            raise InspectionError("elf_dynamic", "动态表在有界检查范围内没有 DT_NULL。")
        if not strings and strtab is None and strsz is None:
            continue
        if strtab is None or strsz is None or strsz == 0:
            raise InspectionError("elf_dynamic", "动态字符串需要非空 DT_STRTAB/DT_STRSZ。")
        offsets = set()
        for load in headers:
            delta = strtab - load["vaddr"]
            if load["type"] == 1 and 0 <= delta <= load["filesz"] and strsz <= load["filesz"] - delta:
                offsets.add(load["offset"] + delta)
        if len(offsets) != 1:
            raise InspectionError("elf_bounds", "动态字符串表不能唯一映射到 PT_LOAD 的文件内范围。")
        offset = offsets.pop()
        reader.check(offset, strsz)
        cache: dict[int, str] = {}
        for tag, value in strings:
            if value >= strsz:
                raise InspectionError("elf_bounds", "动态字符串索引超出 DT_STRSZ。")
            if value not in cache:
                cache[value] = _string(reader, offset + value, strsz - value)
            text = cache[value]
            total_text += len(text)
            if total_text > _MAX_DYNAMIC_TEXT:
                raise InspectionError("elf_limit", "动态字符串总量超过 1 MiB 基础检查上限。")
            elf[{1: "needed", 15: "rpath", 29: "runpath"}[tag]].append(text)


def _parse_elf(reader: _MemberReader, elf: dict) -> None:
    ident = reader.read_at(0, 16)
    if ident[:4] != b"\x7fELF" or ident[4] not in (1, 2) or ident[5] not in (1, 2) or ident[6] != 1:
        raise InspectionError("elf_header", "无效或不支持的 ELF 标识。")
    bits = {1: 32, 2: 64}[ident[4]]
    little = ident[5] == 1
    prefix = "<" if little else ">"
    size = 64 if bits == 64 else 52
    body = "HHIQQQIHHHHHH" if bits == 64 else "HHIIIIIHHHHHH"
    values = struct.unpack(prefix + body, reader.read_at(16, size - 16))
    kind, machine, version, entry, phoff, shoff, flags, ehsize, phentsize, phnum, shentsize, shnum, shstrndx = values
    elf.update({
        "class": bits, "endianness": "little" if little else "big",
        "machine": machine, "arch": _ARCHES.get(machine, f"EM_{machine}"),
        "type": kind, "entry": entry, "osabi": ident[7], "flags": flags,
        "phoff": phoff, "phentsize": phentsize, "phnum": phnum,
    })
    if version != 1 or ehsize != size:
        raise InspectionError("elf_header", "ELF 版本或 header 大小不正确。")
    # 异构辅助文件仍列出架构与入口；本版本只深入解析 ELF64 小端程序头。
    if bits != 64 or not little:
        elf["inspection"] = "header-only"
        return
    elf.update({"program_headers": [], "interpreters": [], "needed": [], "rpath": [], "runpath": []})
    if phnum == 0xFFFF:
        raise InspectionError("elf_header", "暂不支持需要 section header 的扩展程序头计数 PN_XNUM。")
    if phnum and (phentsize != 56 or phoff < size):
        raise InspectionError("elf_header", "ELF64 程序头大小不正确或程序头表与 header 重叠。")
    reader.check(phoff, phnum * phentsize)
    for index in range(phnum):
        ptype, pflags, offset, vaddr, paddr, filesz, memsz, align = struct.unpack(
            "<IIQQQQQQ", reader.read_at(phoff + index * phentsize, 56)
        )
        reader.check(offset, filesz)
        if memsz > (1 << 64) - vaddr:
            raise InspectionError("elf_bounds", "程序段虚拟地址范围溢出 ELF64。")
        if ptype == 1 and filesz > memsz:
            raise InspectionError("elf_bounds", "PT_LOAD 文件大小大于内存大小。")
        if align not in (0, 1) and align & (align - 1):
            raise InspectionError("elf_header", "程序段对齐值不是 2 的幂。")
        header = {
            "type": ptype, "type_name": _PH_TYPES.get(ptype, f"PT_{ptype}"),
            "offset": offset, "vaddr": vaddr, "filesz": filesz, "memsz": memsz,
            "flags": pflags, "align": align,
        }
        elf["program_headers"].append(header)
        if ptype == 3:
            if elf["interpreters"]:
                raise InspectionError("elf_header", "ELF 中不能包含多个 PT_INTERP。")
            if filesz < 2 or filesz > _MAX_STRING:
                raise InspectionError("elf_string", "PT_INTERP 为空或超过有界基础检查上限。")
            if reader.read_at(offset + filesz - 1, 1) != b"\0":
                raise InspectionError("elf_string", "PT_INTERP 必须在声明范围内以 NUL 结束。")
            interpreter = _string(reader, offset, filesz)
            if not interpreter:
                raise InspectionError("elf_string", "PT_INTERP 解释器路径为空。")
            elf["interpreters"].append(interpreter)
    _dynamic(reader, elf["program_headers"], elf)
    elf["inspection"] = "elf64-le-basic"


def _read_tar(raw: BinaryIO, report: dict) -> tuple[dict[str, tarfile.TarInfo], dict[str, dict]]:
    members: dict[str, tarfile.TarInfo] = {}
    metadata: dict[str, dict] = {}
    with gzip.GzipFile(fileobj=raw, mode="rb") as compressed:
        tar_finished = False
        gzip_failed = False
        try:
            with tarfile.open(fileobj=compressed, mode="r:") as archive:
                for member in archive:
                    kind = (
                        "sparse" if member.issparse() else "file" if member.isreg()
                        else "directory" if member.isdir() else "symlink" if member.issym()
                        else "hardlink" if member.islnk() else "unsupported"
                    )
                    record = {"name": member.name, "path": None, "type": kind, "size": member.size, "mode": member.mode}
                    if member.issym() or member.islnk():
                        record["link_target"] = member.linkname
                    report["files"].append(record)
                    if member.size < 0:
                        raise InspectionError("tar_size", "tar 成员大小为负，无法继续可靠遍历。")
                    try:
                        name = _canonical(member.name, directory=member.isdir())
                    except InspectionError as exc:
                        _issue(report, "errors", exc.code, str(exc), member.name)
                        continue
                    record["path"] = name
                    if name in members:
                        _issue(report, "errors", "duplicate_path", "存在规范化后重复的 tar 成员名称。", name)
                        continue
                    members[name] = member
                    metadata[name] = record
                    if kind in ("sparse", "unsupported"):
                        _issue(report, "errors", "unsupported_member", "仅支持普通文件、目录和链接；不支持稀疏文件或特殊设备成员。", name)
                    if kind != "file" or member.size < 4:
                        continue
                    reader = _MemberReader(compressed, member.offset_data, member.size)
                    if reader.read_at(0, 4) != b"\x7fELF":
                        continue
                    elf = {"path": name, "inspection": "failed"}
                    report["elfs"].append(elf)
                    try:
                        _parse_elf(reader, elf)
                    except InspectionError as exc:
                        _issue(report, "errors", exc.code, str(exc), name)
                # tarfile 对首成员之后的坏 header 可能静默停读，显式要求两个结束零块。
                compressed.seek(archive.offset)
                if compressed.read(2 * tarfile.BLOCKSIZE) != b"\0" * (2 * tarfile.BLOCKSIZE):
                    raise InspectionError("tar_end", "tar 缺少两个完整结束零块，或含有被忽略的坏 header。")
            tar_finished = True
        except InspectionError as exc:
            _issue(report, "errors", exc.code, str(exc))
        except _GZIP_ERRORS:
            gzip_failed = True
            _issue(report, "errors", "gzip_integrity", "读取归档时 gzip 数据、CRC 或完整 EOF 校验失败。")
        except (tarfile.TarError, ValueError, OverflowError, RecursionError, struct.error):
            _issue(report, "errors", "tar_invalid", "归档不是可完整读取的有效 tar。")
        finally:
            # tar 可能在第一个零块就停止；无论 tar 是否失败，都继续读完 gzip。
            # 只有真正读到 gzip EOF，才能校验尾部 CRC、ISIZE 和后续 gzip member。
            trailing_data = False
            try:
                while chunk := compressed.read(_CHUNK):
                    if tar_finished and chunk.strip(b"\0"):
                        trailing_data = True
            except _GZIP_ERRORS:
                if not gzip_failed:
                    _issue(report, "errors", "gzip_integrity", "gzip 尾部 CRC、长度或完整 EOF 校验失败。")
            if trailing_data:
                _issue(report, "errors", "tar_trailing_data", "tar 结束标记后有非零数据，不能将被忽略内容视为已检查成员。")
    return members, metadata


def _entrypoint(report: dict, members: dict[str, tarfile.TarInfo], requested: str | None) -> None:
    selected = None
    if requested is not None:
        try:
            selected = _canonical(requested)
        except InspectionError as exc:
            _issue(report, "errors", "entrypoint_path", str(exc), requested)
    else:
        candidates = [
            name for name, member in members.items()
            if name.rsplit("/", 1)[-1] == "Antigravity" and member.isreg() and not member.issparse()
        ]
        if len(candidates) == 1:
            selected = candidates[0]
        else:
            code = "entrypoint_missing" if not candidates else "entrypoint_ambiguous"
            _issue(report, "errors", code, "默认入口必须是唯一 basename == Antigravity 的普通文件；可用 --entrypoint 明确指定。")
    report["entrypoint"] = selected
    if selected is not None:
        member = members.get(selected)
        if member is None:
            _issue(report, "errors", "entrypoint_missing", "指定入口不在归档中。", selected)
        elif not member.isreg() or member.issparse():
            _issue(report, "errors", "entrypoint_not_file", "入口必须直接指定普通文件，不能是目录或链接。", selected)
        else:
            elf = next((item for item in report["elfs"] if item["path"] == selected), None)
            if elf is None:
                _issue(report, "errors", "entrypoint_not_elf", "入口不是 ELF 文件。", selected)
            elif elf["inspection"] != "failed":
                if elf.get("class") != 64 or elf.get("endianness") != "little":
                    _issue(report, "errors", "entrypoint_format", "主入口必须是 ELF64 小端。", selected)
                if elf.get("machine") != 183:
                    _issue(report, "errors", "entrypoint_architecture", "主入口必须是 EM_AARCH64 (183)。", selected)
                if elf.get("type") not in (2, 3):
                    _issue(report, "errors", "entrypoint_type", "主入口必须是 ET_EXEC 或 ET_DYN。", selected)
                if not elf.get("entry"):
                    _issue(report, "errors", "entrypoint_entry", "主入口 e_entry 必须非零。", selected)
    for elf in report["elfs"]:
        elf["role"] = "main" if elf["path"] == selected else "auxiliary"
        if elf["role"] == "auxiliary":
            _issue(report, "warnings", "auxiliary_elf_review", f"辅助 ELF 架构为 {elf.get('arch', 'unknown')}；需核查是否为必需组件，不能仅因异构就判定整个客户端不可用。", elf["path"])
        if elf["inspection"] == "header-only":
            _issue(report, "warnings", "elf_header_only", "此 ELF 仅列出基础 header、架构和入口，未解析其程序头及动态表。", elf["path"])


def inspect_archive(archive: str | os.PathLike[str], entrypoint: str | None = None) -> dict:
    """返回只含来源摘要、文件元数据和 ELF 基础事实的报告；不保存成员正文。"""
    report = {
        "schema": 1, "source": {"sha256": None, "size": None},
        "status": "failed", "device_verified": False, "entrypoint": None,
        "files": [], "elfs": [], "errors": [], "warnings": [],
    }
    _issue(report, "warnings", "static_only", "仅完成静态基础检查；未验证设备、加载器、库、符号、重定位、完整 ABI 或系统调用兼容性，不能据此声称客户端可运行。")
    _issue(report, "warnings", "inspection_scope", "PT_INTERP、DT_NEEDED、RPATH/RUNPATH 仅做有界基础解析；不检查 section headers，不解析全部动态标签；成员写路径保守禁止链接父目录。")
    members: dict[str, tarfile.TarInfo] = {}
    metadata: dict[str, dict] = {}
    try:
        with Path(archive).open("rb") as raw:
            before = os.fstat(raw.fileno())
            digest = hashlib.sha256()
            size = 0
            while chunk := raw.read(_CHUNK):
                size += len(chunk)
                digest.update(chunk)
            report["source"].update({"sha256": digest.hexdigest(), "size": size})
            raw.seek(0)
            members, metadata = _read_tar(raw, report)
            after = os.fstat(raw.fileno())
            if (before.st_size, before.st_mtime_ns, before.st_ctime_ns) != (after.st_size, after.st_mtime_ns, after.st_ctime_ns):
                _issue(report, "errors", "source_changed", "检查期间归档发生变化，摘要与解析结果不能作为同一来源使用。")
    except (OSError, ValueError, OverflowError):
        _issue(report, "errors", "archive_io", "无法完整读取本地归档来源。")
    _validate_links(members, metadata, report)
    _entrypoint(report, members, entrypoint)
    if not report["errors"]:
        report["status"] = "static-inspected"
    return report


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="静态检查 tar.gz 客户端；不提取、不执行、不联网，不代表实际可运行。")
    parser.add_argument("archive", metavar="ARCHIVE", type=Path)
    parser.add_argument("--report", required=True, metavar="PATH", type=Path, help="JSON 报告路径，失败也写报告")
    parser.add_argument("--entrypoint", metavar="REL", help="归档内普通 ELF 文件的相对路径；默认结构发现唯一 Antigravity 文件")
    args = parser.parse_args(argv)
    report = inspect_archive(args.archive, args.entrypoint)
    try:
        if args.archive.resolve() == args.report.resolve() or (
            args.archive.exists() and args.report.exists() and args.archive.samefile(args.report)
        ):
            raise OSError("报告不能覆盖来源归档")
        args.report.parent.mkdir(parents=True, exist_ok=True)
        with args.report.open("w", encoding="utf-8", newline="\n") as stream:
            json.dump(report, stream, ensure_ascii=True, indent=2, allow_nan=False)
            stream.write("\n")
    except (OSError, ValueError, RuntimeError):
        report["status"] = "failed"
        _issue(report, "errors", "report_io", "无法安全写入指定报告；以下为标准错误上的备用 JSON 报告。")
        print(json.dumps(report, ensure_ascii=True), file=sys.stderr)
        return 2
    return 0 if report["status"] == "static-inspected" else 1


if __name__ == "__main__":
    raise SystemExit(main())
