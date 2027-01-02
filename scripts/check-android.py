"""Check the actual release build, offline fixtures and deterministic performance tests."""
import argparse
import os
from pathlib import Path
import re
import subprocess
import sys
from xml.etree import ElementTree
from zipfile import ZipFile

from android_lint import verify_detector_tests, verify_lint

os.chdir(Path(__file__).resolve().parents[1])
build = Path("app/build")


def require(ok, reason):
    if not ok:
        raise SystemExit(reason)


# Keep explicit gates for critical behavior. Every other *Test.kt is discovered
# from source below, so ordinary test classes do not need to be listed twice.
required = {
    "dev.armyja.cindylite.ForegroundSyncTest",
    "dev.armyja.cindylite.QuestionStateTest",
    "dev.armyja.cindylite.WorkerInteractionsTest",
    "dev.armyja.cindylite.tasks.ConfirmationInteractionsTest",
    "dev.armyja.cindylite.tasks.TaskPermissionsEvidenceTest",
    "dev.armyja.cindylite.ui.PermissionPromptTest",
    "dev.armyja.cindylite.tasks.TaskPermissionsTest",
    "dev.armyja.cindylite.tasks.TaskQuestionsTest",
    "dev.armyja.cindylite.tasks.PlanReviewTest",
    "dev.armyja.cindylite.tasks.SetupInteractionsTest",
    "dev.armyja.cindylite.tasks.PluginPageTest",
    "dev.armyja.cindylite.ui.PluginPageBridgeTest",
    "dev.armyja.cindylite.ui.PluginWebDocumentTest",
    "dev.armyja.cindylite.LocalizationTest",
    "dev.armyja.cindylite.agentnet.AgentTunnelNativeTest",
    "dev.armyja.cindylite.agentnet.AgentRelayPoolTest",
    "dev.armyja.cindylite.agentnet.AgentTunnelTest",
    "dev.armyja.cindylite.net.PeerLinksTest",
    "dev.armyja.cindylite.net.DeviceLinkTest",
    "dev.armyja.cindylite.net.DeviceRegistrationTest",
    "dev.armyja.cindylite.update.ReleaseClientTest",
    "dev.armyja.cindylite.ui.FloatingBarsTest",
    "dev.armyja.cindylite.auth.RefreshPortraitTest",
    "dev.armyja.cindylite.im.BuddyReadReceiptTest",
    "dev.armyja.cindylite.im.ChatFilesTest",
    "dev.armyja.cindylite.im.ChatPollingTest",
    "dev.armyja.cindylite.im.CompanionStreamTest",
    "dev.armyja.cindylite.im.GroupStateTest",
    "dev.armyja.cindylite.im.ChatAvatarsTest",
    "dev.armyja.cindylite.im.RoomHistoryTest",
    "dev.armyja.cindylite.ui.BuddyAvatarTest",
    "dev.armyja.cindylite.im.GroupTopicsTest",
    "dev.armyja.cindylite.tasks.AutomationTriggerTest",
    "dev.armyja.cindylite.tasks.BoardRefreshTest",
    "dev.armyja.cindylite.tasks.BuddyRosterTest",
    "dev.armyja.cindylite.tasks.BuddyUnreadTest",
    "dev.armyja.cindylite.tasks.CardSegmentsTest",
    "dev.armyja.cindylite.tasks.ChatPathsTest",
    "dev.armyja.cindylite.tasks.ComputerFilesTest",
    "dev.armyja.cindylite.tasks.ComputerBinaryTest",
    "dev.armyja.cindylite.tasks.CommandSummaryTest",
    "dev.armyja.cindylite.tasks.ToolLabelsTest",
    "dev.armyja.cindylite.tasks.WorkLabelsTest",
    "dev.armyja.cindylite.tasks.DeliveredFileReadTest",
    "dev.armyja.cindylite.tasks.MessageAttachmentsTest",
    "dev.armyja.cindylite.tasks.DeliveredFilesTest",
    "dev.armyja.cindylite.tasks.OrcaMessageSourceTest",
    "dev.armyja.cindylite.tasks.OrcaQueueTest",
    "dev.armyja.cindylite.tasks.PreviewDiskTest",
    "dev.armyja.cindylite.ui.ShareFilesTest",
    "dev.armyja.cindylite.tasks.SearchContextTest",
    "dev.armyja.cindylite.tasks.HistoryViewTest",
    "dev.armyja.cindylite.tasks.WorkContinuationTest",
    "dev.armyja.cindylite.tasks.OpeningHistoryTest",
    "dev.armyja.cindylite.ui.TimelineOpeningTest",
    "dev.armyja.cindylite.ui.WorkPageCacheTest",
    "dev.armyja.cindylite.tasks.HistoryIndexTest",
    "dev.armyja.cindylite.tasks.TaskPreviewsTest",
    "dev.armyja.cindylite.tasks.PreviewTextTest",
    "dev.armyja.cindylite.im.ChatPreviewsTest",
    "dev.armyja.cindylite.ui.HistoryPagingTest",
    "dev.armyja.cindylite.ui.GroupCreationTest",
    "dev.armyja.cindylite.tasks.TaskContentSearchTest",
    "dev.armyja.cindylite.tasks.TeamActionsTest",
    "dev.armyja.cindylite.tasks.TeamApiTest",
    "dev.armyja.cindylite.tasks.TeamPluginTest",
    "dev.armyja.cindylite.tasks.WorkerApiTest",
    "dev.armyja.cindylite.tasks.WorkerInterventionTest",
    "dev.armyja.cindylite.ui.BoardSearchRowsTest",
    "dev.armyja.cindylite.ui.BoardSearchSessionTest",
    "dev.armyja.cindylite.ui.ChatFileSaveTest",
    "dev.armyja.cindylite.ui.DeliveryStageTest",
    "dev.armyja.cindylite.ui.HomeAccountTest",
    "dev.armyja.cindylite.ui.MessageSlicesTest",
    "dev.armyja.cindylite.ui.MessageSpacingTest",
    "dev.armyja.cindylite.ui.HistoryWorkTimingTest",
    "dev.armyja.cindylite.ui.OwnMessageMenuTest",
    "dev.armyja.cindylite.ui.ReplyFoldTest",
    "dev.armyja.cindylite.ui.StreamPacerTest",
    "dev.armyja.cindylite.ui.StreamGrowthTest",
    "dev.armyja.cindylite.ui.SearchContextLayoutTest",
    "dev.armyja.cindylite.ui.TaskBoardTest",
    "dev.armyja.cindylite.ui.SessionModelPickerTest",
    "dev.armyja.cindylite.ui.UnifiedModelPickerTest",
    "dev.armyja.cindylite.ui.PictureFrameTest",
    "dev.armyja.cindylite.ui.TeamPanelTest",
    "dev.armyja.cindylite.ui.WorkerReportTest",
    "dev.armyja.cindylite.ui.VisibleTimersTest",
    "dev.armyja.cindylite.ui.WebLinksTest",
}

