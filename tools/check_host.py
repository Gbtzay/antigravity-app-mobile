#!/usr/bin/env python3
"""只用 Python 3.12 标准库检查当前主机，不安装依赖，也不启动 WSL 发行版。

用法：python tools/check_host.py --report PATH [--sdk PATH] [--ndk PATH]
                                  [--lock PATH]
API：check_host(*, sdk=None, ndk=None, lock=None) 返回可 JSON 序列化的报告。

报告 schema=1：host 为实际运行平台；requirements 标明版本是否由锁文件指定；
checks 的 status 只有 ready/missing/error/mismatch；capabilities 独立汇总
native_build、android_build、device_access，并列出依赖项及 blocked_by。
ready 仅表示本次探测通过，不代表完成构建。退出码：全部能力 ready 为 0，
报告成功但能力不齐为 1，锁文件无效或报告无法写入为 2。

SDK 路径优先级：--sdk、ANDROID_SDK_ROOT、ANDROID_HOME。
NDK 路径优先级：--ndk、ANDROID_NDK_ROOT、ANDROID_NDK_HOME、NDK_HOME，
最后才使用已指定 SDK 下的 ndk/<要求版本>。不枚举其他版本或猜测安装位置。
JAVA_HOME 存在时只检查其 bin/java 和 bin/javac，否则检查 PATH。
CMake、ADB 优先检查指定 SDK 下的确切工具路径，再检查 PATH；不运行 sdkmanager。
只读取显式锁文件和 NDK 的公开 source.properties，并检查固定 SDK 文件路径；
不读取用户私密配置，不扫描磁盘。ADB 输出只保留计数，不保留序列号或原始诊断。
Windows 上 WSL 只执行 --status 和 --list --quiet，按 UTF-16LE 解码报告；
即使 WSL 查询通过，也不将 Windows 判为 Linux 原生构建环境。
"""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import platform
import re
import shutil
import stat
import subprocess
import sys


DEFAULT_JAVA_MAJOR = 21
DEFAULT_COMPILE_SDK = 37
DEFAULT_NDK_VERSION = "29.0.14206865"
DEFAULT_CMAKE_VERSION = "3.22.1"
DEFAULT_REQUIREMENTS = {
    "java_major": DEFAULT_JAVA_MAJOR,
    "compile_sdk": DEFAULT_COMPILE_SDK,
    "ndk_version": DEFAULT_NDK_VERSION,
    "cmake_version": DEFAULT_CMAKE_VERSION,
}
COMMAND_TIMEOUT = 15
Check = dict[str, object]

_VERSION_PATTERNS = {
    "git": r"^\s*git version ([0-9][0-9A-Za-z._+-]*)",
    "make": r"^\s*(?:GNU )?Make ([0-9][0-9A-Za-z._+-]*)",
    "java": r'''^\s*(?:openjdk|java)\s+(?:version\s+)?["']?([0-9][0-9A-Za-z._+-]*)''',
    "javac": r"^\s*javac ([0-9][0-9A-Za-z._+-]*)",
    "clang": r"\bclang version ([0-9][0-9A-Za-z._+-]*)",
    "cmake": r"^\s*cmake version ([0-9][0-9A-Za-z._+-]*)",
    "adb": r"^\s*Android Debug Bridge version ([0-9][0-9A-Za-z._+-]*)",
}


class HostCheckError(ValueError):
    """锁文件不可用；此时不执行任何主机命令。"""


