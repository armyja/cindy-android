"""Offline unit tests for policy_guard.py using synthetic temporary git repos."""
from pathlib import Path
import subprocess
import tempfile
import unittest

import policy_guard


def _git(repo: Path, *args: str) -> str:
    proc = subprocess.run(["git", *args], cwd=repo, check=True, capture_output=True, text=True)
    return proc.stdout.strip()


class _TempRepo:
    def __init__(self, tmp: str):
        self.root = Path(tmp)
        _git(self.root, "init", "-b", "main")
        _git(self.root, "config", "user.name", "Test Bot")
        _git(self.root, "config", "user.email", "test@example.invalid")

    def write(self, rel: str, content: str) -> None:
        p = self.root / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(content, encoding="utf-8")

    def remove(self, rel: str) -> None:
        (self.root / rel).unlink()

    def commit(self, msg: str) -> str:
        _git(self.root, "add", "-A")
        _git(self.root, "commit", "-m", msg)
        return _git(self.root, "rev-parse", "HEAD")


SAMPLE_TEST = """package pkg
import org.junit.Test
class SampleTest {
    @Test fun first() { assert(true) }
    @Test fun second() { assert(true) }
}
"""

CORE_TEST = """package dev.armyja.cindylite.core.board
import org.junit.Test
class BoardFilterTest {
    @Test fun keepsOrder() { assert(true) }
    @Test fun filtersPinned() { assert(true) }
}
"""


