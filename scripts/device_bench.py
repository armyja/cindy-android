#!/usr/bin/env python3
"""Offline-first continuous regression sampler for Cindy Lite benchmark APKs.

Produces a single contract v1 JSON report per device (no pass/fail verdict).
Strictly refuses non-allowlisted devices, non-USB transports, display overrides,
locked/asleep screens, pre-installed benchmark packages, or APKs with permissions.
"""

from __future__ import annotations

import argparse
from contextlib import contextmanager
import dataclasses
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time
from typing import Callable, Iterator

from device_gate import MODELS, MODES, PROFILE, ROUNDS, minimum_frames

BENCH_PKG = "dev.armyja.cindylite.benchmark"
PERSONAL_PKG = "dev.armyja.cindylite"
BENCH_COMPONENT = f"{BENCH_PKG}/{BENCH_PKG}.ChatBenchmarkActivity"
SCHEMA_VERSION = 1

TREE_RE = re.compile(r"^[0-9a-f]{40}$")
SERIAL_RE = re.compile(r"^[^\s\x00-\x1f\x7f]+$")
AAPT_PKG_RE = re.compile(r"^package:\s+name='([^']+)'", re.MULTILINE)
AAPT_PERM_PKG_RE = re.compile(r"^package:\s+(\S+)", re.MULTILINE)
AAPT_USES_PERM_RE = re.compile(r"^uses-permission(?:-sdk-\w+)?:\s*(.*)$", re.MULTILINE)
PHYSICAL_SIZE_RE = re.compile(r"Physical size:\s*(\d+)x(\d+)")
OVERRIDE_SIZE_RE = re.compile(r"Override size:\s*\S+")
PHYSICAL_DENSITY_RE = re.compile(r"Physical density:\s*(\d+)")
OVERRIDE_DENSITY_RE = re.compile(r"Override density:\s*\S+")
REFRESH_RATE_RES = (
    re.compile(r"renderFrameRate\s*[:=]\s*([0-9]+(?:\.[0-9]+)?)"),
    re.compile(r"activeMode=[^}\n]*?\bfps=([0-9]+(?:\.[0-9]+)?)"),
    re.compile(r"\brefreshRate\s*[:=]\s*([0-9]+(?:\.[0-9]+)?)"),
    re.compile(r"\bfps=([0-9]+(?:\.[0-9]+)?)"),
)
KEYGUARD_SHOWING_RE = re.compile(
    r"mDreamingLockscreen=true|isKeyguardShowing=true|mShowingLockscreen=true|"
    r"mKeyguardLocked=true|KeyguardController[^\n]*\bshowing=true|\bshowing=true\b"
)
CURRENT_FOCUS_RE = re.compile(r"mCurrentFocus=([^\n]+)")
FOCUSED_APP_RE = re.compile(r"mFocusedApp=([^\n]+)")
GFX_TOTAL_RE = re.compile(r"Total frames rendered:\s*(\d+)")
GFX_JANK_RE = re.compile(r"Janky frames:\s*(\d+)")
GFX_P95_RE = re.compile(r"95th percentile:\s*(\d+)ms")
TOTAL_TIME_RE = re.compile(r"TotalTime:\s*(\d+)")
PSS_PATTERNS = (
    re.compile(r"TOTAL PSS:\s*(\d+)"),
    re.compile(r"^\s*TOTAL\s+(\d+)\s+\d+", re.MULTILINE),
)
PSS_CMD = ("dumpsys", "meminfo", BENCH_PKG)
HISTORY_VIEW_PAGES = 2
HISTORY_VIEW_TOTAL = 6
QA_TOKEN_RE = re.compile(r"(?<!\S)([a-zA-Z]+)=([^\s]*)")

Runner = Callable[[list[str], float], str]


class BenchError(RuntimeError):
    """Sanitized failure with no device serials or raw log payloads."""


