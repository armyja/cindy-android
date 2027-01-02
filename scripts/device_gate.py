"""Compare two device reports against a separately reviewed benchmark baseline.

create-baseline --baseline NEW.json PHONE.json TABLET.json
verify --baseline APPROVED.json --tree TREE --apk-sha256 HASH PHONE.json TABLET.json

Keep the original rounds alongside the medians so the snapshot can be audited.
The caller supplies the trusted baseline and the expected candidate build IDs.
"""
import argparse
from decimal import Decimal
import json
import math
from pathlib import Path
import re
from statistics import median
import sys


MODELS = ("IN2010", "TB320FC")
PROFILE = "standard-meminfo-cold-qa-headers-v1"
MODES = ("static", "stream", "growth", "historyView", "boardSync")
ROUNDS = (1, 2, 3)
CONFIG = ("width", "height", "density", "sdk", "refresh_hz")
# Absolute allowance and percentage of the reference median, whichever is larger.
ALLOWANCES = {
    "p95_ms": (2, 15),
    "jank_pct": (1, 25),
    "first_ms": (150, 25),
    "peak_pss_kib": (16384, 15),
}
METRICS = ("frames", *ALLOWANCES, "requests")


def _fields(obj, keys, path):
    if type(obj) is not dict or any(type(key) is not str for key in obj):
        raise ValueError(f"{path}: expected JSON object")
    missing, extra = set(keys) - obj.keys(), obj.keys() - set(keys)
    if missing or extra:
        changes = [f"missing {key}" for key in sorted(missing)]
        changes += [f"unexpected {key}" for key in sorted(extra)]
        raise ValueError(f"{path}: " + ", ".join(changes))


def _build(tree, apk_sha256, path):
    for field, value, length in (("tree", tree, 40), ("apk_sha256", apk_sha256, 64)):
        if type(value) is not str or not re.fullmatch(f"[0-9a-f]{{{length}}}", value):
            raise ValueError(f"{path}.{field}: expected {length} lowercase hex characters")


def _header(obj, path, *fields):
    _fields(obj, ("schema", "tree", "apk_sha256", *fields), path)
    if type(obj["schema"]) is not int or obj["schema"] != 1:
        raise ValueError(f"{path}.schema: expected integer 1")
    _build(obj["tree"], obj["apk_sha256"], path)


def _positive_int(value, path):
    if type(value) is not int or value <= 0:
        raise ValueError(f"{path}: expected a positive integer")


def _model(device, path):
    _fields(device, ("model", *CONFIG), path)
    model = device["model"]
    if type(model) is not str or model not in MODELS:
        raise ValueError(f"{path}.model: expected IN2010 or TB320FC")
    for field in CONFIG:
        _positive_int(device[field], f"{path}.{field}")
    return model


def minimum_frames(mode):
    return 61 if mode in ("static", "stream") else 5


def _metrics(row, mode, path):
    for key in ("frames", "peak_pss_kib"):
        _positive_int(row[key], f"{path}.{key}")
    if row["frames"] < minimum_frames(mode):
        raise ValueError(f"{path}.frames: insufficient sample")
    for key in ("p95_ms", "first_ms", "jank_pct"):
        value = row[key]
        if type(value) not in (int, float) or (type(value) is float and not math.isfinite(value)):
            raise ValueError(f"{path}.{key}: expected a finite number")
        if key == "jank_pct":
            if not 0 <= value <= 100:
                raise ValueError(f"{path}.{key}: expected 0 to 100 percent")
        elif value <= 0:
            raise ValueError(f"{path}.{key}: expected a positive duration")
    requests = row["requests"]
    if mode == "boardSync":
        _positive_int(requests, f"{path}.requests")
    else:
        # A successful non-legacy historyView checks both pages=2 and total=6.
        expected = 2 + 6 if mode == "historyView" else 0
        if type(requests) is not int or requests != expected:
            raise ValueError(f"{path}.requests: expected integer {expected}, got {requests!r}")


def _medians(samples, path):
    if type(samples) is not list:
        raise ValueError(f"{path}.samples: expected a list")
    grouped = {mode: {} for mode in MODES}
    for index, row in enumerate(samples):
        entry = f"{path}.samples[{index}]"
        _fields(row, ("mode", "round", "ok", *METRICS), entry)
        mode, number = row["mode"], row["round"]
        if type(mode) is not str or mode not in MODES:
            raise ValueError(f"{entry}.mode: unsupported mode {mode!r}")
        if type(number) is not int or number not in ROUNDS:
            raise ValueError(f"{entry}.{mode}.round: expected 1, 2 or 3")
        label = f"{entry}.{mode} round {number}"
        if number in grouped[mode]:
            raise ValueError(f"{label}: duplicate round")
        if row["ok"] is not True:
            raise ValueError(f"{label}.ok: expected true")
        _metrics(row, mode, label)
        grouped[mode][number] = row
    result = {}
    for mode, rounds in grouped.items():
        for number in ROUNDS:
            if number not in rounds:
                raise ValueError(f"{path}.{mode}: missing round {number}")
        result[mode] = {key: median(row[key] for row in rounds.values()) for key in METRICS}
    return result


