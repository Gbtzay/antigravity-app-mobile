import json
import pathlib
import sys
import unittest


ROOT = pathlib.Path(__file__).resolve().parents[2]
LOCK = ROOT / "config" / "client-runtime.lock.json"
BASE_LOCK = ROOT / "config" / "rootfs.lock.json"

sys.path.insert(0, str(ROOT))
from tools.runtime.build_rootfs import load_lock  # noqa: E402
from tools.runtime.resolve_client_runtime import build_lock  # noqa: E402


class ClientRuntimeLockTests(unittest.TestCase):
    def test_client_runtime_lock_is_a_verified_full_profile(self):
        self.assertTrue(LOCK.is_file(), LOCK)
        lock = json.loads(LOCK.read_text(encoding="utf-8"))
        self.assertEqual(lock["profile"], "client-runtime")
        self.assertEqual(lock["base_profile"], "debian-bookworm-20250101-x11")
        self.assertEqual(lock["status"], "ready")
        self.assertEqual(lock["architecture"], "arm64")
        self.assertGreaterEqual(len(lock["packages"]), 100)
        self.assertEqual(load_lock(LOCK)["profile"], "client-runtime")

    def test_client_runtime_lock_contains_client_entrypoint_dependencies(self):
        lock = json.loads(LOCK.read_text(encoding="utf-8"))
        names = {package["name"] for package in lock["packages"]}
        for package in (
            "libgtk-3-0",
            "libglib2.0-0",
            "libnss3",
            "libdbus-1-3",
            "libasound2",
            "locales",
        ):
            self.assertIn(package, names)

        required_paths = set(lock["required_paths"])
        for path in (
            "usr/lib/aarch64-linux-gnu/libgtk-3.so.0",
            "usr/lib/aarch64-linux-gnu/libnss3.so",
            "lib/aarch64-linux-gnu/libdbus-1.so.3",
            "usr/lib/aarch64-linux-gnu/libasound.so.2",
        ):
            self.assertIn(path, required_paths)

    def test_client_runtime_avoids_systemd_for_the_desktop_gsettings_backend(self):
        lock = json.loads(LOCK.read_text(encoding="utf-8"))
        names = {package["name"] for package in lock["packages"]}
        self.assertIn("gconf-gsettings-backend", names)
        self.assertNotIn("dconf-gsettings-backend", names)
        self.assertNotIn("systemd", names)

    def test_client_runtime_size_report_matches_package_records(self):
        lock = json.loads(LOCK.read_text(encoding="utf-8"))
        base = json.loads(BASE_LOCK.read_text(encoding="utf-8"))
        base_names = {package["name"] for package in base["packages"]}
        package_bytes = sum(package["bytes"] for package in lock["packages"])
        new_package_bytes = sum(
            package["bytes"]
            for package in lock["packages"]
            if package["name"] not in base_names
        )
        indexes = [
            ROOT / "out" / "runtime" / "metadata" / "indexes" / "Packages-arm64.xz",
            ROOT / "out" / "runtime" / "metadata" / "indexes" / "Packages-all.xz",
        ]
        from tools.runtime.resolve_client_runtime import (  # noqa: E402
            _package_table,
            _resolve_names,
            CLIENT_ROOTS,
        )
        package_table = _package_table(indexes)
        resolved_names = set(_resolve_names(CLIENT_ROOTS, package_table))
        new_installed_bytes = sum(
            int(package_table[name].get("Installed-Size", "0")) * 1024
            for name in resolved_names - base_names
        )
        self.assertEqual(
            lock["size_report"]["download_bytes"],
            package_bytes,
        )
        self.assertEqual(
            lock["size_report"]["new_download_bytes"],
            new_package_bytes,
        )
        self.assertEqual(
            lock["size_report"]["new_installed_bytes"],
            new_installed_bytes,
        )
        self.assertGreater(lock["size_report"]["download_bytes"], 50 * 1024 * 1024)
        self.assertGreater(
            lock["size_report"]["new_download_bytes"],
            50 * 1024 * 1024,
        )
        self.assertGreater(
            lock["size_report"]["new_installed_bytes"],
            200 * 1024 * 1024,
        )
        self.assertGreater(lock["size_report"]["installed_bytes"], 200 * 1024 * 1024)

    def test_resolver_output_is_deterministic(self):
        indexes = [
            ROOT / "out" / "runtime" / "metadata" / "indexes" / "Packages-arm64.xz",
            ROOT / "out" / "runtime" / "metadata" / "indexes" / "Packages-all.xz",
        ]
        generated = ROOT / "out" / "test-client-runtime.lock.json"
        try:
            first = build_lock(BASE_LOCK, indexes, generated)
            second = build_lock(BASE_LOCK, indexes, generated)
        finally:
            generated.unlink(missing_ok=True)
        self.assertEqual(first, second)


if __name__ == "__main__":
    unittest.main()
