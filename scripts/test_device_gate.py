from contextlib import redirect_stdout
from copy import deepcopy
from io import StringIO
import json
from pathlib import Path
import unittest
from unittest.mock import mock_open, patch

from device_gate import PROFILE, create_baseline, load_json, main, verify


TREE, APK = "a" * 40, "b" * 64
MODES = ("static", "stream", "growth", "historyView", "boardSync")


def reports(tree=TREE, apk=APK):
    devices = [
        dict(model="IN2010", width=1080, height=2400, density=450, sdk=31, refresh_hz=60),
        dict(model="TB320FC", width=1600, height=2560, density=360, sdk=34, refresh_hz=120),
    ]
    return [dict(schema=1, profile=PROFILE, tree=tree, apk_sha256=apk, device=device, samples=[
        dict(mode=mode, round=number, ok=True, frames=600, p95_ms=8, jank_pct=0.16,
             first_ms=340, peak_pss_kib=85000, requests={"historyView": 8, "boardSync": 4}.get(mode, 0))
        for mode in MODES for number in (1, 2, 3)
    ]) for device in devices]


def set_rounds(report, mode, key, values):
    for row in report["samples"]:
        if row["mode"] == mode:
            row[key] = values[row["round"] - 1]


class DeviceGateTest(unittest.TestCase):
    def setUp(self):
        self.base = create_baseline(reports("c" * 40, "d" * 64))

    def reject(self, candidate, pattern):
        with self.assertRaisesRegex(ValueError, pattern):
            create_baseline(candidate)
        self.assertRegex("\n".join(verify(candidate, self.base, TREE, APK)), pattern)

    def test_rejects_insufficient_frames_in_one_round(self):
        for mode in MODES:
            with self.subTest(mode=mode):
                candidate = reports()
                candidate[0]["samples"][MODES.index(mode) * 3]["frames"] = (
                    60 if mode in ("static", "stream") else 4
                )
                self.reject(candidate, "frames: insufficient sample")

    def test_independent_snapshot_and_read_only_verification_across_builds(self):
        source = reports("c" * 40, "d" * 64)
        baseline = create_baseline(source)
        source[0]["device"]["width"] = 1
        source[0]["samples"][0]["ok"] = False
        self.assertEqual(self.base, baseline)
        current = reports()[::-1]
        current[0]["samples"].reverse()
        original = deepcopy(current)
        self.assertEqual([], verify(current, baseline, TREE, APK))
        self.assertEqual(original, current)
        self.assertEqual(self.base, baseline)
        self.assertEqual(baseline, json.loads(json.dumps(baseline)))

    def test_exact_report_count_models_and_rounds(self):
        for candidate in (None, {}, tuple(reports()), [], reports()[:1], reports() * 2):
            self.reject(candidate, "reports")
        candidate = reports()
        candidate[1]["device"]["model"] = "IN2010"
        self.reject(candidate, "duplicate IN2010")
        for bad in ("in2010", "unknown", [], None):
            candidate[1]["device"]["model"] = bad
            self.reject(candidate, "model")
        candidate = reports()
        candidate[0]["samples"].pop(7)
        self.reject(candidate, "IN2010.growth: missing round 2")
        candidate = reports()
        candidate[1]["samples"][0]["round"] = 2
        self.reject(candidate, "TB320FC.*static round 2: duplicate")
        candidate = reports()
        candidate[0]["samples"].append(candidate[0]["samples"][12])
        self.reject(candidate, "boardSync round 1: duplicate")

    def test_missing_fields_and_injected_fields(self):
        for target in (lambda r: r, lambda r: r["device"], lambda r: r["samples"][1]):
            for key in target(reports()[0]):
                with self.subTest(key=key):
                    candidate = reports()
                    del target(candidate[0])[key]
                    self.reject(candidate, "missing " + key)
            candidate = reports()
            target(candidate[0])["serial"] = "unexpected"
            self.reject(candidate, "unexpected serial")
        for bad in (None, {}, "[]", [None]):
            candidate = reports()
            candidate[0]["samples"] = bad
            self.reject(candidate, "samples")

    def test_build_identity_is_checked_against_both_reports_and_external_values(self):
        for key, length in (("tree", 40), ("apk_sha256", 64)):
            for bad in (None, True, "", "a" * (length - 1), "G" * length, "A" * length,
                        "1" * length + "\n", "１" * length):
                with self.subTest(key=key, bad=bad):
                    candidate = reports()
                    candidate[0][key] = bad
                    self.reject(candidate, key)
                    expected = dict(tree=TREE, apk_sha256=APK)
                    expected[key] = bad
                    self.assertRegex(verify(reports(), self.base, **expected)[0], "expected." + key)
            candidate = reports()
            candidate[1][key] = "f" * length
            self.reject(candidate, key)
        errors = verify(reports(), self.base, self.base["tree"], self.base["apk_sha256"])
        self.assertEqual(["reports.tree", "reports.apk_sha256"], [s.split(":")[0] for s in errors])

    def test_exact_schema_and_device_configuration(self):
        candidate = reports()
        candidate[0]["profile"] = "local-meminfo"
        self.reject(candidate, "profile")
        for invalid in (None, True, False, 1.0, 2, "1"):
            candidate = reports()
            candidate[0]["schema"] = invalid
            self.reject(candidate, "schema")
        for key in ("width", "height", "density", "sdk", "refresh_hz"):
            for invalid in (None, True, 0, -1, "1", 1.0, float("nan"), float("inf")):
                with self.subTest(key=key, invalid=invalid):
                    candidate = reports()
                    candidate[0]["device"][key] = invalid
                    self.reject(candidate, key)
            candidate = reports()
            candidate[1]["device"][key] += 1
            self.assertIn("TB320FC.device." + key, verify(candidate, self.base, TREE, APK)[0])

    def test_no_round_can_skip_a_functional_check(self):
        for index in (0, 1):
            for row in range(15):
                candidate = reports()
                item = candidate[index]["samples"][row]
                item["ok"] = False
                self.reject(candidate, f"{item['mode']} round {item['round']}.ok")
        for key, values in (("mode", (None, [], "history", "legacy", "boardSync ")),
                            ("round", (True, 0, 4, 1.0, "1")), ("ok", (1, "true", None))):
            for invalid in values:
                candidate = reports()
                candidate[0]["samples"][0][key] = invalid
                self.reject(candidate, key)

    def test_numeric_types_ranges_and_nonfinite_even_in_outlier_round(self):
        for key in ("frames", "p95_ms", "first_ms", "jank_pct", "peak_pss_kib", "requests"):
            invalid = [True, False, None, [], "0", -1, float("inf"), -float("inf"), float("nan")]
            invalid.append(100.01 if key == "jank_pct" else 0)
            if key in ("frames", "peak_pss_kib", "requests"):
                invalid.append(4.0)
            for value in invalid:
                with self.subTest(key=key, value=value):
                    candidate = reports()
                    candidate[1]["samples"][-1][key] = value
                    self.reject(candidate, key)
        candidate = reports()
        set_rounds(candidate[0], "stream", "jank_pct", [0, 0.5, 100])
        self.assertEqual([], verify(candidate, self.base, TREE, APK))

    def test_request_semantics_even_for_apparent_improvements(self):
        for mode in MODES:
            invalid = {"historyView": (0, 2, 6, 7, 9, 8.0), "boardSync": (0, -1)}.get(
                mode, (1, False, 0.0))
            for value in invalid:
                candidate = reports()
                set_rounds(candidate[0], mode, "requests", [value] * 3)
                self.reject(candidate, mode + " round 1.requests")

    def test_each_request_count_against_reference_median(self):
        source = reports()
        set_rounds(source[1], "boardSync", "requests", [9, 4, 2])
        baseline = create_baseline(source)
        candidate = reports()
        set_rounds(candidate[1], "boardSync", "requests", [1, 4, 4])
        self.assertEqual([], verify(candidate, baseline, TREE, APK))
        set_rounds(candidate[1], "boardSync", "requests", [1, 5, 3])
        self.assertEqual(["TB320FC.boardSync round 2.requests: 5 > baseline median 4"],
                         verify(candidate, baseline, TREE, APK))

    def test_exact_median_limits_absolute_and_relative(self):
        cases = [
            ("p95_ms", 8, 10, 10.000001), ("p95_ms", 20, 23, 23.000001),
            ("jank_pct", 0.16, 1.16, 1.160001), ("jank_pct", 8, 10, 10.000001),
            ("first_ms", 340, 490, 491), ("first_ms", 800, 1000, 1001),
            ("peak_pss_kib", 85000, 101384, 101385), ("peak_pss_kib", 200001, 230001, 230002),
        ]
        for key, reference, allowed, above in cases:
            with self.subTest(metric=key, baseline=reference):
                source, candidate = reports(), reports()
                set_rounds(source[0], "growth", key, [above, reference, reference])
                baseline = create_baseline(source)
                self.assertEqual(reference, baseline["devices"]["IN2010"]["medians"]["growth"][key])
                set_rounds(candidate[0], "growth", key, [above, reference, allowed])
                self.assertEqual([], verify(candidate, baseline, TREE, APK))
                set_rounds(candidate[0], "growth", key, [above, above, reference])
                errors = verify(candidate, baseline, TREE, APK)
                self.assertEqual(1, len(errors))
                self.assertIn(f"IN2010.growth.{key}: median {above} >", errors[0])

    def test_reports_all_regressions_without_changing_baseline(self):
        candidate = reports()
        set_rounds(candidate[0], "static", "p95_ms", [11] * 3)
        set_rounds(candidate[0], "static", "jank_pct", [10] * 3)
        set_rounds(candidate[1], "historyView", "first_ms", [500] * 3)
        set_rounds(candidate[1], "boardSync", "requests", [5, 4, 6])
        before = deepcopy(self.base)
        errors = verify(candidate, self.base, TREE, APK)
        self.assertEqual(5, len(errors))
        self.assertEqual(before, self.base)

    def test_invalid_baseline_never_accepted(self):
        for baseline in (None, {}, [], reports(), dict(self.base, schema=True),
                         dict(self.base, tree=""), dict(self.base, apk_sha256="bad"),
                         dict(self.base, devices={}), dict(self.base, allowances={})):
            self.assertIn("baseline", verify(reports(), baseline, TREE, APK)[0])
        for target, key, bad in (
            (lambda d: d, "samples", []),
            (lambda d: d["device"], "model", "TB320FC"),
            (lambda d: d["device"], "refresh_hz", 60.0),
            (lambda d: d["samples"][0], "ok", False),
            (lambda d: d["samples"][0], "round", 2),
            (lambda d: d["medians"], "extra", {}),
            (lambda d: d["medians"], "growth", {}),
            (lambda d: d["medians"]["boardSync"], "requests", 100),
            (lambda d: d["medians"]["static"], "requests", False),
            (lambda d: d["medians"]["static"], "p95_ms", 1000),
            (lambda d: d["medians"]["stream"], "jank_pct", float("nan")),
            (lambda d: d["medians"]["growth"], "first_ms", float("inf")),
            (lambda d: d["medians"]["historyView"], "peak_pss_kib", 85000.0),
        ):
            with self.subTest(key=key, bad=bad):
                baseline = deepcopy(self.base)
                target(baseline["devices"]["IN2010"])[key] = bad
                self.assertIn("baseline.devices.IN2010", verify(reports(), baseline, TREE, APK)[0])


