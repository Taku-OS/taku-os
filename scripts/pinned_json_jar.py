#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Prints the path of the pinned org.json jar that host tests compile against, fetching it once.

The jar lives at TAKU_TEST_JSON_JAR or out/ime-replies-host/json-20240303.jar (the path CI caches);
a missing or altered file is downloaded again with retries and checked against its SHA-256.
"""
import hashlib
import os
import pathlib
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / 'scripts'))
from download_retry import download  # noqa: E402

URL = 'https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar'
DIGEST = '3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'


def main() -> None:
    path = pathlib.Path(os.environ.get('TAKU_TEST_JSON_JAR') or ROOT / 'out/ime-replies-host/json-20240303.jar')
    if not path.exists() or hashlib.sha256(path.read_bytes()).hexdigest() != DIGEST:
        data = download(URL)
        if hashlib.sha256(data).hexdigest() != DIGEST:
            sys.exit('org.json jar does not match its pinned SHA-256')
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp = path.with_suffix('.part')
        tmp.write_bytes(data)
        tmp.replace(path)
    print(path)


if __name__ == '__main__':
    main()
