"""Offline checks. Never mutate a repository or contact GitHub from the test suite."""
from datetime import date
import hashlib
import os
from unittest import TestCase
from unittest.mock import patch

import release as r


SHA = "a" * 40
DAY = date(2027, 1, 2)
DIGEST = "1" * 64
ACTIONS = {"GITHUB_ACTIONS": "true", "GITHUB_REPOSITORY": r.REPO,
           "GITHUB_REF": "refs/heads/main", "GITHUB_SHA": SHA}


def public(tag="v0.4.23", when="2027-01-01T15:59:59Z"):
    return {"tag_name": tag, "draft": False, "published_at": when}


def draft(tag="v0.4.24"):
    name = r.filename(tag)
    checksum = r.checksum(tag, DIGEST)
    return {"id": 1, "tag_name": tag, "target_commitish": SHA, "draft": True,
            "prerelease": False, "updated_at": "2027-01-02T01:10:00Z", "assets": [
                {"id": 11, "state": "uploaded", "name": name, "size": 1024, "digest": "sha256:" + DIGEST},
                {"id": 12, "state": "uploaded", "name": name + ".sha256", "size": len(checksum),
                 "digest": "sha256:" + hashlib.sha256(checksum).hexdigest()}]}


class PolicyTest(TestCase):
    def test_withdrawn_release_stays_out_and_still_counts_that_day(self):
        withdrawn = draft("v0.4.23") | {"published_at": "2027-01-02T08:00:00Z"}
        for prerelease in (False, True):
            rows = [withdrawn | {"prerelease": prerelease}]
            self.assertTrue(r.published_today(rows, DAY))
            self.assertFalse(r.published_today(rows, date(2027, 1, 3)))
            self.assertEqual([], r.pending(rows))
            self.assertEqual((0, 4, 23), r.latest(rows))
            self.assertEqual([draft()], r.pending(rows + [draft()]))

    def test_midnight_in_beijing_and_drafts(self):
        self.assertFalse(r.published_today([public(), draft()], DAY))
        self.assertTrue(r.published_today([public(when="2027-01-01T16:00:00Z")], DAY))
        self.assertTrue(r.published_today([public(when="2027-01-02T15:59:59Z")], DAY))
        self.assertFalse(r.published_today([public(when="2027-01-02T16:00:00Z")], DAY))

    def test_no_backfill_no_duplicates_and_numeric_order(self):
        self.assertEqual([], r.pending([draft("v0.4.22")]))
        rows = [public(), draft("v0.4.23"), draft("v0.4.101"), draft("v0.4.99"),
                draft("v0.4.29-rc.1"), draft("v0.04.125"), draft("v1.0.0") | {"prerelease": True}]
        self.assertEqual(["v0.4.101", "v0.4.99"], [d["tag_name"] for d in r.pending(rows)])

    def test_invalid_assets_cannot_be_promoted(self):
        self.assertEqual((11, DIGEST), r.check_assets(draft()))
        for key, value, index in [("size", r.MAX_APK + 1, 0), ("digest", "", 0),
                                  ("state", "starting", 0), ("digest", "sha256:" + DIGEST, 1),
                                  ("name", "wrong.apk", 0), ("size", 2, 1)]:
            row = draft()
            row["assets"][index][key] = value
            with self.subTest(key=key, index=index), self.assertRaises(ValueError):
                r.check_assets(row)
        for assets in ([], draft()["assets"][:1], draft()["assets"] * 2):
            with self.assertRaises(ValueError):
                r.check_assets(draft() | {"assets": assets})

    @patch("release.api")
    def test_annotated_tag_binds_commit_hash_and_version_code(self, api):
        obj = {"tag": "v0.4.24", "object": {"type": "commit", "sha": SHA},
               "message": "Version-Code: 30\nAPK-SHA256: " + DIGEST}
        ref = {"object": {"type": "tag", "sha": "e" * 40}}
        api.side_effect = [ref, obj]
        r.verify_tag("v0.4.24", SHA, 30, DIGEST)
        for bad in ({"tag": "v0.4.23"}, {"object": {"type": "commit", "sha": "b" * 40}},
                    {"message": obj["message"] + "\nVersion-Code: 31"},
                    {"message": obj["message"].replace(DIGEST, "2" * 64)}):
            api.side_effect = [ref, obj | bad]
            with self.assertRaises(ValueError):
                r.verify_tag("v0.4.24", SHA, 30, DIGEST)
        api.side_effect = [{"object": {"type": "commit", "sha": SHA}}]
        with self.assertRaises(ValueError):
            r.verify_tag("v0.4.24", SHA, 30, DIGEST)

    def test_other_branch_and_named_targets_rejected_before_download(self):
        for target in ("main", "dev", "c" * 40):
            with self.assertRaises(ValueError):
                r.verify_draft(draft() | {"target_commitish": target}, [], {SHA})

    @patch("release.api")
    @patch("release.build_version")
    def test_exact_successful_main_run_and_version_increment(self, build, api):
        run = {"head_sha": SHA, "head_branch": "main", "event": "push",
               "status": "completed", "conclusion": "success"}
        for change in ({"event": "pull_request"}, {"head_sha": "b" * 40}, {"head_branch": "dev"},
                       {"conclusion": "cancelled"}, {"status": "in_progress"}, {"conclusion": "failure"}):
            build.side_effect = [("v0.4.24", 30), ("v0.4.23", 29)]
            api.return_value = {"workflow_runs": [run | change]}
            with self.assertRaises(ValueError):
                r.verify_source(SHA, "v0.4.24", [public()])
        api.return_value = {"workflow_runs": [run]}
        for current in [("v0.4.23", 30), ("v0.4.24", 29), ("v0.4.24", 28)]:
            build.side_effect = [current, ("v0.4.23", 29)]
            with self.assertRaises(ValueError):
                r.verify_source(SHA, "v0.4.24", [public()])
        build.side_effect = [("v0.4.24", 30), ("v0.4.23", 29)]
        self.assertEqual(30, r.verify_source(SHA, "v0.4.24", [public()]))


