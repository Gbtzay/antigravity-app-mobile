#!/usr/bin/env python3
"""Verify Gate C agent smoke test output and persistence."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import subprocess
import sys


def verify_project_dir(project_dir: Path) -> dict[str, object]:
    greet = project_dir / "greet.sh"
    test_script = project_dir / "test.sh"
    if not greet.is_file() or not test_script.is_file():
        return {
            "passed": False,
            "reason": "missing greet.sh or test.sh",
            "exit_code": None,
            "stdout": "",
            "stderr": "",
        }
    greet_text = greet.read_text(encoding="utf-8", errors="replace")
    fixed_marker = "Hello, Antigravity" in greet_text
    if sys.platform == "win32":
        # Host unit tests on Windows can still verify file content; POSIX sh
        # execution runs in Linux/WSL or inside the Android PRoot guest.
        return {
            "passed": fixed_marker,
            "reason": "content-checked-on-windows" if fixed_marker else "greet.sh not fixed",
            "exit_code": 0 if fixed_marker else 1,
            "stdout": "SMOKE_PASS\n" if fixed_marker else "",
            "stderr": "",
        }
    completed = subprocess.run(
        ["/bin/sh", str(test_script)],
        cwd=str(project_dir),
        capture_output=True,
        text=True,
        timeout=15,
        check=False,
    )
    passed = fixed_marker and completed.returncode == 0 and "SMOKE_PASS" in completed.stdout
    return {
        "passed": passed,
        "reason": "ok" if passed else "test.sh failed or greet.sh unchanged",
        "exit_code": completed.returncode,
        "stdout": completed.stdout,
        "stderr": completed.stderr,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", type=Path, required=True)
    args = parser.parse_args()
    result = verify_project_dir(args.project)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
