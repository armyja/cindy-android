"""Strict Kotlin source <-> JUnit XML completeness gate (Python 3 stdlib only)."""
from __future__ import annotations

from pathlib import Path
import re
from xml.etree import ElementTree


class GateError(ValueError):
    """Raised with an actionable diagnostic when test verification fails."""


_WS_RE = re.compile(r"\s*")
_IDENT_RE = re.compile(r"[A-Za-z_][A-Za-z0-9_]*")
_QUAL_RE = re.compile(r"[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)*")
_INT_RE = re.compile(r"^\d+$")
_IMPORT_ALIAS_RE = re.compile(r"(?m)^\s*import\s+org\.junit\.(Test|Ignore)\s+as\s+([A-Za-z_][A-Za-z0-9_]*)")
_PACKAGE_RE = re.compile(r"(?m)^\s*package\s+([A-Za-z_][A-Za-z0-9_.]*)\s*(?:;|\s*$)")
_LABEL_KW = frozenset({"return", "break", "continue", "this", "super"})
_FUN_MODS = frozenset({
    "public", "internal", "private", "protected", "open", "final", "override",
    "suspend", "inline", "tailrec", "operator", "infix", "external", "expect", "actual",
})
_MODIFIERS = _FUN_MODS | {
    "abstract", "data", "sealed", "value", "inner", "annotation", "enum",
    "crossinline", "noinline", "const", "lateinit", "vararg",
}
_DECL_BOUNDARY = frozenset({"fun", "val", "var", "class", "object", "interface", "package", "import", "typealias"})


def _line(text: str, pos: int) -> int:
    return text.count("\n", 0, pos) + 1


def _ws(s: str, i: int) -> int:
    return _WS_RE.match(s, i).end()


def _balanced(s: str, i: int, open_ch: str, close_ch: str) -> int | None:
    depth = 0
    for j in range(i, len(s)):
        if s[j] == open_ch:
            depth += 1
        elif s[j] == close_ch:
            depth -= 1
            if depth == 0:
                return j + 1
    return None


def _mask_kotlin(text: str, source: Path) -> tuple[str, str | None]:
    """Blank comments, strings and char literals while preserving newlines and ${...} code."""
    n, out, i, tpl = len(text), list(text), 0, []

    def blank(a: int, b: int) -> None:
        for k in range(a, b):
            if out[k] != "\n":
                out[k] = " "

    def scan_string(j: int) -> int | None:
        while j < n:
            c = text[j]
            if c == "\\":
                blank(j, min(j + 2, n))
                j += 2
            elif c == "\n":
                return None
            elif c == '"':
                out[j] = " "
                return j + 1
            elif text[j:j + 2] == "${":
                blank(j, j + 2)
                tpl.append(0)
                return j + 2
            else:
                blank(j, j + 1)
                j += 1
        return None

    while i < n:
        c, two = text[i], text[i:i + 2]
        if tpl and c in "{}":
            if c == "{":
                tpl[-1] += 1
                i += 1
            elif tpl[-1]:
                tpl[-1] -= 1
                i += 1
            else:
                tpl.pop()
                out[i] = " "
                nxt = scan_string(i + 1)
                if nxt is None:
                    return "", f"{source}:{_line(text, i)}: unterminated string literal after template"
                i = nxt
        elif two == "//":
            end = text.find("\n", i)
            end = n if end == -1 else end
            blank(i, end)
            i = end
        elif two == "/*":
            start, depth, i = i, 1, i + 2
            while i < n and depth:
                pair = text[i:i + 2]
                if pair in ("/*", "*/"):
                    depth += 1 if pair == "/*" else -1
                    i += 2
                else:
                    i += 1
            if depth:
                return "", f"{source}:{_line(text, start)}: unterminated block comment"
            blank(start, i)
        elif text.startswith('"""', i):
            end = text.find('"""', i + 3)
            if end == -1:
                return "", f"{source}:{_line(text, i)}: unterminated raw string literal"
            end += 3
            while end < n and text[end] == '"':
                end += 1
            blank(i, end)
            i = end
        elif c == '"':
            out[i] = " "
            nxt = scan_string(i + 1)
            if nxt is None:
                return "", f"{source}:{_line(text, i)}: unterminated string literal"
            i = nxt
        elif c == "'":
            j = i + 1
            while j < n and text[j] != "\n":
                if text[j] == "\\":
                    j += 2
                elif text[j] == "'":
                    blank(i, j + 1)
                    i = j + 1
                    break
                else:
                    j += 1
            else:
                return "", f"{source}:{_line(text, i)}: unterminated char literal"
        else:
            i += 1

    return ("", f"{source}: unterminated string template expression") if tpl else ("".join(out), None)


