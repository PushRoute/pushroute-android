"""python3 -m unittest scripts/test_version.py: scripts/version.py, in a repository made for each test with the real files."""
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
FILES = ["build.gradle.kts", "core/src/main/kotlin/pushroute/core/Http.kt", "example/build.gradle.kts", "README.md", "docs/guide.md", "CHANGELOG.md"]


class Version(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name, "repository")
        for file in FILES:
            (self.root / file).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(ROOT / file, self.root / file)
        self.git("init", "--quiet", "--initial-branch=main")
        self.git("config", "user.name", "Somebody")
        self.git("config", "user.email", "somebody@example.com")
        self.git("config", "commit.gpgsign", "false")
        self.set("1.2.0")
        self.push()

    def git(self, *arguments):
        return subprocess.run(["git", *arguments], cwd=self.root, check=True, capture_output=True, text=True).stdout.strip()

    def run_it(self, *arguments):
        return subprocess.run([sys.executable, ROOT / "scripts/version.py", *arguments], cwd=self.root, capture_output=True, text=True)

    def set(self, version):
        """A person writes a version in main."""
        path = self.root / "build.gradle.kts"
        path.write_text(re.sub(r'(\n    version = ")[^"]+', rf"\g<1>{version}", path.read_text()))

    def push(self):
        self.git("add", "--all")
        self.git("commit", "--quiet", "--allow-empty", "-m", "a change")

    def next(self, *there):
        file = self.root.parent / "there"
        file.write_text("".join(f"{one}\n" for one in there))
        result = self.run_it("next", str(file))
        self.assertEqual(result.returncode, 0, result.stderr)
        return tuple(line.split("=")[1] for line in result.stdout.split())

    def release(self):
        """As the workflow: the tag is on a commit that main does not get."""
        version, state = self.next()
        self.assertEqual(state, "new")
        result = self.run_it("tag", version)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.git("reset", "--quiet", "--hard", "HEAD~1")
        return version

    def test_the_first_release_is_the_version_that_is_written(self):
        self.git("tag", "v1.1.7")
        self.assertEqual(self.next(), ("1.2.0", "new"))

    def test_each_push_after_it_is_the_next_patch(self):
        for expected in ["1.2.0", "1.2.1", "1.2.2"]:
            self.assertEqual(self.release(), expected)
            self.push()

    def test_a_raised_minor_or_major_begins_again(self):
        self.release()
        for version in ["1.3.0", "2.0.0"]:
            self.set(version)
            self.push()
            self.assertEqual(self.release(), version)

    def test_the_same_commit_twice_is_one_release(self):
        self.assertEqual(self.release(), "1.2.0")
        self.assertEqual(self.next(), ("1.2.0", "done"))
        # Made again, it is the same commit: a tag that is there can be compared with it.
        first = self.git("rev-parse", "v1.2.0^{commit}")
        self.git("tag", "--delete", "v1.2.0")
        self.release()
        self.assertEqual(self.git("rev-parse", "v1.2.0^{commit}"), first)

    def test_tags_out_of_order_and_others(self):
        for tag in ["v1.2.10", "v1.2.0", "v1.2.9", "v1.10.0", "v0.9.0", "v1.2.11-rc1", "v2", "later"]:
            self.git("tag", tag)
        self.assertEqual(self.next(), ("1.2.11", "new"))

    def test_a_tag_on_the_pushed_commit_itself_is_a_version_that_is_used(self):
        self.git("tag", "v1.2.0")
        self.assertEqual(self.next(), ("1.2.1", "new"))

    def test_what_the_registry_has_is_used_also_with_no_tag_and_halfway(self):
        self.assertEqual(self.next("dev/pushroute/pushroute-core/1.2.0/pushroute-core-1.2.0.jar", "dev/pushroute/pushroute-core/maven-metadata.xml"), ("1.2.1", "new"))

    def test_the_versions_of_another_library_of_the_same_repository_are_not_used_here(self):
        self.assertEqual(self.next("dev/pushroute/pushroute-kmp/1.2.7/pushroute-kmp-1.2.7.jar", "dev/pushroute/pushroute-fcm-more/1.2.8/a.jar"), ("1.2.0", "new"))
        self.assertEqual(self.next("dev/pushroute/pushroute-kmp/1.2.7/a.jar", "dev/pushroute/pushroute-fcm/1.2.0/a.aar"), ("1.2.1", "new"))

    def test_a_commit_older_than_one_released_gets_no_version(self):
        old = self.git("rev-parse", "HEAD")
        self.push()
        self.assertEqual(self.release(), "1.2.0")
        self.git("checkout", "--quiet", old)
        result = self.run_it("next")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("1.2.0 was released from a commit after this one", result.stderr)
        self.assertEqual(result.stdout, "")

    def test_an_old_run_made_again_after_a_newer_release_is_still_done(self):
        old = self.git("rev-parse", "HEAD")
        self.release()
        self.push()
        self.assertEqual(self.release(), "1.2.1")
        self.git("checkout", "--quiet", old)
        self.assertEqual(self.next(), ("1.2.0", "done"))

    def test_the_tag_has_the_version_everywhere_and_main_does_not_change(self):
        self.git("tag", "v1.2.0")
        self.push()
        before = self.git("rev-parse", "HEAD")
        self.assertEqual(self.release(), "1.2.1")
        self.assertEqual(self.git("rev-parse", "v1.2.1^"), before)
        self.assertEqual(self.git("rev-parse", "main"), before)
        for file in FILES[:4]:
            self.assertIn("1.2.1", self.git("show", f"v1.2.1:{file}"), file)
        self.assertEqual(self.git("log", "-1", "--format=%an|%s", "v1.2.1"), "github-actions[bot]|Release 1.2.1")

    def test_the_changelog_gets_the_version_and_the_day(self):
        path = self.root / "CHANGELOG.md"
        for heading, expected in [("Unreleased", r"## 1\.2\.0 \(\d{4}-\d\d-\d\d\)"), ("1.2.0 (not published yet)", r"## 1\.2\.0 \(\d{4}-\d\d-\d\d\)"), ("1.1.0", r"## 1\.1\.0")]:
            path.write_text(f"# Changelog\n\n## {heading}\n\n- One.\n")
            self.push()
            self.assertEqual(self.run_it("write", "1.2.0").returncode, 0)
            self.assertRegex(path.read_text(), rf"(?m)^{expected}$")
            self.git("checkout", "--quiet", ".")

    def test_a_place_that_moved_stops_it(self):
        path = self.root / "example/build.gradle.kts"
        path.write_text(path.read_text().replace("versionName", "versionOther"))
        result = self.run_it("write", "1.2.3")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("example/build.gradle.kts", result.stderr)

    def test_a_version_that_is_none_is_refused(self):
        for version in ["1.2", "v1.2.3", "1.2.3-rc1", "1.2.3; true"]:
            self.assertNotEqual(self.run_it("write", version).returncode, 0)


if __name__ == "__main__":
    unittest.main()
