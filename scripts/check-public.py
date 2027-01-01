"""Check staged files for accidental publication. Never print matching lines."""
import argparse
import os
from pathlib import Path
import subprocess
import sys


def git(*args, data=None, no_matches_ok=False):
    result = subprocess.run(
        ["git", "--literal-pathspecs", *args],
        input=data, stdout=subprocess.PIPE, cwd=Path(__file__).resolve().parents[1],
    )
    if not (no_matches_ok and result.returncode == 1):
        result.check_returncode()
    return result.stdout


def paths(output):
    return set(filter(None, output.split(b"\0")))


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--all", action="store_true", help="check the entire Git index")
args = parser.parse_args()
files = paths(git("ls-files", "-z") if args.all else
              git("diff", "--cached", "--no-renames", "--diff-filter=ACMT", "--name-only", "-z"))

# Apply the staged policy even to files added with git add -f. Do not read local
# excludes or an unstaged .gitignore, which can differ from the proposed commit.
blocked = files & paths(git("-c", "core.ignoreCase=true", "ls-files", "-ci", "-z",
                            "--exclude-from=/dev/stdin", data=git("show", ":.gitignore")))
for path in sorted(blocked):
    print(f"Blocked ignored path {os.fsdecode(path)!r}", file=sys.stderr)

# POSIX ERE for git grep. Search indexed text blobs, never working-tree files.
patterns = [
    r"-----BEGIN ([A-Z0-9]+ )*PRIVATE KEY-----",
    r"(gh[pousr]_|github_pat_)[[:alnum:]_]{30,}",
    r"(^|[^[:alnum:]_])sk-[[:alnum:]_-]{32,}",
    r"AIza[[:alnum:]_-]{35}",
    r"""LITE_STORE_PASSWORD[[:space:]]*=[[:space:]]*['"]?[^[:space:]'"$`]""",
]
suspects = set()
allowed = sorted(files - blocked)
for start in range(0, len(allowed), 128):
    suspects.update(paths(git("grep", "--cached", "-IlzE", "-e", "|".join(patterns), "--",
                             *allowed[start:start + 128], no_matches_ok=True)))
for path in sorted(suspects):
    print(f"Possible credential in {os.fsdecode(path)!r}", file=sys.stderr)
# Reject hardcoded real-format Worker IDs in source/tests/scripts. Synthetic fixtures such as
# fixture-worker-0000000000 remain allowed because they are not 24 lowercase alphanumerics.
worker_id_patterns = [
    r"""(workerId|worker_id|headerId)['"]?[[:space:]]*[:=][^[:cntrl:]]*['"][a-z0-9]{24}['"]""",
    r"""worker_id[[:space:]]*:[[:space:]]*[a-z0-9]{24}([^a-z0-9_-]|$)""",
]
worker_sources = [path for path in allowed if path.startswith((b"app/src/", b"scripts/"))]
worker_ids = set()
for start in range(0, len(worker_sources), 128):
    worker_ids.update(paths(git("grep", "--cached", "-IlzE", "-e", "|".join(worker_id_patterns), "--",
                                    *worker_sources[start:start + 128], no_matches_ok=True)))
for path in sorted(worker_ids):
    print(f"Possible hardcoded Worker ID in {os.fsdecode(path)!r}", file=sys.stderr)
blocked.update(worker_ids)
# Keep unscoped jobs, main-thread blocking and explicit wake locks out of production Kotlin.
kotlin = [path for path in allowed if path.startswith(b"app/src/main/java/") and path.endswith(b".kt")]
blocked_calls = r"(Thread\.sleep|runBlocking|newWakeLock)[[:space:]]*\(|GlobalScope\.|scheduleAtFixedRate[[:space:]]*\("
for start in range(0, len(kotlin), 128):
    found = paths(git("grep", "--cached", "-IlzE", "-e", blocked_calls, "--",
                      *kotlin[start:start + 128], no_matches_ok=True))
    for path in sorted(found):
        print(f"Check blocking or unscoped background work: {os.fsdecode(path)!r}", file=sys.stderr)
    blocked.update(found)
if blocked or suspects:
    sys.exit("Review the flagged files and check again.")