def _read_annotation(s: str, i: int) -> tuple[str | None, int | None]:
    m = _QUAL_RE.match(s, i + 1)
    if not m:
        return None, None
    name, j = m.group(0), m.end()
    if j < len(s) and s[j] == ":":
        m2 = _QUAL_RE.match(s, _ws(s, j + 1))
        if not m2:
            return None, None
        name, j = f"{name}:{m2.group(0)}", m2.end()
    k = _ws(s, j)
    if k < len(s) and s[k] == "(":
        end = _balanced(s, k, "(", ")")
        return name, end
    return name, j


def _is_kotlin_label(s: str, i: int, prev_word: str) -> bool:
    if i == 0 or not (s[i - 1].isalnum() or s[i - 1] == "_"):
        return False
    nxt = s[i + 1] if i + 1 < len(s) else ""
    return prev_word in _LABEL_KW or not (nxt.isalpha() or nxt == "_")


def _check_test_body(masked: str, after_params: int) -> str | None:
    """Reject missing or empty-shell @Test bodies (empty {}, comment-only {}, = {}, = Unit)."""
    n, j = len(masked), _ws(masked, after_params)
    if j < n and masked[j] == ":":
        j += 1
        while j < n and masked[j] not in "{=":
            if masked[j] in "<(":
                end = _balanced(masked, j, masked[j], ">" if masked[j] == "<" else ")")
                if end is None:
                    return "malformed return type"
                j = end
            else:
                j += 1
    if j >= n or masked[j] not in "{=":
        return "missing test body"
    if masked[j] == "{":
        end = _balanced(masked, j, "{", "}")
        return "unterminated test body" if end is None else ("empty test body" if not masked[j + 1:end - 1].strip() else None)
    k = _ws(masked, j + 1)
    if k < n and masked[k] == "{":
        end = _balanced(masked, k, "{", "}")
        return "unterminated test expression body" if end is None else ("empty test body" if not masked[k + 1:end - 1].strip() else None)
    wm = _IDENT_RE.match(masked, k)
    if wm and wm.group(0) == "Unit":
        eol = masked.find("\n", wm.end())
        tail = masked[wm.end():n if eol == -1 else eol].strip()
        if not tail or tail.startswith(("}", ";")):
            return "empty test body (= Unit)"
    return None if k < n else "missing test body"


def _parse_test_decl(masked: str, raw: str, start: int, ann: str, cls_name: str, source: Path) -> tuple[str | None, int, list[str]]:
    """Parse modifiers, `fun` signature, and body following a @Test annotation."""
    n, line, j, errs = len(masked), _line(raw, start), _ws(masked, start), []
    while j < n:
        if masked[j] == "@":
            extra, end = _read_annotation(masked, j)
            if extra is None or end is None:
                return None, start, [f"{source}:{_line(raw, j)}: malformed annotation after @{ann}"]
            target = extra.split(":", 1)[-1]
            if target in ("Test", "org.junit.Test"):
                errs.append(f"{source}:{_line(raw, j)}: duplicate @{extra} on one declaration")
            elif target.rsplit(".", 1)[-1] == "Ignore":
                errs.append(f"{source}:{_line(raw, j)}: @{extra} is not allowed in unit tests")
            j = _ws(masked, end)
            continue
        wm = _IDENT_RE.match(masked, j)
        if wm and wm.group(0) in _FUN_MODS:
            j = _ws(masked, wm.end())
            continue
        break
    fm = _IDENT_RE.match(masked, j)
    if not fm or fm.group(0) != "fun":
        return None, start, errs + [f"{source}:{line}: @{ann} is not followed by a recognizable fun declaration"]
    name_i = _ws(masked, fm.end())
    if name_i < n and raw[name_i] == "`":
        bt = raw.find("`", name_i + 1)
        name, after_name = (raw[name_i + 1:bt], bt + 1) if bt > name_i + 1 and "\n" not in raw[name_i + 1:bt] else (None, name_i)
    else:
        nm = _IDENT_RE.match(masked, name_i)
        name, after_name = (nm.group(0), nm.end()) if nm else (None, name_i)
    pk = _ws(masked, after_name)
    params_end = _balanced(masked, pk, "(", ")") if name and pk < n and masked[pk] == "(" else None
    if not name or params_end is None:
        return None, after_name, errs + [f"{source}:{line}: could not parse test method signature after @{ann}"]
    body_err = _check_test_body(masked, params_end)
    if body_err:
        errs.append(f"{source}:{line}: test method '{name}' has {body_err}")
    return name, params_end, errs


