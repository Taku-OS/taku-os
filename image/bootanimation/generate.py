#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Play the first 1.5 seconds of Taku Setup and hold the centered eyes until W04.

Usage: python3 image/bootanimation/generate.py [--out PATH] [--preview DIR]
"""
import argparse
import math
import struct
import zipfile
import zlib
from pathlib import Path

HERE = Path(__file__).resolve().parent
FPS = 60
WAKE_FRAMES = FPS * 3 // 2
BACKGROUND = bytes.fromhex('0C0C0E')
EYES = bytes.fromhex('FFF7EC')
SIZE = 400  # BootAnimation centres this canvas on the physical display.
WIDTH, HEIGHT = 280, 144  # Includes W01 overshoot and W02 gaze at 420 dpi.
LEFT, TOP = (SIZE - WIDTH) // 2, (SIZE - HEIGHT) // 2
DENSITY = 420 / 160
SS = 16


def ease(x, x1, y1, x2, y2):
    """Invert the time component of a CSS cubic-bezier, preserving overshoot."""
    if x <= 0 or x >= 1:
        return min(1, max(0, x))

    def cubic(t, a, b):
        return 3 * (1 - t) * t * ((1 - t) * a + t * b) + t ** 3

    lo, hi = 0., 1.
    for _ in range(18):
        mid = (lo + hi) / 2
        if cubic(mid, x1, x2) < x:
            lo = mid
        else:
            hi = mid
    return cubic((lo + hi) / 2, y1, y2)


def pose(ms):
    # Handoff v0.6 W01. Scale each 15 x 30 dp eye around its own center.
    opened = ease(ms / 285, .2, .8, .28, 1.25)
    blink = (ease((ms - 510) / 63, .42, 0, 1, 1) if ms < 573
             else 1 - ease((ms - 573) / 96, 0, 0, .58, 1))
    sx, sy = .9 + .1 * opened, .1 + .9 * opened - .89 * blink

    # W02 uses a 2320 ms clock. W03 holds the 1.6x pair until the gather cue.
    def pan(start, end):
        return ease((ms / 2320 - start) / (end - start), .42, 0, .58, 1)

    across = pan(.43, .50)
    left = pan(.31, .36) - across
    right = across - pan(.56, .63)
    return 18 * (right - left), left - 2 * right, 24 * sx, 48 * sy


def frame(ms):
    """Integrate horizontal spans of two rounded capsules at subpixel resolution."""
    dx, dy, w, h = pose(ms)
    rx, ry = w * DENSITY / 2, h * DENSITY / 4
    centers = [WIDTH / 2 + (dx + offset) * DENSITY for offset in (-22, 22)]
    cy = HEIGHT / 2 + dy * DENSITY
    palette = [bytes(round(bg + (fg - bg) * i / 255) for bg, fg in zip(BACKGROUND, EYES))
               for i in range(256)]
    rows = []
    for y in range(HEIGHT):
        # Only the two boundary pixels per eye need fractional horizontal coverage.
        samples = [0] * WIDTH
        for k in range(SS):
            v = max(0, abs(y + (k + .5) / SS - cy) - ry) / ry
            if v >= 1:
                continue
            extent = rx * math.sqrt(1 - v * v)
            for cx in centers:
                a, b = cx - extent, cx + extent
                for x in range(int(a), math.ceil(b)):
                    samples[x] += min(x + 1, b) - max(x, a)
        rows.append(b''.join(palette[round(s * 255 / SS)] for s in samples))
    return rows


def png(rows):
    """Opaque 8-bit RGB PNG with unfiltered scanlines. No external renderer is required."""
    def chunk(tag, data):
        return struct.pack('>I', len(data)) + tag + data + struct.pack('>I', zlib.crc32(tag + data))

    header = struct.pack('>IIBBBBB', len(rows[0]) // 3, len(rows), 8, 2, 0, 0, 0)
    pixels = b''.join(b'\x00' + row for row in rows)
    return (b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', header)
            + chunk(b'IDAT', zlib.compress(pixels, 9)) + chunk(b'IEND', b''))


def entry(archive, name, data):
    info = zipfile.ZipInfo(name, date_time=(1980, 1, 1, 0, 0, 0))
    info.compress_type = zipfile.ZIP_STORED
    info.external_attr = 0o644 << 16
    archive.writestr(info, data)


def build(out, preview=None):
    color = BACKGROUND.hex().upper()
    # Complete the wake even on a fast boot. On a slow boot hold the final
    # centered pose, never replay the blink or fade to black.
    desc = f'{SIZE} {SIZE} {FPS}\nc 1 0 part0 #{color}\np 0 0 part1 #{color}\n'
    trim = f'{WIDTH}x{HEIGHT}+{LEFT}+{TOP}\n'
    with zipfile.ZipFile(out, 'w') as archive:
        entry(archive, 'desc.txt', desc)
        for name, count in [('part0', WAKE_FRAMES), ('part1', 1)]:
            for index in range(count):
                t = index if name == 'part0' else WAKE_FRAMES
                rows = frame(t * 1000 / FPS)
                entry(archive, f'{name}/{index:03d}.png', png(rows))
                if preview:
                    pad = [BACKGROUND * SIZE] * TOP
                    image = [BACKGROUND * LEFT + row + BACKGROUND * LEFT for row in rows]
                    (preview / f'{name}-{index:03d}.png').write_bytes(png(pad + image + pad))
            entry(archive, name + '/trim.txt', trim * count)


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
