#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Prepare the pinned WebRTC classes, arm64 library and notices for the Audio Engine APK."""
import hashlib
import json
from pathlib import Path
import shutil
import sys
import zipfile

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[3]
OUT = HERE.parents[1] / 'out'
sys.path.insert(0, str(REPO / 'scripts'))
from download_retry import download  # noqa: E402


def pinned(entry, path):
    """Return the locked bytes, downloading them once; other bytes never reach the cache."""
    if not path.exists():
        raw = download(entry['url'], timeout=120)
        if hashlib.sha256(raw).hexdigest() != entry['sha256']:
            raise SystemExit('Dependency hash mismatch: ' + entry['file'])
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(raw)
    if hashlib.sha256(path.read_bytes()).hexdigest() != entry['sha256']:
        raise SystemExit('Dependency hash mismatch: ' + entry['file'])
    return path


def main():
    lock = json.loads((HERE / 'dependencies.lock.json').read_text())
    target = OUT / 'webrtc'
    library = target / 'lib/arm64-v8a/libjingle_peerconnection_so.so'
    library.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(pinned(lock['aar'], OUT / 'downloads' / lock['aar']['file'])) as archive:
        (target / 'classes.jar').write_bytes(archive.read('classes.jar'))
        library.write_bytes(archive.read('jni/arm64-v8a/libjingle_peerconnection_so.so'))
    notices = OUT / 'assets/licenses/webrtc'
    if notices.exists():
        shutil.rmtree(notices)
    notices.mkdir(parents=True)
    for entry in lock['notices']:
        shutil.copyfile(pinned(entry, OUT / 'downloads' / entry['file']), notices / entry['file'])
    print('Pinned ' + lock['aar']['coordinate'] + ' verified.')


if __name__ == '__main__':
    main()
