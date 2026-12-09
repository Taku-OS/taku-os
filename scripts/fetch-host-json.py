#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
import hashlib
import os
from pathlib import Path
import sys
from urllib.error import URLError

from download_retry import download

target = Path(sys.argv[1])
pinned_jar = os.environ.get("TAKU_TEST_JSON_JAR")
if pinned_jar:
    data = Path(pinned_jar).read_bytes()
else:
    artifact = "/maven2/org/json/json/20240303/json-20240303.jar"
    try:
        data = download("https://repo.maven.apache.org" + artifact, attempts=1)
    except (URLError, TimeoutError, ConnectionError):
        data = download("https://maven-central.storage-download.googleapis.com" + artifact)
digest = "3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed"
if hashlib.sha256(data).hexdigest() != digest:
    raise SystemExit("JSON test dependency checksum mismatch")
target.write_bytes(data)
