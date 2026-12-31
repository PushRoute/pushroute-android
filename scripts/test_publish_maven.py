"""scripts/publish-maven.py against a bucket in memory: python3 -m unittest scripts/test_publish_maven.py

With `--serve PORT FOLDER` it is that bucket and nothing else, and what is written shows in the folder. Gradle reads it as
it will read https://maven.pushroute.dev, at http://127.0.0.1:PORT/bucket.
"""
import hashlib
import http.server
import io
import os
import subprocess
import sys
import tempfile
import threading
import unittest
import zipfile
from pathlib import Path
from urllib.parse import parse_qs, unquote, urlsplit

SCRIPT = Path(__file__).with_name("publish-maven.py")


class Bucket(http.server.ThreadingHTTPServer):
    """What the script uses of S3, with the policy of the real bucket: a write without If-None-Match is refused."""

    def __init__(self, port=0, folder=None):
        self.files, self.writes, self.fail_after, self.folder = {}, [], None, folder
        super().__init__(("127.0.0.1", port), Handler)


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def answer(self, status, body=b"", **headers):
        self.send_response(status)
        for name, value in {"Content-Length": len(body), **headers}.items():
            self.send_header(name.replace("_", "-"), value)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def refuse(self, status, code):
        self.answer(status, f"<Error><Code>{code}</Code><Message>{code}</Message></Error>".encode(), Content_Type="application/xml")

    def do_GET(self):
        url = urlsplit(self.path)
        key, query = unquote(url.path).removeprefix("/bucket").lstrip("/"), parse_qs(url.query)
        files = self.server.files
        if "list-type" in query:
            found = "".join(
                f"<Contents><Key>{k}</Key><LastModified>2027-01-0{1 + n % 9}T00:00:00.000Z</LastModified><ETag>&quot;{hashlib.md5(files[k]).hexdigest()}&quot;</ETag><Size>{len(files[k])}</Size></Contents>"
                for n, k in enumerate(files) if k.startswith(query.get("prefix", [""])[0]))
            return self.answer(200, f'<ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/"><IsTruncated>false</IsTruncated>{found}</ListBucketResult>'.encode(), Content_Type="application/xml")
        return self.answer(200, files[key]) if key in files else self.refuse(404, "NoSuchKey")

    do_HEAD = do_GET

    def do_PUT(self):
        server, key = self.server, unquote(urlsplit(self.path).path).removeprefix("/bucket/")
        data = self.rfile.read(int(self.headers["Content-Length"]))
        if server.fail_after is not None and len(server.writes) >= server.fail_after:
            return self.refuse(403, "AccessDenied")
        if self.headers.get("If-None-Match") != "*" and not key.endswith("/maven-metadata.xml"):
            return self.refuse(403, "AccessDenied")
        if self.headers.get("If-None-Match") == "*" and key in server.files:
            return self.refuse(412, "PreconditionFailed")
        server.files[key] = data
        server.writes.append((key, self.headers.get("Cache-Control")))
        if server.folder:
            file = Path(server.folder, key)
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_bytes(data)
        self.answer(200, ETag=f'"{hashlib.md5(data).hexdigest()}"')

    def log_message(self, *arguments):
        pass


def bundle(version, text="x"):
    data = io.BytesIO()
    with zipfile.ZipFile(data, "w") as archive:
        for artifact in ["pushroute-core", "pushroute-fcm", "pushroute-calls"]:
            for ending in [".pom", ".pom.asc", ".module", ".aar", ".aar.sha1"]:
                archive.writestr(f"dev/pushroute/{artifact}/{version}/{artifact}-{version}{ending}", f"{artifact}{ending}{text}")
    return data.getvalue()


class Test(unittest.TestCase):
    def setUp(self):
        self.bucket = Bucket()
        threading.Thread(target=self.bucket.serve_forever, daemon=True).start()
        self.addCleanup(self.bucket.server_close)
        self.addCleanup(self.bucket.shutdown)

    def publish(self, version, data=None):
        with tempfile.NamedTemporaryFile(suffix=".zip") as file:
            file.write(data or bundle(version))
            file.flush()
            result = subprocess.run([sys.executable, SCRIPT, file.name, version], capture_output=True, text=True, env={
                "PATH": os.environ["PATH"], "HOME": "/nonexistent", "MAVEN_BUCKET": "bucket", "AWS_REGION": "us-east-1", "AWS_MAX_ATTEMPTS": "1",
                "AWS_ENDPOINT_URL_S3": f"http://127.0.0.1:{self.bucket.server_port}", "AWS_ACCESS_KEY_ID": "test", "AWS_SECRET_ACCESS_KEY": "test"})
        return result.returncode, result.stdout + result.stderr

    def listed(self, artifact="pushroute-fcm"):
        return self.bucket.files[f"dev/pushroute/{artifact}/maven-metadata.xml"].decode()

    def test_a_version_is_added_and_only_the_list_changes_after(self):
        self.assertEqual(self.publish("0.9.0")[0], 0)
        first = dict(self.bucket.files)
        self.assertEqual(self.publish("0.10.0")[0], 0)
        self.assertEqual({k for k in first if first[k] != self.bucket.files[k]}, {f"dev/pushroute/{a}/maven-metadata.xml" for a in ["pushroute-core", "pushroute-fcm", "pushroute-calls"]})
        self.assertLess(self.listed().index("<version>0.9.0<"), self.listed().index("<version>0.10.0<"))
        self.assertIn("<release>0.10.0</release>", self.listed())
        for key, cache in self.bucket.writes:
            self.assertEqual(cache, "public, max-age=60" if key.endswith("metadata.xml") else "public, max-age=31536000, immutable", key)

    def test_the_same_version_again_writes_nothing_and_fails_if_it_is_another(self):
        self.publish("0.5.0")
        before, writes = dict(self.bucket.files), len(self.bucket.writes)
        for data, expected, words in [(bundle("0.5.0", "changed"), 1, "is there already"), (bundle("0.5.0"), 0, "ALREADY PUBLISHED")]:
            status, said = self.publish("0.5.0", data)
            self.assertEqual(status, expected, said)
            self.assertIn(words, said)
        self.assertEqual((self.bucket.files, len(self.bucket.writes)), (before, writes))

    def test_what_stopped_halfway_ends_with_the_same_bundle_and_no_other(self):
        for stop in [3, 10, 11]:
            with self.subTest(stop):
                self.bucket.files, self.bucket.writes, self.bucket.fail_after = {}, [], stop
                self.assertEqual(self.publish("0.5.0")[0], 1)
                self.bucket.fail_after = None
                self.assertEqual(self.publish("0.5.0", bundle("0.5.0", "changed"))[0], 1)
                self.assertEqual(self.publish("0.5.0")[0], 0)
                self.assertEqual(len(self.bucket.files), 18)

    def test_a_candidate_is_not_the_release(self):
        self.publish("0.5.0")
        self.publish("0.6.0-rc1")
        self.assertIn("<release>0.5.0</release>", self.listed())
        self.assertIn("<latest>0.6.0-rc1</latest>", self.listed())

    def test_a_bundle_of_another_version_is_refused(self):
        self.assertEqual(self.publish("0.6.0", bundle("0.5.0"))[0], 1)
        self.assertEqual(self.bucket.files, {})


if __name__ == "__main__":
    if sys.argv[1:2] == ["--serve"]:
        Bucket(int(sys.argv[2]), sys.argv[3]).serve_forever()
    unittest.main()
