#!/usr/bin/env python3
"""Render the Taku boot animation into image/bootanimation/bootanimation.zip.

The mark is the Logo Kit adaptive-icon foreground
(system/assistant/res/drawable/ic_launcher_foreground.xml): a cream flag and an ember dot,
drawn here on black. Two parts, 60 fps, 600x600 canvas centred on the screen:

  part0  `c`  0.9 s  the flag fades in while rising 14 px; the dot then grows in.
  part1  `f`  2.0 s  loops until boot completes: a soft ember glow breathes around the dot.
                     On boot completion it keeps playing while fading out over 0.5 s.

Frames are opaque RGB on black, trimmed to their visible pixels (trim.txt) to keep
texture memory small, and stored uncompressed as BootAnimation requires.
The output is byte-for-byte reproducible for a given Pillow version.

Usage: python3 image/bootanimation/generate.py [--out PATH] [--preview DIR]
Requires Pillow (python3 -m pip install pillow).
"""
import argparse
import io
import math
import re
import zipfile
from pathlib import Path

from PIL import Image, ImageChops, ImageDraw, ImageFilter

HERE = Path(__file__).resolve().parent
FPS = 60
SIZE = 600
SS = 4  # supersampling for anti-aliased edges
CREAM = (0xF3, 0xEF, 0xE4)
EMBER = (0xFF, 0x5A, 0x1F)
INTRO_FRAMES = 54
LOOP_FRAMES = 120
FADE_FRAMES = 30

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
SCALE = 1.7  # mark is about 290 px wide on the 1080 px Pixel 9 / emulator screens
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


FLAG_POINTS = flatten(FLAG)


def to_canvas(x, y, dy=0.0):
    return ((ORIGIN[0] + SCALE * x) * SS, (ORIGIN[1] + SCALE * y + dy) * SS)


def mask(draw_shape):
    big = Image.new('L', (SIZE * SS, SIZE * SS), 0)
    draw_shape(ImageDraw.Draw(big))
    return big.resize((SIZE, SIZE), Image.Resampling.BOX)


def flag_mask(dy):
    return mask(lambda d: d.polygon([to_canvas(x, y, dy) for x, y in FLAG_POINTS], fill=255))


def dot_mask(scale):
    cx, cy = to_canvas(*DOT_CENTER)
    r = DOT_RADIUS * SCALE * scale * SS
    return mask(lambda d: d.ellipse((cx - r, cy - r, cx + r, cy + r), fill=255))


GLOW = dot_mask(1.45).filter(ImageFilter.GaussianBlur(26))


def layer(base, color, coverage, opacity):
    if opacity <= 0:
        return base
    alpha = coverage.point(lambda v: round(v * opacity))
    return Image.composite(Image.new('RGB', base.size, color), base, alpha)


def frame(flag_opacity, flag_dy, dot_opacity, dot_scale, glow):
    image = Image.new('RGB', (SIZE, SIZE), (0, 0, 0))
    image = layer(image, EMBER, GLOW, glow)
    image = layer(image, CREAM, flag_mask(flag_dy), flag_opacity)
    if dot_scale > 0:
        image = layer(image, EMBER, dot_mask(dot_scale), dot_opacity)
    return image


def ease_out(p):
    p = min(max(p, 0.0), 1.0)
    return 1 - (1 - p) ** 3


def intro(i):
    t = (i + 1) / FPS
    flag = ease_out(t / 0.5)
    dot = ease_out((t - 0.3) / 0.5)
    return frame(flag, 14 * (1 - flag), dot, 0.6 + 0.4 * dot if dot > 0 else 0, 0)


def loop(i):
    breath = 0.5 - 0.5 * math.cos(2 * math.pi * i / LOOP_FRAMES)
    return frame(1, 0, 1, 1 + 0.03 * breath, 0.34 * breath)


def trimmed(image):
    box = image.getbbox() or (SIZE // 2 - 1, SIZE // 2 - 1, SIZE // 2 + 1, SIZE // 2 + 1)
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
    parts = [('part0', [intro(i) for i in range(INTRO_FRAMES)]),
             ('part1', [loop(i) for i in range(LOOP_FRAMES)])]
    desc = ('%d %d %d\n' % (SIZE, SIZE, FPS)
            + 'c 1 0 part0 #000000\n'
            + 'f 0 0 part1 %d #000000\n' % FADE_FRAMES)
    with zipfile.ZipFile(out, 'w') as archive:
        entry(archive, 'desc.txt', desc)
        for name, frames in parts:
            trims = []
            for index, image in enumerate(frames):
                crop, trim = trimmed(image)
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
