"""主机检查的离线回归测试：使用临时 SDK 和 mock，绝不执行真实主机命令。

运行：python -B -m unittest discover -s tests/host -p test_check_host.py -v
平台、环境、PATH 查找及 subprocess 均隔离；无需 Android SDK 或设备。
"""

from __future__ import annotations

import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from tools import check_host as host


class HostCheckTests(unittest.TestCase):
    def setUp(self) -> None:
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.sdk = self.root / "SDK with spaces"
        self.ndk = self.sdk / "ndk" / host.DEFAULT_NDK_VERSION
        self.path_bin = self.root / "PATH commands"
        self.unavailable: set[str] = set()
        for name in ("git", "make", "java", "javac", "cmake", "adb", "wsl", "clang"):
            for suffix in ("", ".exe"):
                self.put(self.path_bin / (name + suffix))
        self.make_sdk()
        self.start_patch(patch.dict(os.environ, {}, clear=True))
        self.system = self.start_patch(patch.object(host.platform, "system", return_value="Linux"))
        self.machine = self.start_patch(patch.object(host.platform, "machine", return_value="x86_64"))
        self.which = self.start_patch(patch.object(host.shutil, "which", side_effect=self.fake_which))
        self.responses = {
            ("git", "--version"): (0, b"git version 2.47.1.windows.1\n", b""),
            ("make", "--version"): (0, b"GNU Make 4.4.1\n", b""),
            ("java", "-version"): (0, b"", b'openjdk version "21.0.5" 2024-10-15\n'),
            ("javac", "-version"): (0, b"javac 21.0.5\n", b""),
            ("clang", "--version"): (0, b"Android (build 123) clang version 21.0.0\n", b""),
            ("cmake", "--version"): (0, b"cmake version 3.22.1\n", b""),
            ("adb", "version"): (0, b"Android Debug Bridge version 1.0.41\nVersion 36.0.0\n", b""),
            ("adb", "devices"): (0, b"List of devices attached\nSERIAL_PRIVATE_DEFAULT\tdevice\n\n", b""),
            ("wsl", "--status"): (0, "\ufeff默认版本: 2\r\n".encode("utf-16-le"), b""),
            ("wsl", "--list", "--quiet"): (0, "\ufeffUbuntu\r\nDebian\r\n".encode("utf-16-le"), b""),
        }
        self.runner = self.start_patch(patch.object(host.subprocess, "run", side_effect=self.fake_run))

    def start_patch(self, patcher):
        value = patcher.start()
        self.addCleanup(patcher.stop)
        return value

    def put(self, path: Path, content: str = "") -> Path:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content, encoding="utf-8")
        return path

    def make_sdk(self, system: str = "Linux", requirements=None) -> None:
        requirements = requirements or host.DEFAULT_REQUIREMENTS
        suffix = ".exe" if system == "Windows" else ""
        tag = {"Linux": "linux-x86_64", "Windows": "windows-x86_64", "Darwin": "darwin-x86_64"}.get(system)
        self.put(self.sdk / "platforms" / f"android-{requirements['compile_sdk']}" / "android.jar")
        self.put(self.sdk / "cmake" / requirements["cmake_version"] / "bin" / ("cmake" + suffix))
        self.put(self.sdk / "platform-tools" / ("adb" + suffix))
        ndk = self.sdk / "ndk" / requirements["ndk_version"]
        self.put(ndk / "source.properties", f"Pkg.Desc = Android NDK\nPkg.Revision = {requirements['ndk_version']}\n")
        if tag is not None:
            self.put(ndk / "toolchains" / "llvm" / "prebuilt" / tag / "bin" / ("clang" + suffix))

    def fake_which(self, name: str) -> str | None:
        if name.removesuffix(".exe") in self.unavailable:
            return None
        candidate = self.path_bin / name
        return str(candidate) if candidate.is_file() else None

    def fake_run(self, argv, **kwargs):
        # 所有探测共享这一断言：参数数组、有限超时、无 shell、原始 bytes。
        self.assertIsInstance(argv, list)
        self.assertTrue(all(isinstance(arg, str) for arg in argv))
        self.assertEqual(kwargs, {
            "stdin": subprocess.DEVNULL, "capture_output": True, "text": False,
            "shell": False, "check": False, "timeout": host.COMMAND_TIMEOUT,
        })
        if not Path(argv[0]).is_file():
            raise FileNotFoundError(argv[0])
        key = (Path(argv[0]).name.removesuffix(".exe"), *argv[1:])
        self.assertIn(key, self.responses, "出现未批准的探测命令")
        result = self.responses[key]
        if isinstance(result, BaseException):
            raise result
        code, stdout, stderr = result
        return subprocess.CompletedProcess(argv, code, stdout, stderr)

    def report(self, **kwargs):
        return host.check_host(sdk=self.sdk, **kwargs)

    def test_linux_ready_and_candidates_are_not_a_lock(self):
        report = self.report()
        self.assertEqual(report["schema"], 1)
        self.assertEqual(report["host"], {"system": "Linux", "machine": "x86_64"})
        self.assertFalse(report["requirements"]["locked"])
        self.assertEqual(report["requirements"]["source"], "candidate_defaults")
        self.assertIn("未锁定", report["requirements"]["notice"])
        for key, value in host.DEFAULT_REQUIREMENTS.items():
            self.assertEqual(report["requirements"][key], value)
        for capability in report["capabilities"].values():
            self.assertEqual(capability["status"], "ready")
            self.assertEqual(capability["blocked_by"], [])
        self.assertNotIn("wsl", report["checks"])
        self.assertEqual(report["checks"]["java"]["major"], 21)
        self.assertNotIn("SERIAL_PRIVATE", json.dumps(report))
        self.assertEqual(report["checks"]["ndk_clang"]["command"], [
            str(self.ndk / "toolchains/llvm/prebuilt/linux-x86_64/bin/clang"), "--version",
        ])

    def test_capabilities_do_not_imply_each_other(self):
        self.responses[("java", "-version")] = (0, b"", b'openjdk version "17.0.12"\n')
        self.responses[("adb", "devices")] = (0, b"List of devices attached\nSECRET\tunauthorized\n", b"")
        report = self.report()
        self.assertEqual(report["capabilities"]["native_build"]["status"], "ready")
        self.assertEqual(report["capabilities"]["android_build"]["status"], "mismatch")
        self.assertEqual(report["capabilities"]["device_access"]["status"], "missing")

    def test_android_and_device_do_not_require_native_tools(self):
        self.unavailable.update(("git", "make"))
        (self.ndk / "source.properties").unlink()
        report = self.report()
        self.assertEqual(report["capabilities"]["native_build"]["status"], "missing")
        self.assertEqual(report["capabilities"]["android_build"]["status"], "ready")
        self.assertEqual(report["capabilities"]["device_access"]["status"], "ready")

    def test_windows_jdk_and_wsl_never_mean_native_linux_ready(self):
        self.system.return_value = "Windows"
        self.machine.return_value = "AMD64"
        self.make_sdk("Windows")
        report = self.report()
        checks = report["checks"]
        self.assertEqual(report["capabilities"]["native_build"]["status"], "mismatch")
        self.assertEqual(report["capabilities"]["native_build"]["blocked_by"], ["native_platform"])
        self.assertEqual(report["capabilities"]["android_build"]["status"], "ready")
        self.assertEqual(checks["wsl"]["status"], "ready")
        self.assertEqual(checks["wsl"]["status_query"]["stdout"], "默认版本: 2")
        self.assertEqual(checks["wsl"]["list_query"]["distributions"], ["Ubuntu", "Debian"])
        self.assertNotIn("\x00", checks["wsl"]["list_query"]["stdout"])
        self.assertIn("windows-x86_64", checks["ndk_clang"]["command"][0])
        wsl_args = [call.args[0][1:] for call in self.runner.call_args_list if Path(call.args[0][0]).name == "wsl.exe"]
        self.assertEqual(wsl_args, [["--status"], ["--list", "--quiet"]])

    def test_platform_and_architecture_boundaries(self):
        for system, machine, expected in (
            ("Linux", "AMD64", "ready"), ("Linux", "aarch64", "mismatch"),
            ("Darwin", "x86_64", "mismatch"), ("Darwin", "arm64", "mismatch"),
            ("Windows", "ARM64", "mismatch"), ("FreeBSD", "x86_64", "mismatch"),
        ):
            with self.subTest(system=system, machine=machine):
                self.system.return_value = system
                self.machine.return_value = machine
                self.make_sdk(system)
                self.runner.reset_mock()
                report = self.report()
                self.assertEqual(report["capabilities"]["native_build"]["status"], expected)
                self.assertEqual("wsl" in report["checks"], system == "Windows")
                if system in ("FreeBSD", "Windows") or (system == "Linux" and machine == "aarch64"):
                    self.assertEqual(report["checks"]["ndk_clang"]["status"], "mismatch")
                    self.assertFalse(any(Path(call.args[0][0]).stem == "clang" for call in self.runner.call_args_list))

    def test_missing_commands_and_unconfigured_paths(self):
        self.unavailable.update(("git", "make", "java", "javac", "cmake", "adb", "clang"))
        report = host.check_host()
        for name in ("git", "make", "java", "javac", "sdk", "compile_sdk", "ndk", "ndk_clang", "cmake", "adb", "adb_devices"):
            self.assertEqual(report["checks"][name]["status"], "missing", name)
        self.assertTrue(all(item["status"] == "missing" for item in report["capabilities"].values()))
        self.runner.assert_not_called()

    def test_jre_is_not_a_jdk(self):
        self.unavailable.add("javac")
        report = self.report()
        self.assertEqual(report["checks"]["java"]["status"], "ready")
        self.assertEqual(report["checks"]["javac"]["status"], "missing")
        self.assertEqual(report["capabilities"]["android_build"]["blocked_by"], ["javac"])

    def test_java_home_is_authoritative(self):
        home = self.root / "selected JDK"
        os.environ["JAVA_HOME"] = str(home)
        self.put(home / "bin/java")
        report = self.report()
        self.assertEqual(report["checks"]["java"]["command"][0], str(home / "bin/java"))
        self.assertEqual(report["checks"]["javac"]["status"], "missing")
        self.assertEqual(report["checks"]["javac"]["command"][0], str(home / "bin/javac"))

    def test_command_errors_are_reported_without_raw_output(self):
        cases = (
            (FileNotFoundError("PRIVATE_DIAGNOSTIC"), "missing"),
            (PermissionError("PRIVATE_DIAGNOSTIC"), "error"),
            (OSError("PRIVATE_DIAGNOSTIC"), "error"),
            (subprocess.TimeoutExpired(["git"], 15, output=b"PRIVATE_DIAGNOSTIC", stderr=b"PRIVATE_DIAGNOSTIC"), "error"),
            ((2, b"PRIVATE_DIAGNOSTIC", b"PRIVATE_DIAGNOSTIC"), "error"),
            ((-9, b"", b"PRIVATE_DIAGNOSTIC"), "error"),
            ((0, b"unrecognized PRIVATE_DIAGNOSTIC", b""), "error"),
        )
        for response, expected in cases:
            with self.subTest(response=response):
                self.responses[("git", "--version")] = response
                report = self.report()
                self.assertEqual(report["checks"]["git"]["status"], expected)
                self.assertEqual(report["capabilities"]["native_build"]["status"], expected)
                self.assertNotIn("PRIVATE_DIAGNOSTIC", json.dumps(report))
                self.assertEqual(report["capabilities"]["android_build"]["status"], "ready")

    def test_version_parsing(self):
        for tool, text, expected in (
            ("git", "git version 2.47.1.windows.1", "2.47.1.windows.1"),
            ("make", "GNU Make 4.4.1", "4.4.1"),
            ("java", 'openjdk version "21.0.5" 2024-10-15', "21.0.5"),
            ("java", 'java version "1.8.0_402"', "1.8.0_402"),
            ("java", "openjdk 21-ea 2023-09-19", "21-ea"),
            ("javac", "javac 21.0.5", "21.0.5"),
            ("clang", "Android (r123) clang version 21.0.0", "21.0.0"),
            ("clang", "Apple clang version 16.0.0", "16.0.0"),
            ("cmake", "cmake version 3.22.1", "3.22.1"),
            ("adb", "Android Debug Bridge version 1.0.41", "1.0.41"),
        ):
            with self.subTest(tool=tool, text=text):
                self.assertEqual(host.parse_version(tool, text), expected)
        for tool in ("java", "javac", "cmake", "clang", "git", "make", "adb"):
            self.assertIsNone(host.parse_version(tool, "error 21.0.5"))
        for version, expected in (("1.8.0_402", 8), ("21.0.5", 21), ("21-ea", 21), ("bad", None)):
            self.assertEqual(host.java_major(version), expected)

    def test_tool_version_mismatches(self):
        cases = (
            (("java", "-version"), (0, b"", b'java version "1.8.0_402"'), 21),
            (("javac", "-version"), (0, b"javac 22.0.1", b""), 21),
            (("cmake", "--version"), (0, b"cmake version 3.22.10", b""), "3.22.1"),
        )
        for key, response, expected in cases:
            with self.subTest(tool=key[0]), patch.dict(self.responses, {key: response}):
                report = self.report()
                self.assertEqual(report["checks"][key[0]]["status"], "mismatch")
                self.assertEqual(report["checks"][key[0]]["required"], expected)
                self.assertEqual(report["capabilities"]["android_build"]["status"], "mismatch")

    def test_cmake_package_revision_accepts_build_suffix(self):
        self.responses[("cmake", "--version")] = (0, b"cmake version 3.22.1-g37088a8", b"")
        report = self.report()
        self.assertEqual(report["checks"]["cmake"]["status"], "ready")
        self.assertEqual(report["checks"]["cmake"]["version"], "3.22.1-g37088a8")
        self.assertEqual(report["capabilities"]["android_build"]["status"], "ready")

    def test_lock_versions_override_candidates(self):
        requirements = {"java_major": 17, "compile_sdk": 36, "ndk_version": "28.1.13356709", "cmake_version": "3.30.5"}
        lock = self.put(self.root / "toolchain.lock.json", json.dumps({"schema": 1, **requirements}))
        self.make_sdk(requirements=requirements)
        self.responses[("java", "-version")] = (0, b"", b'openjdk version "17.0.12"')
        self.responses[("javac", "-version")] = (0, b"javac 17.0.12", b"")
        self.responses[("cmake", "--version")] = (0, b"cmake version 3.30.5", b"")
        report = self.report(lock=lock)
        self.assertTrue(report["requirements"]["locked"])
        self.assertEqual(report["requirements"]["source"], "lock")
        for key, value in requirements.items():
            self.assertEqual(report["requirements"][key], value)
        self.assertTrue(all(item["status"] == "ready" for item in report["capabilities"].values()))
        self.assertEqual(report["checks"]["ndk"]["version"], requirements["ndk_version"])
        self.assertEqual(report["checks"]["compile_sdk"]["required"], 36)
        self.assertEqual(host.DEFAULT_JAVA_MAJOR, 21)

    def test_invalid_locks_fail_before_probing(self):
        valid = {"schema": 1, **host.DEFAULT_REQUIREMENTS}
        invalid = [
            [], {**valid, "schema": True}, {**valid, "schema": 2},
            {**valid, "java_major": "21"}, {**valid, "java_major": True},
            {**valid, "compile_sdk": 0}, {**valid, "compile_sdk": 37.0},
            {**valid, "ndk_version": "../29.0.14206865"},
            {**valid, "cmake_version": "3.22"}, {**valid, "extra": 1},
            {key: value for key, value in valid.items() if key != "java_major"},
        ]
        raw_invalid = [json.dumps(value) for value in invalid] + [
            "not json", json.dumps(valid).replace('"schema": 1', '"schema": 1, "schema": 1'),
        ]
        for text in raw_invalid:
            with self.subTest(text=text):
                lock = self.put(self.root / "invalid.json", text)
                with self.assertRaises(host.HostCheckError):
                    self.report(lock=lock)
        with self.assertRaises(host.HostCheckError):
            self.report(lock=self.root / "absent.json")
        self.runner.assert_not_called()

    def test_ndk_metadata_missing_invalid_and_mismatched(self):
        properties = self.ndk / "source.properties"
        for content, expected in (
            (None, "missing"), (b"Pkg.Desc = NDK\n", "error"), (b"\xff", "error"),
            (b"Pkg.Revision = 29.invalid\n", "error"),
            (b"Pkg.Revision = 29.0.14206865\nPkg.Revision = 29.0.14206865\n", "error"),
            (b"Pkg.Revision = 28.1.13356709\n", "mismatch"),
        ):
            with self.subTest(content=content):
                if content is None:
                    properties.unlink()
                else:
                    properties.write_bytes(content)
                report = self.report()
                self.assertEqual(report["checks"]["ndk"]["status"], expected)
                self.assertEqual(report["capabilities"]["native_build"]["status"], expected)

    def test_path_clang_cannot_replace_missing_ndk_clang(self):
        clang = self.ndk / "toolchains/llvm/prebuilt/linux-x86_64/bin/clang"
        clang.unlink()
        report = self.report()
        self.assertEqual(report["checks"]["ndk_clang"]["status"], "missing")
        self.assertEqual(report["checks"]["ndk_clang"]["command"][0], str(clang))
        self.assertEqual(report["capabilities"]["native_build"]["blocked_by"], ["ndk_clang"])
        self.assertNotIn("clang", [call.args[0] for call in self.which.call_args_list])

    def test_sdk_requires_exact_compile_platform_jar_without_scanning(self):
        jar = self.sdk / "platforms/android-37/android.jar"
        jar.unlink()
        self.put(self.sdk / "platforms/android-36/android.jar")
        with patch.object(Path, "iterdir", side_effect=AssertionError("禁止枚举目录")), \
             patch.object(Path, "glob", side_effect=AssertionError("禁止 glob")), \
             patch.object(Path, "rglob", side_effect=AssertionError("禁止递归扫描")), \
             patch.object(os, "walk", side_effect=AssertionError("禁止扫描磁盘")):
            report = self.report()
        self.assertEqual(report["checks"]["sdk"]["status"], "ready")
        self.assertEqual(report["checks"]["compile_sdk"]["status"], "missing")
        self.assertEqual(report["checks"]["compile_sdk"]["path"], str(jar))
        self.assertEqual(report["capabilities"]["android_build"]["blocked_by"], ["compile_sdk"])

    def test_sdk_tools_prefer_exact_sdk_paths_and_can_use_path(self):
        report = self.report()
        cmake = self.sdk / "cmake/3.22.1/bin/cmake"
        adb = self.sdk / "platform-tools/adb"
        self.assertEqual(report["checks"]["cmake"]["command"][0], str(cmake))
        self.assertEqual(report["checks"]["adb"]["command"][0], str(adb))
        cmake.unlink()
        adb.unlink()
        report = self.report()
        self.assertEqual(report["checks"]["cmake"]["command"][0], str(self.path_bin / "cmake"))
        self.assertEqual(report["checks"]["adb"]["command"][0], str(self.path_bin / "adb"))

    def test_explicit_and_environment_paths_have_deterministic_precedence(self):
        os.environ.update({"ANDROID_SDK_ROOT": str(self.sdk), "ANDROID_HOME": str(self.root / "other SDK")})
        report = host.check_host()
        self.assertEqual(report["checks"]["sdk"]["path"], str(self.sdk))
        explicit = self.root / "explicit absent SDK"
        report = host.check_host(sdk=explicit)
        self.assertEqual(report["checks"]["sdk"]["path"], str(explicit))
        self.assertEqual(report["checks"]["sdk"]["status"], "missing")
        del os.environ["ANDROID_SDK_ROOT"]
        self.assertEqual(host.check_host()["checks"]["sdk"]["path"], os.environ["ANDROID_HOME"])
        for variable in ("NDK_HOME", "ANDROID_NDK_HOME", "ANDROID_NDK_ROOT"):
            path = self.root / variable
            os.environ[variable] = str(path)
            self.assertEqual(self.report()["checks"]["ndk"]["path"], str(path))
        self.assertEqual(self.report(ndk=self.ndk)["checks"]["ndk"]["status"], "ready")

    def test_invalid_sdk_path_is_an_error(self):
        sdk_file = self.put(self.root / "not a directory")
        report = host.check_host(sdk=sdk_file)
        self.assertEqual(report["checks"]["sdk"]["status"], "error")
        self.assertEqual(report["capabilities"]["android_build"]["status"], "error")

    def test_adb_authorization_and_counts_only(self):
        header = "List of devices attached\n"
        cases = (
            (header, "missing", (0, 0, 0, 0, 0)),
            (header + "SERIAL_PRIVATE_A\tunauthorized\n", "missing", (1, 0, 1, 0, 0)),
            (header + "SERIAL_PRIVATE_A\toffline\n", "missing", (1, 0, 0, 1, 0)),
            (header + "SERIAL_PRIVATE_A\tno permissions (udev)\n", "missing", (1, 0, 0, 0, 1)),
            (header + "SERIAL_PRIVATE_A\tdevice\n", "ready", (1, 1, 0, 0, 0)),
            (header + "SERIAL_PRIVATE_A\tdevice\nSERIAL_PRIVATE_B\tunauthorized\nSERIAL_PRIVATE_C\toffline\nSERIAL_PRIVATE_D\trecovery\n", "ready", (4, 1, 1, 1, 1)),
            ("SERIAL_PRIVATE_A\tdevice\n", "error", (0, 0, 0, 0, 0)),
            (header + "SERIAL_PRIVATE_MALFORMED\n", "error", (0, 0, 0, 0, 0)),
        )
        for output, expected, counts in cases:
            with self.subTest(output=output):
                self.responses[("adb", "devices")] = (0, output.encode(), b"SERIAL_PRIVATE_STDERR")
                report = self.report()
                check = report["checks"]["adb_devices"]
                self.assertEqual(check["status"], expected)
                self.assertEqual(check["counts"], dict(zip(("total", "authorized", "unauthorized", "offline", "other"), counts)))
                self.assertEqual(report["capabilities"]["device_access"]["status"], expected)
                self.assertNotIn("SERIAL_PRIVATE", json.dumps(report))

    def test_adb_errors_never_export_device_output(self):
        secret = b"List of devices attached\nSERIAL_PRIVATE_A\tdevice\n"
        for response in (
            (1, secret, secret),
            subprocess.TimeoutExpired(["adb", "devices"], 15, output=secret, stderr=secret),
            PermissionError("SERIAL_PRIVATE_A"),
        ):
            with self.subTest(response=response):
                self.responses[("adb", "devices")] = response
                report = self.report()
                self.assertEqual(report["capabilities"]["device_access"]["status"], "error")
                self.assertEqual(report["checks"]["adb_devices"]["counts"]["authorized"], 0)
                self.assertNotIn("SERIAL_PRIVATE", json.dumps(report))

    def test_wsl_errors_decode_bytes_but_do_not_change_native_capability(self):
        self.system.return_value = "Windows"
        self.machine.return_value = "AMD64"
        self.make_sdk("Windows")
        cases = (
            ({("wsl", "--list", "--quiet"): (0, b"", b"")}, "missing"),
            ({("wsl", "--status"): (1, b"", "虚拟化不可用".encode("utf-16-le"))}, "error"),
            ({("wsl", "--status"): (0, b"\xff", b"")}, "error"),
            ({("wsl", "--status"): subprocess.TimeoutExpired(["wsl", "--status"], 15)}, "error"),
        )
        for responses, expected in cases:
            with self.subTest(responses=responses), patch.dict(self.responses, responses):
                report = self.report()
                wsl = report["checks"]["wsl"]
                self.assertEqual(wsl["status"], expected)
                self.assertEqual(report["capabilities"]["native_build"]["status"], "mismatch")
                if wsl["status_query"].get("returncode") == 1:
                    self.assertEqual(wsl["status_query"]["stderr"], "虚拟化不可用")
        self.unavailable.add("wsl")
        self.assertEqual(self.report()["checks"]["wsl"]["status"], "missing")

    def test_cli_report_lock_and_success_exit(self):
        lock = self.put(self.root / "toolchain.lock.json", json.dumps({"schema": 1, **host.DEFAULT_REQUIREMENTS}))
        report_path = self.root / "reports/host.json"
        code = host.main(["--report", str(report_path), "--sdk", str(self.sdk), "--ndk", str(self.ndk), "--lock", str(lock)])
        self.assertEqual(code, 0)
        report = json.loads(report_path.read_text(encoding="utf-8"))
        self.assertEqual(report["schema"], 1)
        self.assertTrue(report["requirements"]["locked"])
        self.assertNotIn("SERIAL_PRIVATE", report_path.read_text(encoding="utf-8"))

    def test_cli_incomplete_host_still_writes_report(self):
        self.unavailable.add("git")
        report_path = self.root / "host.json"
        self.assertEqual(host.main(["--report", str(report_path), "--sdk", str(self.sdk)]), 1)
        self.assertEqual(json.loads(report_path.read_text(encoding="utf-8"))["checks"]["git"]["status"], "missing")

    def test_cli_invalid_lock_does_not_probe_or_write(self):
        report_path = self.root / "host.json"
        with patch("sys.stderr", new=io.StringIO()):
            self.assertEqual(host.main(["--report", str(report_path), "--lock", str(self.root / "absent.json")]), 2)
        self.runner.assert_not_called()
        self.assertFalse(report_path.exists())

    def test_cli_requires_report_and_handles_write_errors(self):
        with patch("sys.stderr", new=io.StringIO()), self.assertRaises(SystemExit) as error:
            host.main([])
        self.assertEqual(error.exception.code, 2)
        self.runner.assert_not_called()
        with patch("sys.stderr", new=io.StringIO()):
            self.assertEqual(host.main(["--report", str(self.root), "--sdk", str(self.sdk)]), 2)


if __name__ == "__main__":
    unittest.main()
