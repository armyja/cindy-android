"""Policy guard for main PRs: runs from trusted base, never executes PR code."""
from __future__ import annotations

import argparse
from pathlib import Path
import re
import subprocess
import sys
import tempfile

from junit_gate import discover_test_suites

TEST_ROOT = "app/src/test/java"
CORE_TEST_ROOT = "core/src/test/kotlin"
PROTECTED_TEST_PREFIXES = ("app/src/test/", "core/src/test/")
_SHA_RE = re.compile(r"^[0-9a-f]{40}$")
_SUPPRESS_RE = re.compile(r"@(?:file:)?Suppress(?:Lint|Warnings)?\b|\btools:ignore\s*=|//\s*noinspection\b")
_SENSITIVE_PREFIXES = (".github/", "scripts/", "lint-rules/", "app/src/benchmark/", "gradle/")
_SENSITIVE_NAMES = frozenset({"gradle.properties", "gradlew", "gradlew.bat", "lint.xml", "lint-baseline.xml", "lint-reviewed.txt", "proguard-rules.pro"})
_CODE_SUFFIXES = (".kt", ".java", ".xml", ".gradle", ".kts")


def _git(repo: Path, args: list[str], data: bytes | None = None) -> bytes:
    proc = subprocess.run(
        ["git", "--literal-pathspecs", "--no-pager", "-c", "core.fsmonitor=false", "-c", "core.hooksPath=/dev/null", *args],
        cwd=repo, input=data, capture_output=True, check=False,
    )
    if proc.returncode != 0:
        raise ValueError(f"git {' '.join(args[:3])} failed: {proc.stderr.decode('utf-8', 'replace').strip()}")
    return proc.stdout


def _check_sha(repo: Path, label: str, sha: str) -> str:
    if not _SHA_RE.fullmatch(sha):
        raise ValueError(f"Invalid {label} SHA (must be 40 lowercase hex chars): {sha!r}")
    if _git(repo, ["cat-file", "-t", sha]).decode().strip() != "commit":
        raise ValueError(f"{label} is not a commit object: {sha}")
    return sha


def _sensitive_reason(path: str) -> str | None:
    norm = path.replace("\\", "/")
    name = norm.rsplit("/", 1)[-1]
    if norm.startswith(_SENSITIVE_PREFIXES):
        return f"protected path: {norm}"
    if name in _SENSITIVE_NAMES or name.endswith((".gradle", ".gradle.kts")):
        return f"build/lint config: {norm}"
    if "baseline" in name.lower() and name.lower().endswith((".json", ".xml", ".txt")):
        return f"baseline file: {norm}"
    return None


def _changed_entries(repo: Path, base: str, head: str) -> list[tuple[str, str | None]]:
    raw = _git(repo, ["diff", "--no-ext-diff", "--no-textconv", "-M", "--name-status", "-z", base, head])
    parts, entries, i = raw.decode("utf-8", "surrogateescape").split("\0"), [], 0
    while i < len(parts) and parts[i]:
        step = 3 if parts[i].startswith(("R", "C")) else 2
        entries.append((parts[i + 1], parts[i + 2] if step == 3 else None))
        i += step
    return entries


def _load_suites(
    repo: Path,
    sha: str,
    root: str = TEST_ROOT,
    required: bool = True,
) -> tuple[dict[str, set[str]], list[str]]:
    raw = _git(repo, ["ls-tree", "-r", "-z", sha, "--", root])
    blobs: list[tuple[str, str]] = []
    for entry in raw.split(b"\0"):
        if not entry:
            continue
        meta, path_b = entry.split(b"\t", 1)
        mode, kind, oid = meta.decode().split(" ", 2)
        path = path_b.decode("utf-8", "replace")
        if mode == "120000":
            return {}, [f"{sha[:12]}:{path}: symlink not allowed in {root}"]
        if kind == "blob" and path.endswith(".kt"):
            blobs.append((oid, path))
    if not blobs:
        if not required:
            return {}, []
        return {}, [f"Missing test source tree '{root}' at {sha[:12]}"]
    payload = _git(repo, ["cat-file", "--batch"], "".join(f"{oid}\n" for oid, _ in blobs).encode())
    with tempfile.TemporaryDirectory() as tmp:
        tmp_path, pos = Path(tmp).resolve(), 0
        for _, rel in blobs:
            nl = payload.index(b"\n", pos)
            size = int(payload[pos:nl].decode().split()[2])
            body, pos = payload[nl + 1:nl + 1 + size], nl + 2 + size
            target = (tmp_path / rel).resolve()
            if tmp_path not in target.parents:
                return {}, [f"Path traversal rejected: {rel}"]
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(body)
        return discover_test_suites(tmp_path / root)