test_source_root = Path("app/src/test/java")


def discover_test_suites(source_root):
    """One *Test.kt with @Test declares one same-named test class; helpers are allowed."""
    suites = set()
    problems = []
    for source in sorted(source_root.rglob("*.kt")):
        body = source.read_text(encoding="utf-8")
        if not re.search(r"(?m)^\s*@Test\b", body):
            continue
        if not source.name.endswith("Test.kt"):
            problems.append(f"{source}: contains @Test but filename must end with Test.kt; "
                            "rename it to <ClassName>Test.kt matching its test class")
            continue
        package = re.search(r"(?m)^\s*package\s+([A-Za-z_][A-Za-z0-9_.]*)\s*$", body)
        if package is None:
            problems.append(f"{source}: add a package declaration so its full class name matches JUnit XML")
            continue
        test_class = rf"(?m)^(?:public |internal |private |open |abstract |data |sealed )*class\s+{re.escape(source.stem)}\b"
        if re.search(test_class, body) is None:
            problems.append(f"{source}: expected one top-level test class named {source.stem} "
                            "matching the filename; keep helper classes separate in the same file")
            continue
        suites.add(f"{package.group(1)}.{source.stem}")
    return suites, problems


def verify_test_suites(report_dir, source_root, required_suites):
    suites = set()
    total = 0
    for report in sorted(report_dir.glob("TEST-*.xml")):
        suite = ElementTree.parse(report).getroot()
        name = suite.attrib.get("name")
        require(bool(name), f"Missing testsuite name: {report}")
        require(all(int(suite.get(k, "0")) == 0 for k in ("skipped", "failures", "errors")),
                f"Test failed or skipped: {name}")
        count = int(suite.attrib.get("tests", "0"))
        if count:
            suites.add(name)
            total += count
    source_suites, problems = discover_test_suites(source_root)
    require(not problems, "Test source convention errors (one *Test.kt per same-named test class):\n"
            + "\n".join(problems))
    missing_keys = sorted(required_suites - source_suites)
    require(not missing_keys, f"Key suites missing from test sources: {missing_keys}")
    missing_keys = sorted(required_suites - suites)
    require(not missing_keys, f"Missing key suites: {missing_keys}")
    missing = sorted(source_suites - suites)
    require(not missing, f"Test classes did not run: {missing}")
    return total, suites


