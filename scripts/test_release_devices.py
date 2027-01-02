"""Offline tests for release device-gate binding in prepare, check and publish."""
from datetime import date
import hashlib
import io
import json
import os
from pathlib import Path
import tempfile
from unittest import TestCase
from unittest.mock import patch
from zipfile import ZipFile

import device_gate
import release as r
import release_devices as rd


SHA = "a" * 40
TREE = "b" * 40
TAG_SHA = "e" * 40
APK_DIGEST = "1" * 64
DAY = date(2027, 1, 2)
RUN_ID = 42
RUN_ATTEMPT = 2
BENCH_BYTES = b"synthetic-benchmark-apk"
BENCH_SHA = hashlib.sha256(BENCH_BYTES).hexdigest()
ACTIONS = {
    "GITHUB_ACTIONS": "true",
    "GITHUB_REPOSITORY": r.REPO,
    "GITHUB_REF": "refs/heads/main",
    "GITHUB_SHA": SHA,
}


def make_zip(entries=None, bytes_data=BENCH_BYTES):
    buf = io.BytesIO()
    with ZipFile(buf, "w") as archive:
        if entries is None:
            archive.writestr("app-benchmark.apk", bytes_data)
        else:
            for name, content in entries:
                archive.writestr(name, content)
    return buf.getvalue()


def make_report(model, tree=TREE, apk_sha=BENCH_SHA, p95=10, requests_board=8):
    if model == "IN2010":
        device = {"model": model, "width": 1080, "height": 2400, "density": 450, "sdk": 31, "refresh_hz": 60}
    else:
        device = {"model": model, "width": 1600, "height": 2560, "density": 360, "sdk": 34, "refresh_hz": 120}
    samples = []
    for mode in device_gate.MODES:
        req = 8 if mode == "historyView" else (requests_board if mode == "boardSync" else 0)
        for rnd in device_gate.ROUNDS:
            samples.append({
                "mode": mode, "round": rnd, "ok": True, "frames": 600,
                "p95_ms": p95, "jank_pct": 0.5, "first_ms": 300,
                "peak_pss_kib": 80000, "requests": req,
            })
    return {"schema": 1, "profile": device_gate.PROFILE, "tree": tree,
            "apk_sha256": apk_sha, "device": device, "samples": samples}


def make_run(sha=SHA, repo=r.REPO, run_id=RUN_ID, attempt=RUN_ATTEMPT):
    return {
        "id": run_id, "run_attempt": attempt, "head_sha": sha, "head_branch": "main",
        "event": "push", "status": "completed", "conclusion": "success",
        "repository": {"full_name": repo},
    }


def make_draft(tag="v0.4.24"):
    name = r.filename(tag)
    checksum = r.checksum(tag, APK_DIGEST)
    return {
        "id": 1, "tag_name": tag, "target_commitish": SHA, "draft": True,
        "prerelease": False, "updated_at": "2027-01-02T01:10:00Z", "assets": [
            {"id": 11, "state": "uploaded", "name": name, "size": 1024, "digest": "sha256:" + APK_DIGEST},
            {"id": 12, "state": "uploaded", "name": name + ".sha256", "size": len(checksum),
             "digest": "sha256:" + hashlib.sha256(checksum).hexdigest()},
        ],
    }


def make_public(tag="v0.4.23", when="2027-01-01T15:59:59Z"):
    return {"tag_name": tag, "draft": False, "published_at": when}


def make_baseline_bytes():
    reports = [make_report("IN2010"), make_report("TB320FC")]
    snap = device_gate.create_baseline(reports)
    return (json.dumps(snap, indent=2, sort_keys=True) + "\n").encode("utf-8"), snap, reports


class ArtifactTest(TestCase):
    def test_unique_artifact_required_and_zip_strictly_checked(self):
        good_zip = make_zip()
        good_digest = "sha256:" + hashlib.sha256(good_zip).hexdigest()
        art = {
            "id": 77, "name": f"device-apk-{RUN_ATTEMPT}", "expired": False,
            "digest": good_digest,
            "workflow_run": {"id": RUN_ID, "head_sha": SHA, "head_branch": "main"},
        }
        got = rd.fetch_benchmark_sha256(
            make_run(), r.REPO, SHA,
            api=lambda path: {"total_count": 1, "artifacts": [art]},
            download_zip=lambda aid: good_zip,
        )
        self.assertEqual(BENCH_SHA, got)

        bad_cases = [
            ([], good_zip),
            ([art | {"name": "device-apk-1"}], good_zip),
            ([art, art | {"id": 78}], good_zip),
            ([art | {"expired": True}], good_zip),
            ([art | {"digest": "sha256:" + "0" * 64}], good_zip),
            ([art | {"workflow_run": {"id": 999, "head_sha": SHA, "head_branch": "main"}}], good_zip),
            ([art | {"digest": None}], make_zip([("other.apk", BENCH_BYTES)])),
            ([art | {"digest": None}], make_zip([("app-benchmark.apk", BENCH_BYTES), ("extra", b"x")])),
        ]
        for artifacts, payload in bad_cases:
            with self.subTest(count=len(artifacts)), self.assertRaises(ValueError):
                rd.fetch_benchmark_sha256(
                    make_run(), r.REPO, SHA,
                    api=lambda path, a=artifacts: {"total_count": len(a), "artifacts": a},
                    download_zip=lambda aid, p=payload: p,
                )

    def test_wrong_repo_blocks_artifact_download(self):
        called = []
        with self.assertRaises(ValueError):
            rd.fetch_benchmark_sha256(
                make_run(repo="evil/cindy-android"), r.REPO, SHA,
                api=lambda path: called.append(path),
                download_zip=lambda aid: called.append(aid),
            )
        self.assertEqual([], called)


