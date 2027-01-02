"""Stage a verified Android build locally and publish at most one draft per Beijing day."""
import argparse
from datetime import datetime, timedelta, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from zipfile import ZipFile

import release_devices as rd

REPO = "armyja/cindy-android"
API = "repos/" + REPO
ROOT = Path(__file__).resolve().parents[1]
CST = timezone(timedelta(hours=8))
FIRST = (0, 4, 23)
TAG = re.compile(r"v(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)", re.ASCII)
CERT = "4790eb7ef4a839fd5761f32540011991088732ed6031f1975b40f25608ca0a9f"
MAX_APK = 8 * 1024 * 1024


def require(condition, message):
    if not condition:
        raise ValueError(message)


def run(*args):
    return subprocess.check_output(args, cwd=ROOT, text=True).strip()


def api(path, *args):
    return json.loads(run("gh", "api", API + "/" + path, *args))


def releases():
    result = []
    page = 1
    while True:
        batch = api(f"releases?per_page=100&page={page}")
        result.extend(batch)
        if len(batch) < 100:
            return result
        page += 1


def version(tag):
    match = TAG.fullmatch(tag)
    return tuple(map(int, match.groups())) if match else ()


def today():
    return datetime.now(CST).date()


def published_today(rows, day):
    for row in rows:
        if row["draft"] and not row.get("published_at"):
            continue
        stamp = datetime.fromisoformat(row["published_at"].replace("Z", "+00:00"))
        if stamp.astimezone(CST).date() == day:
            return True
    return False


def latest(rows):
    return max((version(row["tag_name"]) for row in rows
                if not row["draft"] or row.get("published_at")), default=())


def pending(rows):
    floor = latest(rows)
    return sorted((r for r in rows if r["draft"] and not r["prerelease"] and not r.get("published_at") and
                   version(r["tag_name"]) >= FIRST and version(r["tag_name"]) > floor),
                  key=lambda r: version(r["tag_name"]), reverse=True)


def build_version(ref):
    text = run("git", "show", ref + ":app/build.gradle.kts")
    names = re.findall(r'^\s*versionName\s*=\s*"([^"]+)"\s*$', text, re.M)
    codes = re.findall(r"^\s*versionCode\s*=\s*([1-9][0-9]*)\s*$", text, re.M)
    require(len(names) == len(codes) == 1, "Missing or ambiguous Android version")
    return "v" + names[0], int(codes[0])


def run_bytes(*args):
    return subprocess.check_output(args, cwd=ROOT)


def git_tree(ref):
    tree = run("git", "rev-parse", ref + "^{tree}")
    require(re.fullmatch("[0-9a-f]{40}", tree), "Invalid Git tree")
    return tree


def git_show_bytes(ref, path):
    return run_bytes("git", "show", f"{ref}:{path}")


def download_artifact_zip(artifact_id):
    return run_bytes("gh", "api", f"{API}/actions/artifacts/{artifact_id}/zip")


def verify_source_run(sha, tag, rows):
    require(re.fullmatch("[0-9a-f]{40}", sha), "Invalid commit")
    actual, code = build_version(sha)
    require(actual == tag and version(tag) >= FIRST, "Tag must match the Android version")
    last = latest(rows)
    require(version(tag) > last, "Already released or superseded")
    if last:
        previous = "v" + ".".join(map(str, last))
        prior, old_code = build_version("refs/tags/" + previous)
        require(prior == previous and code > old_code, "versionCode must increase")
    runs = api("actions/workflows/android.yml/runs?event=push&branch=main&head_sha=" +
               sha + "&per_page=1")["workflow_runs"]
    require(runs and runs[0]["head_sha"] == sha and runs[0]["head_branch"] == "main" and
            runs[0]["event"] == "push" and runs[0]["conclusion"] == "success" and
            runs[0]["status"] == "completed", "No successful Android build on main for this commit")
    return code, runs[0]


def verify_source(sha, tag, rows):
    return verify_source_run(sha, tag, rows)[0]


def same_tree(left, right):
    return run("git", "rev-parse", left + "^{tree}") == run("git", "rev-parse", right + "^{tree}")


def verify_signing_identity(output):
    # Build Tools 37 labels v3 signers by scheme. Require one signer and one pinned digest.
    counts = [line for line in output.splitlines() if line.startswith("Number of signers:")]
    digests = [line for line in output.splitlines() if "certificate SHA-256 digest:" in line]
    require(counts == ["Number of signers: 1"] and len(digests) == 1 and digests[0] in {
        f"Signer #1 certificate SHA-256 digest: {CERT}",
        f"V3.0 Signer: certificate SHA-256 digest: {CERT}",
    }, "Unexpected APK signing identity")


