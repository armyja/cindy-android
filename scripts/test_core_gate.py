#!/usr/bin/env python3
"""Synthetic offline unit tests for scripts/core_gate.py (Python 3 stdlib only)."""

from __future__ import annotations

from pathlib import Path
import tempfile
import unittest

import core_gate as cg
from junit_gate import GateError


def write(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")


def build_valid_repo(root: Path) -> None:
    write(root / "settings.gradle.kts", 'rootProject.name = "CindyLite"\ninclude(":app", ":core", ":lint-rules")\n')
    write(
        root / "core/build.gradle.kts",
        """
        plugins {
            id("org.jetbrains.kotlin.jvm")
        }
        dependencies {
            testImplementation("junit:junit:4.13.2")
        }
        val verifyCoreDependencies by tasks.registering {}
        tasks.named("check") { dependsOn(verifyCoreDependencies) }
        """,
    )
    write(
        root / "app/build.gradle.kts",
        """
        plugins {
            id("com.android.application")
        }
        dependencies {
            implementation(project(":core"))
        }
        """,
    )
    write(
        root / "lint-rules/build.gradle.kts",
        """
        plugins {
            kotlin("jvm")
        }
        """,
    )
    write(
        root / "core/src/main/kotlin/dev/armyja/cindylite/core/board/BoardFilter.kt",
        """
        package dev.armyja.cindylite.core.board

        import java.time.LocalDate
        import java.util.Locale

        // Previously imported android.util.Log and org.json.JSONObject — comment must not fail.
        /* dev.armyja.cindylite.ui.TaskFilter in block comment */
        enum class Group { ACTION, RUNNING, DONE, ARCHIVED }
        enum class BoardSort { UPDATED_DESC, UPDATED_ASC }
        enum class Period { ANY, DAYS }
        data class TaskFilter(val sort: BoardSort = BoardSort.UPDATED_DESC)
        data class BoardSectionResult<T>(val items: List<T> = emptyList())

        fun <T> buildBoardSections(today: LocalDate, filter: TaskFilter): BoardSectionResult<T> {
            val sample = "android.util.Log org.json.JSONObject java.io.File"
            val explicitDate = java.time.LocalDate.of(2027, 1, 2)
            val withClock = LocalDate.now(java.time.Clock.systemUTC())
            val _meta = sample.lowercase(Locale.ROOT) + explicitDate.toString() + today.toString() + withClock.toString()
            return BoardSectionResult(emptyList())
        }
        """,
    )
    write(
        root / "core/src/test/kotlin/dev/armyja/cindylite/core/board/BoardFilterTest.kt",
        """
        package dev.armyja.cindylite.core.board

        import org.junit.Assert.assertEquals
        import org.junit.Test
        import java.time.LocalDate

        class BoardFilterTest {
            @Test fun filtersWithExplicitDate() {
                assertEquals(0, buildBoardSections<String>(LocalDate.of(2027, 1, 2), TaskFilter()).items.size)
            }
        }
        """,
    )
    write(
        root / "app/src/main/java/dev/armyja/cindylite/ui/TaskFilterAdapter.kt",
        """
        package dev.armyja.cindylite.ui

        import dev.armyja.cindylite.core.board.buildBoardSections
        import java.time.LocalDate

        // Comment mentioning enum class Group and data class TaskFilter must be ignored.
        data class BoardEntry(val id: String)
        internal typealias Group = dev.armyja.cindylite.core.board.Group
        internal typealias BoardSort = dev.armyja.cindylite.core.board.BoardSort
        internal typealias Period = dev.armyja.cindylite.core.board.Period
        internal typealias TaskFilter = dev.armyja.cindylite.core.board.TaskFilter
        internal typealias BoardSections = dev.armyja.cindylite.core.board.BoardSectionResult<BoardEntry>

        internal val Group.label: String get() = name
        internal fun filteredBoardSections(today: LocalDate, filter: TaskFilter): BoardSections =
            buildBoardSections(today, filter)

        internal val note = "enum class Group data class TaskFilter fun buildBoardSections()"
        """,
    )
    # Unrelated Group type outside dev.armyja.cindylite.ui must NOT trigger a false positive.
    write(
        root / "app/src/main/java/dev/armyja/cindylite/im/ChatModels.kt",
        """
        package dev.armyja.cindylite.im
        enum class Group { DIRECT, ROOM }
        internal typealias BoardSections = String
        """,
    )


def write_junit_xml(root: Path, suite: str, methods: list[str], extra: str = "") -> None:
    cases = "".join(f'<testcase classname="{suite}" name="{m}" time="0.01">{extra}</testcase>' for m in methods)
    write(
        root / f"core/build/test-results/test/TEST-{suite}.xml",
        f'<?xml version="1.0" encoding="UTF-8"?>\n'
        f'<testsuite name="{suite}" tests="{len(methods)}" skipped="0" failures="0" errors="0">{cases}</testsuite>\n',
    )


class CoreGateTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        build_valid_repo(self.root)

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_valid_slice_comments_strings_and_unrelated_group_pass(self) -> None:
        self.assertEqual([], cg.verify_core_preflight(self.root))
        write_junit_xml(self.root, cg.REQUIRED_CORE_SUITE, ["filtersWithExplicitDate"])
        total, suites = cg.verify_core_reports(self.root)
        self.assertEqual(1, total)
        self.assertEqual({cg.REQUIRED_CORE_SUITE}, suites)
        self.assertEqual(0, cg.main(["--reports", "--root", str(self.root)]))

    def test_rejects_any_core_project_dep_missing_verifier_and_cycles(self) -> None:
        write(self.root / "settings.gradle.kts", 'include(":app")\n')
        self.assertTrue(any("does not include ':core'" in e for e in cg.verify_core_preflight(self.root)))
        build_valid_repo(self.root)

        # Any project(...) edge from :core (even a neutral helper module) is forbidden.
        write(self.root / "settings.gradle.kts", 'include(":app", ":core", ":shared", ":lint-rules")\n')
        write(self.root / "shared/build.gradle.kts", 'plugins { kotlin("jvm") }\n')
        write(self.root / "core/build.gradle.kts", 'dependencies { implementation(project(":shared")) }\n')
        errs = "\n".join(cg.verify_core_preflight(self.root))
        self.assertIn("must not depend on any project module", errs)
        self.assertIn("verifyCoreDependencies", errs)

        # Transitive cycle :core -> :shared -> :app -> :core
        write(self.root / "shared/build.gradle.kts", 'dependencies { implementation(project(":app")) }\n')
        self.assertTrue(any("cycle" in e for e in cg.verify_core_preflight(self.root)))

    def test_rejects_java_sources_forbidden_imports_aliases_fqn_and_implicit_clock(self) -> None:
        # Java source inside core/src/main and core/src/test
        main_java = self.root / "core/src/main/java/dev/armyja/cindylite/core/board/Leak.java"
        test_java = self.root / "core/src/test/java/dev/armyja/cindylite/core/board/LeakTest.java"
        write(main_java, "package dev.armyja.cindylite.core.board; class Leak {}\n")
        write(test_java, "package dev.armyja.cindylite.core.board; class LeakTest {}\n")
        errs = "\n".join(cg.verify_core_preflight(self.root))
        self.assertIn("Leak.java: Java sources are not allowed", errs)
        self.assertIn("LeakTest.java: Java sources are not allowed", errs)
        main_java.unlink()
        test_java.unlink()

        target = self.root / "core/src/main/kotlin/dev/armyja/cindylite/core/board/Bad.kt"
        bad_imports = [
            ("import android.util.Log\n", "forbidden platform/IO/UI import"),
            ("import androidx.compose.runtime.State as S\n", "forbidden platform/IO/UI import"),
            ("import dev.armyja.cindylite.R\n", "forbidden reverse dependency import"),
            ("import dev.armyja.cindylite.ui.ChatScreen\n", "forbidden reverse dependency import"),
            ("import org.json.JSONObject\n", "forbidden platform/IO/UI import"),
            ("import java.io.File\n", "forbidden java import"),
            ("import java.net.URL\n", "forbidden java import"),
            ("import java.util.prefs.Preferences\n", "forbidden platform/IO/UI import"),
            ("import okhttp3.OkHttpClient\n", "forbidden platform/IO/UI import"),
            ("import kotlin.io.path.Path\n", "forbidden platform/IO/UI import"),
            ("import java.time.LocalDate.now\n", "implicit clock import"),
        ]
        for imp, expected in bad_imports:
            with self.subTest(imp=imp.strip()):
                write(target, f"package dev.armyja.cindylite.core.board\n{imp}fun f() = 1\n")
                got = cg.verify_core_preflight(self.root)
                self.assertTrue(any(expected in e for e in got), got)

        write(
            target,
            """
            package dev.armyja.cindylite.core.board
            import java.time.LocalDate as LD
            fun f(row: Map<String, String>): String {
                val _a = android.util.Log.d("x", "y")
                val _b = org.json.JSONObject()
                val _c = java.io.File("x")
                val _d = dev.armyja.cindylite.ui.TaskFilter()
                val _e = dev.armyja.cindylite.R.string.ok
                val _f = java.lang.Runtime.getRuntime()
                val _g = LD.now()
                val _h = java.time.LocalDate.now()
                val _i = System.currentTimeMillis()
                return row["android"].toString() + _a + _b + _c + _d + _e + _f + _g
            }
            """,
        )
        errs = "\n".join(cg.verify_core_preflight(self.root))
        for token in ("java.time.LocalDate.now()", "System.currentTimeMillis()", "android.util", "org.json.JSONObject", "java.io.File", "dev.armyja.cindylite.ui.TaskFilter",
                      "dev.armyja.cindylite.R", "java.lang.Runtime", "via alias 'LD.now()'"):
            self.assertIn(token, errs)
        target.unlink()

        write(
            target,
            """
            package dev.armyja.cindylite.core.board
            class Holder(val android: String)
            fun ok(h: Holder) = h.android
            """,
        )
        self.assertEqual([], cg.verify_core_preflight(self.root))

    def test_rejects_duplicate_ui_authority_wrong_typealias_and_daterange_ext(self) -> None:
        dup = self.root / "app/src/main/java/dev/armyja/cindylite/ui/Dup.kt"
        write(
            dup,
            """
            package dev.armyja.cindylite.ui
            enum class Group { ACTION }
            enum class BoardSort { UPDATED_DESC }
            enum class Period { ANY }
            data class TaskFilter(val x: Int = 0)
            fun buildBoardSections() = Unit
            fun TaskFilter.dateRange() = Unit
            internal typealias BoardSections = dev.armyja.cindylite.core.board.BoardSectionResult<String>
            """,
        )
        errs = "\n".join(cg.verify_core_preflight(self.root))
        for msg in (
            "duplicate authoritative enum class Group",
            "duplicate authoritative enum class BoardSort",
            "duplicate authoritative enum class Period",
            "duplicate authoritative data class TaskFilter",
            "duplicate authoritative fun buildBoardSections",
            "duplicate authoritative TaskFilter.dateRange",
            "typealias BoardSections must point to dev.armyja.cindylite.core.board.BoardSectionResult<BoardEntry>",
        ):
            self.assertIn(msg, errs)
        dup.unlink()

        write(self.root / "app/src/main/java/dev/armyja/cindylite/ui/TaskFilterAdapter.kt", "package dev.armyja.cindylite.ui\n")
        self.assertTrue(any("does not reference" in e for e in cg.verify_core_preflight(self.root)))

    def test_rejects_platform_imports_in_core_tests_and_stray_test_files(self) -> None:
        write(
            self.root / "core/src/test/kotlin/dev/armyja/cindylite/core/board/BadTest.kt",
            "package dev.armyja.cindylite.core.board\nimport android.content.Context\nimport org.junit.Test\nclass BadTest { @Test fun t() {} }\n",
        )
        errs = "\n".join(cg.verify_core_preflight(self.root))
        self.assertIn("forbidden platform/UI import in core test 'android.content.Context'", errs)

        with self.assertRaises(GateError):
            cg.verify_core_reports(self.root)
        write_junit_xml(self.root, cg.REQUIRED_CORE_SUITE, ["renamedMethod"])
        with self.assertRaises(GateError):
            cg.verify_core_reports(self.root)
        write_junit_xml(self.root, cg.REQUIRED_CORE_SUITE, ["filtersWithExplicitDate"])
        write(
            self.root / "core/src/test/java/dev/armyja/cindylite/core/board/HiddenTest.kt",
            "package dev.armyja.cindylite.core.board\nimport org.junit.Test\nclass HiddenTest { @Test fun t() {} }\n",
        )
        with self.assertRaises(GateError):
            cg.verify_core_reports(self.root)

    def test_codeowners_protects_core_tests_build_and_settings_only(self) -> None:
        policy = (Path(__file__).resolve().parents[1] / ".github/CODEOWNERS").read_text(encoding="utf-8")
        lines = [line.strip() for line in policy.splitlines() if line.strip() and not line.strip().startswith("#")]
        self.assertIn("/core/build.gradle.kts @armyja", lines)
        self.assertIn("/core/settings.gradle.kts @armyja", lines)
        self.assertIn("/core/src/test/ @armyja", lines)
        self.assertNotIn("/core/ @armyja", lines)
        self.assertNotIn("/core/src/main/ @armyja", lines)


if __name__ == "__main__":
    unittest.main()
