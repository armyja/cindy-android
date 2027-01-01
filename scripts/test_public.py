"""Run the staged policy in a tiny disposable repository, never the developer's index."""
import os
from pathlib import Path
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest


class StagedPolicyTest(unittest.TestCase):
    def setUp(self):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.repo = Path(folder.name)
        self.env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
        self.command("git", "init", "--quiet")
        (self.repo / ".gitignore").write_text("*.jks\n")
        (self.repo / "scripts").mkdir()
        shutil.copy(Path(__file__).with_name("check-public.py"), self.repo / "scripts")
        self.source = self.repo / "app/src/main/java/dev/armyja/cindylite/ui/PluginDocument.kt"
        self.source.parent.mkdir(parents=True)

    def command(self, *args, check=True):
        return subprocess.run(args, env=self.env, cwd=self.repo, capture_output=True, text=True, check=check)

    def check_staged(self, staged, working=""):
        self.source.write_text(staged)
        self.command("git", "add", ".")
        self.source.write_text(working)
        return self.command(sys.executable, "-B", "scripts/check-public.py", check=False)

    def test_new_api_suppression_is_blocked_even_when_unstaged_edits_remove_it(self):
        result = self.check_staged('@SuppressLint("NewApi")\nfun code() = Unit')
        self.assertNotEqual(0, result.returncode)
        self.assertIn("Review Lint suppression", result.stderr)

    def test_existing_exception_does_not_cover_another_method(self):
        good = '@SuppressLint("SetJavaScriptEnabled")\nprivate fun configureWebView() {}'
        bad = good.replace("configureWebView", "otherView")
        self.assertEqual(0, self.check_staged(good, bad).returncode)
        self.assertIn("Review Lint suppression", self.check_staged(good + "\n" + bad).stderr)
