#!/usr/bin/env python3
"""Offline mock unit tests for scripts/device_bench.py (zero real ADB or aapt calls)."""

from __future__ import annotations

import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import device_bench as db  # noqa: E402


class FakeToolRunner:
    def __init__(self, package: str = db.BENCH_PKG, perms: list[str] | None = None) -> None:
        self.package = package
        self.perms = perms or []
        self.calls: list[list[str]] = []

    def __call__(self, args: list[str], timeout: float) -> str:
        self.calls.append(args)
        if args[1:3] == ["dump", "badging"]:
            return f"package: name='{self.package}' versionCode='1' versionName='1.0'\n"
        if args[1:3] == ["dump", "permissions"]:
            lines = [f"package: {self.package}"]
            for perm in self.perms:
                lines.append(f"uses-permission: name='{perm}'")
            return "\n".join(lines) + "\n"
        raise AssertionError(f"Unexpected tool call: {args}")


class FakeAdb:
    def __init__(
        self,
        serial: str = "FAKEUSB123",
        model: str = "IN2010",
        size_out: str = "Physical size: 1080x2400\n",
        density_out: str = "Physical density: 450\n",
        display_out: str = "activeMode={id=1, fps=120.4}\n",
        power_out: str = "mWakefulness=Awake\n",
        window_out: str = "mCurrentFocus=Window{u0 dev.armyja.cindylite.benchmark/.ChatBenchmarkActivity}\n",
        packages_out: str = "package:dev.armyja.cindylite\n",
        qa_lines: dict[str, str] | None = None,
        gfx_out: str = (
            "Total frames rendered: 600\n"
            "Janky frames: 1\n"
            "95th percentile: 8ms\n"
        ),
        pss_kib: int = 85000,
        uid_out: str = "10234\n",
        fail_on_mode: str | None = None,
        fail_uninstall: bool = False,
        leave_installed: bool = False,
        drop_focus_on_swipe: bool = False,
        change_pid_on_second: bool = False,
        usb_line: bool = True,
    ) -> None:
        self.serial = serial
        self.model = model
        self.size_out = size_out
        self.density_out = density_out
        self.display_out = display_out
        self.power_out = power_out
        self.window_out = window_out
        self.packages_out = packages_out
        self.qa_lines = qa_lines or {
            "growth": "I/CindyLiteQA( 4242): growth=true motion=true\n",
            "historyView": "I/CindyLiteQA( 4242): historyView=true legacy=false pages=2 deferred=true total=6\n",
            "boardSync": "I/CindyLiteQA( 4242): boardSync=true requests=4\n",
            "headers": "I/CindyLiteQA( 4242): headers=true rows=12\n",
        }
        self.gfx_out = gfx_out
        self.pss_kib = pss_kib
        self.uid_out = uid_out
        self.fail_on_mode = fail_on_mode
        self.fail_uninstall = fail_uninstall
        self.leave_installed = leave_installed
        self.drop_focus_on_swipe = drop_focus_on_swipe
        self.change_pid_on_second = change_pid_on_second
        self.usb_line = usb_line
        self.calls: list[list[str]] = []
        self.current_mode = ""
        self.installed = False
        self.pid_calls = 0
        self.swipes: list[list[str]] = []
        self.gfx_resets: list[str] = []

    def __call__(self, args: list[str], timeout: float) -> str:
        self.calls.append(args)
        if args == ["devices", "-l"]:
            transport = "usb:1-1" if self.usb_line else "tcp:5555"
            return f"List of devices attached\n{self.serial} device {transport} model:{self.model}\n"
        assert args[:2] == ["-s", self.serial]
        rest = args[2:]
        if rest[0] == "install":
            self.installed = True
            return "Success\n"
        if rest[0] == "uninstall":
            if self.fail_uninstall:
                raise db.BenchError("uninstall failed")
            if not self.leave_installed:
                self.installed = False
            return "Success\n"
        assert rest[0] == "shell"
        cmd = rest[1:]
        if cmd == ["getprop", "ro.product.model"]:
            return self.model + "\n"
        if cmd == ["getprop", "ro.build.version.sdk"]:
            return "31\n"
        if cmd == ["wm", "size"]:
            return self.size_out
        if cmd == ["wm", "density"]:
            return self.density_out
        if cmd == ["dumpsys", "display"]:
            return self.display_out
        if cmd == ["dumpsys", "power"]:
            return self.power_out
        if cmd == ["dumpsys", "window"]:
            return self.window_out
        if cmd == ["dumpsys", "window", "displays"]:
            if self.drop_focus_on_swipe and len(self.swipes) >= 2:
                return "mCurrentFocus=Window{u0 com.android.launcher/.Launcher}\n"
            return self.window_out
        if cmd[:3] == ["pm", "list", "packages"]:
            return f"package:{db.BENCH_PKG}\n" if self.installed else self.packages_out
        if cmd[:4] == ["am", "start", "-S", "-W"]:
            self.pid_calls = 0
            if "headers" in cmd:
                self.current_mode = "headers"
            elif "growth" in cmd:
                self.current_mode = "growth"
            elif "historyView" in cmd:
                self.current_mode = "historyView"
            elif "boardSync" in cmd:
                self.current_mode = "boardSync"
            elif "streaming" in cmd and cmd[cmd.index("streaming") + 1] == "true":
                self.current_mode = "stream"
            else:
                self.current_mode = "static"
            if self.fail_on_mode == self.current_mode:
                raise db.BenchError("Simulated launch timeout")
            return "Status: ok\nTotalTime: 340\n"
        if cmd == ["pidof", db.BENCH_PKG]:
            self.pid_calls += 1
            return "9999\n" if (self.change_pid_on_second and self.pid_calls >= 2) else "4242\n"
        if cmd[:4] == ["ps", "-o", "UID=", "-p"]:
            return self.uid_out
        if cmd[:3] == ["dumpsys", "gfxinfo", db.BENCH_PKG]:
            if len(cmd) == 4 and cmd[3] == "reset":
                self.gfx_resets.append(self.current_mode)
                return ""
            return self.gfx_out
        if cmd == ["dumpsys", "meminfo", db.BENCH_PKG]:
            return f"        TOTAL PSS:   {self.pss_kib}   TOTAL RSS: 120000\n"
        if cmd[:2] == ["input", "swipe"]:
            self.swipes.append(cmd)
            return ""
        if cmd[:2] == ["am", "force-stop"]:
            return ""
        if cmd[0] == "logcat":
            return self.qa_lines.get(self.current_mode, "")
        raise AssertionError(f"Unexpected adb command: {args}")


class DeviceBenchTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.apk = self.root / "bench.apk"
        self.apk.write_bytes(b"fake-apk-bytes")
        self.out = self.root / "report.json"
        self.tree = "a" * 40
        self.inspector = lambda p: db.inspect_apk(
            p, aapt_path=Path("/mock/aapt"), tool_runner=FakeToolRunner()
        )

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_aapt_inspect_checks_package_and_zero_permissions(self) -> None:
        sha = self.inspector(self.apk)
        self.assertEqual(len(sha), 64)

        with self.assertRaises(db.BenchError):
            db.inspect_apk(
                self.apk,
                aapt_path=Path("/mock/aapt"),
                tool_runner=FakeToolRunner(package=db.PERSONAL_PKG),
            )
        with self.assertRaises(db.BenchError):
            db.inspect_apk(
                self.apk,
                aapt_path=Path("/mock/aapt"),
                tool_runner=FakeToolRunner(perms=["android.permission.INTERNET"]),
            )

    def test_full_run_resets_gfx_only_for_static_and_stream(self) -> None:
        adb = FakeAdb()
        clock_t = [0.0]

        def clock() -> float:
            clock_t[0] += 0.5
            return clock_t[0]

        report = db.run_benchmark(
            serial="FAKEUSB123",
            model="IN2010",
            apk_path=self.apk,
            tree=self.tree,
            output_path=self.out,
            adb=adb,
            sleep=lambda _: None,
            clock=clock,
            apk_inspector=self.inspector,
            lock_dir=self.root,
        )
        raw = self.out.read_text(encoding="utf-8")
        self.assertNotIn("FAKEUSB123", raw)
        parsed = json.loads(raw)
        self.assertEqual(parsed, report)
        self.assertEqual(parsed["schema"], 1)
        self.assertEqual(len(parsed["samples"]), 15)
        self.assertTrue(all(row["ok"] is True for row in parsed["samples"]))
        # Only static and stream reset gfxinfo after warmup; QA modes keep all frames from launch.
        self.assertEqual(set(adb.gfx_resets), {"static", "stream"})
        self.assertEqual(len(adb.gfx_resets), 6)
        pss = [cmd for cmd in adb.calls if "meminfo" in cmd]
        self.assertGreaterEqual(len(pss), 30)
        self.assertTrue(all(cmd == ["-s", adb.serial, "shell", "dumpsys", "meminfo", db.BENCH_PKG] for cmd in pss))
        self.assertFalse(any("--local" in cmd for cmd in pss))
        self.assertEqual(4, sum("headers" in args for args in adb.calls))
        by_mode = {row["mode"]: row for row in parsed["samples"] if row["round"] == 1}
        self.assertEqual(by_mode["static"]["requests"], 0)
        self.assertEqual(by_mode["stream"]["requests"], 0)
        self.assertEqual(by_mode["growth"]["requests"], 0)
        self.assertEqual(by_mode["historyView"]["requests"], 8)
        self.assertEqual(by_mode["boardSync"]["requests"], 4)
        self.assertEqual(adb.swipes[0][2:6], ["540", "720", "540", "1728"])
        self.assertFalse(adb.installed)

    def test_layout_failure_prevents_report_and_removes_package(self):
        adb = FakeAdb()
        adb.qa_lines["headers"] = "I/CindyLiteQA( 4242): headers=false rows=12"
        with self.assertRaisesRegex(db.BenchError, "Message layout failed"):
            db.run_benchmark(
                adb.serial, adb.model, self.apk, self.tree, self.out, adb=adb,
                sleep=lambda _: None, apk_inspector=self.inspector, lock_dir=self.root,
            )
        self.assertFalse(adb.installed)
        self.assertFalse(self.out.exists())

    def test_refuses_to_overwrite_existing_report(self) -> None:
        self.out.write_text("{}", encoding="utf-8")
        with self.assertRaises(db.BenchError):
            db.run_benchmark(
                "FAKEUSB123", "IN2010", self.apk, self.tree, self.out,
                adb=FakeAdb(), apk_inspector=self.inspector, lock_dir=self.root,
            )

    def test_foreground_prefers_current_focus_and_rejects_keyguard(self) -> None:
        self.assertFalse(
            db.check_foreground_window(
                f"mCurrentFocus=Window{{u0 com.android.systemui/.Dialog}}\n"
                f"mFocusedApp=ActivityRecord{{u0 {db.BENCH_PKG}/.ChatBenchmarkActivity}}\n"
            )
        )
        self.assertFalse(
            db.check_foreground_window(
                f"mCurrentFocus=Window{{u0 {db.BENCH_PKG}/.ChatBenchmarkActivity}}\n"
                f"KeyguardController showing=true\n"
            )
        )
        self.assertTrue(
            db.check_foreground_window(
                f"mCurrentFocus=Window{{u0 {db.BENCH_PKG}/.ChatBenchmarkActivity}}\n"
            )
        )

    def test_cleanup_failure_and_leftover_package_fail_loudly(self) -> None:
        with self.assertRaisesRegex(db.BenchError, "Cleanup verification failed"):
            db.run_benchmark(
                "FAKEUSB123", "IN2010", self.apk, self.tree, self.out,
                adb=FakeAdb(fail_uninstall=True), sleep=lambda _: None,
                apk_inspector=self.inspector, lock_dir=self.root,
            )
        self.assertFalse(self.out.exists())

        with self.assertRaisesRegex(db.BenchError, "Cleanup verification failed"):
            db.run_benchmark(
                "FAKEUSB123", "IN2010", self.apk, self.tree, self.out,
                adb=FakeAdb(leave_installed=True), sleep=lambda _: None,
                apk_inspector=self.inspector, lock_dir=self.root,
            )

    def test_rejects_invalid_device_states_and_overrides(self) -> None:
        cases = [
            ("non-usb", FakeAdb(usb_line=False)),
            ("wrong-model", FakeAdb(model="TB320FC")),
            ("override-size", FakeAdb(size_out="Physical size: 1080x2400\nOverride size: 720x1600\n")),
            ("override-density", FakeAdb(density_out="Physical density: 450\nOverride density: 320\n")),
            ("locked", FakeAdb(window_out="KeyguardController showing=true\n")),
            ("asleep", FakeAdb(power_out="mWakefulness=Asleep\n")),
            ("preinstalled", FakeAdb(packages_out=f"package:{db.BENCH_PKG}\n")),
            ("bad-uid", FakeAdb(uid_out="0\n")),
            ("unknown-uid", FakeAdb(uid_out="?\n")),
        ]
        for label, adb in cases:
            with self.subTest(label=label):
                with self.assertRaises(db.BenchError):
                    db.run_benchmark(
                        "FAKEUSB123", "IN2010", self.apk, self.tree, self.out,
                        adb=adb, sleep=lambda _: None,
                        apk_inspector=self.inspector, lock_dir=self.root,
                    )

    def test_bad_qa_single_frame_focus_loss_and_pid_change(self) -> None:
        bad_qa = FakeAdb(
            qa_lines={
                "growth": "I/CindyLiteQA( 4242): growth=false\n",
                "historyView": "I/CindyLiteQA( 4242): historyView=true legacy=true pages=2 total=6\n",
                "boardSync": "I/CindyLiteQA( 4242): boardSync=true requests=0\n",
            }
        )
        report = db.run_benchmark(
            "FAKEUSB123", "IN2010", self.apk, self.tree, self.out,
            adb=bad_qa, sleep=lambda _: None, apk_inspector=self.inspector, lock_dir=self.root,
        )
        by_mode = {row["mode"]: row for row in report["samples"] if row["round"] == 1}
        self.assertFalse(by_mode["growth"]["ok"])
        self.assertFalse(by_mode["historyView"]["ok"])
        self.assertFalse(by_mode["boardSync"]["ok"])

        # Single rendered frame must fail (never pass with only 1 frame).
        with self.assertRaises(db.BenchError):
            db.parse_gfxinfo("Total frames rendered: 1\nJanky frames: 0\n95th percentile: 8ms\n", min_frames=5)

        for label, adb in (
            ("focus-loss", FakeAdb(drop_focus_on_swipe=True)),
            ("pid-change", FakeAdb(change_pid_on_second=True)),
            ("fail-launch", FakeAdb(fail_on_mode="growth")),
        ):
            with self.subTest(label=label):
                out = self.root / f"{label}.json"
                with self.assertRaises(db.BenchError):
                    db.run_benchmark(
                        "FAKEUSB123", "IN2010", self.apk, self.tree, out,
                        adb=adb, sleep=lambda _: None, apk_inspector=self.inspector, lock_dir=self.root,
                    )
                self.assertFalse(adb.installed)

    def test_standard_meminfo_guard_rejects_local_and_extra_flags(self) -> None:
        db.verify_pss_command(("dumpsys", "meminfo", db.BENCH_PKG))
        for bad_cmd in (
            ("dumpsys", "meminfo", "--local", db.BENCH_PKG),
            ("dumpsys", "meminfo", "-a", db.BENCH_PKG),
            ("dumpsys", "meminfo", "-S", db.BENCH_PKG),
            ("dumpsys", "meminfo", db.PERSONAL_PKG),
            ("dumpsys", "meminfo"),
        ):
            with self.subTest(bad_cmd=bad_cmd):
                with self.assertRaises(db.BenchError):
                    db.verify_pss_command(bad_cmd)

        orig_cmd = db.PSS_CMD
        try:
            db.PSS_CMD = ("dumpsys", "meminfo", "--local", db.BENCH_PKG)
            with self.assertRaises(db.BenchError):
                db.sample_pss(FakeAdb(), "FAKEUSB123")
        finally:
            db.PSS_CMD = orig_cmd

    def test_pss_polling_uses_fixed_ticks_without_catch_up_bursts(self):
        adb = FakeAdb()
        adb.current_mode = "growth"
        at = [0.0]
        probes = []

        def advance(seconds):
            at[0] += seconds

        def slow_tools(args, timeout):
            if "logcat" in args and len(probes) < 3:
                advance(0.1)
                return ""
            if "meminfo" in args:
                probes.append(at[0])
                advance(0.7 if len(probes) == 2 else 0.1)
            return adb(args, timeout)

        samples = []
        self.assertEqual((True, 0), db._wait_for_qa(
            slow_tools, adb.serial, 4242, "growth", advance, lambda: at[0], samples
        ))
        self.assertEqual([0.5, 1.0, 2.0], probes)
        self.assertEqual([adb.pss_kib] * 3, samples)

    def test_strict_growth_motion_and_history_view_counts(self) -> None:
        # Valid growth requires both growth=true and motion=true.
        self.assertEqual(
            db.parse_qa_marker("growth", "I/CindyLiteQA( 1): growth=true motion=true\n"),
            (True, True, 0),
        )
        for line in (
            "I/CindyLiteQA( 1): growth=true\n",
            "I/CindyLiteQA( 1): growth=true motion=false\n",
            "I/CindyLiteQA( 1): growth=true motion=yes\n",
            "I/CindyLiteQA( 1): growth=false motion=true\n",
            "I/CindyLiteQA( 1): growth=true motion=true motion=false\n",
            "I/CindyLiteQA( 1): growth=maybe motion=true\n",
        ):
            with self.subTest(line=line):
                self.assertEqual(db.parse_qa_marker("growth", line), (True, False, 0))

        # Invalid newer marker must not fall through to an older passing line.
        self.assertEqual(
            db.parse_qa_marker(
                "growth",
                "I/CindyLiteQA( 1): growth=true motion=true\n"
                "I/CindyLiteQA( 1): growth=true motion=false\n",
            ),
            (True, False, 0),
        )

        # historyView requires pages=2 AND total=6 separately, not just sum == 8.
        self.assertEqual(
            db.parse_qa_marker(
                "historyView",
                "I/CindyLiteQA( 1): historyView=true legacy=false pages=2 deferred=true total=6\n",
            ),
            (True, True, 8),
        )
        for line, expected_reqs in (
            ("I/CindyLiteQA( 1): historyView=true legacy=false pages=3 total=5\n", 8),
            ("I/CindyLiteQA( 1): historyView=true legacy=false pages=1 total=7\n", 8),
            ("I/CindyLiteQA( 1): historyView=true legacy=false pages=0 total=8\n", 8),
            ("I/CindyLiteQA( 1): historyView=true legacy=false pages=2 total=5\n", 7),
            ("I/CindyLiteQA( 1): historyView=true legacy=true pages=2 total=6\n", 8),
            ("I/CindyLiteQA( 1): historyView=true legacy=false pages=2\n", 0),
            ("I/CindyLiteQA( 1): historyView=true legacy=false pages=two total=6\n", 0),
            ("I/CindyLiteQA( 1): historyView=true legacy=false pages=-2 total=10\n", 0),
            ("I/CindyLiteQA( 1): historyView=true legacy=false pages=2 pages=2 total=6\n", 0),
        ):
            with self.subTest(line=line):
                self.assertEqual(db.parse_qa_marker("historyView", line), (True, False, expected_reqs))

        # Malformed headers/boardSync markers must fail loudly rather than skip.
        for mode, line in (
            ("headers", "I/CindyLiteQA( 1): headers=true\n"),
            ("headers", "I/CindyLiteQA( 1): headers=true rows=0\n"),
            ("headers", "I/CindyLiteQA( 1): headers=true rows=abc\n"),
            ("boardSync", "I/CindyLiteQA( 1): boardSync=true\n"),
            ("boardSync", "I/CindyLiteQA( 1): boardSync=true requests=-1\n"),
            ("boardSync", "I/CindyLiteQA( 1): boardSync=true requests=NaN\n"),
        ):
            with self.subTest(mode=mode, line=line):
                self.assertEqual(db.parse_qa_marker(mode, line), (True, False, 0))

    def test_exclusive_device_lock_and_serial_redaction(self) -> None:
        with db.device_lock("TB320FC", self.root):
            with self.assertRaises(db.BenchError):
                with db.device_lock("TB320FC", self.root):
                    pass
        self.assertEqual(db.redact_serial("device ABC999 offline", "ABC999"), "device <serial> offline")


if __name__ == "__main__":
    unittest.main()