def _snapshot(reports):
    if type(reports) is not list or len(reports) != len(MODELS):
        raise ValueError("reports: expected one IN2010 and one TB320FC report")
    devices = {}
    for index, report in enumerate(reports):
        path = f"reports[{index}]"
        _header(report, path, "device", "samples", "profile")
        if report["profile"] != PROFILE:
            raise ValueError(f"{path}.profile: incompatible collection method")
        model = _model(report["device"], f"{path}.device")
        if model in devices:
            raise ValueError(f"{path}.device.model: duplicate {model}")
        for field in ("tree", "apk_sha256"):
            if report[field] != reports[0][field]:
                raise ValueError(f"{path}.{field}: {model} differs from reports[0]")
        samples = report["samples"]
        medians = _medians(samples, f"{path}.{model}")
        devices[model] = {"device": report["device"].copy(), "medians": medians,
                          "samples": [row.copy() for row in samples]}
    return {"schema": 1, "tree": reports[0]["tree"], "apk_sha256": reports[0]["apk_sha256"],
            "devices": devices}


def create_baseline(reports):
    """Return an independent JSON snapshot for explicit review and calibration."""
    return _snapshot(reports)


def _validate_baseline(baseline):
    _header(baseline, "baseline", "devices")
    _fields(baseline["devices"], MODELS, "baseline.devices")
    for model, item in baseline["devices"].items():
        path = f"baseline.devices.{model}"
        _fields(item, ("device", "medians", "samples"), path)
        if _model(item["device"], f"{path}.device") != model:
            raise ValueError(f"{path}.device.model: expected {model}")
        computed = _medians(item["samples"], path)
        _fields(item["medians"], MODES, f"{path}.medians")
        for mode, saved in item["medians"].items():
            label = f"{path}.medians.{mode}"
            _fields(saved, METRICS, label)
            _metrics(saved, mode, label)
            for key, value in saved.items():
                if value != computed[mode][key]:
                    raise ValueError(f"{label}.{key}: inconsistent with saved rounds")


def _compare(current, baseline, tree, apk_sha256):
    _build(tree, apk_sha256, "expected")
    _validate_baseline(baseline)
    errors = []
    for field, expected in (("tree", tree), ("apk_sha256", apk_sha256)):
        if current[field] != expected:
            errors.append(f"reports.{field}: expected {expected}, got {current[field]}")
    for model in MODELS:
        actual, reference = current["devices"][model], baseline["devices"][model]
        for key in CONFIG:
            old, new = reference["device"][key], actual["device"][key]
            if old != new:
                errors.append(f"{model}.device.{key}: baseline {old}, got {new}")
        for mode, medians in actual["medians"].items():
            saved = reference["medians"][mode]
            for key, (absolute, percent) in ALLOWANCES.items():
                # Compare the reported decimal values without rounding the ceiling.
                old = Decimal(str(saved[key]))
                limit = old + max(absolute, old * percent / 100)
                if Decimal(str(medians[key])) > limit:
                    errors.append(f"{model}.{mode}.{key}: median {medians[key]} > {limit} "
                                  f"(baseline {old})")
        for row in actual["samples"]:
            mode = row["mode"]
            allowed = reference["medians"][mode]["requests"]
            if row["requests"] > allowed:
                errors.append(f"{model}.{mode} round {row['round']}.requests: "
                              f"{row['requests']} > baseline median {allowed}")
    return errors


def verify(reports, baseline, tree, apk_sha256):
    """Return all comparison failures, or a validation error for incomplete evidence."""
    try:
        return _compare(_snapshot(reports), baseline, tree, apk_sha256)
    except ValueError as error:
        return [str(error)]


def _unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"duplicate JSON field {key!r}")
        result[key] = value
    return result


def load_json(path):
    """Read a report or baseline without silently retaining the last duplicate key."""
    try:
        return json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=_unique_object)
    except ValueError as error:
        raise ValueError(f"{path}: {error}") from error


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    create = commands.add_parser("create-baseline")
    check = commands.add_parser("verify")
    for command in (create, check):
        command.add_argument("--baseline", type=Path, required=True)
        command.add_argument("reports", type=Path, nargs=2)
    check.add_argument("--tree", required=True)
    check.add_argument("--apk-sha256", required=True)
    args = parser.parse_args(argv)
    reports = [load_json(path) for path in args.reports]
    if args.command == "create-baseline":
        snapshot = create_baseline(reports)
        data = json.dumps(snapshot, indent=2, sort_keys=True, allow_nan=False)
        with args.baseline.open("x", encoding="utf-8") as output:
            output.write(data + "\n")
        errors = []
    else:
        snapshot = _snapshot(reports)
        errors = _compare(snapshot, load_json(args.baseline), args.tree, args.apk_sha256)
    summary = {model: {"device": item["device"], "medians": item["medians"]}
               for model, item in snapshot["devices"].items()}
    print(json.dumps(dict(snapshot, devices=summary), indent=2, sort_keys=True, allow_nan=False))
    if errors:
        raise ValueError("\n".join(errors))


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError) as error:
        sys.exit(str(error))