def _parse_kotlin_test_file(source: Path, source_root: Path) -> tuple[str | None, set[str], list[str]]:
    raw = source.read_text(encoding="utf-8")
    masked, mask_err = _mask_kotlin(raw, source)
    if mask_err is not None:
        return None, set(), [mask_err]

    problems = [
        f"{source}:{_line(masked, m.start())}: aliased import of org.junit.{m.group(1)} ({m.group(2)}) is not supported"
        for m in _IMPORT_ALIAS_RE.finditer(masked)
    ]
    pkg_matches = list(_PACKAGE_RE.finditer(masked))
    package = pkg_matches[0].group(1) if len(pkg_matches) == 1 else None
    if len(pkg_matches) > 1:
        problems.append(f"{source}: multiple package declarations found")

    scopes: list[str] = []
    pending_class: str | None = None
    paren = i = 0
    saw_test = saw_class = False
    methods: set[str] = set()
    cls_name, n, prev_word, prev_ch = source.stem, len(masked), "", ""

    while i < n:
        i = _ws(masked, i)
        if i >= n:
            break
        ch = masked[i]
        if ch in "()":
            paren = paren + 1 if ch == "(" else max(0, paren - 1)
            prev_ch, i = ch, i + 1
        elif ch == "{":
            scopes.append(pending_class if paren == 0 and pending_class else "block")
            pending_class = None if scopes[-1] != "block" else pending_class
            prev_ch, prev_word, i = "{", "", i + 1
        elif ch == "}":
            if scopes:
                scopes.pop()
            pending_class, prev_ch, prev_word, i = None, "}", "", i + 1
        elif ch == "@":
            if _is_kotlin_label(masked, i, prev_word):
                i += 1
                continue
            ann, after_ann = _read_annotation(masked, i)
            line = _line(raw, i)
            if ann is None or after_ann is None:
                problems.append(f"{source}:{line}: malformed annotation")
                if after_ann is None:
                    break
                i = after_ann
                continue
            target = ann.split(":", 1)[-1]
            last = target.rsplit(".", 1)[-1]
            if last == "Ignore":
                saw_test = True
                problems.append(f"{source}:{line}: @{ann} is not allowed in unit tests")
            elif target in ("Test", "org.junit.Test"):
                saw_test = True
                if paren != 0 or not scopes or scopes[-1] != "test_class":
                    problems.append(f"{source}:{line}: @{ann} must be declared directly inside top-level class {cls_name}")
                else:
                    name, after_decl, decl_errs = _parse_test_decl(masked, raw, after_ann, ann, cls_name, source)
                    problems.extend(decl_errs)
                    if name in methods:
                        problems.append(f"{source}:{line}: duplicate @Test method '{name}' in {cls_name}")
                    elif name:
                        methods.add(name)
                    i, prev_word, prev_ch = after_decl, name or "", ")"
                    continue
            elif last.endswith("Test"):
                saw_test = True
                problems.append(f"{source}:{line}: unsupported test annotation @{ann}")
            i, prev_word, prev_ch = after_ann, "", ""
        elif masked[i:i + 2] == "::":
            prev_ch, i = "::", i + 2
        elif (wm := _IDENT_RE.match(masked, i)):
            word, i = wm.group(0), wm.end()
            if paren == 0:
                if word in ("class", "object", "interface") and prev_ch != "::":
                    nm = _IDENT_RE.match(masked, _ws(masked, i)) if not scopes and word == "class" and prev_word != "annotation" else None
                    if nm and nm.group(0) == cls_name:
                        saw_class, pending_class = True, "test_class"
                    else:
                        pending_class = "other_class"
                elif pending_class and word in _DECL_BOUNDARY and prev_word not in _MODIFIERS:
                    pending_class = None
            prev_word, prev_ch = word, ""
        else:
            prev_ch, prev_word, i = ch, "", i + 1

    if not saw_test and not problems:
        return None, set(), []
    if not source.name.endswith("Test.kt"):
        return None, set(), problems + [f"{source}: contains @Test but filename must end with Test.kt; rename it to <ClassName>Test.kt matching its test class"]
    if package is None:
        return None, set(), problems + [f"{source}: add a package declaration so its full class name matches JUnit XML"]
    expected_pkg = ".".join(source.relative_to(source_root).parent.parts)
    if package != expected_pkg:
        problems.append(f"{source}: package '{package}' does not match directory path '{expected_pkg}'")
    if not saw_class:
        return None, set(), problems + [f"{source}: expected one top-level test class named {cls_name} matching the filename; keep helper classes separate in the same file"]
    return f"{package}.{cls_name}", methods, problems


def discover_test_suites(source_root: Path) -> tuple[dict[str, set[str]], list[str]]:
    """Discover all test suites and their exact @Test method names from Kotlin sources."""
    suites, owners, problems = {}, {}, []
    if not source_root.is_dir():
        return suites, [f"Test source root does not exist: {source_root}"]
    for source in sorted(source_root.rglob("*.kt")):
        fqcn, methods, file_problems = _parse_kotlin_test_file(source, source_root)
        problems.extend(file_problems)
        if fqcn is None:
            continue
        if fqcn in owners:
            problems.append(f"Duplicate test class '{fqcn}' declared in both {owners[fqcn]} and {source}")
            continue
        owners[fqcn], suites[fqcn] = source, methods
    return suites, problems


