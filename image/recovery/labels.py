#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Render the recovery logo's text as 8-bit coverage masks in labels/.

Only needed after changing a label, font or size; generate.py composes the committed masks
with the standard library. Needs Pillow, for example from a throwaway venv:

    python3 -m venv /tmp/recovery-venv && /tmp/recovery-venv/bin/pip install pillow
    /tmp/recovery-venv/bin/python image/recovery/labels.py && python3 image/recovery/generate.py
"""
import math
from pathlib import Path
import runpy

from PIL import Image, ImageDraw, ImageFont

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
FONTS = ROOT / 'system/design-system/res/font'
generator = runpy.run_path(str(HERE / 'generate.py'))


def render(text, font_file, size):
    """Coverage of `text` in a box from the font's ascender to its descender, one pixel of air."""
    font = ImageFont.truetype(str(FONTS / font_file), size)
    ascent, descent = font.getmetrics()
    width = math.ceil(font.getlength(text)) + 2
    image = Image.new('L', (width, ascent + descent), 0)
    ImageDraw.Draw(image).text((1, 0), text, fill=255, font=font)
    rows = [bytes(image.crop((0, y, width, y + 1)).tobytes()) for y in range(image.height)]
    return rows


def main():
    folder = HERE / 'labels'
    folder.mkdir(exist_ok=True)
    for key, (text, font_file, size) in generator['LABELS'].items():
        for density, scale in generator['DENSITIES'].items():
            rows = render(text, font_file, round(size * scale))
            (folder / f'{key}-{density}.png').write_bytes(generator['png'](rows, gray=True))
    print('labels rendered into', folder.relative_to(ROOT))


if __name__ == '__main__':
    main()
