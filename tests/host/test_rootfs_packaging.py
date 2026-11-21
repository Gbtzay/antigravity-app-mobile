import json
import hashlib
import pathlib
import subprocess
import sys
import tempfile
import unittest

from tools.runtime.package_rootfs import _casefold_asset_collisions


ROOT = pathlib.Path(__file__).resolve().parents[2]
PACKAGER = ROOT / "tools" / "runtime" / "package_rootfs.py"


class RootfsPackagingTests(unittest.TestCase):
    def test_packager_percent_escapes_non_ascii_asset_names(self):
        from tools.runtime.package_rootfs import _asset_path

        self.assertEqual(
            _asset_path("usr/share/ca-certificates/mozilla/Főtanúsítvány.crt"),
            "rootfs/usr/share/ca-certificates/mozilla/F%C5%91tan%C3%BAs%C3%ADtv%C3%A1ny.crt",
        )

    def test_packager_detects_case_distinct_asset_collisions(self):
        collisions = _casefold_asset_collisions(
            {
                "usr/lib/Sys/cdefs.ph": {"type": "file"},
                "usr/lib/sys/cdefs.ph": {"type": "file"},
            }
        )
        self.assertEqual(
            collisions,
            [
                (
                    "rootfs/usr/lib/Sys/cdefs.ph",
                    "rootfs/usr/lib/sys/cdefs.ph",
                )
            ],
        )

    def test_packager_copies_allowlisted_files_and_writes_asset_manifest(self):
        with tempfile.TemporaryDirectory() as temporary:
            source = pathlib.Path(temporary) / "runtime"
            rootfs = source / "rootfs"
            metadata = source / "metadata"
            (rootfs / "bin").mkdir(parents=True)
            metadata.mkdir()
            (rootfs / "bin" / "sh").write_bytes(b"guest-shell")
            digest = hashlib.sha256(b"guest-shell").hexdigest()
            (metadata / "manifest.json").write_text(
                json.dumps(
                    {
                        "schema": 1,
                        "status": "rootfs assembled and statically audited; Android execution not tested",
                        "architecture": "arm64",
                        "device_execution_tested": False,
                        "required_paths": ["bin/sh"],
                        "rootfs": {
                            "bin": {"type": "directory"},
                            "bin/sh": {
                                "type": "file",
                                "bytes": len(b"guest-shell"),
                                "sha256": digest,
                            },
                        },
                    }
                ),
                encoding="utf-8",
            )
            output = pathlib.Path(temporary) / "assets"
            result = subprocess.run(
                [
                    sys.executable,
                    "-B",
                    str(PACKAGER),
                    "--rootfs",
                    str(source),
                    "--output",
                    str(output),
                    "--version",
                    "debian-bookworm-20250101",
                    "--no-guest-scripts",
                ],
                cwd=ROOT,
                text=True,
                capture_output=True,
            )
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertEqual(
                (output / "rootfs" / "bin" / "sh").read_bytes(),
                b"guest-shell",
            )
            manifest = json.loads(
                (output / "rootfs-manifest.json").read_text(encoding="utf-8")
            )
            self.assertEqual(manifest["version"], "debian-bookworm-20250101")
            self.assertEqual(manifest["rootfs"]["bin/sh"]["asset"], "rootfs/bin/sh")

    def test_packager_rejects_non_rootfs_manifest_before_output(self):
        with tempfile.TemporaryDirectory() as temporary:
            source = pathlib.Path(temporary) / "runtime"
            (source / "metadata").mkdir(parents=True)
            (source / "metadata" / "manifest.json").write_text(
                json.dumps({"schema": 1, "status": "not-a-rootfs"}),
                encoding="utf-8",
            )
            output = pathlib.Path(temporary) / "assets"
            result = subprocess.run(
                [
                    sys.executable,
                    "-B",
                    str(PACKAGER),
                    "--rootfs",
                    str(source),
                    "--output",
                    str(output),
                    "--version",
                    "debian-bookworm-20250101",
                    "--no-guest-scripts",
                ],
                cwd=ROOT,
                text=True,
                capture_output=True,
            )
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse(output.exists())

    def test_packager_neutralizes_gzip_asset_suffix(self):
        with tempfile.TemporaryDirectory() as temporary:
            source = pathlib.Path(temporary) / "runtime"
            rootfs = source / "rootfs"
            metadata = source / "metadata"
            (rootfs / "usr" / "share" / "info").mkdir(parents=True)
            metadata.mkdir()
            gzip_bytes = b"\x1f\x8b\x08\x00guest-info"
            (rootfs / "usr" / "share" / "info" / "coreutils.info.gz").write_bytes(
                gzip_bytes
            )
            digest = hashlib.sha256(gzip_bytes).hexdigest()
            (metadata / "manifest.json").write_text(
                json.dumps(
                    {
                        "schema": 1,
                        "status": "rootfs assembled and statically audited; Android execution not tested",
                        "architecture": "arm64",
                        "device_execution_tested": False,
                        "required_paths": ["usr/share/info/coreutils.info.gz"],
                        "rootfs": {
                            "usr": {"type": "directory"},
                            "usr/share": {"type": "directory"},
                            "usr/share/info": {"type": "directory"},
                            "usr/share/info/coreutils.info.gz": {
                                "type": "file",
                                "bytes": len(gzip_bytes),
                                "sha256": digest,
                            },
                        },
                    }
                ),
                encoding="utf-8",
            )
            output = pathlib.Path(temporary) / "assets"
            result = subprocess.run(
                [
                    sys.executable,
                    "-B",
                    str(PACKAGER),
                    "--rootfs",
                    str(source),
                    "--output",
                    str(output),
                    "--version",
                    "debian-bookworm-20250101",
                    "--no-guest-scripts",
                ],
                cwd=ROOT,
                text=True,
                capture_output=True,
            )
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertEqual(
                (
                    output
                    / "rootfs"
                    / "usr"
                    / "share"
                    / "info"
                    / "coreutils.info.gz.antigravity-gzip"
                ).read_bytes(),
                gzip_bytes,
            )
            manifest = json.loads(
                (output / "rootfs-manifest.json").read_text(encoding="utf-8")
            )
            self.assertEqual(
                manifest["rootfs"]["usr/share/info/coreutils.info.gz"]["asset"],
                "rootfs/usr/share/info/coreutils.info.gz.antigravity-gzip",
            )

    def test_packager_has_no_shell_or_recursive_delete(self):
        content = PACKAGER.read_text(encoding="utf-8")
        self.assertNotIn("shell=True", content)
        self.assertNotIn("rm -rf", content)
        self.assertNotIn("os.system(", content)


if __name__ == "__main__":
    unittest.main()