def check_apk(path, tag, code, sha):
    require(0 < path.stat().st_size <= MAX_APK, "Invalid APK size")
    tools = Path(os.environ["ANDROID_HOME"]) / "build-tools"
    choices = [p for p in tools.glob("*") if re.fullmatch(r"\d+\.\d+\.\d+", p.name)]
    require(choices, "Install Android SDK build tools")
    sdk = max(choices, key=lambda p: tuple(map(int, p.name.split("."))))
    verify_signing_identity(run(sdk / "apksigner", "verify", "--verbose", "--print-certs", path))
    info = run(sdk / "aapt", "dump", "badging", path)
    expected = f"package: name='dev.armyja.cindylite' versionCode='{code}' versionName='{tag[1:]}'"
    require(info.startswith(expected + " ") and "application-debuggable" not in info and
            re.search(r"^native-code:\s*'arm64-v8a'\s*$", info, re.M), "Wrong APK, version or ABI")
    with ZipFile(path) as apk:
        stamp = apk.read("META-INF/version-control-info.textproto").decode()
        source = re.findall(r'revision: "([0-9a-f]{40})"', stamp)
        require(len(source) == 1 and same_tree(source[0], sha), "APK source tree differs from the tag")
        for name in ("LICENSE", "NOTICE", "THIRD_PARTY_NOTICES.md"):
            require(apk.read("assets/" + name).decode().strip() == run("git", "show", sha + ":" + name),
                    "Bundled notices differ from the tagged sources")
    return hashlib.sha256(path.read_bytes()).hexdigest()


def filename(tag):
    return "Cindy-Lite-" + tag[1:] + ".apk"


def checksum(tag, digest):
    return (digest + "  " + filename(tag) + "\n").encode()


def tag_object_sha(tag):
    ref = api("git/ref/tags/" + tag)["object"]
    require(ref["type"] == "tag", "Expected an annotated tag")
    return ref["sha"]


def verify_tag(tag, sha, code, digest):
    ref_sha = tag_object_sha(tag)
    obj = api("git/tags/" + ref_sha)
    lines = obj["message"].splitlines()
    require(obj["tag"] == tag and obj["object"]["type"] == "commit" and obj["object"]["sha"] == sha
            and [line for line in lines if line.startswith("Version-Code:")] == [f"Version-Code: {code}"]
            and [line for line in lines if line.startswith("APK-SHA256:")] == [f"APK-SHA256: {digest}"],
            "Tag does not bind this commit, versionCode and APK")
    return ref_sha, obj["message"]


def check_assets(row):
    tag = row["tag_name"]
    name = filename(tag)
    assets = {a["name"]: a for a in row["assets"]}
    require(len(row["assets"]) == 2 and set(assets) == {name, name + ".sha256"} and
            all(a["state"] == "uploaded" for a in assets.values()), "Expected APK and checksum only")
    apk, sidecar = assets[name], assets[name + ".sha256"]
    digest = apk.get("digest") or ""
    require(0 < apk["size"] <= MAX_APK and re.fullmatch(r"sha256:[a-f0-9]{64}", digest),
            "Missing APK digest or invalid size")
    expected = checksum(tag, digest[7:])
    require(sidecar["size"] == len(expected) and
            sidecar.get("digest") == "sha256:" + hashlib.sha256(expected).hexdigest(),
            "Checksum file does not match the APK")
    return apk["id"], digest[7:]


def verify_draft(row, rows, mainline):
    tag, sha = row["tag_name"], row["target_commitish"]
    require(sha in mainline, "Draft must point to a first-parent main commit")
    code, run_obj = verify_source_run(sha, tag, rows)
    asset_id, digest = check_assets(row)
    tag_sha, message = verify_tag(tag, sha, code, digest)
    tree = git_tree(sha)
    baseline, baseline_sha256 = rd.load_baseline(git_show_bytes(sha, rd.BASELINE_PATH))
    benchmark_sha256 = rd.fetch_benchmark_sha256(run_obj, REPO, sha, api, download_artifact_zip)
    rd.verify_device_gate_message(message, baseline, tree, baseline_sha256, benchmark_sha256)
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / filename(tag)
        with path.open("wb") as out:
            subprocess.run(["gh", "api", f"{API}/releases/assets/{asset_id}", "-H",
                            "Accept: application/octet-stream"], stdout=out, check=True)
        require(hashlib.sha256(path.read_bytes()).hexdigest() == digest, "Downloaded APK mismatch")
        require(check_apk(path, tag, code, sha) == digest, "Verified APK mismatch")
    return tag_sha


def fingerprint(row):
    return (row["id"], row["tag_name"], row["target_commitish"], row["updated_at"], check_assets(row))


