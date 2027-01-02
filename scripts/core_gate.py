#!/usr/bin/env python3
"""Issue #39 pure-core static boundary & JUnit report gate (Python 3 stdlib only).

Complements Gradle's 4-classpath allowlist (`verifyCoreDependencies` in core/build.gradle.kts)
by checking module graph/cycles, Kotlin source purity, Java/FQN/alias/implicit-clock bypasses,
duplicate authoritative filter definitions in app/src/main/java/dev/armyja/cindylite/ui,
and exact JUnit XML coverage via junit_gate.verify_junit_gate.

Usage:
    python3 -B scripts/core_gate.py            # preflight static checks
    python3 -B scripts/core_gate.py --reports  # preflight + core JUnit XML gate
"""

from __future__ import annotations

import argparse
from graphlib import CycleError, TopologicalSorter
from pathlib import Path
import re
import sys

from junit_gate import GateError, _mask_kotlin, verify_junit_gate

CORE_BOARD_PACKAGE = "dev.armyja.cindylite.core.board"
CORE_PACKAGE_PREFIX = "dev.armyja.cindylite.core"
UI_PACKAGE = "dev.armyja.cindylite.ui"
REQUIRED_CORE_SUITE = "dev.armyja.cindylite.core.board.BoardFilterTest"

_PACKAGE_RE = re.compile(r"(?m)^\s*package\s+([A-Za-z_][A-Za-z0-9_.]*)\s*(?:;|\s*$)")
_IMPORT_RE = re.compile(
    r"(?m)^\s*import\s+([A-Za-z_][A-Za-z0-9_.]*(?:\.\*)?)(?:\s+as\s+([A-Za-z_][A-Za-z0-9_]*))?\s*(?:;|\s*$)"
)
_PROJECT_DEP_RE = re.compile(r"""\bproject\s*\(\s*(?:path\s*=\s*)?["'](:[A-Za-z0-9_.:-]+)["']\s*\)""")
_INCLUDE_CALL_RE = re.compile(r"\binclude\s*\(([^)]*)\)")
_QUOTED_MOD_RE = re.compile(r"""["'](:?[A-Za-z0-9_.:-]+)["']""")
_CLOCK_TYPES = ("LocalDate", "LocalDateTime", "ZonedDateTime", "OffsetDateTime", "Instant", "LocalTime")
_IMPLICIT_CLOCK_RE = re.compile(
    r"(?<![A-Za-z0-9_.])(?:java\.time\.)?(?:" + "|".join(_CLOCK_TYPES) + r")\.now\s*\(\s*\)"
    r"|(?<![A-Za-z0-9_.])System\.(?:currentTimeMillis|nanoTime)\s*\(\s*\)"
)
_IMPLICIT_CLOCK_IMPORT_RE = re.compile(
    r"^java\.time\.(?:" + "|".join(_CLOCK_TYPES) + r")\.now$|^java\.lang\.System\.(?:currentTimeMillis|nanoTime)$"
)

_FORBIDDEN_IMPORT_PREFIXES = (
    "android.",
    "androidx.",
    "com.google.android.",
    "org.json.",
    "okhttp3.",
    "okio.",
    "kotlinx.coroutines.android.",
    "kotlinx.coroutines.Dispatchers",
    "kotlin.io.",
    "kotlin.reflect.",
    "kotlin.system.",
    "kotlin.concurrent.",
    "java.util.prefs.",
    "java.util.ServiceLoader",
    "java.util.logging.",
)

_FORBIDDEN_FQN_RE = re.compile(
    r"(?<![A-Za-z0-9_.])(?:"
    r"android\.\w+|"
    r"androidx\.\w+|"
    r"com\.google\.android\.\w+|"
    r"org\.json\.\w+|"
    r"okhttp3\.\w+|"
    r"okio\.\w+|"
    r"java\.(?:io|nio|net|sql|lang\.reflect|util\.prefs|util\.logging)\.\w+|"
    r"java\.lang\.(?:Runtime|ProcessBuilder|Process|System)\b|"
    r"java\.util\.ServiceLoader\b|"
    r"javax\.\w+|"
    r"kotlin\.(?:io|reflect|system|concurrent)\.\w+|"
    r"kotlinx\.coroutines\.(?:android|Dispatchers)\b|"
    r"dev\.armyja\.cindylite\.R\b|"
    r"dev\.armyja\.cindylite\.(?!core\.)[A-Za-z_][A-Za-z0-9_.]*"
    r")"
)

_TEST_FORBIDDEN_PREFIXES = (
    "android.",
    "androidx.",
    "com.google.android.",
    "org.json.",
    "okhttp3.",
    "okio.",
    "kotlinx.coroutines.android.",
)