def _unique_object(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result: dict[str, object] = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("重复 JSON 字段")
        result[key] = value
    return result


def load_lock(path: str | os.PathLike[str]) -> dict[str, int | str]:
    """读取严格的 schema-1 工具链锁；版本字段不得成为路径片段注入。"""
    try:
        with Path(path).open(encoding="utf-8") as stream:
            document = json.load(stream, object_pairs_hook=_unique_object)
    except (OSError, ValueError, UnicodeError) as exc:
        raise HostCheckError("无法读取有效的工具链锁 JSON") from exc
    if not isinstance(document, dict) or set(document) != {
        "schema", *DEFAULT_REQUIREMENTS,
    }:
        raise HostCheckError("工具链锁必须且只能包含 schema 和四个版本字段")
    if type(document["schema"]) is not int or document["schema"] != 1:
        raise HostCheckError("工具链锁 schema 必须为整数 1")
    for key in ("java_major", "compile_sdk"):
        if type(document[key]) is not int or document[key] <= 0:
            raise HostCheckError(f"工具链锁 {key} 必须为正整数")
    for key in ("ndk_version", "cmake_version"):
        value = document[key]
        if not isinstance(value, str) or re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", value) is None:
            raise HostCheckError(f"工具链锁 {key} 必须为三段数字版本")
    return {key: document[key] for key in DEFAULT_REQUIREMENTS}


def _check(status: str, message: str, **details: object) -> Check:
    return {"status": status, "message": message, **details}


def _combined(checks: list[Check]) -> str:
    # 错误优先于版本/平台不匹配，其次才是缺失；每个阻塞项仍单独保留。
    for status in ("error", "mismatch", "missing"):
        if any(item["status"] == status for item in checks):
            return status
    return "ready"


def _capability(checks: dict[str, Check], names: list[str]) -> Check:
    return {
        "status": _combined([checks[name] for name in names]),
        "checks": names,
        "blocked_by": [name for name in names if checks[name]["status"] != "ready"],
    }


def _path_check(path: Path | None, label: str, *, directory: bool = False) -> Check:
    if path is None:
        return _check("missing", f"未配置 {label} 路径")
    details = {"path": str(path)}
    try:
        mode = path.stat().st_mode
    except (FileNotFoundError, NotADirectoryError):
        return _check("missing", f"未找到 {label}", **details)
    except OSError:
        return _check("error", f"无法检查 {label}", **details)
    correct_type = stat.S_ISDIR(mode) if directory else stat.S_ISREG(mode)
    if not correct_type:
        return _check("error", f"{label} 的文件类型不正确", **details)
    return _check("ready", f"已找到 {label}", **details)


def _binary(name: str, system: str) -> str:
    return name + ".exe" if system == "Windows" else name


def _command(
    name: str, system: str, directory: Path | None = None, *, required: bool = False,
) -> str | None:
    # 仅检查固定文件及 PATH；显式 JAVA_HOME 不被 PATH 中的其他 JDK 掩盖。
    filename = _binary(name, system)
    if directory is not None:
        candidate = directory / filename
        if required or _path_check(candidate, name)["status"] != "missing":
            return str(candidate)
    return shutil.which(filename)


def _run(executable: str | None, args: list[str]) -> tuple[Check, subprocess.CompletedProcess[bytes] | None]:
    if executable is None:
        return _check("missing", "未找到本机命令"), None
    argv = [executable, *args]
    try:
        result = subprocess.run(
            argv, stdin=subprocess.DEVNULL, capture_output=True, text=False,
            shell=False, check=False, timeout=COMMAND_TIMEOUT,
        )
    except FileNotFoundError:
        return _check("missing", "未找到本机命令文件", command=argv), None
    except subprocess.TimeoutExpired:
        # 异常的 stdout/stderr 可能包含设备序列号或环境内容，不能导出。
        return _check("error", "本机命令执行超时", command=argv, timeout=COMMAND_TIMEOUT), None
    except OSError:
        return _check("error", "无法执行本机命令", command=argv), None
    status = "ready" if result.returncode == 0 else "error"
    return _check(status, "命令执行成功" if status == "ready" else "命令退出码非零",
                  command=argv, returncode=result.returncode), result


def parse_version(tool: str, output: str) -> str | None:
    """从已知工具的版本横幅解析版本，不把任意数字当作安装成功的证据。"""
    match = re.search(_VERSION_PATTERNS[tool], output, re.MULTILINE | re.IGNORECASE)
    return match.group(1) if match else None


def java_major(version: str) -> int | None:
    """同时支持 21.0.x、21-ea 和旧式 1.8.0_xxx 的 Java 主版本。"""
    match = re.match(r"([0-9]+)(?:\.([0-9]+))?", version)
    if match is None:
        return None
    first, second = match.groups()
    return int(second) if first == "1" and second is not None else int(first)


def _version_check(
    tool: str, executable: str | None, args: list[str], expected: int | str | None = None,
) -> Check:
    record, result = _run(executable, args)
    if expected is not None:
        record["required"] = expected
    if record["status"] != "ready" or result is None:
        return record
    output = result.stdout.decode("utf-8", errors="replace") + "\n" + result.stderr.decode("utf-8", errors="replace")
    version = parse_version(tool, output)
    if version is None:
        record.update(status="error", message="无法解析命令版本")
        return record
    record["version"] = version
    actual: int | str | None = version
    if tool in ("java", "javac"):
        actual = java_major(version)
        record["major"] = actual
    elif tool == "cmake":
        # The Android SDK CMake package appends its build revision to the
        # semver banner while keeping the SDK directory at the package version.
        match = re.fullmatch(r"([0-9]+\.[0-9]+\.[0-9]+)(?:[-+][0-9A-Za-z._+-]+)?", version)
        if match is not None:
            actual = match.group(1)
    if expected is not None and actual != expected:
        record.update(status="mismatch", message="本机版本与要求不匹配")
    else:
        record["message"] = "已验证本机命令版本"
    return record


def _ndk_check(path: Path | None, expected: str) -> Check:
    record = _path_check(path, "NDK", directory=True)
    record["required"] = expected
    if record["status"] != "ready" or path is None:
        return record
    properties = path / "source.properties"
    metadata = _path_check(properties, "NDK source.properties")
    if metadata["status"] != "ready":
        record.update(status=metadata["status"], message=metadata["message"])
        return record
    try:
        text = properties.read_text(encoding="utf-8")
    except (OSError, UnicodeError):
        record.update(status="error", message="无法读取 NDK 版本元数据")
        return record
    versions = re.findall(r"^\s*Pkg\.Revision\s*=\s*([^\r\n]*)", text, re.MULTILINE)
    if len(versions) != 1 or re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", versions[0].strip()) is None:
        record.update(status="error", message="NDK Pkg.Revision 无效或重复")
        return record
    version = versions[0].strip()
    record.update(version=version, status="ready" if version == expected else "mismatch",
                  message="NDK 版本符合要求" if version == expected else "NDK 版本与要求不匹配")
    return record


def _ndk_host_tag(system: str, machine: str) -> str | None:
    x86 = machine.casefold() in ("x86_64", "amd64")
    if system == "Linux" and x86:
        return "linux-x86_64"
    if system == "Windows" and x86:
        return "windows-x86_64"
    if system == "Darwin" and (x86 or machine.casefold() in ("arm64", "aarch64")):
        # macOS 的通用工具仍位于 NDK 官方的 darwin-x86_64 目录。
        return "darwin-x86_64"
    return None


def parse_adb_devices(output: str) -> dict[str, int] | None:
    """只统计状态恰为 device 的已授权设备，绝不返回序列号。"""
    counts = dict.fromkeys(("total", "authorized", "unauthorized", "offline", "other"), 0)
    lines = output.splitlines()
    header = next((i for i, line in enumerate(lines) if line.strip() == "List of devices attached"), None)
    if header is None:
        return None
    for line in lines[header + 1:]:
        if not line.strip():
            continue
        fields = line.split()
        if len(fields) < 2:
            return None
        state = fields[1]
        key = {"device": "authorized", "unauthorized": "unauthorized", "offline": "offline"}.get(state, "other")
        counts["total"] += 1
        counts[key] += 1
    return counts


def _adb_devices_check(executable: str | None) -> Check:
    record, result = _run(executable, ["devices"])
    record["counts"] = dict.fromkeys(("total", "authorized", "unauthorized", "offline", "other"), 0)
    if record["status"] != "ready" or result is None:
        return record
    counts = parse_adb_devices(result.stdout.decode("utf-8", errors="replace"))
    if counts is None:
        record.update(status="error", message="无法解析 ADB 设备列表；原始输出未导出")
        return record
    record["counts"] = counts
    if counts["authorized"] == 0:
        record.update(status="missing", message="没有状态为 device 的已授权设备")
    else:
        record["message"] = "至少有一个已授权设备"
    return record


def _wsl_check(executable: str | None) -> Check:
    queries: dict[str, Check] = {}
    for name, args in (("status_query", ["--status"]), ("list_query", ["--list", "--quiet"])):
        record, result = _run(executable, args)
        if result is not None:
            try:
                # 即使命令失败，也按 WSL 的 UTF-16LE 协议报告诊断；不能先 text=True。
                stdout = result.stdout.decode("utf-16-le").removeprefix("\ufeff").strip()
                stderr = result.stderr.decode("utf-16-le").removeprefix("\ufeff").strip()
            except UnicodeError:
                record.update(status="error", message="WSL 输出不是有效的 UTF-16LE")
            else:
                record.update(stdout=stdout, stderr=stderr)
                if name == "list_query" and record["status"] == "ready":
                    distributions = [line.strip() for line in stdout.splitlines() if line.strip()]
                    record["distributions"] = distributions
                    if not distributions:
                        record.update(status="missing", message="未列出 WSL 发行版")
        queries[name] = record
    return _check(_combined(list(queries.values())),
                  "WSL 仅为查询结果，不证明发行版内 Linux 构建工具可用", **queries)


def _configured_path(explicit: str | os.PathLike[str] | None, *variables: str) -> Path | None:
    if explicit is not None:
        return Path(explicit)
    for name in variables:
        value = os.environ.get(name)
        if value:
            return Path(value)
    return None


def check_host(
    *, sdk: str | os.PathLike[str] | None = None,
    ndk: str | os.PathLike[str] | None = None,
    lock: str | os.PathLike[str] | None = None,
) -> dict[str, object]:
    """检查实际平台与本机工具；不通过 WSL、远端或安装动作补齐缺失项。"""
    requirements = load_lock(lock) if lock is not None else DEFAULT_REQUIREMENTS.copy()
    system, machine = platform.system(), platform.machine()
    sdk_path = _configured_path(sdk, "ANDROID_SDK_ROOT", "ANDROID_HOME")
    ndk_path = _configured_path(ndk, "ANDROID_NDK_ROOT", "ANDROID_NDK_HOME", "NDK_HOME")
    if ndk_path is None and sdk_path is not None:
        ndk_path = sdk_path / "ndk" / requirements["ndk_version"]
    java_home = _configured_path(None, "JAVA_HOME")
    java_bin = java_home / "bin" if java_home is not None else None
    native_platform = system == "Linux" and machine.casefold() in ("x86_64", "amd64")
    checks = {
        "native_platform": _check("ready" if native_platform else "mismatch",
                                  "原生构建仅支持实际 Linux x86_64 主机",
                                  required="Linux x86_64", actual=f"{system} {machine}"),
        "git": _version_check("git", _command("git", system), ["--version"]),
        "make": _version_check("make", _command("make", system), ["--version"]),
        "java": _version_check("java", _command("java", system, java_bin, required=True),
                               ["-version"], requirements["java_major"]),
        "javac": _version_check("javac", _command("javac", system, java_bin, required=True),
                                ["-version"], requirements["java_major"]),
        "sdk": _path_check(sdk_path, "Android SDK", directory=True),
    }
    # 空的 platforms/android-N 目录不算已安装的编译平台，必须有 android.jar。
    jar = sdk_path / "platforms" / f"android-{requirements['compile_sdk']}" / "android.jar" if sdk_path is not None else None
    checks["compile_sdk"] = _path_check(jar, "compile SDK android.jar")
    checks["compile_sdk"]["required"] = requirements["compile_sdk"]
    checks["ndk"] = _ndk_check(ndk_path, requirements["ndk_version"])
    host_tag = _ndk_host_tag(system, machine)
    if host_tag is None:
        checks["ndk_clang"] = _check("mismatch", "没有当前平台的已知 NDK 本机工具路径；不尝试其他架构")
    elif ndk_path is None:
        checks["ndk_clang"] = _check("missing", "未配置 NDK 路径；不以 PATH clang 冒充 NDK clang")
    else:
        clang = ndk_path / "toolchains" / "llvm" / "prebuilt" / host_tag / "bin" / _binary("clang", system)
        checks["ndk_clang"] = _version_check("clang", str(clang), ["--version"])
    cmake_bin = sdk_path / "cmake" / requirements["cmake_version"] / "bin" if sdk_path is not None else None
    checks["cmake"] = _version_check("cmake", _command("cmake", system, cmake_bin),
                                    ["--version"], requirements["cmake_version"])
    adb_bin = sdk_path / "platform-tools" if sdk_path is not None else None
    adb = _command("adb", system, adb_bin)
    checks["adb"] = _version_check("adb", adb, ["version"])
    checks["adb_devices"] = _adb_devices_check(adb)
    if system == "Windows":
        checks["wsl"] = _wsl_check(_command("wsl", system))
    return {
        "schema": 1,
        "host": {"system": system, "machine": machine},
        "requirements": {
            **requirements, "locked": lock is not None,
            "source": "lock" if lock is not None else "candidate_defaults",
            "notice": "使用显式版本锁" if lock is not None else "未锁定：这些版本只是候选要求，不代表本机已安装",
        },
        "checks": checks,
        "capabilities": {
            "native_build": _capability(checks, ["native_platform", "git", "make", "ndk", "ndk_clang"]),
            "android_build": _capability(checks, ["java", "javac", "sdk", "compile_sdk", "cmake"]),
            "device_access": _capability(checks, ["adb", "adb_devices"]),
        },
    }


def main(argv: list[str] | None = None) -> int:
    """生成 UTF-8 JSON 报告，仅写入用户指定的报告位置。"""
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--report", type=Path, required=True, help="报告 JSON 路径")
    parser.add_argument("--sdk", type=Path, help="Android SDK 根目录")
    parser.add_argument("--ndk", type=Path, help="NDK 根目录")
    parser.add_argument("--lock", type=Path, help="schema-1 工具链版本锁")
    args = parser.parse_args(argv)
    try:
        report = check_host(sdk=args.sdk, ndk=args.ndk, lock=args.lock)
    except HostCheckError as exc:
        print(f"主机检查失败：{exc}", file=sys.stderr)
        return 2
    try:
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    except (OSError, UnicodeError):
        print("无法写入指定的主机检查报告", file=sys.stderr)
        return 2
    return 0 if all(item["status"] == "ready" for item in report["capabilities"].values()) else 1


if __name__ == "__main__":
    raise SystemExit(main())