def publish(dry_run=True):
    rows = releases()
    day = today()
    if published_today(rows, day):
        print(f"Skip: a release was already published on {day} in Asia/Shanghai.")
        return
    choices = pending(rows)
    if not choices:
        print("Skip: no newer stable draft.")
        return
    head = api("branches/main")["commit"]["sha"]
    require(run("git", "rev-parse", "HEAD") == head, "Use the current main checkout")
    mainline = set(run("git", "rev-list", "--first-parent", head).splitlines())
    # Fail closed. Never silently fall back to an older release when the newest draft is broken.
    row = choices[0]
    verified_tag_sha = verify_draft(row, rows, mainline)
    if dry_run:
        print("Dry run passed for", row["tag_name"])
        return
    require(os.getenv("GITHUB_ACTIONS") == "true" and os.getenv("GITHUB_REPOSITORY") == REPO and
            os.getenv("GITHUB_REF") == "refs/heads/main" and os.getenv("GITHUB_SHA") == head,
            "Publication requires the main workflow")
    require(api("branches/main")["commit"]["sha"] == head, "main moved during verification")
    fresh = releases()
    require(today() == day, "Date changed during verification")
    if published_today(fresh, day):
        print("Skip: already published today.")
        return
    candidates = pending(fresh)
    require(candidates and fingerprint(candidates[0]) == fingerprint(row), "Release changed, retry later")
    require(tag_object_sha(row["tag_name"]) == verified_tag_sha, "Tag changed during verification")
    result = api("releases/" + str(row["id"]), "--method", "PATCH",
                 "-F", "draft=false", "-f", "make_latest=true")
    require(not result["draft"] and result["tag_name"] == row["tag_name"] and
            result["published_at"], "Release was not confirmed")
    print("Published", result["html_url"])


def prepare(path, notes, device_reports):
    require(not os.getenv("GITHUB_ACTIONS"), "Prepare the accepted APK locally")
    require(not run("git", "status", "--porcelain"), "Use a clean working tree")
    require(run("git", "remote", "get-url", "--push", "origin") in
            {f"https://github.com/{REPO}.git", f"git@github.com:{REPO}.git"}, "Unexpected push target")
    run("git", "fetch", "--tags", "origin", "main")
    sha = api("branches/main")["commit"]["sha"]
    require(same_tree("HEAD", sha), "Check out the accepted main source tree")
    tag, _ = build_version(sha)
    rows = releases()
    require(all(r["tag_name"] != tag for r in rows), "Draft or release already exists")
    code, run_obj = verify_source_run(sha, tag, rows)
    digest = check_apk(path, tag, code, sha)
    require(path.name == filename(tag) and notes.read_text().strip(), "Check APK name and release notes")
    tree = git_tree(sha)
    baseline, baseline_sha256 = rd.load_baseline(git_show_bytes(sha, rd.BASELINE_PATH))
    benchmark_sha256 = rd.fetch_benchmark_sha256(run_obj, REPO, sha, api, download_artifact_zip)
    reports = rd.load_reports(device_reports)
    gate_line = rd.encode_device_gate(reports, baseline, tree, baseline_sha256, benchmark_sha256)
    body = f"Version-Code: {code}\nAPK-SHA256: {digest}\n{gate_line}"
    expected_contents = f"Cindy Lite {tag[1:]}\n\n{body}"
    ref = "refs/tags/" + tag
    if not run("git", "ls-remote", "--refs", "origin", ref):
        user = json.loads(run("gh", "api", "user"))
        login = user["login"]
        email = str(user["id"]) + "+" + login + "@users.noreply.github.com"
        if not run("git", "tag", "--list", tag):
            run("git", "-c", "user.name=" + login, "-c", "user.email=" + email,
                "tag", "-a", tag, sha, "-m", "Cindy Lite " + tag[1:], "-m", body)
        require(run("git", "rev-parse", ref + "^{commit}") == sha and
                run("git", "for-each-ref", "--format=%(contents)", ref) == expected_contents,
                "Refusing to push a conflicting local tag")
        run("git", "push", "origin", ref)
    _, message = verify_tag(tag, sha, code, digest)
    rd.verify_device_gate_message(message, baseline, tree, baseline_sha256, benchmark_sha256)
    with tempfile.TemporaryDirectory() as tmp:
        sidecar = Path(tmp) / (path.name + ".sha256")
        sidecar.write_bytes(checksum(tag, digest))
        run("gh", "release", "create", tag, "-R", REPO, "--draft", "--verify-tag",
            "--target", sha, "--title", "Cindy Lite " + tag[1:], "--notes-file", notes, path, sidecar)
    draft, = [r for r in releases() if r["tag_name"] == tag and r["draft"]]
    require(draft["target_commitish"] == sha and check_assets(draft)[1] == digest, "Check uploaded draft")
    print("Prepared draft", tag, sha, digest)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    stage = commands.add_parser("prepare")
    stage.add_argument("--apk", required=True, type=Path)
    stage.add_argument("--notes", required=True, type=Path)
    stage.add_argument("--device-reports", required=True, type=Path)
    commands.add_parser("check")
    commands.add_parser("publish")
    options = parser.parse_args()
    if options.command == "prepare":
        prepare(options.apk.resolve(), options.notes.resolve(), options.device_reports.resolve())
    else:
        publish(dry_run=options.command == "check")


if __name__ == "__main__":
    try:
        main()
    except (KeyError, ValueError, OSError, subprocess.CalledProcessError) as error:
        sys.exit(str(error))
