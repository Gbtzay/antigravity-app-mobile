import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
NATIVE_TOOLS = ROOT / "tools" / "native"


class NativeToolingTests(unittest.TestCase):
    def test_runtime_builder_is_pinned_and_non_destructive(self):
        script = NATIVE_TOOLS / "build_runtime.sh"
        self.assertTrue(script.is_file(), "native runtime builder is missing")
        text = script.read_text(encoding="utf-8")
        for required in (
            "29.0.14206865",
            "4abbbcdc842f3d4879206e9695d52709603e52dd68d3c1fff04b3b5e7a308ecf",
            "7266fb3e8516535682f5a9c8f3a7e70f6506eddb",
            "7f0bd7e25dbdd146265aff7c6a890029e374622d",
            "dc46c40b9f46bb34dd97fe41f548b0e8b247b77a918576733c528e83abd854dd",
            "--output",
        ):
            self.assertIn(required, text)
        self.assertNotIn("rm -rf", text)

    def test_elf_validator_fails_closed_on_missing_artifacts(self):
        validator = NATIVE_TOOLS / "verify_elf.py"
        self.assertTrue(validator.is_file(), "ELF validator is missing")
        with tempfile.TemporaryDirectory() as temp:
            artifact = Path(temp) / "artifact"
            (artifact / "runtime" / "arm64-v8a").mkdir(parents=True)
            (artifact / "build").mkdir()
            result = subprocess.run(
                [
                    sys.executable,
                    str(validator),
                    "--artifact",
                    str(artifact),
                    "--ndk",
                    str(Path(temp) / "ndk"),
                    "--proot",
                    "test",
                    "--shmem",
                    "test",
                    "--ndk-archive-sha",
                    "test",
                ],
                text=True,
                capture_output=True,
                check=False,
            )
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("unexpected native artifact set", result.stderr + result.stdout)

    def test_manifest_schema_is_json_when_present(self):
        manifest = ROOT / "out" / "native" / "manifest.json"
        if not manifest.is_file():
            self.skipTest("native build has not been run in this checkout")
        data = json.loads(manifest.read_text(encoding="utf-8"))
        self.assertEqual(data["schema"], 1)
        self.assertEqual(data["status"], "cross-compiled and statically verified; Android execution not tested")
        self.assertEqual(
            set(data["artifacts"]),
            {
                "libproot.so",
                "libproot-loader.so",
                "libproot-loader32.so",
                "libtalloc.so",
                "libandroid-shmem.so",
            },
        )

    def test_manifest_collector_preserves_static_status(self):
        runtime = ROOT / "out" / "native" / "runtime"
        if not runtime.is_dir():
            self.skipTest("native build has not been run in this checkout")
        with tempfile.TemporaryDirectory() as temp:
            output = Path(temp) / "manifest.json"
            result = subprocess.run(
                [
                    sys.executable,
                    str(NATIVE_TOOLS / "collect_manifest.py"),
                    "--runtime",
                    str(runtime),
                    "--output",
                    str(output),
                ],
                text=True,
                capture_output=True,
                check=False,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            data = json.loads(output.read_text(encoding="utf-8"))
            self.assertEqual(
                data["status"],
                "cross-compiled and statically verified; Android execution not tested",
            )
            self.assertFalse(data["collection"]["device_execution_tested"])
            self.assertEqual(
                set(data["collection"]["runtime"]),
                {
                    "arm64-v8a/libproot.so",
                    "arm64-v8a/libproot-loader.so",
                    "arm64-v8a/libproot-loader32.so",
                    "arm64-v8a/libtalloc.so",
                    "arm64-v8a/libandroid-shmem.so",
                },
            )

    def test_android_build_exposes_explicit_native_asset_switch(self):
        build_file = ROOT / "android" / "app" / "build.gradle"
        text = build_file.read_text(encoding="utf-8")
        self.assertIn("antigravityNativeRuntime", text)
        self.assertIn("prepareAntigravityNativeRuntime", text)
        self.assertIn("project.delete(destination)", text)
        self.assertIn("into(new File(destination, 'runtime'))", text)

    def test_manifest_collector_rejects_duplicate_runtime_basenames(self):
        with tempfile.TemporaryDirectory() as temp:
            runtime = Path(temp) / "runtime"
            required = (
                "libproot.so",
                "libproot-loader.so",
                "libproot-loader32.so",
                "libtalloc.so",
                "libandroid-shmem.so",
            )
            for name in required:
                path = runtime / "arm64-v8a" / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(name.encode("ascii"))
            duplicate = runtime / "extra" / "libproot.so"
            duplicate.parent.mkdir(parents=True, exist_ok=True)
            duplicate.write_bytes(b"duplicate")
            result = subprocess.run(
                [
                    sys.executable,
                    str(NATIVE_TOOLS / "collect_manifest.py"),
                    "--runtime",
                    str(runtime),
                    "--output",
                    str(Path(temp) / "manifest.json"),
                ],
                text=True,
                capture_output=True,
                check=False,
            )
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("artifact set", result.stderr + result.stdout)


if __name__ == "__main__":
    unittest.main()