def self_test():
    """Offline gate regression: missing, skipped, failed, same short name and helper cases."""
    import tempfile

    def suite(name, tests=1, skipped=0, failures=0, errors=0):
        return (f'<testsuite name="{name}" tests="{tests}" skipped="{skipped}" '
                f'failures="{failures}" errors="{errors}"/>')

    def check(case, sources, reports, required_suites=(), expected=None):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source_root = root / "app/src/test/java"
            report_dir = root / "build/test-results/testDebugUnitTest"
            report_dir.mkdir(parents=True)
            for relative, body in sources.items():
                source = source_root / relative
                source.parent.mkdir(parents=True, exist_ok=True)
                source.write_text(body, encoding="utf-8")
            for index, report in enumerate(reports):
                (report_dir / f"TEST-{case}-{index}.xml").write_text(report, encoding="utf-8")
            try:
                verify_test_suites(report_dir, source_root, set(required_suites))
            except SystemExit as error:
                if expected is None:
                    raise AssertionError(f"{case}: unexpected failure: {error}") from error
                assert expected in str(error.code), f"{case}: {error.code!r} lacks {expected!r}"
            else:
                assert expected is None, f"{case}: expected failure containing {expected!r}"

    test_body = """package pkg
class FooTest {
    @Test fun works() {}
}
private class Helper {
    fun support() {}
}
"""
    check("helper", {"pkg/FooTest.kt": test_body},
          [suite("pkg.FooTest")], ["pkg.FooTest"])
    check("missing", {"pkg/FooTest.kt": test_body},
          [], [], "did not run")
    check("skipped", {"pkg/FooTest.kt": test_body},
          [suite("pkg.FooTest", skipped=1)], ["pkg.FooTest"], "failed or skipped")
    check("failed", {"pkg/FooTest.kt": test_body},
          [suite("pkg.FooTest", failures=1)], ["pkg.FooTest"], "failed or skipped")
    duplicate = {"a/SameTest.kt": test_body.replace("FooTest", "SameTest"),
                 "b/SameTest.kt": test_body.replace("FooTest", "SameTest").replace("package pkg", "package other")}
    check("same-name-partial", duplicate, [suite("pkg.SameTest")],
          [], "other.SameTest")
    check("same-name-both", duplicate,
          [suite("pkg.SameTest"), suite("other.SameTest")], [])
    check("bad-filename", {"pkg/FooCases.kt": test_body.replace("FooTest", "FooCasesTest")},
          [suite("pkg.FooCasesTest")], [], "filename must end with Test.kt")
    check("bad-class", {"pkg/FooTest.kt": "package pkg\nclass OtherTest {\n    @Test fun works() {}\n}\n"},
          [suite("pkg.FooTest")], [], "expected one top-level test class named FooTest")
    check("missing-key", {}, [], ["pkg.KeyTest"], "Key suites missing from test sources")
    print("gate self-test passed: missing, skipped, failed, duplicate short names, helper and convention cases")


variants = ("release", "preview", "benchmark")
parser = argparse.ArgumentParser(description=__doc__)
mode = parser.add_mutually_exclusive_group()
mode.add_argument("--self-test", action="store_true")
mode.add_argument("--only", choices=("lint", "tests", *variants),
                  help="Validate a single CI job. Without this option every gate is required.")
options = parser.parse_args()
if options.self_test:
    self_test()
    sys.exit(0)

if options.only in (None, "lint"):
    try:
        reviewed = verify_lint(build / "reports/lint-results-release.xml")
        detectors = verify_detector_tests(Path("lint-rules/build/test-results/test"))
    except ValueError as error:
        sys.exit(str(error))
    print(f"Lint passed with {reviewed} reviewed warnings and {detectors} detector tests")
if options.only in (None, "tests"):
    total, suites = verify_test_suites(build / "test-results/testDebugUnitTest", test_source_root, required)
    print(f"{total} tests, {len(suites)} suites passed")
if options.only in ("lint", "tests"):
    sys.exit(0)

expected_main_permissions = {
    "android.permission.INTERNET",
    "android.permission.CAMERA",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
}
main_manifest = Path("app/src/main/AndroidManifest.xml").read_text()
manifest_permissions = set(re.findall(r'<uses-permission[^>]*android:name="([^"]+)"', main_manifest))
require(manifest_permissions == expected_main_permissions,
        f"Check main manifest permissions: {sorted(manifest_permissions ^ expected_main_permissions)}")
android = "{http://schemas.android.com/apk/res/android}"
install_permission = "android.permission.REQUEST_INSTALL_PACKAGES"
installer = ElementTree.parse("app/src/release/AndroidManifest.xml").getroot()
require([p.get(android + "name") for p in installer.findall("uses-permission")] == [install_permission],
        "Only the release APK may request installation after a user action")
update_providers = installer.findall("application/provider")
require(len(update_providers) == 1 and update_providers[0].get(android + "name") == ".update.UpdateProvider"
        and update_providers[0].get(android + "exported") == "false"
        and update_providers[0].get(android + "grantUriPermissions") == "true"
        and update_providers[0].get(android + "authorities") == "${applicationId}.update"
        and [m.get(android + "resource") for m in update_providers[0].findall("meta-data")] == ["@xml/update_paths"],
        "Updates must use a private FileProvider")
