#!/usr/bin/env python3
"""Build a Central Publisher Portal ZIP from only the selected Maven publications."""
import argparse
import hashlib
from pathlib import Path
import re
import subprocess
import xml.etree.ElementTree as ET
import zipfile

MODULES = {
    "core": set(),
    "api": {"core"},
    "resilience4j": {"api"},
    "spring-boot-starter": {"api"},
}
NS = {"m": "http://maven.apache.org/POM/4.0.0"}


def bundle(staging, destination, group, prefix, version, verify_signatures=True):
    if not re.fullmatch(r"[A-Za-z0-9_-]+(?:\.[A-Za-z0-9_-]+)+", group):
        raise ValueError("invalid group")
    if not re.fullmatch(r"[a-z0-9][a-z0-9-]*", prefix):
        raise ValueError("invalid artifact prefix")
    if not re.fullmatch(r"(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)", version):
        raise ValueError("a final semantic version is required")
    base = staging.joinpath(*group.split("."))
    entries = {}
    for module, required in MODULES.items():
        artifact = f"{prefix}-{module}"
        directory = base / artifact / version
        stem = f"{artifact}-{version}"
        pom = directory / (stem + ".pom")
        root = ET.parse(pom).getroot()
        for tag, value in [("groupId", group), ("artifactId", artifact), ("version", version)]:
            if root.findtext("m:" + tag, namespaces=NS) != value:
                raise ValueError(f"incorrect POM {tag}: {pom}")
        for tag in ["name", "description", "url", "licenses", "developers", "scm"]:
            if root.find("m:" + tag, NS) is None:
                raise ValueError(f"missing POM {tag}: {pom}")
        dependencies = set()
        for dep in root.findall("m:dependencies/m:dependency", NS):
            if dep.findtext("m:groupId", namespaces=NS) in (group, "io.ratebraid", "io.fluxgate"):
                if dep.findtext("m:groupId", namespaces=NS) != group:
                    raise ValueError(f"stale internal group in {pom}")
                if dep.findtext("m:version", namespaces=NS) != version:
                    raise ValueError(f"stale internal version in {pom}")
                dependencies.add(dep.findtext("m:artifactId", namespaces=NS))
        if dependencies != {f"{prefix}-{m}" for m in required}:
            raise ValueError(f"incorrect internal dependencies in {pom}: {dependencies}")

        for suffix in [".pom", ".jar", "-sources.jar", "-javadoc.jar", ".module"]:
            path = directory / (stem + suffix)
            signature = path.with_name(path.name + ".asc")
            if not path.is_file() or not signature.is_file():
                raise ValueError(f"missing signed artifact: {path}")
            if verify_signatures:
                subprocess.run(["gpg", "--batch", "--verify", str(signature), str(path)],
                               check=True, stdout=subprocess.DEVNULL)
            data = path.read_bytes()
            relative = path.relative_to(staging).as_posix()
            entries[relative] = data
            entries[relative + ".asc"] = signature.read_bytes()
            for algorithm in ("md5", "sha1", "sha256", "sha512"):
                entries[relative + "." + algorithm] = hashlib.new(algorithm, data).hexdigest().encode("ascii")
    destination.parent.mkdir(parents=True, exist_ok=True)
    if destination.exists():
        raise FileExistsError(destination)
    with zipfile.ZipFile(destination, "x", zipfile.ZIP_DEFLATED) as archive:
        for name, data in sorted(entries.items()):
            archive.writestr(name, data)
    print(f"Wrote {destination}: {len(MODULES)} publications, {len(entries)} files")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--staging", type=Path, required=True)
    parser.add_argument("--destination", type=Path, required=True)
    parser.add_argument("--group", required=True)
    parser.add_argument("--prefix", required=True)
    parser.add_argument("--version", required=True)
    args = parser.parse_args()
    bundle(args.staging, args.destination, args.group, args.prefix, args.version)
