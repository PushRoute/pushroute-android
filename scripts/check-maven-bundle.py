#!/usr/bin/env python3
"""Checks a bundle before it is published: whole, signed, and with what Maven Central asks for, should it ever go there.

    scripts/check-maven-bundle.py build/maven-bundle.zip VERSION

https://central.sonatype.org/publish/requirements/ has the rules. The signatures are verified with the keyring
of gpg (GNUPGHOME), which must have the public key.
"""
import hashlib
import io
import json
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

GROUP = "dev.pushroute"
MODULES = {"pushroute-core": "jar", "pushroute-fcm": "aar", "pushroute-calls": "aar"}
REQUIRED = [
    "name", "description", "url", "licenses/license/name", "licenses/license/url", "developers/developer/name",
    "developers/developer/email", "scm/url", "scm/connection", "scm/developerConnection",
]
errors = []


def check(condition, message):
    if not condition:
        errors.append(message)


def signer(data, signature):
    """The fingerprint of the key that made the signature, or None. Maven verifies only against a primary key."""
    with tempfile.TemporaryDirectory() as folder:
        file, asc = Path(folder, "file"), Path(folder, "file.asc")
        file.write_bytes(data)
        asc.write_bytes(signature)
        result = subprocess.run(["gpg", "--batch", "--status-fd", "1", "--verify", asc, file], capture_output=True, text=True)
    valid = [line.split() for line in result.stdout.splitlines() if line.startswith("[GNUPG:] VALIDSIG ")]
    if result.returncode or not valid or valid[0][2] != valid[0][-1]:
        return None
    return valid[0][2]


def check_pom(path, data, artifact, packaging, version):
    pom = ET.fromstring(data)
    space = "{http://maven.apache.org/POM/4.0.0}"

    def text(where, node=pom):
        return (node.findtext("/".join(space + part for part in where.split("/"))) or "").strip()

    for field, expected in [("groupId", GROUP), ("artifactId", artifact), ("version", version)]:
        check(text(field) == expected, f"{path}: {field} is '{text(field)}', not '{expected}'")
    check((text("packaging") or "jar") == packaging, f"{path}: packaging is '{text('packaging')}', not '{packaging}'")
    for field in REQUIRED:
        check(text(field), f"{path}: no {field}")
    check(text("developers/developer/email").endswith("@pushroute.dev"), f"{path}: the email is not of pushroute.dev")
    dependencies = pom.findall(f"{space}dependencies/{space}dependency")
    for node in dependencies:
        name, wanted = f"{text('groupId', node)}:{text('artifactId', node)}", text("version", node)
        check(wanted and "SNAPSHOT" not in wanted, f"{path}: {name} has the version '{wanted}'")
        check(text("groupId", node) != GROUP or (text("artifactId", node) in MODULES and wanted == version), f"{path}: {name}:{wanted} is not in this release")
    if artifact == "pushroute-fcm":
        check(any(text("artifactId", node) == "pushroute-core" for node in dependencies), f"{path}: does not bring pushroute-core")
    if artifact == "pushroute-calls":
        check(any(text("artifactId", node) == "pushroute-fcm" for node in dependencies), f"{path}: does not bring pushroute-fcm")


def check_sbom(path, data, artifact, packaging, version, pom):
    """The list of parts names this module, and every dependency of its .pom among its parts."""
    try:
        sbom = json.loads(data)
    except ValueError:
        return errors.append(f"{path}: not JSON")
    check(sbom.get("bomFormat") == "CycloneDX" and sbom.get("specVersion") == "1.6", f"{path}: not CycloneDX 1.6")
    own = f"pkg:maven/{GROUP}/{artifact}@{version}?type={packaging}"
    check(sbom.get("metadata", {}).get("component", {}).get("purl") == own, f"{path}: is not of {own}")
    parts = {part.get("purl", "").split("@")[0] for part in sbom.get("components", [])}
    refs = {part.get("bom-ref") for part in sbom.get("components", [])} | {own}
    for edge in sbom.get("dependencies", []):
        check(edge.get("ref") in refs and set(edge.get("dependsOn", [])) <= refs, f"{path}: {edge.get('ref')} points to a part it does not list")
    if pom is not None:
        space = "{http://maven.apache.org/POM/4.0.0}"
        for node in ET.fromstring(pom).findall(f"{space}dependencies/{space}dependency"):
            name = f"pkg:maven/{node.findtext(space + 'groupId')}/{node.findtext(space + 'artifactId')}"
            check(name in parts, f"{path}: does not list {name}, which the .pom asks for")


def main(bundle, version):
    check("SNAPSHOT" not in version, "a snapshot is not a release")
    with zipfile.ZipFile(bundle) as archive:
        files = {name: archive.read(name) for name in archive.namelist() if not name.endswith("/")}
    expected, signers, poms, sboms = set(), set(), {}, {}
    for artifact, packaging in MODULES.items():
        base = f"{GROUP.replace('.', '/')}/{artifact}/{version}/{artifact}-{version}"
        for ending in [f".{packaging}", ".pom", ".module", "-sources.jar", "-javadoc.jar", "-cyclonedx.json"]:
            path = base + ending
            expected |= {path + extra for extra in ["", ".asc", ".md5", ".sha1", ".sha256", ".sha512"]}
            data = files.get(path)
            if data is None:
                errors.append(f"{path}: missing")
                continue
            for kind in ["md5", "sha1", "sha256", "sha512"]:
                # The first two have to be there; the others are optional, but not wrong.
                found = files.get(f"{path}.{kind}")
                check(found is not None or kind.startswith("sha") and kind != "sha1", f"{path}.{kind}: missing")
                check(found is None or found.decode().strip() == hashlib.new(kind, data).hexdigest(), f"{path}.{kind}: wrong")
            by = signer(data, files.get(path + ".asc", b""))
            check(by, f"{path}: no good signature of a primary key")
            signers |= {by} - {None}
            if ending == ".pom":
                check_pom(path, data, artifact, packaging, version)
                poms[artifact] = data
            elif ending == "-cyclonedx.json":
                sboms[artifact] = (path, data)
            elif ending != ".module":
                inside = zipfile.ZipFile(io.BytesIO(data)).namelist()
                check(ending != "-sources.jar" or any(name.endswith(".kt") for name in inside), f"{path}: no sources inside")
                check(any(not name.startswith("META-INF") for name in inside), f"{path}: empty")
    for artifact, (path, data) in sboms.items():
        check_sbom(path, data, artifact, MODULES[artifact], version, poms.get(artifact))
    check(len(signers) <= 1, "signed by more than one key")
    for extra in sorted(set(files) - expected):
        errors.append(f"{extra}: should not be there")
    if errors:
        sys.exit("NOT READY\n" + "\n".join(errors))
    print(f"READY: {GROUP} {version}, {len(files)} files, {Path(bundle).stat().st_size:,} bytes, signed by {signers.pop()}")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    main(*sys.argv[1:])