class PublishTest(TestCase):
    TAG_SHA = "e" * 40

    def setUp(self):
        self.writes = []
        self.current_tag = {"type": "tag", "sha": self.TAG_SHA}
        self.candidates = [public(), draft()]
        self.after = list(self.candidates)

        def request(path, *args):
            if path == "branches/main":
                return {"commit": {"sha": SHA}}
            if path.startswith("git/ref/tags/"):
                return {"object": self.current_tag}
            self.assertEqual("releases/1", path)
            self.assertIn("PATCH", args)
            self.assertIn("draft=false", args)
            self.writes.append(path)
            return public("v0.4.24", "2027-01-02T13:30:00Z") | {"html_url": "fixture"}

        for p in (patch("release.today", return_value=DAY),
                  patch("release.api", side_effect=request),
                  patch("release.run", return_value=SHA),
                  patch("release.releases", side_effect=[self.candidates, self.after]),
                  patch("release.verify_draft", return_value=self.TAG_SHA),
                  patch.dict(os.environ, ACTIONS)):
            p.start()
            self.addCleanup(p.stop)

    def test_dry_run_never_publishes(self):
        r.publish()
        r.verify_draft.assert_called_once()
        self.assertFalse(self.writes)

    def test_publish_exactly_one(self):
        r.publish(False)
        self.assertEqual(["releases/1"], self.writes)

    def test_same_day_retry_skips_before_verification(self):
        self.candidates.append(public(when="2027-01-02T09:20:00Z"))
        r.publish(False)
        r.verify_draft.assert_not_called()
        self.assertFalse(self.writes)

    def test_no_draft_no_publication(self):
        self.candidates.pop()
        r.publish(False)
        self.assertFalse(self.writes)

    def test_concurrent_publication_skips_after_verification(self):
        self.after.append(public(when="2027-01-02T13:30:00Z"))
        r.publish(False)
        self.assertFalse(self.writes)

    def test_newer_draft_during_validation_requires_a_new_check(self):
        self.after.append(draft("v0.4.25"))
        with self.assertRaises(ValueError):
            r.publish(False)
        self.assertFalse(self.writes)

    def test_local_or_other_branch_cannot_publish(self):
        os.environ["GITHUB_REF"] = "refs/heads/dev"
        with self.assertRaises(ValueError):
            r.publish(False)
        self.assertFalse(self.writes)

    def test_bad_assets_do_not_publish(self):
        r.verify_draft.side_effect = ValueError("bad signature")
        with self.assertRaises(ValueError):
            r.publish(False)
        self.assertFalse(self.writes)

    def test_concurrent_tag_change_blocks_publish(self):
        self.current_tag = {"type": "tag", "sha": "f" * 40}
        with self.assertRaises(ValueError):
            r.publish(False)
        self.assertFalse(self.writes)

    def test_tag_replaced_by_lightweight_ref_blocks_publish(self):
        self.current_tag = {"type": "commit", "sha": SHA}
        with self.assertRaises(ValueError):
            r.publish(False)
        self.assertFalse(self.writes)


class SigningIdentityTest(TestCase):
    def test_sdk_35_and_37_accept_the_same_single_pinned_signer(self):
        for label in ("Signer #1", "V3.0 Signer:"):
            with self.subTest(label=label):
                r.verify_signing_identity(
                    f"Verifies\nNumber of signers: 1\n{label} certificate SHA-256 digest: {r.CERT}\n"
                    f"{label} public key SHA-256 digest: {DIGEST}\n"
                )

    def test_wrong_missing_ambiguous_or_unknown_signer_is_rejected(self):
        count = "Number of signers: 1\n"
        old = f"Signer #1 certificate SHA-256 digest: {r.CERT}\n"
        new = f"V3.0 Signer: certificate SHA-256 digest: {r.CERT}\n"
        for output in (
            "", count, new, count + count + new, "Number of signers: 2\n" + new,
            count + old.replace(r.CERT, DIGEST), count + new.replace(r.CERT, DIGEST),
            count + new + old, count + new + new, count + new + old.replace("#1", "#2"),
            count + new.replace("V3.0", "Unknown"), count + new.replace("certificate", "public key"),
        ):
            with self.subTest(output=output), self.assertRaisesRegex(ValueError, "signing identity"):
                r.verify_signing_identity(output)
