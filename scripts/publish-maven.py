#!/usr/bin/env python3
"""Adds a checked bundle to the Maven repository, https://maven.pushroute.dev: static files in a bucket of S3.

    MAVEN_BUCKET=... scripts/publish-maven.py build/maven-bundle.zip VERSION

A released version never changes: every file is written with If-None-Match, so S3 itself refuses one that is there, and a
version that is there with other files is refused before anything is written. With the same files it is fine, and nothing is written.
Only maven-metadata.xml, the list of versions, is written again. If a run stops halfway, the same bundle (and no other) ends the work: run the job again.

It calls `aws`, with whatever credentials it has. They only need to add objects and to list their names.
"""
import hashlib
import json
import re
import subprocess
import sys
import tempfile
import zipfile
from concurrent.futures import ThreadPoolExecutor
from os import environ
from pathlib import Path

PREFIX = "dev/pushroute/"
TYPES = {".pom": "application/xml", ".xml": "application/xml", ".module": "application/json", ".asc": "text/plain",
         ".md5": "text/plain", ".sha1": "text/plain", ".sha256": "text/plain", ".sha512": "text/plain"}
FOREVER, SHORT = "public, max-age=31536000, immutable", "public, max-age=60"


def aws(*arguments):
    result = subprocess.run(["aws", "s3api", *arguments, "--bucket", environ["MAVEN_BUCKET"], "--output", "json"], capture_output=True, text=True)
    if result.returncode:
        sys.exit(f"NOT PUBLISHED\n{result.stderr.strip()}")
    return json.loads(result.stdout or "{}")


def there(prefix):
    """What the bucket has under a prefix: key -> (MD5, when it was written)."""
    objects = aws("list-objects-v2", "--prefix", prefix).get("Contents") or []
    return {o["Key"]: (o["ETag"].strip('"'), o["LastModified"]) for o in objects}


def put(key, data, cache, *condition):
    with tempfile.NamedTemporaryFile() as file:
        file.write(data)
        file.flush()
        kind = TYPES.get(Path(key).suffix, "application/octet-stream")
        aws("put-object", "--key", key, "--body", file.name, "--content-type", kind, "--cache-control", cache, *condition)


def order(version):
    """1.0.0-rc1 comes before 1.0.0, and 0.10 after 0.9."""
    number, _, extra = version.partition("-")
    return [int(part) for part in number.split(".")], not extra, extra


def metadata(artifact, objects):
    """The list of versions, from what is in the bucket: the same files always give the same list."""
    found = {}
    for key, (_, written) in objects.items():
        match = re.fullmatch(rf"{PREFIX}{artifact}/([0-9][^/]*)/{artifact}-\1\.pom", key)
        if match:
            found[match[1]] = re.sub(r"\D", "", written)[:14]
    versions = sorted(found, key=order)
    release = [v for v in versions if "-" not in v][-1:] or versions[-1:]
    lines = "".join(f"      <version>{v}</version>\n" for v in versions)
    return f"""<?xml version="1.0" encoding="UTF-8"?>
<metadata>
  <groupId>{PREFIX.strip('/').replace('/', '.')}</groupId>
  <artifactId>{artifact}</artifactId>
  <versioning>
    <latest>{versions[-1]}</latest>
    <release>{release[0]}</release>
    <versions>
{lines}    </versions>
    <lastUpdated>{max(found.values())}</lastUpdated>
  </versioning>
</metadata>
""".encode()


def main(bundle, version):
    if not re.fullmatch(r"\d+\.\d+\.\d+(-[A-Za-z0-9.]+)?", version):
        sys.exit(f"NOT PUBLISHED\n{version} is not a version")
    with zipfile.ZipFile(bundle) as archive:
        files = {name: archive.read(name) for name in archive.namelist() if not name.endswith("/")}
    strange = [key for key in files if not re.fullmatch(rf"{PREFIX}([a-z-]+)/{re.escape(version)}/\1-{re.escape(version)}[.-][\w.-]+", key)]
    if strange or not files:
        sys.exit("NOT PUBLISHED\nnot of this version: " + ", ".join(strange or ["the bundle is empty"]))
    artifacts = sorted({key[len(PREFIX):].split("/")[0] for key in files})

    before = {}
    for artifact in artifacts:
        before |= there(f"{PREFIX}{artifact}/")
    ours = {key for key in before if f"/{version}/" in key}
    if any(key not in files or before[key][0] != hashlib.md5(files[key]).hexdigest() for key in ours):
        sys.exit(f"NOT PUBLISHED\n{version} is there already, with other files. A released version never changes: use a new number.")
    missing = sorted(set(files) - ours)
    if ours and missing:
        print(f"An earlier run stopped halfway: {len(ours)} files are there, {len(missing)} are not")
    # The .pom of a version is what puts it on the list: it goes last, when the rest is there.
    last = [key for key in missing if key.endswith(".pom")]
    for some in [sorted(set(missing) - set(last)), last]:
        with ThreadPoolExecutor(8) as pool:
            list(pool.map(lambda key: put(key, files[key], FOREVER, "--if-none-match", "*"), some))

    # The modules that others need go first: nobody finds a list with a version whose dependency is not on its own.
    listed = 0
    for artifact in artifacts:
        now = there(f"{PREFIX}{artifact}/")
        key, data = f"{PREFIX}{artifact}/maven-metadata.xml", metadata(artifact, now)
        if now.get(key, [None])[0] != hashlib.md5(data).hexdigest():
            put(key, data, SHORT)
            listed += 1
    if not missing and not listed:
        return print(f"ALREADY PUBLISHED: {version} is there, whole and the same")
    print(f"PUBLISHED: {version} of {', '.join(artifacts)}, {len(missing)} new files")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    main(*sys.argv[1:])
