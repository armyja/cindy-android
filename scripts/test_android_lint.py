from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from xml.etree import ElementTree as Xml

from android_lint import (DETECTOR, REQUIRED_DETECTOR_TESTS, ROOT, verify_detector_tests,
                          verify_lint, warning_key)


class DetectorCoverageTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.suite = Xml.Element("testsuite", name=DETECTOR, skipped="0", failures="0", errors="0")
        for name in sorted(REQUIRED_DETECTOR_TESTS):
            Xml.SubElement(self.suite, "testcase", classname=DETECTOR, name=name)

    def verify(self):
        self.suite.set("tests", str(len(self.suite)))
        Xml.ElementTree(self.suite).write(self.root / f"TEST-{DETECTOR}.xml")
        return verify_detector_tests(self.root)

    def test_can_add_tests(self):
        Xml.SubElement(self.suite, "testcase", classname=DETECTOR, name="testExtra")
        self.assertEqual(len(REQUIRED_DETECTOR_TESTS) + 1, self.verify())

    def test_same_count_cannot_mask_a_lost_check(self):
        self.suite[0].set("name", "testUnrelated")
        with self.assertRaisesRegex(ValueError, "Missing"):
            self.verify()

    def test_duplicate_or_wrong_class_is_invalid(self):
        extra = Xml.SubElement(self.suite, "testcase", classname=DETECTOR, name=self.suite[0].get("name"))
        with self.assertRaisesRegex(ValueError, "Invalid"):
            self.verify()
        extra.set("name", "testExtra")
        extra.set("classname", "OtherTest")
        with self.assertRaisesRegex(ValueError, "Invalid"):
            self.verify()

    def test_suite_totals_cannot_hide_a_skipped_or_failing_case(self):
        for reason in ("skipped", "failure", "error"):
            item = Xml.SubElement(self.suite[0], reason)
            with self.subTest(reason=reason), self.assertRaisesRegex(ValueError, "Invalid"):
                self.verify()
            self.suite[0].remove(item)


class LintReviewTest(unittest.TestCase):
    def setUp(self):
        self.directory = TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.report = Path(self.directory.name) / "lint.xml"
        self.review = Path(self.directory.name) / "review.txt"
        self.root = Xml.Element("issues", by="lint 8.9.2")
        self.item = Xml.SubElement(self.root, "issue", id="VectorPath", severity="Warning",
                                   message="Long path", errorLine1="pathData=fixture")
        self.location = Xml.SubElement(self.item, "location", line="12",
                                       file=str(ROOT / "app/src/main/res/drawable/icon.xml"))
        self.review.write_text(warning_key(self.item) + "\n")

    def verify(self):
        Xml.ElementTree(self.root).write(self.report)
        return verify_lint(self.report, self.review)

    def test_line_move_and_version_advice_are_stable(self):
        self.location.set("line", "300")
        Xml.SubElement(self.root, "issue", id="GradleDependency", severity="Warning")
        self.assertEqual(1, self.verify())

    def test_same_count_different_declaration_fails(self):
        self.item.set("errorLine1", "pathData=new")
        with self.assertRaisesRegex(ValueError, "Unexpected"):
            self.verify()

    def test_same_warning_in_another_file_fails(self):
        self.location.set("file", str(ROOT / "app/src/main/res/drawable/other.xml"))
        with self.assertRaisesRegex(ValueError, "Unexpected"):
            self.verify()

    def test_duplicate_counts_twice(self):
        self.root.append(self.item)
        with self.assertRaisesRegex(ValueError, "Unexpected"):
            self.verify()

    def test_fixed_warning_cannot_leave_spare_capacity(self):
        self.root.remove(self.item)
        with self.assertRaisesRegex(ValueError, "Remove resolved"):
            self.verify()

    def test_never_exempt_errors_unknown_warnings_or_invalid_xml(self):
        for code, severity in (("VectorPath", "Error"), ("GradleDependency", "Fatal"),
                              ("NewApi", "Warning"), ("Unknown", "Warning"), ("VectorPath", "")):
            with self.subTest(code=code, severity=severity):
                self.item.set("id", code)
                self.item.set("severity", severity)
                self.review.write_text(warning_key(self.item))
                with self.assertRaises(ValueError):
                    self.verify()
        self.root.tag = "unrelated"
        with self.assertRaisesRegex(ValueError, "Android Lint XML"):
            self.verify()