def _changed_standards(repo: Path, base: str, head: str, path: str) -> list[str]:
    if not path.endswith(_CODE_SUFFIXES):
        return []
    diff = _git(repo, ["diff", "--text", "--no-ext-diff", "--no-textconv", "--no-color", "-U0", base, head, "--", path])
    reasons = set()
    is_protected_test = path.startswith(PROTECTED_TEST_PREFIXES)
    for line in diff.decode("utf-8", "replace").splitlines():
        if line.startswith("+") and not line.startswith("+++ ") and _SUPPRESS_RE.search(line[1:]):
            reasons.add(f"added lint suppression in {path!r}")
        # A renamed method isn't the only way to weaken coverage. Additions remain automatic.
        if is_protected_test and line.startswith("-") and not line.startswith("--- "):
            if line[1:].strip() not in ("", "{", "}"):
                reasons.add(f"existing test code changed in {path!r}")
    return sorted(reasons)


def _diff_suites(base_suites: dict[str, set[str]], head_suites: dict[str, set[str]], findings: list[str]) -> None:
    for suite in sorted(base_suites):
        if suite not in head_suites:
            findings.append(f"deleted or renamed test suite: {suite}")
        else:
            findings.extend(
                f"deleted or renamed @Test method: {suite}.{m}"
                for m in sorted(base_suites[suite] - head_suites[suite])
            )


def evaluate(repo: Path, base: str, head: str, approved: str | None = None) -> list[str]:
    """Return blocking error strings; empty list means PR satisfies main policy."""
    base, head = _check_sha(repo, "base", base), _check_sha(repo, "head", head)
    if approved is not None and not _SHA_RE.fullmatch(approved):
        raise ValueError(f"Invalid approved SHA (40 lowercase hex required): {approved!r}")
    findings: list[str] = []
    for p1, p2 in _changed_entries(repo, base, head):
        findings.extend(r for p in (p1, p2) if p and (r := _sensitive_reason(p)))
        for path in (p1, p2):
            if path:
                findings.extend(_changed_standards(repo, base, head, path))

    # A base predating the separate JVM project has no core test tree.
    for root, label in ((TEST_ROOT, ""), (CORE_TEST_ROOT, "core ")):
        before, problems = _load_suites(repo, base, root, required=root == TEST_ROOT)
        if problems:
            raise ValueError(f"Invalid base {label}test tree: " + "; ".join(problems))
        after, problems = _load_suites(repo, head, root, required=root == TEST_ROOT)
        if problems:
            return [f"head {label}test problem: {p}" for p in problems]
        _diff_suites(before, after, findings)
    if not findings:
        return []
    findings = sorted(dict.fromkeys(findings))
    for label, cond in (
        ("Sensitive changes require --approved <40-hex head SHA>:", approved is None),
        ("Self-approval rejected: --approved cannot equal --base", approved == base),
        (f"Approval expired/mismatched: approved={approved} != head={head}", approved != head),
    ):
        if cond:
            return [label] + findings
    return []


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=Path("."))
    parser.add_argument("--base", required=True)
    parser.add_argument("--head", required=True)
    parser.add_argument("--approved")
    opts = parser.parse_args(argv)
    try:
        errors = evaluate(opts.repo, opts.base, opts.head, opts.approved)
    except ValueError as err:
        print(f"policy-guard error: {err}", file=sys.stderr)
        return 2
    return (print("\n".join(errors), file=sys.stderr) or 1) if errors else 0


if __name__ == "__main__":
    raise SystemExit(main())
