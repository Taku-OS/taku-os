#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Checks a built component runtime and the pinned library copy it came from against runtime.lock.json.

  python3 verify.py DIR LIB            exits 1 unless DIR and the library copy LIB hold exactly the recorded files
  python3 verify.py DIR LIB --record   records them, after a deliberate rebuild
"""
import hashlib
import json
import sys
from pathlib import Path

LOCK = Path(__file__).resolve().parent / 'runtime.lock.json'
NAMES = ('runtime.js', 'runtime.css', 'components.json')


SOURCES = ('src/tokens/tokens.css', 'src/tokens/typography.css')


def hashes(folder, names):
    missing = [n for n in names if not (Path(folder) / n).is_file()]
    if missing:
        sys.exit('%s has no %s. A build with components needs the pinned library copy and its built runtime.' % (folder, ', '.join(missing)))
    return {n: hashlib.sha256((Path(folder) / n).read_bytes()).hexdigest() for n in names}


def main(folder, library, record=False):
    lock = json.loads(LOCK.read_text())
    found = {'files': hashes(folder, NAMES), 'sources': hashes(library, SOURCES)}
    if record:
        LOCK.write_text(json.dumps({**lock, **found}, indent=1) + '\n')
        return
    wrong = [n for part in found for n in found[part] if found[part][n] != lock.get(part, {}).get(n)]
    if wrong:
        sys.exit('Not the recorded library build: ' + ', '.join(wrong))


if __name__ == '__main__':
    main(sys.argv[1], sys.argv[2], '--record' in sys.argv[3:])
