from pathlib import Path
import shutil
import tempfile
import unittest

from tools.device.verify_agent_result import verify_project_dir


REPO_ROOT = Path(__file__).resolve().parents[2]
FIXTURE_DIR = REPO_ROOT / "tests" / "fixtures" / "agent-smoke"


class AgentResultVerifierTests(unittest.TestCase):
    def test_unmodified_fixture_fails(self) -> None:
        result = verify_project_dir(FIXTURE_DIR)
        self.assertFalse(result["passed"])

    def test_fixed_fixture_passes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / "agent-smoke"
            shutil.copytree(FIXTURE_DIR, target)
            (target / "greet.sh").write_text(
                "#!/bin/sh\nprintf 'Hello, Antigravity\\n'\n",
                encoding="utf-8",
            )
            result = verify_project_dir(target)
            self.assertTrue(result["passed"])
            self.assertEqual(result["exit_code"], 0)


if __name__ == "__main__":
    unittest.main()