_UI_DUPLICATE_DECL_PATTERNS = (
    (re.compile(r"\benum\s+class\s+Group\b"), "duplicate authoritative enum class Group in ui"),
    (re.compile(r"\benum\s+class\s+BoardSort\b"), "duplicate authoritative enum class BoardSort in ui"),
    (re.compile(r"\benum\s+class\s+Period\b"), "duplicate authoritative enum class Period in ui"),
    (re.compile(r"\bdata\s+class\s+TaskFilter\b"), "duplicate authoritative data class TaskFilter in ui"),
    (re.compile(r"\b(?:data\s+)?class\s+BoardSections\b"), "duplicate authoritative BoardSections in ui"),
)

_GLOBAL_DUPLICATE_DECL_PATTERNS = (
    (re.compile(r"\bfun\s+buildBoardSections\b"), "duplicate authoritative fun buildBoardSections in app"),
    (re.compile(r"\bfun\s+TaskFilter\s*\.\s*dateRange\s*\("), "duplicate authoritative TaskFilter.dateRange in app"),
)

_EXPECTED_UI_TYPEALIASES = {
    "Group": f"{CORE_BOARD_PACKAGE}.Group",
    "BoardSort": f"{CORE_BOARD_PACKAGE}.BoardSort",
    "Period": f"{CORE_BOARD_PACKAGE}.Period",
    "TaskFilter": f"{CORE_BOARD_PACKAGE}.TaskFilter",
    "BoardSections": f"{CORE_BOARD_PACKAGE}.BoardSectionResult<BoardEntry>",
}

_TYPEALIAS_RE = re.compile(
    r"(?m)^\s*(?:internal\s+|public\s+|private\s+)?typealias\s+"
    r"(Group|BoardSort|Period|TaskFilter|BoardSections)\s*=\s*([^\n]+?)\s*$"
)


def _strip_comments(text: str) -> str:
    """Strip // and /* */ comments in Gradle .kts files while keeping string literals intact."""
    n, out, i = len(text), list(text), 0
    while i < n:
        c, two = text[i], text[i : i + 2]
        if text.startswith('"""', i):
            end = text.find('"""', i + 3)
            i = n if end == -1 else end + 3
        elif c == '"':
            i += 1
            while i < n:
                if text[i] == "\\":
                    i += 2
                elif text[i] == '"':
                    i += 1
                    break
                else:
                    i += 1
        elif two == "//":
            end = text.find("\n", i)
            end = n if end == -1 else end
            for k in range(i, end):
                out[k] = " "
            i = end
        elif two == "/*":
            start, depth, i = i, 1, i + 2
            while i < n and depth:
                pair = text[i : i + 2]
                if pair in ("/*", "*/"):
                    depth += 1 if pair == "/*" else -1
                    i += 2
                else:
                    i += 1
            for k in range(start, i):
                if out[k] != "\n":
                    out[k] = " "
        else:
            i += 1
    return "".join(out)


def _line_no(text: str, pos: int) -> int:
    return text.count("\n", 0, pos) + 1


def _strip_pkg_and_imports(masked: str) -> str:
    return "\n".join(
        "" if line.lstrip().startswith(("package ", "import ")) else line
        for line in masked.splitlines()
    )


def _is_forbidden_import(target: str) -> str | None:
    if _IMPLICIT_CLOCK_IMPORT_RE.match(target):
        return f"implicit clock import '{target}' (pass explicit date/today or Clock)"
    if target.startswith("java."):
        if not (target.startswith("java.time.") or target.startswith("java.util.")):
            return f"forbidden java import '{target}' (only java.time and java.util allowed)"
    if target.startswith("javax."):
        return f"forbidden javax import '{target}'"
    for prefix in _FORBIDDEN_IMPORT_PREFIXES:
        if target.startswith(prefix) or target == prefix.rstrip("."):
            return f"forbidden platform/IO/UI import '{target}'"
    if target.startswith("dev.armyja.cindylite."):
        if not (target.startswith(CORE_PACKAGE_PREFIX + ".") or target == CORE_PACKAGE_PREFIX):
            return f"forbidden reverse dependency import '{target}'"
    return None


def _is_forbidden_test_import(target: str) -> str | None:
    for prefix in _TEST_FORBIDDEN_PREFIXES:
        if target.startswith(prefix) or target == prefix.rstrip("."):
            return f"forbidden platform/UI import in core test '{target}'"
    if target.startswith("dev.armyja.cindylite."):
        if not (target.startswith(CORE_PACKAGE_PREFIX + ".") or target == CORE_PACKAGE_PREFIX):
            return f"forbidden reverse dependency import in core test '{target}'"
    return None


