#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Writes fonts.css and the design system font files its text tokens name into the renderer's assets."""
import json
import re
import shutil
import sys
from pathlib import Path

SYSTEM = Path(__file__).resolve().parents[1] / 'design-system'


def main(out):
    used = set(re.findall(r'--taku-font-[\w-]+:[^;"]*"([^"]+)"', (SYSTEM / 'generated/tokens.css').read_text()))
    faces = [f for f in json.loads((SYSTEM / 'fonts.json').read_text())['faces'] if f['family'] in used]
    missing = used - {f['family'] for f in faces}
    if missing:
        sys.exit('No font file for ' + ', '.join(sorted(missing)))
    (out / 'fonts').mkdir()
    rules = []
    for face in faces:
        source = SYSTEM / face['file']
        shutil.copy(source, out / 'fonts')
        rules.append('@font-face { font-family: "%s"; font-weight: %d; src: url(/fonts/%s) format("truetype"); font-display: block }'
                     % (face['family'], face['weight'], source.name))
    (out / 'fonts.css').write_text('\n'.join(rules) + '\n')


if __name__ == '__main__':
    main(Path(sys.argv[1]))