class DeviceGatePrepareAndPublishTest(TestCase):
    def setUp(self):
        self.baseline_bytes, self.baseline, self.reports = make_baseline_bytes()
        self.baseline_sha = hashlib.sha256(self.baseline_bytes).hexdigest()
        self.gate_line = rd.encode_device_gate(
            self.reports, self.baseline, TREE, self.baseline_sha, BENCH_SHA
        )
        self.tag_message = f"Cindy Lite 0.4.24\n\nVersion-Code: 30\nAPK-SHA256: {APK_DIGEST}\n{self.gate_line}"

    def _artifact_reply(self, zip_bytes=None):
        data = make_zip() if zip_bytes is None else zip_bytes
        return data, {
            "total_count": 1,
            "artifacts": [{
                "id": 9, "name": f"device-apk-{RUN_ATTEMPT}", "expired": False,
                "digest": "sha256:" + hashlib.sha256(data).hexdigest(),
                "workflow_run": {"id": RUN_ID, "head_sha": SHA, "head_branch": "main"},
            }],
        }

    def test_prepare_without_proof_or_with_wrong_tree_or_apk_performs_zero_writes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            apk = root / r.filename("v0.4.24")
            apk.write_bytes(b"release-apk")
            notes = root / "notes.md"
            notes.write_text("Release notes\n", encoding="utf-8")
            reports_dir = root / "reports"
            reports_dir.mkdir()
            zip_bytes, art_reply = self._artifact_reply()

            def run_prepare(baseline_bytes, report_pair, bench_zip=zip_bytes, tree=TREE):
                writes = []
                def fake_run(*args):
                    joined = " ".join(str(a) for a in args)
                    if (args[0] == "git" and ("tag" in args or "push" in args)) or args[:2] == ("gh", "release"):
                        writes.append(joined)
                    if args == ("git", "status", "--porcelain"):
                        return ""
                    if args == ("git", "remote", "get-url", "--push", "origin"):
                        return f"https://github.com/{r.REPO}.git"
                    if args[:2] == ("git", "fetch"):
                        return ""
                    if args[:2] == ("git", "rev-parse"):
                        return tree
                    if args[:2] == ("git", "ls-remote"):
                        return ""
                    if args[:2] == ("git", "tag") and "--list" in args:
                        return ""
                    return ""

                def fake_api(path, *args):
                    if path == "branches/main":
                        return {"commit": {"sha": SHA}}
                    if path.startswith("actions/runs/"):
                        return art_reply
                    raise AssertionError(path)

                for name in ("IN2010.json", "TB320FC.json"):
                    p = reports_dir / name
                    if p.exists():
                        p.unlink()
                for rep in report_pair:
                    (reports_dir / f"{rep['device']['model']}.json").write_text(json.dumps(rep), encoding="utf-8")

                with patch("release.run", side_effect=fake_run), \
                     patch("release.api", side_effect=fake_api), \
                     patch("release.build_version", return_value=("v0.4.24", 30)), \
                     patch("release.releases", return_value=[make_public()]), \
                     patch("release.verify_source_run", return_value=(30, make_run())), \
                     patch("release.check_apk", return_value=APK_DIGEST), \
                     patch("release.git_show_bytes", return_value=baseline_bytes), \
                     patch("release.download_artifact_zip", return_value=bench_zip), \
                     patch.dict(os.environ, {}, clear=True):
                    with self.assertRaises(ValueError):
                        r.prepare(apk, notes, reports_dir)
                self.assertEqual([], writes)

            # 1) Missing device reports
            run_prepare(self.baseline_bytes, [])
            # 2) Missing baseline
            run_prepare(b"", self.reports)
            # 3) Tree mismatch
            run_prepare(self.baseline_bytes, self.reports, tree="c" * 40)
            # 4) Report claims wrong benchmark APK SHA (swapped package)
            bad_reports = [make_report("IN2010", apk_sha="9" * 64), make_report("TB320FC", apk_sha="9" * 64)]
            run_prepare(self.baseline_bytes, bad_reports)
            # 5) Performance regression
            slow_reports = [make_report("IN2010", p95=99), make_report("TB320FC")]
            run_prepare(self.baseline_bytes, slow_reports)

    def test_verify_draft_recomputes_and_blocks_missing_tampered_or_swapped_evidence(self):
        zip_bytes, art_reply = self._artifact_reply()

        def run_verify(message, baseline_bytes=None, bench_zip=None, tree=TREE):
            b_bytes = self.baseline_bytes if baseline_bytes is None else baseline_bytes
            z_bytes = zip_bytes if bench_zip is None else bench_zip
            def fake_api(path, *args):
                if path.startswith("actions/workflows/"):
                    return {"workflow_runs": [make_run()]}
                if path == "git/ref/tags/v0.4.24":
                    return {"object": {"type": "tag", "sha": TAG_SHA}}
                if path == "git/tags/" + TAG_SHA:
                    return {"tag": "v0.4.24", "object": {"type": "commit", "sha": SHA}, "message": message}
                if path.startswith("actions/runs/"):
                    return art_reply
                raise AssertionError(path)

            with patch("release.api", side_effect=fake_api), \
                 patch("release.build_version", side_effect=[("v0.4.24", 30), ("v0.4.23", 29)]), \
                 patch("release.git_tree", return_value=tree), \
                 patch("release.git_show_bytes", return_value=b_bytes), \
                 patch("release.download_artifact_zip", return_value=z_bytes):
                with self.assertRaises(ValueError):
                    r.verify_draft(make_draft(), [make_public()], {SHA})

        # Missing Device-Gate entry
        run_verify(f"Cindy Lite 0.4.24\n\nVersion-Code: 30\nAPK-SHA256: {APK_DIGEST}")
        # Duplicate Device-Gate line
        run_verify(self.tag_message + "\n" + self.gate_line)
        # Claimed pass field rejected (strict schema)
        run_verify(self.tag_message.replace('"tree":', '"pass":true,"tree":'))
        # Target tree changed
        run_verify(self.tag_message, tree="d" * 40)
        # Baseline changed
        other_baseline = self.baseline_bytes + b" "
        run_verify(self.tag_message, baseline_bytes=other_baseline)
        # Swapped benchmark APK (digest mismatch against artifact metadata)
        run_verify(self.tag_message, bench_zip=make_zip(bytes_data=b"tampered-benchmark-apk"))
        # Regressed metric inside tag payload even with matching hashes
        regressed = [make_report("IN2010", p95=50), make_report("TB320FC")]
        bad_payload = {
            "baseline_sha256": self.baseline_sha,
            "benchmark_sha256": BENCH_SHA,
            "reports": regressed,
            "tree": TREE,
        }
        bad_line = f"{rd.GATE_PREFIX} {rd.GATE_VERSION} {rd.canonical_json(bad_payload)}"
        run_verify(f"Cindy Lite 0.4.24\n\nVersion-Code: 30\nAPK-SHA256: {APK_DIGEST}\n{bad_line}")

    def test_prepare_happy_path_binds_gate_before_push_and_blocks_conflicting_local_tag(self):
        zip_bytes, art_reply = self._artifact_reply()
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            apk = root / r.filename("v0.4.24")
            apk.write_bytes(b"release-apk")
            notes = root / "notes.md"
            notes.write_text("Release notes\n", encoding="utf-8")
            reports_dir = root / "reports"
            reports_dir.mkdir()
            for rep in self.reports:
                (reports_dir / f"{rep['device']['model']}.json").write_text(json.dumps(rep), encoding="utf-8")

            actions = []
            expected_contents = f"Cindy Lite 0.4.24\n\nVersion-Code: 30\nAPK-SHA256: {APK_DIGEST}\n{self.gate_line}"

            def run_case(local_contents):
                actions.clear()
                def fake_run(*args):
                    if args == ("git", "status", "--porcelain"):
                        return ""
                    if args == ("git", "remote", "get-url", "--push", "origin"):
                        return f"https://github.com/{r.REPO}.git"
                    if args[:2] == ("git", "fetch"):
                        return ""
                    if args[:2] == ("git", "ls-remote"):
                        return ""
                    if args[:2] == ("git", "tag") and "--list" in args:
                        return "v0.4.24" if local_contents is not None else ""
                    if args[0] == "git" and "tag" in args and "-a" in args:
                        actions.append(("tag", args[-1]))
                        return ""
                    if args[:2] == ("git", "rev-parse"):
                        return TREE if "^{tree}" in args[2] else SHA
                    if args[:2] == ("git", "for-each-ref"):
                        return expected_contents if local_contents is None else local_contents
                    if args[:2] == ("git", "push"):
                        actions.append(("push", args[-1]))
                        return ""
                    if args[:2] == ("gh", "api") and args[2] == "user":
                        return json.dumps({"login": "tester", "id": 123})
                    if args[:2] == ("gh", "release"):
                        actions.append(("release", args[2]))
                        return ""
                    raise AssertionError(args)

                def fake_api(path, *args):
                    if path == "branches/main":
                        return {"commit": {"sha": SHA}}
                    if path.startswith("actions/runs/"):
                        return art_reply
                    if path == "git/ref/tags/v0.4.24":
                        return {"object": {"type": "tag", "sha": TAG_SHA}}
                    if path == "git/tags/" + TAG_SHA:
                        return {"tag": "v0.4.24", "object": {"type": "commit", "sha": SHA}, "message": self.tag_message}
                    raise AssertionError(path)

                with patch("release.run", side_effect=fake_run), \
                     patch("release.api", side_effect=fake_api), \
                     patch("release.build_version", return_value=("v0.4.24", 30)), \
                     patch("release.releases", side_effect=[[make_public()], [make_public(), make_draft()]]), \
                     patch("release.verify_source_run", return_value=(30, make_run())), \
                     patch("release.check_apk", return_value=APK_DIGEST), \
                     patch("release.git_show_bytes", return_value=self.baseline_bytes), \
                     patch("release.download_artifact_zip", return_value=zip_bytes), \
                     patch.dict(os.environ, {}, clear=True):
                    r.prepare(apk, notes, reports_dir)

            # Happy path: tag created with Device-Gate line before push, then release draft created.
            run_case(None)
            self.assertEqual(["tag", "push", "release"], [a[0] for a in actions])
            self.assertIn(self.gate_line, actions[0][1])

            # Conflicting local tag without Device-Gate refuses to push or create release.
            with self.assertRaises(ValueError):
                run_case(f"Cindy Lite 0.4.24\n\nVersion-Code: 30\nAPK-SHA256: {APK_DIGEST}")
            self.assertEqual([], actions)

    def test_publish_blocks_when_tag_changes_after_verify_draft(self):
        zip_bytes, art_reply = self._artifact_reply()
        writes = []
        ref_calls = []
        apk_bytes = b"release-apk-bytes"
        apk_digest = hashlib.sha256(apk_bytes).hexdigest()
        checksum = r.checksum("v0.4.24", apk_digest)
        row = make_draft()
        row["assets"][0]["digest"] = "sha256:" + apk_digest
        row["assets"][0]["size"] = len(apk_bytes)
        row["assets"][1]["digest"] = "sha256:" + hashlib.sha256(checksum).hexdigest()
        row["assets"][1]["size"] = len(checksum)
        msg = f"Cindy Lite 0.4.24\n\nVersion-Code: 30\nAPK-SHA256: {apk_digest}\n{self.gate_line}"

        def fake_api_real(path, *args):
            if path == "branches/main":
                return {"commit": {"sha": SHA}}
            if path.startswith("actions/workflows/"):
                return {"workflow_runs": [make_run()]}
            if path == "git/ref/tags/v0.4.24":
                ref_calls.append(1)
                return {"object": {"type": "tag", "sha": TAG_SHA if len(ref_calls) == 1 else "f" * 40}}
            if path == "git/tags/" + TAG_SHA:
                return {"tag": "v0.4.24", "object": {"type": "commit", "sha": SHA}, "message": msg}
            if path.startswith("actions/runs/"):
                return art_reply
            if path == "releases/1":
                writes.append(path)
                return make_public("v0.4.24", "2027-01-02T13:30:00Z") | {"html_url": "fixture"}
            raise AssertionError(path)

        def fake_dl(cmd, stdout=None, check=None):
            stdout.write(apk_bytes)

        rows2 = [make_public(), row]
        with patch("release.today", return_value=DAY), \
             patch("release.api", side_effect=fake_api_real), \
             patch("release.run", return_value=SHA), \
             patch("release.releases", side_effect=[rows2, list(rows2)]), \
             patch("release.build_version", side_effect=[("v0.4.24", 30), ("v0.4.23", 29)]), \
             patch("release.git_tree", return_value=TREE), \
             patch("release.git_show_bytes", return_value=self.baseline_bytes), \
             patch("release.download_artifact_zip", return_value=zip_bytes), \
             patch("release.subprocess.run", side_effect=fake_dl), \
             patch("release.check_apk", return_value=apk_digest), \
             patch.dict(os.environ, ACTIONS):
            with self.assertRaises(ValueError):
                r.publish(False)
        self.assertEqual([], writes)
        self.assertEqual(2, len(ref_calls))
