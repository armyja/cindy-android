from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from xml.etree import ElementTree as Xml

from android_lint import ROOT, verify_lint, warning_key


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