def _check_gradle_graph(root: Path, errors: list[str]) -> None:
    settings_path = root / "settings.gradle.kts"
    if not settings_path.is_file():
        errors.append("missing settings.gradle.kts")
        return
    settings_text = _strip_comments(settings_path.read_text(encoding="utf-8"))
    included: set[str] = set()
    for call in _INCLUDE_CALL_RE.finditer(settings_text):
        for mod in _QUOTED_MOD_RE.finditer(call.group(1)):
            name = mod.group(1)
            included.add(name if name.startswith(":") else f":{name}")
    if ":app" not in included:
        errors.append("settings.gradle.kts does not include ':app'")
    if ":core" not in included:
        errors.append("settings.gradle.kts does not include ':core'")

    graph: dict[str, set[str]] = {}
    for mod in sorted(included):
        rel = mod.lstrip(":").replace(":", "/")
        kts = root / rel / "build.gradle.kts"
        if not kts.is_file():
            errors.append(f"missing {rel}/build.gradle.kts for included module {mod}")
            continue
        raw = _strip_comments(kts.read_text(encoding="utf-8"))
        deps = {m.group(1) for m in _PROJECT_DEP_RE.finditer(raw)}
        graph[mod] = deps
        if mod == ":core":
            # Full dependency allowlist across all 4 classpaths is enforced by Gradle's
            # verifyCoreDependencies task; here we reject any project(...) edge immediately.
            if deps:
                errors.append(f"core/build.gradle.kts must not depend on any project module: {sorted(deps)}")
            if "verifyCoreDependencies" not in raw:
                errors.append("core/build.gradle.kts must wire verifyCoreDependencies classpath allowlist")
        if mod == ":app" and ":core" not in deps:
            errors.append("app/build.gradle.kts must declare project(':core') dependency")

    try:
        TopologicalSorter(graph).prepare()
    except CycleError as error:
        cycle = error.args[1]
        errors.append(f"module dependency cycle detected: {' -> '.join(cycle)}")


def _check_core_sources(root: Path, errors: list[str]) -> None:
    board_dir = root / "core/src/main/kotlin/dev/armyja/cindylite/core/board"
    if not board_dir.is_dir() or not any(board_dir.rglob("*.kt")):
        errors.append("missing Kotlin sources under core/src/main/kotlin/dev/armyja/cindylite/core/board/")
        return

    core_main = root / "core/src/main"
    for java_file in sorted(core_main.rglob("*.java")):
        errors.append(f"{java_file.relative_to(root)}: Java sources are not allowed in :core (use pure Kotlin)")

    for kt in sorted(core_main.rglob("*.kt")):
        rel = kt.relative_to(root)
        text = kt.read_text(encoding="utf-8")
        masked, err = _mask_kotlin(text, rel)
        if err:
            errors.append(err)
            continue
        pkg_match = _PACKAGE_RE.search(masked)
        if not pkg_match:
            errors.append(f"{rel}: missing package declaration")
        else:
            pkg = pkg_match.group(1)
            if kt.is_relative_to(board_dir) and pkg != CORE_BOARD_PACKAGE:
                errors.append(f"{rel}: expected package {CORE_BOARD_PACKAGE}, found {pkg}")
            elif not (pkg == CORE_PACKAGE_PREFIX or pkg.startswith(CORE_PACKAGE_PREFIX + ".")):
                errors.append(f"{rel}: package '{pkg}' must stay under {CORE_PACKAGE_PREFIX}")
        clock_aliases: set[str] = set()
        for m in _IMPORT_RE.finditer(masked):
            target, alias = m.group(1), m.group(2)
            reason = _is_forbidden_import(target)
            if reason:
                errors.append(f"{rel}:{_line_no(masked, m.start())}: {reason}")
            if alias and target in {f"java.time.{t}" for t in _CLOCK_TYPES}:
                clock_aliases.add(alias)
        body = _strip_pkg_and_imports(masked)
        for m in _FORBIDDEN_FQN_RE.finditer(body):
            errors.append(f"{rel}:{_line_no(body, m.start())}: forbidden fully-qualified reference '{m.group(0)}'")
        for m in _IMPLICIT_CLOCK_RE.finditer(body):
            errors.append(
                f"{rel}:{_line_no(body, m.start())}: implicit clock call '{m.group(0).strip()}' (pass explicit date/today or Clock)"
            )
        if clock_aliases:
            alias_re = re.compile(r"(?<![A-Za-z0-9_.])(?:" + "|".join(sorted(map(re.escape, clock_aliases))) + r")\.now\s*\(\s*\)")
            for m in alias_re.finditer(body):
                errors.append(
                    f"{rel}:{_line_no(body, m.start())}: implicit clock call via alias '{m.group(0).strip()}'"
                )

    core_test = root / "core/src/test"
    if core_test.is_dir():
        for java_file in sorted(core_test.rglob("*.java")):
            errors.append(f"{java_file.relative_to(root)}: Java sources are not allowed in :core tests (use pure Kotlin)")
        for kt in sorted(core_test.rglob("*.kt")):
            rel = kt.relative_to(root)
            text = kt.read_text(encoding="utf-8")
            masked, err = _mask_kotlin(text, rel)
            if err:
                errors.append(err)
                continue
            for m in _IMPORT_RE.finditer(masked):
                reason = _is_forbidden_test_import(m.group(1))
                if reason:
                    errors.append(f"{rel}:{_line_no(masked, m.start())}: {reason}")
            body = _strip_pkg_and_imports(masked)
            for m in _FORBIDDEN_FQN_RE.finditer(body):
                token = m.group(0)
                if token.startswith(("java.", "javax.", "kotlin.")):
                    continue
                errors.append(f"{rel}:{_line_no(body, m.start())}: forbidden platform/reverse reference in core test '{token}'")


