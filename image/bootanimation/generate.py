#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Render Taku Setup's closed eyes and hold the first welcome pose until boot completes.

Usage: python3 image/bootanimation/generate.py [--out PATH] [--preview DIR]
"""
import argparse
import struct
import zipfile
import zlib
from pathlib import Path

HERE = Path(__file__).resolve().parent
FPS = 60
FADE_IN_FRAMES = 72
BACKGROUND = bytes.fromhex('0C0C0E')
EYES = bytes.fromhex('FFF7EC')
SIZE = 400  # BootAnimation centres this canvas on the physical display.
WIDTH, HEIGHT = 180, 20  # Keep a small border around the antialiased eyes.
LEFT, TOP = (SIZE - WIDTH) // 2, (SIZE - HEIGHT) // 2
SS = 16

# Setup Handoff v0.6 W01 and W03 at t=0. Each 15 x 30 capsule scales around
# its own centre, then the pair (including the 12.5 gap) scales together.
# BootAnimation uses physical pixels. Match the 1080 × 2424, 420 dpi setup reference.
SCALE = (420 / 160) * 1.6
OFFSET = (15 + 12.5) * SCALE / 2
RX, RY = 7.5 * 0.9 * SCALE, 7.5 * 0.1 * SCALE


def eye_mask():
    """Supersample two vertically compressed capsules with elliptical caps."""
    xs = [((abs((x + 0.5) / SS - WIDTH / 2) - OFFSET) / RX) ** 2 for x in range(WIDTH * SS)]
    ys = [(max(0, abs((y + 0.5) / SS - HEIGHT / 2) - RY) / RY) ** 2 for y in range(HEIGHT * SS)]
    mask = bytearray(WIDTH * HEIGHT)
    for y in range(HEIGHT):
        for x in range(WIDTH):
            covered = sum(xx + yy <= 1 for yy in ys[y * SS:(y + 1) * SS]
                          for xx in xs[x * SS:(x + 1) * SS])
            mask[y * WIDTH + x] = round(255 * covered / (SS * SS))
    return mask


def frame(mask, progress):
    opacity = progress * progress * (3 - 2 * progress)
    palette = [bytes(round(bg + (fg - bg) * opacity * level / 255) for bg, fg in zip(BACKGROUND, EYES))
               for level in range(256)]
    return [b''.join(palette[level] for level in mask[i:i + WIDTH]) for i in range(0, len(mask), WIDTH)]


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
    mask = eye_mask()
    color = BACKGROUND.hex().upper()
    # Finish the reveal even on a fast boot. The interruptible hold has the
    # same pixels as the final reveal frame. Never append a fade to black.
    desc = f'{SIZE} {SIZE} {FPS}\nc 1 0 part0 #{color}\np 0 0 part1 #{color}\n'
    trim = f'{WIDTH}x{HEIGHT}+{LEFT}+{TOP}\n'
    with zipfile.ZipFile(out, 'w') as archive:
        entry(archive, 'desc.txt', desc)
        for name, count in [('part0', FADE_IN_FRAMES), ('part1', 1)]:
            for index in range(count):
                rows = frame(mask, (index + 1) / count)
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