class PolicyGuardTest(unittest.TestCase):
    def _base(self, repo: _TempRepo) -> str:
        repo.write("app/src/test/java/pkg/SampleTest.kt", SAMPLE_TEST)
        repo.write("app/src/main/java/pkg/App.kt", "package pkg\nclass App\n")
        return repo.commit("base")

    def test_allows_normal_change_and_adding_new_tests(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = _TempRepo(tmp)
            base = self._base(repo)
            repo.write("app/src/main/java/pkg/App.kt", "package pkg\nclass App { val ok = true }\n")
            repo.write(
                "app/src/test/java/pkg/SampleTest.kt",
                "package pkg\nimport org.junit.Test\nclass SampleTest {\n"
                "    @Test fun first() { assert(true) }\n"
                "    @Test fun second() { assert(true) }\n"
                "    @Test fun third() { assert(true) }\n}\n",
            )
            repo.write(
                "app/src/test/java/pkg/ExtraTest.kt",
                "package pkg\nclass ExtraTest { @Test fun works() { assert(true) } }\n",
            )
            head = repo.commit("add feature and test")
            self.assertEqual([], policy_guard.evaluate(repo.root, base, head))

    def test_blocks_deleted_or_renamed_test_method_and_suite_until_exact_approval(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = _TempRepo(tmp)
            base = self._base(repo)
            repo.write("app/src/test/java/pkg/SampleTest.kt", SAMPLE_TEST.replace("second", "renamedSecond"))
            head = repo.commit("rename test method")
            errs = policy_guard.evaluate(repo.root, base, head)
            self.assertTrue(any("pkg.SampleTest.second" in e for e in errs))
            self.assertEqual([], policy_guard.evaluate(repo.root, base, head, approved=head))

            # Expired approval (from previous head) must fail on a new commit.
            repo.write("app/src/main/java/pkg/App.kt", "package pkg\nclass App { val v = 2 }\n")
            head2 = repo.commit("follow up")
            expired = policy_guard.evaluate(repo.root, base, head2, approved=head)
            self.assertTrue(any("expired/mismatched" in e for e in expired))

            # Deleting an entire test suite must be flagged.
            repo.remove("app/src/test/java/pkg/SampleTest.kt")
            repo.write("app/src/test/java/pkg/OtherTest.kt", "package pkg\nclass OtherTest { @Test fun keep() { assert(true) } }\n")
            head3 = repo.commit("delete suite")
            errs3 = policy_guard.evaluate(repo.root, base, head3)
            self.assertTrue(any("deleted or renamed test suite: pkg.SampleTest" in e for e in errs3))

    def test_blocks_sensitive_paths_with_spaces_renames_and_suppressions(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = _TempRepo(tmp)
            base = self._base(repo)
            repo.write(".github/workflows/ci with space.yml", "name: ci\n")
            head = repo.commit("add workflow with space")
            errs = policy_guard.evaluate(repo.root, base, head)
            self.assertTrue(any("protected path: .github/workflows/ci with space.yml" in e for e in errs))

            # Rename away from protected path must still be caught.
            with tempfile.TemporaryDirectory() as tmp2:
                repo2 = _TempRepo(tmp2)
                repo2.write("scripts/perf baseline.json", "{}\n")
                repo2.write("app/src/test/java/pkg/SampleTest.kt", SAMPLE_TEST)
                b2 = repo2.commit("base")
                repo2.remove("scripts/perf baseline.json")
                repo2.write("docs/moved.json", "{}\n")
                h2 = repo2.commit("rename baseline")
                errs2 = policy_guard.evaluate(repo2.root, b2, h2)
                self.assertTrue(any("protected path: scripts/perf baseline.json" in e for e in errs2))

                # Added lint suppression in normal source must be flagged.
                repo2.write("app/src/main/java/pkg/App.kt", 'package pkg\n@Suppress("UNCHECKED_CAST")\nclass App\n')
                h3 = repo2.commit("add suppress")
                errs3 = policy_guard.evaluate(repo2.root, b2, h3)
                self.assertTrue(any("added lint suppression" in e for e in errs3))

                # Existing suppression renamed without new suppression is also tested via CLI.
                self.assertEqual(0, policy_guard.main(["--repo", str(repo2.root), "--base", b2, "--head", h2, "--approved", h2]))
                self.assertEqual(1, policy_guard.main(["--repo", str(repo2.root), "--base", b2, "--head", h2]))
                self.assertEqual(2, policy_guard.main(["--repo", str(repo2.root), "--base", "bad", "--head", h2]))

    def test_replacing_assertions_without_changing_method_names_needs_review(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = _TempRepo(tmp)
            base = self._base(repo)
            repo.write("app/src/test/java/pkg/SampleTest.kt", SAMPLE_TEST.replace("assert(true)", "println(1)"))
            head = repo.commit("remove assertions")
            self.assertTrue(any("existing test code" in e for e in policy_guard.evaluate(repo.root, base, head)))

    def test_rejects_self_approval_short_sha_and_missing_base(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = _TempRepo(tmp)
            base = self._base(repo)
            repo.write("scripts/lint-reviewed.txt", "# tweaked\n")
            head = repo.commit("touch lint review")
            errs = policy_guard.evaluate(repo.root, base, head, approved=base)
            self.assertTrue(any("Self-approval rejected" in e for e in errs))
            with self.assertRaises(ValueError):
                policy_guard.evaluate(repo.root, base, head, approved=head[:12])
            with self.assertRaises(ValueError):
                policy_guard.evaluate(repo.root, "0" * 40, head)

    def test_rejects_missing_base_test_tree_and_symlinks(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = _TempRepo(tmp)
            repo.write("README.md", "no tests yet\n")
            base = repo.commit("no test tree")
            repo.write("app/src/test/java/pkg/SampleTest.kt", SAMPLE_TEST)
            head = repo.commit("add test")
            with self.assertRaises(ValueError):
                policy_guard.evaluate(repo.root, base, head)

            with tempfile.TemporaryDirectory() as tmp2:
                repo2 = _TempRepo(tmp2)
                b2 = self._base(repo2)
                link = repo2.root / "app/src/test/java/pkg/LinkTest.kt"
                link.symlink_to("/etc/hosts")
                h2 = repo2.commit("add symlink")
                errs = policy_guard.evaluate(repo2.root, b2, h2)
                self.assertTrue(any("symlink not allowed" in e for e in errs))

    def test_core_tests_first_introduction_and_additions_allowed(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = _TempRepo(tmp)
            base = self._base(repo)  # no core/src/test/kotlin yet
            repo.write("core/src/main/kotlin/dev/armyja/cindylite/core/board/BoardFilter.kt", "package dev.armyja.cindylite.core.board\nclass X\n")
            repo.write("core/src/test/kotlin/dev/armyja/cindylite/core/board/BoardFilterTest.kt", CORE_TEST)
            intro = repo.commit("introduce core slice")
            self.assertEqual([], policy_guard.evaluate(repo.root, base, intro))

            # Daily core main edit and adding a new test remain unblocked.
            repo.write("core/src/main/kotlin/dev/armyja/cindylite/core/board/BoardFilter.kt", "package dev.armyja.cindylite.core.board\nclass X { val ok = true }\n")
            repo.write(
                "core/src/test/kotlin/dev/armyja/cindylite/core/board/BoardFilterTest.kt",
                "package dev.armyja.cindylite.core.board\n"
                "import org.junit.Test\n"
                "class BoardFilterTest {\n"
                "    @Test fun keepsOrder() { assert(true) }\n"
                "    @Test fun filtersPinned() { assert(true) }\n"
                "    @Test fun extra() { assert(true) }\n"
                "}\n",
            )
            grow = repo.commit("add core logic and test")
            self.assertEqual([], policy_guard.evaluate(repo.root, intro, grow))

    def test_core_test_delete_rename_weaken_symlink_and_settings_require_approval(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = _TempRepo(tmp)
            self._base(repo)
            repo.write("core/src/test/kotlin/dev/armyja/cindylite/core/board/BoardFilterTest.kt", CORE_TEST)
            base = repo.commit("base with core tests")

            # Weakening assertion without renaming requires approval.
            repo.write(
                "core/src/test/kotlin/dev/armyja/cindylite/core/board/BoardFilterTest.kt",
                CORE_TEST.replace("assert(true)", "println(1)", 1),
            )
            weaken = repo.commit("weaken core test")
            errs = policy_guard.evaluate(repo.root, base, weaken)
            self.assertTrue(any("existing test code changed" in e for e in errs))
            self.assertEqual([], policy_guard.evaluate(repo.root, base, weaken, approved=weaken))

            # Renaming @Test method requires approval.
            repo.write(
                "core/src/test/kotlin/dev/armyja/cindylite/core/board/BoardFilterTest.kt",
                CORE_TEST.replace("filtersPinned", "renamedPinned"),
            )
            renamed = repo.commit("rename core test")
            errs2 = policy_guard.evaluate(repo.root, base, renamed)
            self.assertTrue(any("dev.armyja.cindylite.core.board.BoardFilterTest.filtersPinned" in e for e in errs2))

            # Deleting entire core test suite requires approval.
            repo.remove("core/src/test/kotlin/dev/armyja/cindylite/core/board/BoardFilterTest.kt")
            deleted = repo.commit("delete core suite")
            errs3 = policy_guard.evaluate(repo.root, base, deleted)
            self.assertTrue(any("deleted or renamed test suite: dev.armyja.cindylite.core.board.BoardFilterTest" in e for e in errs3))

            # Modifying standalone core/settings.gradle.kts requires approval.
            repo.write("core/src/test/kotlin/dev/armyja/cindylite/core/board/BoardFilterTest.kt", CORE_TEST)
            repo.write("core/settings.gradle.kts", 'rootProject.name = "core"\n')
            settings_chg = repo.commit("edit core settings")
            errs4 = policy_guard.evaluate(repo.root, base, settings_chg)
            self.assertTrue(any("build/lint config: core/settings.gradle.kts" in e for e in errs4))

            # Symlink inside core/src/test/kotlin is blocked.
            link = repo.root / "core/src/test/kotlin/dev/armyja/cindylite/core/board/LinkTest.kt"
            link.symlink_to("/etc/hosts")
            sym = repo.commit("symlink in core test")
            errs5 = policy_guard.evaluate(repo.root, base, sym)
            self.assertTrue(any("symlink not allowed" in e for e in errs5))


if __name__ == "__main__":
    unittest.main()
