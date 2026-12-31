#!/usr/bin/env python3
"""The version of a release. Every push to main publishes one, with no change of the files of main.

    scripts/version.py next [FILE]     which one this commit gets: `version=X.Y.Z` and `state=new|done`
    scripts/version.py write X.Y.Z     writes it everywhere it is written, in this folder
    scripts/version.py tag X.Y.Z       writes it, makes the release commit on top of this one, and its tag. It pushes nothing

The version in build.gradle.kts, if nobody used it yet; if somebody did, the next patch after the highest of that major.minor.
Used is what has a tag, or a file of this SDK in our Maven repository: FILE has its addresses, one on each line. `done` is a commit
that has its release already. An older commit than one that was released gets none: its code would be the newest version. Everything is made from the commit alone, so the same commit always gives the same release commit.
"""
import re
import subprocess
import sys
from os import environ
from pathlib import Path

BUILD = "build.gradle.kts"
NUMBER = r"\d+\.\d+\.\d+"
# Where it is written: the file, and the text around it. Each has to be there. The changelog is apart.
PLACES = [
    (BUILD, rf'(\n    version = "){NUMBER}(")'),
    ("core/src/main/kotlin/pushroute/core/Http.kt", rf'(SDK_VERSION: String = "){NUMBER}(")'),
    ("example/build.gradle.kts", rf'(versionName = "){NUMBER}(")'),
    ("README.md", rf"(dev\.pushroute:pushroute-fcm:){NUMBER}(\b)"),
    ("docs/guide.md", rf"(dev\.pushroute:pushroute-fcm:){NUMBER}(\b)"),
    ("docs/guide.md", rf"(pushroute-android/){NUMBER}(\b)"),
]
# What this repository publishes. Others publish under dev/pushroute/ too, with versions of their own.
ARTIFACTS = ["pushroute-core", "pushroute-fcm", "pushroute-calls"]
BOT = "github-actions[bot]", "41898282+github-actions[bot]@users.noreply.github.com"


def git(*arguments, **more):
    return subprocess.run(["git", *arguments], check=True, capture_output=True, text=True, **more).stdout.strip()


def number(version):
    return tuple(int(part) for part in version.split("."))


def written():
    return re.search(rf'\n    version = "({NUMBER})"', Path(BUILD).read_text())[1]


def tags():
    return [tag[1:] for tag in git("tag", "--list", "v*").splitlines() if re.fullmatch(rf"v{NUMBER}", tag)]


def after(version, used):
    """The version itself, or the next patch after the highest used one of its major.minor."""
    mine = number(version)
    highest = max((number(v)[2] for v in used if number(v)[:2] == mine[:2]), default=-1)
    return version if mine[2] > highest else f"{mine[0]}.{mine[1]}.{highest + 1}"


def released():
    """The version whose release commit is on top of this one, or None."""
    head = git("rev-parse", "HEAD")
    mine = [v for v in tags() if git("log", "-1", "--format=%P", f"v{v}^{{commit}}") == head and git("log", "-1", "--format=%s", f"v{v}^{{commit}}") == f"Release {v}"]
    return max(mine, key=number, default=None)


def release_after():
    """A version that was made from a commit after this one, or None."""
    head = git("rev-parse", "HEAD")
    for version in sorted(tags(), key=number, reverse=True):
        # What is after this commit and is in that release: the release commit itself is always there, so it takes another.
        if subprocess.run(["git", "merge-base", "--is-ancestor", head, f"v{version}^{{commit}}"], capture_output=True).returncode == 0:
            if int(git("rev-list", "--count", f"{head}..v{version}")) > 1:
                return version
    return None


def in_registry(file):
    """Any file counts, also those of a publication that stopped halfway: they cannot change."""
    return re.findall(rf"^dev/pushroute/(?:{'|'.join(ARTIFACTS)})/({NUMBER})/", Path(file).read_text(), re.M) if file else []


def write(version):
    for file, pattern in PLACES:
        path = Path(file)
        text, times = re.subn(pattern, rf"\g<1>{version}\g<2>", path.read_text())
        if not times:
            sys.exit(f"{file}: the version is not where it was ({pattern})")
        path.write_text(text)
    # What has no version yet, or this one with no date. A section of another version is left as it is.
    path = Path("CHANGELOG.md")
    day = git("log", "-1", "--format=%cs")
    path.write_text(re.sub(rf"^## (Unreleased|{re.escape(version)} \(not published yet\))$", f"## {version} ({day})", path.read_text(), count=1, flags=re.M))


def tag(version):
    if git("status", "--porcelain", "--untracked-files=no"):
        sys.exit("there are changes that are not committed")
    when = git("log", "-1", "--format=%cI")
    write(version)
    who = {f"GIT_{role}_{what}": value for role in ["AUTHOR", "COMMITTER"] for what, value in zip(["NAME", "EMAIL", "DATE"], [*BOT, when])}
    env = {**environ, **who}
    git("commit", "--quiet", "--all", "--allow-empty", "--no-verify", "--no-gpg-sign", "-m", f"Release {version}", env=env)
    git("tag", "--annotate", "--no-sign", f"v{version}", "-m", f"v{version}", env=env)
    print(git("rev-parse", "HEAD"))


def main(what, *rest):
    if what == "next" and len(rest) < 2:
        done = released()
        if not done and (later := release_after()):
            sys.exit(f"{later} was released from a commit after this one: an older one is not published as a newer version")
        print(f"version={done or after(written(), tags() + in_registry(*(rest or [None])))}\nstate={'done' if done else 'new'}")
    elif what in ("write", "tag") and len(rest) == 1 and re.fullmatch(NUMBER, rest[0]):
        (write if what == "write" else tag)(rest[0])
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    main(*sys.argv[1:])
