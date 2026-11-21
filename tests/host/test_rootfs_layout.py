import json
import pathlib
import subprocess
import sys
import tempfile
import unittest


ROOT = pathlib.Path(__file__).resolve().parents[2]
LOCK = ROOT / "config" / "rootfs.lock.json"
BUILDER = ROOT / "tools" / "runtime" / "build_rootfs.py"
WRAPPER = ROOT / "tools" / "runtime" / "build_rootfs.sh"
PROBE = ROOT / "runtime" / "guest" / "probe-runtime.sh"
START = ROOT / "runtime" / "guest" / "start-session.sh"

sys.path.insert(0, str(ROOT))
from tools.runtime.build_rootfs import load_lock  # noqa: E402


class RootfsLayoutTests(unittest.TestCase):
    def test_lock_records_verified_arm64_closure(self):
        lock = json.loads(LOCK.read_text(encoding="utf-8"))
        self.assertEqual(lock["schema"], 1)
        self.assertEqual(lock["status"], "ready")
        self.assertEqual(lock["architecture"], "arm64")
        self.assertEqual(len(lock["packages"]), 58)
        self.assertIn("usr/share/X11/xkb/rules/evdev", lock["required_paths"])
        self.assertIn("usr/bin/xterm", lock["required_paths"])
        self.assertIn("usr/lib/locale/C.utf8/LC_CTYPE", lock["required_paths"])
        self.assertEqual(len(lock["source"]["package_indexes"]), 2)
        self.assertEqual(len(lock["source"]["release_index_sha256"]), 64)
        self.assertEqual(load_lock(LOCK)["status"], "ready")

    def test_builder_fails_before_creating_output_for_recipe_lock(self):
        with tempfile.TemporaryDirectory() as temporary:
            recipe_lock = pathlib.Path(temporary) / "recipe-only.json"
            lock = json.loads(LOCK.read_text(encoding="utf-8"))
            lock["status"] = "recipe-only"
            lock["packages"] = []
            lock["source"]["base_url"] = None
            lock["source"]["release_index"] = None
            lock["source"]["release_index_sha256"] = None
            lock["source"]["package_indexes"] = []
            recipe_lock.write_text(
                json.dumps(lock),
                encoding="utf-8",
            )
            output = pathlib.Path(temporary) / "rootfs"
            result = subprocess.run(
                [
                    sys.executable,
                    "-B",
                    str(BUILDER),
                    "--lock",
                    str(recipe_lock),
                    "--output",
                    str(output),
                ],
                cwd=ROOT,
                text=True,
                capture_output=True,
            )
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("not buildable", result.stdout)
            self.assertFalse(output.exists())

    def test_builder_has_no_shell_or_destructive_recursive_cleanup(self):
        content = BUILDER.read_text(encoding="utf-8")
        self.assertIn('["dpkg-deb", "--extract"', content)
        self.assertIn("subprocess.run(", content)
        self.assertNotIn("shell=True", content)
        self.assertNotIn("rm -rf", content)
        self.assertNotIn("os.system(", content)

    def test_guest_scripts_require_host_supplied_context(self):
        for script in (PROBE, START):
            content = script.read_text(encoding="utf-8")
            self.assertTrue(content.startswith("#!/usr/bin/env sh"), script)
            self.assertIn("set -eu", content)
            self.assertNotIn("/home/antigravity", content)
            self.assertNotIn("G:/", content)
            self.assertNotIn("C:/", content)

    def test_layout_keeps_guest_data_outside_rootfs(self):
        lock = json.loads(LOCK.read_text(encoding="utf-8"))
        layout = lock["layout"]
        self.assertNotEqual(layout["rootfs"], layout["home"])
        self.assertNotEqual(layout["rootfs"], layout["projects"])
        self.assertNotEqual(layout["rootfs"], layout["runtime"])
        self.assertNotEqual(layout["home"], layout["projects"])
        self.assertIn("bin/sh", lock["required_paths"])


if __name__ == "__main__":
    unittest.main()