class DeviceGateCliTest(unittest.TestCase):
    create = ["create-baseline", "--baseline", "new.json", "a.json", "b.json"]
    check = ["verify", "--baseline", "saved.json", "--tree", TREE, "--apk-sha256", APK,
             "a.json", "b.json"]

    def test_duplicate_json_keys_are_rejected_before_dict_conversion(self):
        text = '{"samples":[{"ok":false,"ok":true}]}'
        with patch.object(Path, "read_text", return_value=text):
            with self.assertRaisesRegex(ValueError, "a.json: duplicate JSON field 'ok'"):
                load_json(Path("a.json"))

    def test_only_explicit_creation_writes_exclusively_and_prints_medians(self):
        output, writer = StringIO(), mock_open()
        with patch("device_gate.load_json", side_effect=reports()), patch.object(Path, "open", writer):
            with redirect_stdout(output):
                main(self.create)
        writer.assert_called_once_with("x", encoding="utf-8")
        saved = json.loads(writer().write.call_args.args[0])
        self.assertEqual(create_baseline(reports()), saved)
        summary = json.loads(output.getvalue())
        for model, device in summary["devices"].items():
            self.assertEqual(saved["devices"][model]["medians"], device["medians"])
            self.assertNotIn("samples", device)
        with patch("device_gate.load_json", side_effect=reports()), \
                patch.object(Path, "open", side_effect=FileExistsError):
            with self.assertRaises(FileExistsError):
                main(self.create)

    def test_incomplete_creation_never_opens_destination(self):
        incomplete = reports()
        incomplete[1]["samples"].pop()
        with patch("device_gate.load_json", side_effect=incomplete), patch.object(Path, "open") as writer:
            with self.assertRaisesRegex(ValueError, "missing round"):
                main(self.create)
            writer.assert_not_called()

    def test_read_only_check_with_json_inputs(self):
        inputs = [*reports(), create_baseline(reports("c" * 40, "d" * 64))]
        output = StringIO()
        with patch.object(Path, "read_text", side_effect=map(json.dumps, inputs)), \
                patch.object(Path, "open") as writer, redirect_stdout(output):
            main(self.check)
            writer.assert_not_called()
        summary = json.loads(output.getvalue())
        self.assertEqual((TREE, APK), (summary["tree"], summary["apk_sha256"]))
        self.assertEqual(8, summary["devices"]["TB320FC"]["medians"]["historyView"]["requests"])

    def test_missing_reference_never_bootstraps_and_failure_still_prints_summary(self):
        with patch.object(Path, "open") as writer:
            with patch("device_gate.load_json", side_effect=[*reports(), FileNotFoundError()]):
                with self.assertRaises(FileNotFoundError):
                    main(self.check)
            candidate, output = reports(), StringIO()
            set_rounds(candidate[1], "boardSync", "requests", [5, 4, 4])
            with patch("device_gate.load_json", side_effect=[*candidate, create_baseline(reports())]):
                with redirect_stdout(output), self.assertRaisesRegex(ValueError, "round 1.requests"):
                    main(self.check)
            self.assertEqual(TREE, json.loads(output.getvalue())["tree"])
            writer.assert_not_called()
