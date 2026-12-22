#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Checks a built component runtime against runtime.lock.json.

  python3 verify.py DIR            exits 1 unless DIR holds exactly the recorded files
  python3 verify.py DIR --record   records them, after a deliberate rebuild
"""
import hashlib
import json
import sys
from pathlib import Path

LOCK = Path(__file__).resolve().parent / 'runtime.lock.json'
NAMES = ('runtime.js', 'runtime.css', 'components.json')


def main(folder, record=False):
    lock = json.loads(LOCK.read_text())
    found = {name: hashlib.sha256((Path(folder) / name).read_bytes()).hexdigest() for name in NAMES}
    if record:
        LOCK.write_text(json.dumps({**lock, 'files': found}, indent=1) + '\n')
    elif found != lock['files']:
        sys.exit('The component runtime is not the recorded build: ' + ', '.join(n for n in NAMES if found[n] != lock['files'].get(n)))


if __name__ == '__main__':
    main(sys.argv[1], '--record' in sys.argv[2:])
