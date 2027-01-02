"""Device-gate evidence helpers shared by release prepare, check and publish."""
import hashlib
import io
import json
import re
from zipfile import BadZipFile, ZipFile

import device_gate

BASELINE_PATH = "scripts/device-baseline.json"
GATE_PREFIX = "Device-Gate:"
GATE_VERSION = "v1"
GATE_KEYS = ("baseline_sha256", "benchmark_sha256", "reports", "tree")
MAX_BENCHMARK_ZIP = 64 * 1024 * 1024
MAX_BENCHMARK_APK = 64 * 1024 * 1024
HEX40 = re.compile(r"[0-9a-f]{40}")
HEX64 = re.compile(r"[0-9a-f]{64}")


def _require(condition, message):
    if not condition:
        raise ValueError(message)


def _unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"Duplicate JSON field {key!r}")
        result[key] = value
    return result


def load_json_bytes(raw, label):
    try:
        text = raw.decode("utf-8")
        return json.loads(text, object_pairs_hook=_unique_object)
    except (UnicodeDecodeError, ValueError) as error:
        raise ValueError(f"{label}: invalid JSON ({error})") from error


def canonical_json(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), allow_nan=False)


def sanitize_report(report):
    """Return a strict schema-v1 report copy containing only approved metrics."""
    _require(type(report) is dict, "Device report must be a JSON object")
    expected_top = ("schema", "tree", "apk_sha256", "device", "samples", "profile")
    _require(set(report.keys()) == set(expected_top), "Unexpected device report fields")
    device = report["device"]
    _require(type(device) is dict, "Device metadata must be a JSON object")
    device_keys = ("model", "width", "height", "density", "sdk", "refresh_hz")
    _require(set(device.keys()) == set(device_keys), "Unexpected device metadata fields")
    samples = report["samples"]
    _require(type(samples) is list, "Device samples must be a list")
    sample_keys = ("mode", "round", "ok", "frames", "p95_ms", "jank_pct", "first_ms",
                   "peak_pss_kib", "requests")
    clean_samples = []
    for row in samples:
        _require(type(row) is dict and set(row.keys()) == set(sample_keys),
                 "Unexpected device sample fields")
        clean_samples.append({k: row[k] for k in sample_keys})
    return {
        "schema": report["schema"],
        "profile": report["profile"],
        "tree": report["tree"],
        "apk_sha256": report["apk_sha256"],
        "device": {k: device[k] for k in device_keys},
        "samples": clean_samples,
    }


def load_baseline(raw_bytes):
    """Parse tracked scripts/device-baseline.json bytes and return (baseline, sha256)."""
    _require(type(raw_bytes) is bytes and len(raw_bytes) > 0, "Missing device baseline")
    baseline = load_json_bytes(raw_bytes, BASELINE_PATH)
    _require(type(baseline) is dict, "Invalid device baseline")
    return baseline, hashlib.sha256(raw_bytes).hexdigest()


def load_reports(directory):
    """Read IN2010.json and TB320FC.json strictly from directory."""
    reports = []
    for model in device_gate.MODELS:
        path = directory / f"{model}.json"
        _require(path.is_file(), f"Missing device report {model}.json")
        raw = path.read_bytes()
        report = sanitize_report(load_json_bytes(raw, str(path.name)))
        _require(report["device"]["model"] == model, f"{path.name}: model mismatch")
        reports.append(report)
    return reports


def check_workflow_run(run_obj, repo, sha):
    """Require an exact successful push run on main for this repo and commit."""
    _require(type(run_obj) is dict, "Missing Android workflow run")
    run_id = run_obj.get("id")
    attempt = run_obj.get("run_attempt")
    repository = run_obj.get("repository")
    full_name = repository.get("full_name") if type(repository) is dict else None
    _require(full_name == repo, "Workflow run repository mismatch")
    _require(type(run_id) is int and run_id > 0, "Invalid workflow run ID")
    _require(type(attempt) is int and attempt > 0, "Invalid workflow run attempt")
    _require(run_obj.get("head_sha") == sha and run_obj.get("head_branch") == "main" and
             run_obj.get("event") == "push" and run_obj.get("status") == "completed" and
             run_obj.get("conclusion") == "success",
             "No successful Android build on main for this commit")
    return run_id, attempt