@dataclasses.dataclass(frozen=True)
class DeviceInfo:
    model: str
    width: int
    height: int
    density: int
    sdk: int
    refresh_hz: int

    def to_json(self) -> dict[str, object]:
        return dataclasses.asdict(self)


def redact_serial(text: str, serial: str) -> str:
    return text.replace(serial, "<serial>") if serial else text


def _version_key(path: Path) -> tuple[int, ...]:
    parts = re.findall(r"\d+", path.parent.name)
    return tuple(int(p) for p in parts) if parts else (0,)


def find_aapt() -> Path:
    candidates: list[Path] = []
    for env_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        root = os.environ.get(env_key)
        if not root:
            continue
        build_tools = Path(root) / "build-tools"
        if build_tools.is_dir():
            candidates.extend(
                p for p in build_tools.glob("*/aapt") if p.is_file() and os.access(p, os.X_OK)
            )
    if candidates:
        return max(candidates, key=_version_key)
    on_path = shutil.which("aapt")
    if on_path:
        return Path(on_path)
    raise BenchError("Android SDK build-tools aapt not found")


def _run_tool(args: list[str], timeout: float) -> str:
    try:
        proc = subprocess.run(
            args, capture_output=True, text=True, timeout=timeout, check=False
        )
    except subprocess.TimeoutExpired as exc:
        raise BenchError(f"Command timed out ({timeout:.0f}s)") from exc
    except OSError as exc:
        raise BenchError("Failed to execute host tool") from exc
    if proc.returncode != 0:
        raise BenchError(f"Host tool failed with exit {proc.returncode}")
    return proc.stdout


def default_adb_runner(args: list[str], timeout: float) -> str:
    return _run_tool(["adb", *args], timeout)


def parse_aapt_badging_package(output: str) -> str:
    match = AAPT_PKG_RE.search(output)
    if not match:
        raise BenchError("Missing package name in aapt badging output")
    return match.group(1)


def parse_aapt_permissions(output: str) -> tuple[str, tuple[str, ...]]:
    pkg_match = AAPT_PERM_PKG_RE.search(output)
    if not pkg_match:
        raise BenchError("Missing package name in aapt permissions output")
    perms = tuple(m.group(1).strip() or "<unnamed>" for m in AAPT_USES_PERM_RE.finditer(output))
    return pkg_match.group(1), perms


def inspect_apk(
    apk_path: Path,
    *,
    aapt_path: Path | None = None,
    tool_runner: Runner = _run_tool,
) -> str:
    if not apk_path.is_file():
        raise BenchError("APK file does not exist")
    digest = hashlib.sha256()
    with apk_path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            digest.update(chunk)
    aapt = str(aapt_path or find_aapt())
    badging_pkg = parse_aapt_badging_package(
        tool_runner([aapt, "dump", "badging", str(apk_path)], 30.0)
    )
    perm_pkg, perms = parse_aapt_permissions(
        tool_runner([aapt, "dump", "permissions", str(apk_path)], 30.0)
    )
    if badging_pkg != BENCH_PKG or perm_pkg != BENCH_PKG or badging_pkg == PERSONAL_PKG:
        raise BenchError("APK package is not the benchmark package")
    if perms:
        raise BenchError("Benchmark APK must declare zero permissions")
    return digest.hexdigest()