update_paths = ElementTree.parse("app/src/release/res/xml/update_paths.xml").getroot()
require([(p.tag, p.get("path")) for p in update_paths] == [("cache-path", "lite-updates/")],
        "Only expose the update cache to the installer")
application = ElementTree.fromstring(main_manifest).find("application")
require(application is not None and application.get(android + "allowBackup") == "false"
        and application.get(android + "fullBackupContent") == "false"
        and application.get(android + "usesCleartextTraffic") == "false"
        and application.get(android + "networkSecurityConfig") is None,
        "Check backup and cleartext traffic policy")
providers = application.findall("provider")
require(len(providers) == 2 and all(p.get(android + "exported") == "false" for p in providers),
        "Unexpected or exported file provider")
camera = [p for p in providers if p.get(android + "name") == ".ui.TaskCameraProvider"]
require(len(camera) == 1 and camera[0].get(android + "grantUriPermissions") == "true"
        and camera[0].get(android + "authorities") == "${applicationId}.task.camera"
        and [node.get(android + "resource") for node in camera[0].findall("meta-data")]
        == ["@xml/camera_paths"], "Camera requires a private, dedicated FileProvider")
camera_paths = ElementTree.parse("app/src/main/res/xml/camera_paths.xml").getroot()
require([(p.tag, p.get("path")) for p in camera_paths] == [("cache-path", "task-camera/")],
        "Only expose the camera cache")
sharing = [p for p in providers if p.get(android + "name") == ".ui.OutgoingProvider"]
require(len(sharing) == 1 and sharing[0].get(android + "exported") == "false"
        and sharing[0].get(android + "grantUriPermissions") == "true"
        and sharing[0].get(android + "authorities") == "${applicationId}.outgoing"
        and [node.get(android + "resource") for node in sharing[0].findall("meta-data")]
        == ["@xml/outgoing_paths"], "Sharing requires a private, dedicated FileProvider")
paths = ElementTree.parse("app/src/main/res/xml/outgoing_paths.xml").getroot()
require([(p.tag, p.get("path")) for p in paths] == [("cache-path", "outgoing-shares/")],
        "Share only the dedicated temporary directory")
require(re.search(r'<service[^>]*android:name="\.notify\.NoticeService"[^>]*android:exported="false"'
                  r'[^>]*android:foregroundServiceType="specialUse"', main_manifest, re.S) is not None,
        "Main manifest NoticeService must be unexported specialUse")
require("android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" in main_manifest,
        "Main manifest NoticeService needs PROPERTY_SPECIAL_USE_FGS_SUBTYPE")
benchmark_manifest = Path("app/src/benchmark/AndroidManifest.xml").read_text()
require('tools:node="removeAll"' in benchmark_manifest, "Benchmark must remove all permissions")
require(re.search(r'<service[^>]*android:name="dev\.armyja\.cindylite\.notify\.NoticeService"'
                  r'[^>]*tools:node="remove"', benchmark_manifest, re.S) is not None,
        "Benchmark manifest must remove NoticeService")

aapt = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0/aapt"
for variant in variants if options.only is None else (options.only,):
    apk, = (build / f"outputs/apk/{variant}").glob("*.apk")
    package = "dev.armyja.cindylite" + ("" if variant == "release" else "." + variant)
    permissions = subprocess.check_output([aapt, "dump", "permissions", apk], text=True)
    require(permissions.splitlines()[0] == f"package: {package}", f"Wrong package: {variant}")
    declared = set(re.findall(r"uses-permission[^:]*: name='([^']+)'", permissions))
    declared.discard(package + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
    expected = set() if variant == "benchmark" else expected_main_permissions
    if variant == "release":
        expected = expected | {install_permission}
    require(declared == expected, f"Check {variant} permissions: {sorted(declared ^ expected)}")
    # ARM64 only, including the native tunnel.
    require(apk.stat().st_size <= 8 * 1024 * 1024, f"{variant} exceeds 8 MiB")
    with ZipFile(apk) as archive:
        for name in ("LICENSE", "NOTICE", "THIRD_PARTY_NOTICES.md"):
            require(archive.read(f"assets/{name}") == Path(name).read_bytes(), f"{variant}: {name}")
        native = "arm64-v8a/liblite_agentnet.so"
        expected_bytes = (build / "generated/agentnet/jniLibs" / native).read_bytes()
        require(expected_bytes and archive.read("lib/" + native) == expected_bytes,
                f"{variant}: wrong AgentNet binary")
    print(f"{variant}: {apk.stat().st_size} bytes")
if options.only is None:
    print(f"{total} tests, {len(suites)} suites, lint and package checks passed")