def fetch_benchmark_sha256(run_obj, repo, sha, api, download_zip):
    """Download unique device-apk-<run_attempt> artifact and hash app-benchmark.apk."""
    run_id, attempt = check_workflow_run(run_obj, repo, sha)
    target_name = f"device-apk-{attempt}"
    artifacts = []
    page = 1
    expected_total = None
    while True:
        reply = api(f"actions/runs/{run_id}/artifacts?per_page=100&page={page}")
        _require(type(reply) is dict, "Invalid artifacts response")
        batch = reply.get("artifacts")
        _require(type(batch) is list, "Invalid artifacts list")
        if expected_total is None and "total_count" in reply:
            total = reply["total_count"]
            _require(type(total) is int and total >= 0, "Invalid artifacts total_count")
            expected_total = total
        artifacts.extend(batch)
        if len(batch) < 100:
            break
        page += 1
    if expected_total is not None:
        _require(len(artifacts) == expected_total, "Incomplete artifacts listing")
    matches = [a for a in artifacts if type(a) is dict and a.get("name") == target_name]
    _require(len(matches) == 1, f"Expected unique artifact {target_name}")
    artifact = matches[0]
    _require(artifact.get("expired") is not True, f"Artifact {target_name} has expired")
    artifact_id = artifact.get("id")
    _require(type(artifact_id) is int and artifact_id > 0, "Invalid artifact ID")
    wf = artifact.get("workflow_run")
    if type(wf) is dict:
        if "id" in wf:
            _require(wf["id"] == run_id, "Artifact workflow run ID mismatch")
        if "head_sha" in wf:
            _require(wf["head_sha"] == sha, "Artifact commit mismatch")
        if "head_branch" in wf:
            _require(wf["head_branch"] == "main", "Artifact branch mismatch")
    zip_bytes = download_zip(artifact_id)
    _require(type(zip_bytes) is bytes and 0 < len(zip_bytes) <= MAX_BENCHMARK_ZIP,
             "Invalid benchmark artifact archive size")
    digest_field = artifact.get("digest")
    if digest_field:
        _require(type(digest_field) is str and re.fullmatch(r"sha256:[0-9a-f]{64}", digest_field),
                 "Invalid benchmark artifact digest metadata")
        _require("sha256:" + hashlib.sha256(zip_bytes).hexdigest() == digest_field,
                 "Downloaded benchmark artifact archive digest mismatch")
    try:
        with ZipFile(io.BytesIO(zip_bytes)) as archive:
            infos = archive.infolist()
            _require(len(infos) == 1, "Benchmark artifact must contain only app-benchmark.apk")
            info = infos[0]
            mode = (info.external_attr >> 16) & 0o170000
            _require(info.filename == "app-benchmark.apk" and not info.is_dir() and mode != 0o120000,
                     "Benchmark artifact must contain app-benchmark.apk file")
            _require(0 < info.file_size <= MAX_BENCHMARK_APK, "Invalid benchmark APK size")
            with archive.open(info, "r") as stream:
                apk_bytes = stream.read(MAX_BENCHMARK_APK + 1)
            _require(0 < len(apk_bytes) <= MAX_BENCHMARK_APK and len(apk_bytes) == info.file_size,
                     "Benchmark APK size mismatch")
    except BadZipFile as error:
        raise ValueError("Corrupt benchmark artifact archive") from error
    return hashlib.sha256(apk_bytes).hexdigest()


def encode_device_gate(reports, baseline, tree, baseline_sha256, benchmark_sha256):
    """Verify reports against baseline and build the single versioned annotated tag line."""
    _require(type(tree) is str and HEX40.fullmatch(tree), "Invalid target tree")
    _require(type(baseline_sha256) is str and HEX64.fullmatch(baseline_sha256),
             "Invalid baseline SHA-256")
    _require(type(benchmark_sha256) is str and HEX64.fullmatch(benchmark_sha256),
             "Invalid benchmark APK SHA-256")
    clean = [sanitize_report(r) for r in reports]
    _require([r["device"]["model"] for r in clean] == list(device_gate.MODELS),
             "Device reports must be ordered IN2010 then TB320FC")
    errors = device_gate.verify(clean, baseline, tree, benchmark_sha256)
    _require(not errors, "Device gate failed: " + "; ".join(errors))
    payload = {
        "baseline_sha256": baseline_sha256,
        "benchmark_sha256": benchmark_sha256,
        "reports": clean,
        "tree": tree,
    }
    return f"{GATE_PREFIX} {GATE_VERSION} {canonical_json(payload)}"


def verify_device_gate_message(message, baseline, tree, baseline_sha256, benchmark_sha256):
    """Recompute and verify the single Device-Gate line from an annotated tag message."""
    lines = [line for line in message.splitlines() if line.startswith(GATE_PREFIX)]
    _require(len(lines) == 1, "Tag must contain exactly one Device-Gate entry")
    prefix = f"{GATE_PREFIX} {GATE_VERSION} "
    line = lines[0]
    _require(line.startswith(prefix), "Unsupported Device-Gate version")
    raw_json = line[len(prefix):]
    _require(raw_json and raw_json == raw_json.strip(), "Malformed Device-Gate payload")
    payload = load_json_bytes(raw_json.encode("utf-8"), "Device-Gate")
    _require(type(payload) is dict and set(payload.keys()) == set(GATE_KEYS),
             "Unexpected Device-Gate fields")
    _require(raw_json == canonical_json(payload), "Non-canonical Device-Gate payload")
    _require(payload["tree"] == tree, "Device-Gate tree mismatch")
    _require(payload["baseline_sha256"] == baseline_sha256, "Device-Gate baseline mismatch")
    _require(payload["benchmark_sha256"] == benchmark_sha256,
             "Device-Gate benchmark APK mismatch")
    clean = [sanitize_report(r) for r in payload["reports"]] if type(payload["reports"]) is list else []
    _require([r["device"]["model"] for r in clean] == list(device_gate.MODELS),
             "Device-Gate reports must be ordered IN2010 then TB320FC")
    errors = device_gate.verify(clean, baseline, tree, benchmark_sha256)
    _require(not errors, "Device gate failed: " + "; ".join(errors))
    return payload
