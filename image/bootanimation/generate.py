#!/usr/bin/env python3
"""Render the Taku boot animation into image/bootanimation/bootanimation.zip.

The mark is the Logo Kit adaptive-icon foreground
(system/assistant/res/drawable/ic_launcher_foreground.xml): a cream flag and an ember dot,
drawn small and centred on black. The whole mark fades as one; nothing moves or scales.

  part0  `c`  1.2 s  the mark fades in.
  part1  `p`  one still frame, held until boot completes.
  part2  `c`  1.0 s  the mark fades out; `c` parts always play to completion.

Both fades follow a smoothstep curve, gentle at both ends. The fade-out is rendered here
rather than using an `f` part, whose built-in fade is linear.

Frames are opaque RGB on black, trimmed to their visible pixels (trim.txt), and stored
uncompressed as BootAnimation requires. The output is byte-for-byte reproducible for a
given Pillow version.

Usage: python3 image/bootanimation/generate.py [--out PATH] [--preview DIR]
Requires Pillow (python3 -m pip install pillow).
"""
import argparse
import io
import re
import zipfile
from pathlib import Path

from PIL import Image, ImageDraw

HERE = Path(__file__).resolve().parent
FPS = 60
SIZE = 400  # canvas, centred on the screen; frames are trimmed to the mark
SS = 4  # supersampling for anti-aliased edges
CREAM = (0xF3, 0xEF, 0xE4)
EMBER = (0xFF, 0x5A, 0x1F)
FADE_IN_FRAMES = 72
FADE_OUT_FRAMES = 60

# Logo Kit mark, adaptive-icon viewport units (before the icon's group transform).
FLAG = ('M108.939 36.2588C107.769 36.2791 106.386 37.4337 103.622 39.7441L30.6357 100.748'
        'C29.9327 101.336 29.5813 101.63 29.3291 101.99C29.1058 102.309 28.9407 102.665 28.8408 '
        '103.041C28.728 103.466 28.7297 103.924 28.7334 104.841L28.9268 152.732C28.9413 156.335 '
        '28.9487 158.137 29.6875 159.045C30.3298 159.834 31.2997 160.285 32.3174 160.268'
        'C33.4881 160.247 34.8704 159.092 37.6348 156.781L110.621 95.7773C111.324 95.1898 '
        '111.676 94.8961 111.928 94.5361C112.151 94.2171 112.317 93.8608 112.417 93.4844'
        'C112.53 93.0597 112.527 92.6015 112.523 91.6855L112.33 43.7939C112.315 40.1917 '
        '112.308 38.3898 111.569 37.4814C110.927 36.6919 109.957 36.2412 108.939 36.2588Z')
DOT_CENTER = (156.8, 127.6)
DOT_RADIUS = 42.9
MARK_BOX = (28.73, 36.26, 199.7, 170.5)  # flag and dot bounds
SCALE = 1.1  # mark is about 188 px wide, roughly a sixth of the 1080 px screens
ORIGIN = (SIZE / 2 - SCALE * (MARK_BOX[0] + MARK_BOX[2]) / 2,
          SIZE / 2 - SCALE * (MARK_BOX[1] + MARK_BOX[3]) / 2)


def flatten(path, steps=24):
    """Absolute M/L/C/Z path data to a polygon."""
    tokens = re.findall(r'[MLCZ]|-?\d+(?:\.\d+)?', path)
    points, i, command = [], 0, None
    while i < len(tokens):
        if tokens[i] in 'MLCZ':
            command = tokens[i]
            i += 1
            if command == 'Z':
                continue
        if command in 'ML':
            points.append((float(tokens[i]), float(tokens[i + 1])))
            i += 2
        elif command == 'C':
            p0 = points[-1]
            p1, p2, p3 = [(float(tokens[i + k]), float(tokens[i + k + 1])) for k in (0, 2, 4)]
            for n in range(1, steps + 1):
                t = n / steps
                u = 1 - t
                points.append(tuple(u ** 3 * a + 3 * u * u * t * b + 3 * u * t * t * c + t ** 3 * d
                                    for a, b, c, d in zip(p0, p1, p2, p3)))
            i += 6
        else:
            raise ValueError('Unsupported path command: %s' % command)
    return points


def to_canvas(x, y):
    return ((ORIGIN[0] + SCALE * x) * SS, (ORIGIN[1] + SCALE * y) * SS)


def mark():
    """The full-opacity mark on black."""
    flag = Image.new('L', (SIZE * SS, SIZE * SS), 0)
    ImageDraw.Draw(flag).polygon([to_canvas(x, y) for x, y in flatten(FLAG)], fill=255)
    dot = Image.new('L', (SIZE * SS, SIZE * SS), 0)
    cx, cy = to_canvas(*DOT_CENTER)
    r = DOT_RADIUS * SCALE * SS
    ImageDraw.Draw(dot).ellipse((cx - r, cy - r, cx + r, cy + r), fill=255)
    image = Image.new('RGB', (SIZE, SIZE), (0, 0, 0))
    for color, coverage in ((CREAM, flag), (EMBER, dot)):
        coverage = coverage.resize((SIZE, SIZE), Image.Resampling.BOX)
        image = Image.composite(Image.new('RGB', image.size, color), image, coverage)
    return image


def faded(logo, p):
    opacity = p * p * (3 - 2 * p)  # smoothstep
    return Image.blend(Image.new('RGB', logo.size, (0, 0, 0)), logo, opacity)


def fade_in(logo, i):
    return faded(logo, (i + 1) / FADE_IN_FRAMES)


def fade_out(logo, i):
    return faded(logo, 1 - (i + 1) / FADE_OUT_FRAMES)


def trimmed(image, box):
    left, top, right, bottom = box
    return image.crop(box), '%dx%d+%d+%d\n' % (right - left, bottom - top, left, top)


def png(image):
    out = io.BytesIO()
    image.save(out, 'PNG', optimize=True)
    return out.getvalue()


def entry(archive, name, data):
    info = zipfile.ZipInfo(name, date_time=(1980, 1, 1, 0, 0, 0))
    info.compress_type = zipfile.ZIP_STORED
    info.external_attr = 0o644 << 16
    archive.writestr(info, data)


def build(out, preview=None):
    logo = mark()
    box = logo.getbbox()  # every frame shares the full mark's bounds
    parts = [('part0', [fade_in(logo, i) for i in range(FADE_IN_FRAMES)]),
             ('part1', [logo]),
             ('part2', [fade_out(logo, i) for i in range(FADE_OUT_FRAMES)])]
    desc = ('%d %d %d\n' % (SIZE, SIZE, FPS)
            + 'c 1 0 part0 #000000\n'
            + 'p 0 0 part1 #000000\n'
            + 'c 1 0 part2 #000000\n')
    with zipfile.ZipFile(out, 'w') as archive:
        entry(archive, 'desc.txt', desc)
        for name, frames in parts:
            trims = []
            for index, image in enumerate(frames):
                crop, trim = trimmed(image, box)
                trims.append(trim)
                entry(archive, '%s/%03d.png' % (name, index), png(crop))
                if preview:
                    image.save(Path(preview) / ('%s-%03d.png' % (name, index)))
            entry(archive, name + '/trim.txt', ''.join(trims))


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--out', type=Path, default=HERE / 'bootanimation.zip')
    parser.add_argument('--preview', type=Path, help='also write untrimmed frames here')
    args = parser.parse_args()
    if args.preview:
        args.preview.mkdir(parents=True, exist_ok=True)
    build(args.out, args.preview)
    print('%s: %d bytes' % (args.out, args.out.stat().st_size))


if __name__ == '__main__':
    main()