def _check_app_no_duplicates(root: Path, errors: list[str]) -> None:
    app_main = root / "app/src/main"
    if not app_main.is_dir():
        errors.append("missing app/src/main directory")
        return
    uses_core_board = False
    for kt in sorted(app_main.rglob("*.kt")):
        rel = kt.relative_to(root)
        text = kt.read_text(encoding="utf-8")
        masked, err = _mask_kotlin(text, rel)
        if err:
            errors.append(err)
            continue
        if CORE_BOARD_PACKAGE in masked:
            uses_core_board = True
        pkg_match = _PACKAGE_RE.search(masked)
        in_ui = pkg_match is not None and pkg_match.group(1) == UI_PACKAGE
        for pattern, message in _GLOBAL_DUPLICATE_DECL_PATTERNS:
            for m in pattern.finditer(masked):
                errors.append(f"{rel}:{_line_no(masked, m.start())}: {message}")
        if in_ui:
            for pattern, message in _UI_DUPLICATE_DECL_PATTERNS:
                for m in pattern.finditer(masked):
                    errors.append(f"{rel}:{_line_no(masked, m.start())}: {message}")
            for m in _TYPEALIAS_RE.finditer(masked):
                alias_name = m.group(1)
                target = re.sub(r"\s+", "", m.group(2))
                expected = _EXPECTED_UI_TYPEALIASES[alias_name]
                if target != expected:
                    errors.append(
                        f"{rel}:{_line_no(masked, m.start())}: typealias {alias_name} must point to {expected}, got {target}"
                    )
    if not uses_core_board:
        errors.append(f"app/src/main does not reference {CORE_BOARD_PACKAGE}; core module is unused")


def verify_core_preflight(repo_root: Path) -> list[str]:
    """Run static pure-core architecture, dependency, and duplication checks."""
    errors: list[str] = []
    _check_gradle_graph(repo_root, errors)
    _check_core_sources(repo_root, errors)
    _check_app_no_duplicates(repo_root, errors)
    return errors


def verify_core_reports(repo_root: Path) -> tuple[int, set[str]]:
    """Reuse junit_gate.verify_junit_gate for independent :core JVM test XML reports."""
    test_root = repo_root / "core/src/test"
    kotlin_root = test_root / "kotlin"
    if test_root.is_dir():
        stray = sorted(
            str(p.relative_to(repo_root))
            for p in (*test_root.rglob("*.kt"), *test_root.rglob("*.java"))
            if not p.is_relative_to(kotlin_root) or p.suffix == ".java"
        )
        if stray:
            raise GateError(f"Core tests must be Kotlin files under core/src/test/kotlin/: {stray}")
    return verify_junit_gate(
        report_dir=repo_root / "core/build/test-results/test",
        source_root=kotlin_root,
        required_suites={REQUIRED_CORE_SUITE},
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Issue #39 pure-core architecture gate")
    parser.add_argument("--reports", action="store_true", help="Also verify core JUnit XML reports")
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[1])
    args = parser.parse_args(argv)
    root = args.root.resolve()

    errors = verify_core_preflight(root)
    if errors:
        for err in errors:
            print(f"ERROR: {err}", file=sys.stderr)
        return 1

    if args.reports:
        try:
            total, suites = verify_core_reports(root)
        except GateError as exc:
            print(f"ERROR: {exc}", file=sys.stderr)
            return 1
        print(f"core_gate: preflight ok; {total} core tests passed across {len(suites)} suite(s)")
    else:
        print("core_gate: preflight ok")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