@contextmanager
def device_lock(model: str, lock_dir: Path | None = None) -> Iterator[None]:
    base = lock_dir or Path(tempfile.gettempdir())
    base.mkdir(parents=True, exist_ok=True)
    lock_file = base / f"cindy-device-bench-{model}.lock"
    with lock_file.open("a+") as fh:
        try:
            fcntl.flock(fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as exc:
            raise BenchError("Device benchmark lock is already held") from exc
        try:
            yield
        finally:
            fcntl.flock(fh.fileno(), fcntl.LOCK_UN)


def _adb_shell(adb: Runner, serial: str, *cmd: str, timeout: float = 15.0) -> str:
    return adb(["-s", serial, "shell", *cmd], timeout)


def verify_usb_connected(adb: Runner, serial: str) -> None:
    if ":" in serial or serial.startswith("emulator-"):
        raise BenchError("Only direct USB hardware serials are allowed")
    listing = adb(["devices", "-l"], 15.0)
    for raw in listing.splitlines():
        parts = raw.strip().split()
        if len(parts) >= 2 and parts[0] == serial:
            if parts[1] != "device":
                raise BenchError("Target device is not ready")
            if not any(token.startswith("usb:") for token in parts[2:]):
                raise BenchError("Target device is not connected over USB")
            return
    raise BenchError("Target USB device not found")


def parse_physical_size(output: str) -> tuple[int, int]:
    if OVERRIDE_SIZE_RE.search(output):
        raise BenchError("Display size override is active")
    match = PHYSICAL_SIZE_RE.search(output)
    if not match:
        raise BenchError("Missing physical display size")
    width, height = int(match.group(1)), int(match.group(2))
    if width <= 0 or height <= 0:
        raise BenchError("Invalid physical display size")
    return width, height


def parse_physical_density(output: str) -> int:
    if OVERRIDE_DENSITY_RE.search(output):
        raise BenchError("Display density override is active")
    match = PHYSICAL_DENSITY_RE.search(output)
    if not match:
        raise BenchError("Missing physical display density")
    density = int(match.group(1))
    if density <= 0:
        raise BenchError("Invalid physical display density")
    return density


def parse_refresh_hz(output: str) -> int:
    for pattern in REFRESH_RATE_RES:
        match = pattern.search(output)
        if match:
            rate = round(float(match.group(1)))
            if rate > 0:
                return rate
    raise BenchError("Missing display refresh rate")


def verify_unlocked_and_awake(power_out: str, window_out: str) -> None:
    if "mWakefulness=Awake" not in power_out:
        raise BenchError("Device screen must be awake before running")
    if KEYGUARD_SHOWING_RE.search(window_out):
        raise BenchError("Device screen must be unlocked before running")


def verify_benchmark_absent(packages_out: str) -> None:
    for line in packages_out.splitlines():
        if line.strip() == f"package:{BENCH_PKG}":
            raise BenchError("Benchmark package is already installed; refusing to overwrite")


def collect_device_info(adb: Runner, serial: str, expected_model: str) -> DeviceInfo:
    if expected_model not in MODELS:
        raise BenchError("Unsupported device model")
    verify_usb_connected(adb, serial)
    model = _adb_shell(adb, serial, "getprop", "ro.product.model").strip()
    if model != expected_model:
        raise BenchError("Connected device model does not match expected model")
    width, height = parse_physical_size(_adb_shell(adb, serial, "wm", "size"))
    density = parse_physical_density(_adb_shell(adb, serial, "wm", "density"))
    sdk_raw = _adb_shell(adb, serial, "getprop", "ro.build.version.sdk").strip()
    if not sdk_raw.isdigit() or int(sdk_raw) <= 0:
        raise BenchError("Invalid device SDK level")
    refresh_hz = parse_refresh_hz(_adb_shell(adb, serial, "dumpsys", "display", timeout=20.0))
    power_out = _adb_shell(adb, serial, "dumpsys", "power", timeout=15.0)
    window_out = _adb_shell(adb, serial, "dumpsys", "window", timeout=15.0)
    verify_unlocked_and_awake(power_out, window_out)
    verify_benchmark_absent(_adb_shell(adb, serial, "pm", "list", "packages", BENCH_PKG))
    return DeviceInfo(
        model=model,
        width=width,
        height=height,
        density=density,
        sdk=int(sdk_raw),
        refresh_hz=refresh_hz,
    )


def check_foreground_window(window_out: str) -> bool:
    """Prefer mCurrentFocus over mFocusedApp; reject keyguard/lockscreen overlays."""
    if KEYGUARD_SHOWING_RE.search(window_out):
        return False
    focus_lines = CURRENT_FOCUS_RE.findall(window_out)
    if focus_lines:
        return any(f"{BENCH_PKG}/" in line and "null" not in line for line in focus_lines)
    app_lines = FOCUSED_APP_RE.findall(window_out)
    return any(f"{BENCH_PKG}/" in line for line in app_lines)


def ensure_foreground(adb: Runner, serial: str) -> bool:
    power_out = _adb_shell(adb, serial, "dumpsys", "power", timeout=15.0)
    if "mWakefulness=Awake" not in power_out:
        return False
    window_out = _adb_shell(adb, serial, "dumpsys", "window", "displays", timeout=15.0)
    return check_foreground_window(window_out)


def parse_pid(pid_output: str) -> int:
    parts = pid_output.strip().split()
    if len(parts) != 1 or not parts[0].isdigit() or int(parts[0]) <= 0:
        raise BenchError("Benchmark process PID not found or ambiguous")
    return int(parts[0])


def parse_app_uid(uid_output: str) -> int:
    raw = uid_output.strip()
    if not raw.isdigit():
        raise BenchError("Benchmark process UID is missing or invalid")
    uid = int(raw)
    if uid < 10000:
        raise BenchError("Benchmark process UID is not an app UID")
    return uid


def parse_gfxinfo(output: str, min_frames: int) -> tuple[int, int, float]:
    total_m = GFX_TOTAL_RE.search(output)
    jank_m = GFX_JANK_RE.search(output)
    p95_m = GFX_P95_RE.search(output)
    if not (total_m and jank_m and p95_m):
        raise BenchError("Incomplete gfxinfo metrics")
    frames = int(total_m.group(1))
    jank = int(jank_m.group(1))
    p95_ms = int(p95_m.group(1))
    if frames < min_frames or frames <= 0 or jank < 0 or jank > frames or p95_ms < 0:
        raise BenchError("Invalid gfxinfo metrics")
    return frames, p95_ms, round(100.0 * jank / frames, 2)


def parse_pss_kib(output: str) -> int:
    for pattern in PSS_PATTERNS:
        match = pattern.search(output)
        if match:
            value = int(match.group(1))
            if value > 0:
                return value
    raise BenchError("Missing PSS memory reading")


def verify_pss_command(cmd: tuple[str, ...] | list[str]) -> None:
    """Prevent mixing incompatible dumpsys meminfo flags such as --local."""
    if tuple(cmd) != ("dumpsys", "meminfo", BENCH_PKG):
        raise BenchError("Incompatible meminfo command; must use standard dumpsys meminfo")


def sample_pss(adb: Runner, serial: str) -> int:
    # Keep the same measurement as the baseline. --local changes reported PSS.
    verify_pss_command(PSS_CMD)
    return parse_pss_kib(_adb_shell(adb, serial, *PSS_CMD))


def parse_first_ms(launch_output: str) -> int:
    if "Status: ok" not in launch_output:
        raise BenchError("Benchmark activity launch failed")
    match = TOTAL_TIME_RE.search(launch_output)
    if not match:
        raise BenchError("Missing launch TotalTime metric")
    first_ms = int(match.group(1))
    if first_ms <= 0:
        raise BenchError("Invalid launch TotalTime metric")
    return first_ms


def parse_qa_marker(mode: str, log_output: str) -> tuple[bool, bool, int]:
    """Use only the latest marker. Missing or duplicate fields must never pass."""
    if mode in ("static", "stream"):
        return True, True, 0
    if mode not in ("headers", "growth", "historyView", "boardSync"):
        raise BenchError("Unknown benchmark mode")
    for line in reversed(log_output.splitlines()):
        if "CindyLiteQA" not in line:
            continue
        fields = {}
        for key, value in QA_TOKEN_RE.findall(line):
            fields[key] = None if key in fields else value
        if mode not in fields:
            continue

        def count(key):
            value = fields.get(key)
            return int(value) if value and re.fullmatch(r"[0-9]{1,9}", value) else None

        passed = fields[mode] == "true"
        if mode == "headers":
            return True, passed and (count("rows") or 0) > 0, 0
        if mode == "growth":
            return True, passed and fields.get("motion") == "true", 0
        if mode == "historyView":
            pages, total = count("pages"), count("total")
            if pages is None or total is None:
                return True, False, 0
            ok = (passed and fields.get("legacy") == "false" and
                  pages == HISTORY_VIEW_PAGES and total == HISTORY_VIEW_TOTAL)
            return True, ok, pages + total
        requests = count("requests") or 0
        return True, passed and requests > 0, requests
    return False, False, 0


def _mode_extras(mode: str) -> list[str]:
    base = ["--ez", "deviceGate", "true"]
    if mode == "static":
        return ["--ez", "streaming", "false", *base]
    if mode == "stream":
        return ["--ez", "streaming", "true", *base]
    if mode == "growth":
        return ["--ez", "growth", "true", *base]
    if mode == "historyView":
        return ["--ez", "historyView", "true", "--ez", "legacy", "false", *base]
    if mode == "boardSync":
        return ["--ez", "boardSync", "true", *base]
    raise BenchError("Unknown benchmark mode")


def _verify_process_identity(adb: Runner, serial: str, expected_pid: int, expected_uid: int) -> None:
    if parse_pid(_adb_shell(adb, serial, "pidof", BENCH_PKG, timeout=10.0)) != expected_pid:
        raise BenchError("Benchmark PID changed during sample")
    if parse_app_uid(_adb_shell(adb, serial, "ps", "-o", "UID=", "-p", str(expected_pid), timeout=10.0)) != expected_uid:
        raise BenchError("Benchmark UID changed during sample")


def _wait_for_qa(
    adb: Runner,
    serial: str,
    pid: int,
    mode: str,
    sleep: Callable[[float], None],
    clock: Callable[[], float],
    pss_samples: list[int],
    timeout_s: float = 25.0,
) -> tuple[bool, int]:
    start = clock()
    deadline = start + timeout_s
    tick = start
    while clock() <= deadline:
        if not ensure_foreground(adb, serial):
            raise BenchError(f"Benchmark lost foreground focus during {mode}")
        log_out = _adb_shell(
            adb, serial, "logcat", "-v", "threadtime", "--pid", str(pid), "-d", "-s", "CindyLiteQA:I",
            timeout=15.0,
        )
        found, ok, requests = parse_qa_marker(mode, log_out)
        if found:
            return ok, requests
        # Anchor probes to a monotonic clock. Skip missed ticks instead of bursts.
        now = clock()
        tick = max(tick + 0.5, start + (int((now - start) / 0.5) + 1) * 0.5)
        if tick > deadline:
            break
        sleep(max(0.0, tick - now))
        if mode != "headers":
            pss_samples.append(sample_pss(adb, serial))
    return False, 0


def verify_headers(adb, serial, device, sleep, clock):
    """Run real Compose geometry assertions separately, outside timed samples."""
    wide = min(640, device.width * 160 // device.density)
    for light, width, step in (("true", 320, 2), ("false", 320, 4),
                               ("true", wide, 4), ("false", wide, 2)):
        launch = _adb_shell(
            adb, serial, "am", "start", "-S", "-W", "-n", BENCH_COMPONENT,
            "--ez", "headers", "true", "--ez", "noMotion", "true", "--ez", "light", light,
            "--ei", "headerWidth", str(width), "--ei", "fontStep", str(step), timeout=30.0,
        )
        parse_first_ms(launch)
        pid = parse_pid(_adb_shell(adb, serial, "pidof", BENCH_PKG))
        uid = parse_app_uid(_adb_shell(adb, serial, "ps", "-o", "UID=", "-p", str(pid)))
        ok, _ = _wait_for_qa(adb, serial, pid, "headers", sleep, clock, [], timeout_s=10.0)
        _verify_process_identity(adb, serial, pid, uid)
        if not ok:
            raise BenchError(f"Message layout failed: light={light}, width={width}, fontStep={step}")


def run_single_sample(
    adb: Runner,
    serial: str,
    device: DeviceInfo,
    mode: str,
    round_index: int,
    sleep: Callable[[float], None] = time.sleep,
    clock: Callable[[], float] = time.monotonic,
) -> dict[str, object]:
    if mode == "growth":
        # Separate the previous streaming process teardown from cold-start frames.
        sleep(1.0)
    launch_out = _adb_shell(
        adb, serial, "am", "start", "-S", "-W", "-n", BENCH_COMPONENT, *_mode_extras(mode),
        timeout=30.0,
    )
    first_ms = parse_first_ms(launch_out)
    pid = parse_pid(_adb_shell(adb, serial, "pidof", BENCH_PKG, timeout=10.0))
    uid = parse_app_uid(_adb_shell(adb, serial, "ps", "-o", "UID=", "-p", str(pid), timeout=10.0))
    if not ensure_foreground(adb, serial):
        raise BenchError(f"Benchmark not in foreground for {mode}")

    pss_samples = [sample_pss(adb, serial)]
    qa_ok = True
    requests = 0
    if mode in ("static", "stream"):
        # Only reset gfxinfo after warmup for interactive/streaming steady-state sampling.
        # Automated cold-start QA modes keep all frames from process launch.
        sleep(1.5)
        if not ensure_foreground(adb, serial):
            raise BenchError(f"Benchmark lost foreground focus during {mode} warmup")
        _adb_shell(adb, serial, "dumpsys", "gfxinfo", BENCH_PKG, "reset", timeout=15.0)
        if mode == "static":
            x = round(device.width * 0.50)
            y1 = round(device.height * 0.30)
            y2 = round(device.height * 0.72)
            for step in range(7):
                if not ensure_foreground(adb, serial):
                    raise BenchError("Benchmark lost foreground focus during static swipe")
                _adb_shell(adb, serial, "input", "swipe", str(x), str(y1), str(x), str(y2), "375", timeout=15.0)
                sleep(0.21)
                if step in (2, 5):
                    pss_samples.append(sample_pss(adb, serial))
            sleep(0.6)
        else:
            for _ in range(4):
                sleep(1.25)
                if not ensure_foreground(adb, serial):
                    raise BenchError("Benchmark lost foreground focus during stream")
                pss_samples.append(sample_pss(adb, serial))
    else:
        qa_ok, requests = _wait_for_qa(adb, serial, pid, mode, sleep, clock, pss_samples)

    if not ensure_foreground(adb, serial):
        raise BenchError(f"Benchmark lost foreground focus before sampling {mode}")
    _verify_process_identity(adb, serial, pid, uid)

    pss_samples.append(sample_pss(adb, serial))
    min_frames = minimum_frames(mode)
    frames, p95_ms, jank_pct = parse_gfxinfo(
        _adb_shell(adb, serial, "dumpsys", "gfxinfo", BENCH_PKG, timeout=15.0),
        min_frames=min_frames,
    )
    _adb_shell(adb, serial, "am", "force-stop", BENCH_PKG, timeout=15.0)
    return {
        "mode": mode,
        "round": round_index,
        "ok": bool(qa_ok),
        "frames": frames,
        "p95_ms": p95_ms,
        "jank_pct": jank_pct,
        "first_ms": first_ms,
        "peak_pss_kib": max(pss_samples),
        "requests": requests,
    }


def _cleanup_temp_apk(adb: Runner, serial: str) -> list[str]:
    errors: list[str] = []
    for label, cmd in (
        ("force-stop", ["-s", serial, "shell", "am", "force-stop", BENCH_PKG]),
        ("uninstall", ["-s", serial, "uninstall", BENCH_PKG]),
    ):
        try:
            adb(cmd, 30.0)
        except BenchError as exc:
            errors.append(f"{label}: {exc}")
    try:
        verify_benchmark_absent(_adb_shell(adb, serial, "pm", "list", "packages", BENCH_PKG))
    except BenchError as exc:
        errors.append(f"verify-uninstall: {exc}")
    return errors


def _write_json_exclusive(path: Path, payload: dict[str, object]) -> None:
    if path.exists():
        raise BenchError("Output report already exists; refusing to overwrite")
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(f".{path.name}.{os.getpid()}.tmp")
    try:
        with tmp.open("x", encoding="utf-8") as fh:
            fh.write(json.dumps(payload, indent=2) + "\n")
        os.link(tmp, path)
    except FileExistsError as exc:
        raise BenchError("Output report already exists; refusing to overwrite") from exc
    finally:
        if tmp.exists():
            tmp.unlink()


def run_benchmark(
    serial: str,
    model: str,
    apk_path: Path,
    tree: str,
    output_path: Path,
    *,
    adb: Runner = default_adb_runner,
    sleep: Callable[[float], None] = time.sleep,
    clock: Callable[[], float] = time.monotonic,
    apk_inspector: Callable[[Path], str] = inspect_apk,
    lock_dir: Path | None = None,
) -> dict[str, object]:
    if model not in MODELS:
        raise BenchError("Model must be IN2010 or TB320FC")
    if not SERIAL_RE.match(serial):
        raise BenchError("Invalid device serial format")
    if not TREE_RE.match(tree):
        raise BenchError("Tree must be 40 lowercase hex characters")
    if output_path.exists():
        raise BenchError("Output report already exists; refusing to overwrite")

    apk_sha256 = apk_inspector(apk_path)
    with device_lock(model, lock_dir):
        device = collect_device_info(adb, serial, model)
        installed_by_us = False
        samples: list[dict[str, object]] = []
        primary_error: BaseException | None = None
        cleanup_errors: list[str] = []
        try:
            adb(["-s", serial, "install", str(apk_path)], 60.0)
            installed_by_us = True
            for round_index in ROUNDS:
                for mode in MODES:
                    samples.append(
                        run_single_sample(
                            adb, serial, device, mode, round_index, sleep=sleep, clock=clock
                        )
                    )
            if all(row["ok"] for row in samples):
                verify_headers(adb, serial, device, sleep, clock)
        except BaseException as exc:
            primary_error = exc
        finally:
            if installed_by_us:
                cleanup_errors = _cleanup_temp_apk(adb, serial)
        if primary_error is not None:
            if cleanup_errors:
                raise BenchError(
                    f"{primary_error}; cleanup failed: {'; '.join(cleanup_errors)}"
                ) from primary_error
            raise primary_error
        if cleanup_errors:
            raise BenchError(f"Cleanup verification failed: {'; '.join(cleanup_errors)}")
        report: dict[str, object] = {
            "schema": SCHEMA_VERSION,
            "profile": PROFILE,
            "tree": tree,
            "apk_sha256": apk_sha256,
            "device": device.to_json(),
            "samples": samples,
        }
        _write_json_exclusive(output_path, report)
        return report


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Cindy Lite device benchmark sampler")
    parser.add_argument("--serial", required=True)
    parser.add_argument("--model", required=True)
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--tree", required=True)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args(argv)
    try:
        report = run_benchmark(
            serial=args.serial,
            model=args.model,
            apk_path=args.apk,
            tree=args.tree,
            output_path=args.output,
        )
    except BenchError as exc:
        print(redact_serial(str(exc), args.serial), file=sys.stderr)
        return 2
    samples = report.get("samples", [])
    if not isinstance(samples, list) or len(samples) != len(MODES) * len(ROUNDS):
        return 1
    if any(not isinstance(row, dict) or row.get("ok") is not True for row in samples):
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
