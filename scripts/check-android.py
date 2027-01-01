"""Check the actual release build, offline fixtures and deterministic performance tests."""
from collections import Counter
import os
from pathlib import Path
import re
import subprocess
from xml.etree import ElementTree
from zipfile import ZipFile

os.chdir(Path(__file__).resolve().parents[1])
build = Path("app/build")


def require(ok, reason):
    if not ok:
        raise SystemExit(reason)


# Ratchet existing lint debt by issue category. SDK repository metadata for newer
# dependencies varies by date and runner, so version suggestions remain advisory.
limits = dict(PluralsCandidate=20, VectorPath=17, UseKtx=11, UnusedAttribute=1,
              AppBundleLocaleChanges=1, DiscouragedApi=1, ChromeOsAbiSupport=1,
              ObsoleteSdkInt=1, IconLocation=1)
issues = ElementTree.parse(build / "reports/lint-results-release.xml").getroot()
counts = Counter()
for issue in issues.findall("issue"):
    code = issue.get("id")
    require(issue.get("severity") not in ("Error", "Fatal"), f"Lint error: {code}")
    if issue.get("severity") == "Warning" and code != "GradleDependency":
        counts[code] += 1
for code, count in counts.items():
    require(count <= limits.get(code, 0), f"New lint warnings for {code}: {count} > {limits.get(code, 0)}")

suites = set()
total = 0
for report in (build / "test-results/testDebugUnitTest").glob("TEST-*.xml"):
    suite = ElementTree.parse(report).getroot()
    name = suite.attrib["name"].split(".")[-1]
    require(all(int(suite.get(k, "0")) == 0 for k in ("skipped", "failures", "errors")),
            f"Test failed or skipped: {name}")
    if int(suite.attrib["tests"]):
        suites.add(name)
        total += int(suite.attrib["tests"])
required = {"AgentTunnelNativeTest", "AgentTunnelTest", "ForegroundSyncTest", "VisibleTimersTest",
            "ChatPollingTest", "BoardRefreshTest", "CardSegmentsTest", "MessageSlicesTest", "LocalizationTest",
            "BoardSearchSessionTest", "TaskContentSearchTest", "BoardSearchRowsTest", "SearchContextTest",
            "GroupStateTest", "AutomationTriggerTest", "WebLinksTest"}
require(not required - suites, f"Missing suites: {sorted(required - suites)}")

aapt = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0/aapt"
for variant in ("release", "preview", "benchmark"):
    apk, = (build / f"outputs/apk/{variant}").glob("*.apk")
    package = "dev.armyja.cindylite" + ("" if variant == "release" else "." + variant)
    permissions = subprocess.check_output([aapt, "dump", "permissions", apk], text=True)
    require(permissions.splitlines()[0] == f"package: {package}", f"Wrong package: {variant}")
    declared = set(re.findall(r"uses-permission[^:]*: name='([^']+)'", permissions))
    declared.discard(package + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
    expected = set() if variant == "benchmark" else {"android.permission.INTERNET", "android.permission.CAMERA"}
    require(declared == expected, f"Check {variant} permissions: {sorted(declared ^ expected)}")
    # ARM64 only. Current compressed APKs are about 6 MiB, including the native tunnel.
    require(apk.stat().st_size <= 8 * 1024 * 1024, f"{variant} exceeds 8 MiB")
    with ZipFile(apk) as archive:
        for name in ("LICENSE", "NOTICE", "THIRD_PARTY_NOTICES.md"):
            require(archive.read(f"assets/{name}") == Path(name).read_bytes(), f"{variant}: {name}")
        if variant != "benchmark":
            require("lib/arm64-v8a/liblite_agentnet.so" in archive.namelist(), "Missing native library")
    print(f"{variant}: {apk.stat().st_size} bytes")
print(f"{total} tests, {len(suites)} suites, lint and package checks passed")
