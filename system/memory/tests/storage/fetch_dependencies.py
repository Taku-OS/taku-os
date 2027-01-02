#!/usr/bin/env python3
"""Download the pinned Robolectric test classpath into a directory and print it."""
import hashlib
import json
from pathlib import Path
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[4]
sys.path.insert(0, str(ROOT / "scripts"))
from download_retry import download  # noqa: E402


def write(file, data):
    """In one step: another run of the suite may be reading the same cache."""
    with tempfile.NamedTemporaryFile(dir=file.parent, delete=False) as temporary:
        temporary.write(data)
    Path(temporary.name).replace(file)


target = Path(sys.argv[1]).resolve()
target.mkdir(parents=True, exist_ok=True)
jars = []
for artifact in json.loads((Path(__file__).parent / "dependencies.json").read_text())["artifacts"]:
    path, digest = artifact["path"], artifact["sha256"]
    file = target / Path(path).name
    if not file.exists() or hashlib.sha256(file.read_bytes()).hexdigest() != digest:
        host = "https://dl.google.com/dl/android/maven2/" if path.startswith("androidx/") else "https://repo.maven.apache.org/maven2/"
        data = download(host + path)
        if hashlib.sha256(data).hexdigest() != digest:
            raise SystemExit(f"Checksum mismatch: {path}")
        write(file, data)
    if file.suffix == ".aar":
        jar = file.with_suffix(".jar")
        with zipfile.ZipFile(file) as archive:
            write(jar, archive.read("classes.jar"))
        file = jar
    jars.append(str(file))
print(":".join(jars))
