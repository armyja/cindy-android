"""Match individual reviewed warnings across line moves. Never accept errors as debt."""
from collections import Counter
from hashlib import sha256
from pathlib import Path
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[1]
REVIEW = ROOT / "scripts/lint-reviewed.txt"
REVIEWABLE = {"ChromeOsAbiSupport", "DiscouragedApi", "UnusedAttribute", "UseKtx", "VectorPath"}
DETECTOR = "dev.armyja.lint.LiteDetectorTest"
REQUIRED_DETECTOR_TESTS = {
    "testBoundedWorkRejectsCallsButNotStringsOrNamesakes",
    "testWebViewSettingsCheckTheArgumentAndReceiver",
    "testDecisionsRequireAScopedHandlerEvenWithAConstantChannel",
    "testConfirmationWritesStayInTheReviewedMethodIncludingConcreteLinks",
    "testScopeAndBlockingAreResolvedAgainstCoroutines",
}


def verify_detector_tests(directory):
    """Keep each critical check covered when unrelated tests are added."""
    report = directory / f"TEST-{DETECTOR}.xml"
    try:
        root = ElementTree.parse(report).getroot()
    except (OSError, ElementTree.ParseError) as error:
        raise ValueError(f"Cannot read detector test report: {report}") from error
    cases = root.findall("testcase")
    if (root.tag != "testsuite" or root.get("name") != DETECTOR or
            root.get("tests") != str(len(cases)) or
            any(root.get(k) != "0" for k in ("skipped", "failures", "errors"))):
        raise ValueError("Invalid or incomplete Lint detector test suite")
    names = set()
    for case in cases:
        name = case.get("name")
        if (case.get("classname") != DETECTOR or not name or name in names or
                any(case.find(k) is not None for k in ("skipped", "failure", "error"))):
            raise ValueError(f"Invalid Lint detector test: {name}")
        names.add(name)
    missing = REQUIRED_DETECTOR_TESTS - names
    if missing:
        raise ValueError("Missing Lint detector tests: " + ", ".join(sorted(missing)))
    return len(names)


def warning_key(issue):
    code = issue.get("id")
    location = issue.find("location")
    if location is None or not location.get("file"):
        raise ValueError(f"Missing Lint location for {code}")
    # Keep the exact offending declaration and Lint diagnostic. Line numbers and
    # checkout prefixes differ between CI and local runs.
    path = Path(location.get("file")).resolve().relative_to(ROOT).as_posix()
    evidence = "\n".join(issue.get(k, "").strip() for k in ("message", "errorLine1"))
    return f"{code} {path} {sha256(evidence.encode()).hexdigest()[:24]}"


def verify_lint(report, review=REVIEW):
    root = ElementTree.parse(report).getroot()
    if root.tag != "issues" or not root.get("by", "").startswith("lint "):
        raise ValueError("Expected an Android Lint XML report")
    approved = Counter(line.strip() for line in review.read_text().splitlines()
                       if line.strip() and not line.lstrip().startswith("#"))
    found = Counter()
    for issue in root.findall("issue"):
        code, severity = issue.get("id"), issue.get("severity")
        if not code or severity not in {"Warning", "Information", "Informational"}:
            raise ValueError(f"Blocking Lint issue: {code} ({severity})")
        # Newer dependency metadata varies across machines and publication dates.
        if severity != "Warning" or code == "GradleDependency":
            continue
        if code not in REVIEWABLE:
            raise ValueError(f"Unreviewable Lint warning: {code}")
        found[warning_key(issue)] += 1

    new, stale = found - approved, approved - found
    if new or stale:
        changes = ["Unexpected Lint warning: " + key for key in sorted(new.elements())]
        changes += ["Remove resolved Lint exception: " + key for key in sorted(stale.elements())]
        raise ValueError("\n".join(changes))
    return sum(found.values())
