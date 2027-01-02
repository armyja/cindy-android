"""Offline unit tests for scripts/junit_gate.py."""
from pathlib import Path
import tempfile
import unittest

from junit_gate import GateError, discover_test_suites, verify_junit_gate


def _suite_xml(name, methods=("works",), tests=None, skipped=0, failures=0, errors=0, classname=None, case_children=""):
    count = len(methods) if tests is None else tests
    cls = name if classname is None else classname
    body = "".join(
        f'<testcase name="{m}" classname="{cls}" time="0.01">{case_children}</testcase>'
        for m in methods
    )
    return (
        f'<?xml version="1.0" encoding="UTF-8"?>'
        f'<testsuite name="{name}" tests="{count}" skipped="{skipped}" '
        f'failures="{failures}" errors="{errors}">{body}</testsuite>'
    )


class JunitGateTest(unittest.TestCase):
    def _run(self, sources, reports, required=()):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            src_root = root / "app/src/test/java"
            src_root.mkdir(parents=True)
            rep_dir = root / "build/test-results/testDebugUnitTest"
            rep_dir.mkdir(parents=True)
            for rel, body in sources.items():
                p = src_root / rel
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text(body, encoding="utf-8")
            for idx, xml in enumerate(reports):
                (rep_dir / f"TEST-case-{idx}.xml").write_text(xml, encoding="utf-8")
            return verify_junit_gate(rep_dir, src_root, set(required))

    def _expect_error(self, needle, sources, reports, required=()):
        with self.assertRaises(GateError) as ctx:
            self._run(sources, reports, required)
        self.assertIn(needle, str(ctx.exception))

    def test_accepts_real_kotlin_annotations_backticks_comments_strings_and_labels(self):
        kt = '''package pkg
import org.junit.Test
// @Test fun commentedOut() { assert(true) }
/* outer /* @Test fun nestedComment() { assert(true) } */ still comment */
class RealTest {
    private val snippet = "@Test fun inString() { assert(true) }"
    private val raw = """
        @Test fun inRawString() { assert(true) }
    """
    private val templ = "${"x" + "}"} @Test fun afterTemplate() { assert(true) }"
    private val quote = '"'

    @Test fun plain() { assert(true) }

    @Test
    fun newlineAfterAnnotation() = run { assert(true) }

    @Test(expected = IllegalStateException::class)
    fun withArgs() { error("boom") }

    @org.junit.Test(
        timeout = 5000L
    )
    @Suppress("unused")
    internal fun fullyQualifiedAndModified() {
        run label@{ return@RealTest }
    }

    @Test fun `handles spaces and (parens)`() { assert(true) }

    private class Helper {
        val kind = String::class
        fun helperMethod() {}
    }
}
'''
        expected_methods = (
            "plain",
            "newlineAfterAnnotation",
            "withArgs",
            "fullyQualifiedAndModified",
            "handles spaces and (parens)",
        )
        total, suites = self._run(
            {"pkg/RealTest.kt": kt},
            [_suite_xml("pkg.RealTest", methods=expected_methods)],
            required=("pkg.RealTest",),
        )
        self.assertEqual(5, total)
        self.assertEqual({"pkg.RealTest"}, suites)

    def test_rejects_empty_bodies_and_ignore_annotations(self):
        cases = [
            ("empty test body", "package pkg\nclass ShellTest {\n  @Test fun empty() {}\n}\n"),
            ("empty test body", "package pkg\nclass ShellTest {\n  @Test fun commentOnly() { /* todo */ }\n}\n"),
            ("empty test body", "package pkg\nclass ShellTest {\n  @Test fun emptyExpr() = {}\n}\n"),
            ("empty test body (= Unit)", "package pkg\nclass ShellTest {\n  @Test fun unitExpr() = Unit\n}\n"),
            ("@Ignore is not allowed", "package pkg\nclass ShellTest {\n  @Ignore @Test fun a() { assert(true) }\n}\n"),
            ("@Ignore is not allowed", "package pkg\nclass ShellTest {\n  @Test @Ignore fun a() { assert(true) }\n}\n"),
            ("@org.junit.Ignore is not allowed", "package pkg\n@org.junit.Ignore\nclass ShellTest {\n  @Test fun a() { assert(true) }\n}\n"),
            ("aliased import of org.junit.Ignore", "package pkg\nimport org.junit.Ignore as Skip\nclass ShellTest {}\n"),
        ]
        for expected, body in cases:
            self._expect_error(
                expected,
                {"pkg/ShellTest.kt": body},
                [_suite_xml("pkg.ShellTest", methods=("a",))],
            )

    def test_rejects_two_declared_methods_when_only_one_reported(self):
        kt = "package pkg\nclass TwoTest {\n  @Test fun alpha() { assert(true) }\n  @Test fun beta() { assert(true) }\n}\n"
        self._expect_error(
            "pkg.TwoTest.beta",
            {"pkg/TwoTest.kt": kt},
            [_suite_xml("pkg.TwoTest", methods=("alpha",))],
        )

    def test_rejects_extra_stale_method_and_stale_suite(self):
        kt = "package pkg\nclass OneTest {\n  @Test fun alpha() { assert(true) }\n}\n"
        self._expect_error(
            "Stale or unexpected test methods",
            {"pkg/OneTest.kt": kt},
            [_suite_xml("pkg.OneTest", methods=("alpha", "ghost"))],
        )
        self._expect_error(
            "Stale or unexpected test suites",
            {"pkg/OneTest.kt": kt},
            [_suite_xml("pkg.OneTest", methods=("alpha",)), _suite_xml("pkg.OldTest", methods=("gone",))],
        )

    def test_rejects_duplicate_suite_method_and_xml_count_mismatch(self):
        kt = "package pkg\nclass OneTest {\n  @Test fun alpha() { assert(true) }\n}\n"
        self._expect_error(
            "Duplicate testsuite",
            {"pkg/OneTest.kt": kt},
            [_suite_xml("pkg.OneTest", methods=("alpha",)), _suite_xml("pkg.OneTest", methods=("alpha",))],
        )
        self._expect_error(
            "Duplicate testcase method",
            {"pkg/OneTest.kt": kt},
            [_suite_xml("pkg.OneTest", methods=("alpha", "alpha"))],
        )
        self._expect_error(
            "count mismatch",
            {"pkg/OneTest.kt": kt},
            [_suite_xml("pkg.OneTest", methods=("alpha",), tests=2)],
        )

    def test_rejects_mismatched_classname_wrong_package_and_case_level_failure(self):
        kt = "package pkg\nclass OneTest {\n  @Test fun alpha() { assert(true) }\n}\n"
        self._expect_error(
            "classname mismatch",
            {"pkg/OneTest.kt": kt},
            [_suite_xml("pkg.OneTest", methods=("alpha",), classname="other.OneTest")],
        )
        self._expect_error(
            "does not match directory path",
            {"wrong/OneTest.kt": kt},
            [_suite_xml("pkg.OneTest", methods=("alpha",))],
        )
        self._expect_error(
            "failed or skipped",
            {"pkg/OneTest.kt": kt},
            [_suite_xml("pkg.OneTest", methods=("alpha",), case_children="<failure/>")],
        )
        self._expect_error(
            "failed or skipped",
            {"pkg/OneTest.kt": kt},
            [_suite_xml("pkg.OneTest", methods=("alpha",), case_children="<skipped/>")],
        )
        self._expect_error(
            "Empty testsuite report",
            {"pkg/OneTest.kt": kt},
            [_suite_xml("pkg.OneTest", methods=(), tests=0)],
        )

    def test_rejects_unrecognized_test_annotations_aliasing_nesting_and_malformed_source(self):
        cases = [
            ("aliased import", "package pkg\nimport org.junit.Test as JTest\nclass BadTest {}\n"),
            ("unsupported test annotation", "package pkg\nclass BadTest { @org.junit.jupiter.api.Test fun a() { assert(true) } }\n"),
            ("unsupported test annotation", "package pkg\nclass BadTest { @FakeTest fun a() { assert(true) } }\n"),
            ("not followed by a recognizable fun", "package pkg\nclass BadTest { @Test val x = 1 }\n"),
            ("must be declared directly inside", "package pkg\nclass BadTest { class Nested { @Test fun a() { assert(true) } } }\n"),
            ("duplicate @Test method", "package pkg\nclass BadTest { @Test fun a() { assert(true) }\n @Test fun a() { assert(true) } }\n"),
            ("unterminated block comment", "package pkg\nclass BadTest { /* oops }\n"),
            ("unterminated raw string", 'package pkg\nclass BadTest { val s = """oops }\n'),
        ]
        for expected, body in cases:
            self._expect_error(
                expected,
                {"pkg/BadTest.kt": body},
                [_suite_xml("pkg.BadTest", methods=("a",))],
            )

    def test_rejects_malformed_xml_and_missing_key_source(self):
        kt = "package pkg\nclass OneTest {\n  @Test fun alpha() { assert(true) }\n}\n"
        self._expect_error(
            "Malformed JUnit XML",
            {"pkg/OneTest.kt": kt},
            ["<testsuite"],
        )
        self._expect_error(
            "Key suites missing from test sources",
            {"pkg/OneTest.kt": kt},
            [_suite_xml("pkg.OneTest", methods=("alpha",))],
            required=("pkg.MissingTest",),
        )
        with tempfile.TemporaryDirectory() as tmp:
            _, problems = discover_test_suites(Path(tmp) / "missing")
            self.assertTrue(problems)


if __name__ == "__main__":
    unittest.main()