def _xml_int(attrs: dict[str, str], key: str, report: Path, name: str, required: bool = False) -> int:
    raw = attrs.get(key)
    if raw is None:
        if required:
            raise GateError(f"Missing '{key}' attribute in {report.name} ({name})")
        return 0
    if not _INT_RE.match(raw):
        raise GateError(f"Invalid '{key}' value '{raw}' in {report.name} ({name})")
    return int(raw)


def parse_junit_reports(report_dir: Path) -> tuple[dict[str, set[str]], dict[str, Path], int]:
    """Strictly parse every TEST-*.xml in report_dir and return (methods_by_suite, file_by_suite, total)."""
    if not report_dir.is_dir():
        raise GateError(f"Test report directory not found: {report_dir}")
    xml_methods, xml_files, total = {}, {}, 0
    for report in sorted(report_dir.glob("TEST-*.xml")):
        try:
            suite = ElementTree.parse(report).getroot()
        except ElementTree.ParseError as error:
            raise GateError(f"Malformed JUnit XML in {report.name}: {error}") from error
        if suite.tag != "testsuite":
            raise GateError(f"Unexpected root element <{suite.tag}> in {report.name}; expected <testsuite>")
        name = suite.attrib.get("name", "").strip()
        if not name:
            raise GateError(f"Missing testsuite name: {report.name}")
        if name in xml_files:
            raise GateError(f"Duplicate testsuite name '{name}' in {report.name} (already seen in {xml_files[name].name})")
        tests = _xml_int(suite.attrib, "tests", report, name, required=True)
        counts = {k: _xml_int(suite.attrib, k, report, name) for k in ("skipped", "failures", "errors")}
        if any(counts.values()):
            raise GateError(f"Test failed or skipped: {name} ({report.name}: {counts})")
        cases = suite.findall("testcase")
        if len(cases) != tests:
            raise GateError(f"Test count mismatch in {report.name} ({name}): header tests={tests} but found {len(cases)} <testcase> element(s)")
        if tests == 0:
            raise GateError(f"Empty testsuite report with 0 tests: {name} ({report.name})")
        methods: set[str] = set()
        for case in cases:
            method, classname = case.attrib.get("name", ""), case.attrib.get("classname", "")
            if not method or not classname:
                raise GateError(f"Missing testcase name or classname in {report.name} ({name})")
            if classname != name:
                raise GateError(f"Testcase classname mismatch in {report.name} ({name}): method '{method}' has classname '{classname}'")
            bad = next((c.tag for c in case if c.tag in ("skipped", "failure", "error")), None)
            if bad:
                raise GateError(f"Test failed or skipped: {name}.{method} ({report.name} <{bad}>)")
            if method in methods:
                raise GateError(f"Duplicate testcase method '{name}.{method}' in {report.name}")
            methods.add(method)
        xml_files[name], xml_methods[name], total = report, methods, total + tests
    return xml_methods, xml_files, total


def verify_junit_gate(report_dir: Path, source_root: Path, required_suites: set[str]) -> tuple[int, set[str]]:
    """Verify exact 1:1 match of test suites and methods between Kotlin sources and JUnit XML."""
    source_suites, problems = discover_test_suites(source_root)
    if problems:
        raise GateError("Test source convention errors (one *Test.kt per same-named test class):\n" + "\n".join(problems))
    xml_methods, xml_files, total = parse_junit_reports(report_dir)

    for label, missing in (
        ("Key suites missing from test sources", sorted(required_suites - source_suites.keys())),
        ("Missing key suites", sorted(required_suites - xml_methods.keys())),
        ("Test classes did not run", sorted(source_suites.keys() - xml_methods.keys())),
    ):
        if missing:
            raise GateError(f"{label}: {missing}")
    extra_suites = sorted(xml_methods.keys() - source_suites.keys())
    if extra_suites:
        raise GateError(f"Stale or unexpected test suites in XML reports: {[f'{s} ({xml_files[s].name})' for s in extra_suites]}")

    missing_methods = [f"{s}.{m}" for s in sorted(source_suites) for m in sorted(source_suites[s] - xml_methods[s])]
    extra_methods = [f"{s}.{m}" for s in sorted(source_suites) for m in sorted(xml_methods[s] - source_suites[s])]
    if missing_methods:
        raise GateError(f"Missing test methods in XML reports ({len(missing_methods)}): {missing_methods}")
    if extra_methods:
        raise GateError(f"Stale or unexpected test methods in XML reports ({len(extra_methods)}): {extra_methods}")
    return total, set(xml_methods.keys())
