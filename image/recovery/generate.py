#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Render Taku's recovery and fastbootd images in place of LineageOS's.

Standard library only: shapes are drawn with analytic antialiasing from the Taku design tokens,
text comes from the committed coverage masks in labels/ (labels.py). Every image keeps the
upstream file name, size class and an opaque format minui loads (8-bit RGB, no interlace).

Usage: python3 image/recovery/generate.py [--check]
"""
import argparse
import json
from pathlib import Path
import struct
import zlib

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
TOKENS = ROOT / 'system/design-system/tokens/taku.tokens.json'
OUTPUT = HERE / 'res'
# Recovery has no theming. Images are opaque, so they carry the background the UI clears to:
# Taku's sleep canvas, as in the boot animation and the setup wizard's first frame.
BACKGROUND = (0x0C, 0x0C, 0x0E)
EYES = (0xFF, 0xF7, 0xEC)  # setup_eyes and the boot animation's closed eyes
DENSITIES = {'mdpi': 1, 'hdpi': 1.5, 'xhdpi': 2, 'xxhdpi': 3, 'xxxhdpi': 4}
BACK_SIZES = {'mdpi': 34, 'hdpi': 52, 'xhdpi': 80, 'xxhdpi': 120, 'xxxhdpi': 160}  # upstream sizes
FRAMES = 30  # recovery plays loop00000..loop00029 at ro.recovery.ui.animation_fps (30)
LABELS = {
    'title': ('Taku Recovery', 'space_grotesk_regular.ttf', 22),
    'recovery': ('Recovery', 'hanken_grotesk_medium.ttf', 14),
    'fastboot': ('Fastboot', 'hanken_grotesk_medium.ttf', 14),
}
# Dark-mode design tokens, composited over BACKGROUND. screen_ui.cpp uses the same values.
ROLES = {
    'primary': 'color.labels.primary',
    'secondary': 'color.labels.secondary',
    'tertiary': 'color.labels.tertiary',
    'quaternary': 'color.labels.quaternary',
    'control': 'color.fills.control-background',
    'surface': 'color.backgrounds.primary',
    'dots': 'color.dot-matrix.trend.opacity-24',
    'brand': 'color.accents.brand',
    'red': 'color.accents.red',
    'selected': 'color.actions.primary.background',
    'on-selected': 'color.actions.primary.foreground',
    'on-brand': 'color.actions.attention.foreground',
}


TOKEN_DATA = json.loads(TOKENS.read_text())


def token(path):
    """A token's dark-mode value as opaque RGB over BACKGROUND, e.g. token('color.labels.primary')."""
    found = TOKEN_DATA
    for part in path.split('.'):
        found = found[part]
    value = found.get('$extensions', {}).get('ai.taku.modes', {}).get('dark') or found['$value']
    if isinstance(value, str):
        return token(value.strip('{}'))
    rgb = bytes.fromhex(value['hex'][1:])
    alpha = value.get('alpha', 1)
    return tuple(round(bg + (fg - bg) * alpha) for fg, bg in zip(rgb, BACKGROUND))


PALETTE = {role: token(path) for role, path in ROLES.items()}


def mix(a, b, t):
    return tuple(round(x + (y - x) * t) for x, y in zip(a, b))


def clamp(value):
    return 0.0 if value <= 0 else 1.0 if value >= 1 else value


def cos_sin(turns):
    """Cosine and sine from + and * only, so every platform renders identical pixels."""
    x = (turns % 1.0) * 6.283185307179586
    if x > 3.141592653589793:
        x -= 6.283185307179586
    cos, sin, term_c, term_s = 1.0, x, 1.0, x
    for n in range(1, 16):
        term_c *= -x * x / ((2 * n - 1) * (2 * n))
        term_s *= -x * x / ((2 * n) * (2 * n + 1))
        cos += term_c
        sin += term_s
    return cos, sin


class Canvas:
    def __init__(self, width, height):
        self.width, self.height = width, height
        self.pixels = bytearray(bytes(BACKGROUND) * (width * height))

    def blend(self, x, y, color, alpha):
        if alpha <= 0 or not (0 <= x < self.width and 0 <= y < self.height):
            return
        i = (y * self.width + x) * 3
        p = self.pixels
        for k in range(3):
            p[i + k] = round(p[i + k] + (color[k] - p[i + k]) * alpha)

    def span(self, box):
        x0, y0, x1, y1 = box
        return (range(max(0, int(y0) - 1), min(self.height, int(y1) + 2)),
                range(max(0, int(x0) - 1), min(self.width, int(x1) + 2)))

    def shape(self, box, coverage, color):
        """Blend `color` where coverage(px, py) > 0, for pixel centres inside box."""
        p, (r, g, b) = self.pixels, color
        rows, columns = self.span(box)
        for y in rows:
            base = y * self.width
            for x in columns:
                alpha = coverage(x + 0.5, y + 0.5)
                if alpha <= 0:
                    continue
                i = (base + x) * 3
                if alpha >= 1:
                    p[i], p[i + 1], p[i + 2] = r, g, b
                else:
                    p[i] = round(p[i] + (r - p[i]) * alpha)
                    p[i + 1] = round(p[i + 1] + (g - p[i + 1]) * alpha)
                    p[i + 2] = round(p[i + 2] + (b - p[i + 2]) * alpha)

    def erase(self, box):
        """Restore the background over everything shape(box, ...) could have touched."""
        rows, columns = self.span(box)
        fill = bytes(BACKGROUND) * len(columns)
        for y in rows:
            i = (y * self.width + columns.start) * 3
            self.pixels[i:i + len(fill)] = fill

    def copy(self):
        twin = Canvas.__new__(Canvas)
        twin.width, twin.height, twin.pixels = self.width, self.height, bytearray(self.pixels)
        return twin

    def circle(self, cx, cy, r, color):
        self.shape((cx - r, cy - r, cx + r, cy + r),
                   lambda x, y: clamp(r - ((x - cx) ** 2 + (y - cy) ** 2) ** 0.5 + 0.5), color)

    def capsule(self, cx, cy, width, height, color):
        """A vertical pill, the open eye of Taku's face."""
        r, straight = width / 2, max(0.0, height - width) / 2

        def coverage(x, y):
            dy = max(0.0, abs(y - cy) - straight)
            return clamp(r - ((x - cx) ** 2 + dy * dy) ** 0.5 + 0.5)
        self.shape((cx - r, cy - height / 2, cx + r, cy + height / 2), coverage, color)

    def closed_eye(self, cx, cy, rx, ry, color, ss=4):
        """The boot animation's closed eye: a flat bar with elliptical caps, supersampled."""
        def coverage(x, y):
            hits = 0
            for j in range(ss):
                yy = (max(0.0, abs(y - 0.5 + (j + 0.5) / ss - cy) - ry) / ry) ** 2
                for i in range(ss):
                    hits += ((x - 0.5 + (i + 0.5) / ss - cx) / rx) ** 2 + yy <= 1
            return hits / (ss * ss)
        self.shape((cx - rx, cy - 2 * ry, cx + rx, cy + 2 * ry), coverage, color)

    def rounded_rect(self, cx, cy, width, height, r, color):
        hw, hh = width / 2, height / 2

        def coverage(x, y):
            qx, qy = abs(x - cx) - (hw - r), abs(y - cy) - (hh - r)
            outside = (max(qx, 0.0) ** 2 + max(qy, 0.0) ** 2) ** 0.5
            return clamp(0.5 - (outside + min(max(qx, qy), 0.0) - r))
        self.shape((cx - hw, cy - hh, cx + hw, cy + hh), coverage, color)

    def stroke(self, points, width, color):
        """A polyline with round joins and caps, blended once per pixel."""
        segments = list(zip(points, points[1:]))
        xs, ys = [p[0] for p in points], [p[1] for p in points]
        r = width / 2

        def coverage(x, y):
            best = None
            for (ax, ay), (bx, by) in segments:
                dx, dy = bx - ax, by - ay
                t = clamp(((x - ax) * dx + (y - ay) * dy) / (dx * dx + dy * dy))
                d = ((x - ax - t * dx) ** 2 + (y - ay - t * dy) ** 2) ** 0.5
                best = d if best is None else min(best, d)
            return clamp(r - best + 0.5)
        self.shape((min(xs) - r, min(ys) - r, max(xs) + r, max(ys) + r), coverage, color)

    def mask(self, mask, cx, cy, color):
        """Tint a label's coverage rows, centring its line box on (cx, cy)."""
        x0, y0 = round(cx - len(mask[0]) / 2), round(cy - len(mask) / 2)
        for j, row in enumerate(mask):
            for i, level in enumerate(row):
                if level:
                    self.blend(x0 + i, y0 + j, color, level / 255)

    def rows(self):
        stride = self.width * 3
        return [bytes(self.pixels[i:i + stride]) for i in range(0, len(self.pixels), stride)]


def png(rows, gray=False):
    """8-bit RGB or grayscale PNG with unfiltered scanlines and no ancillary chunks."""
    def chunk(tag, data):
        return struct.pack('>I', len(data)) + tag + data + struct.pack('>I', zlib.crc32(tag + data))

    channels = 1 if gray else 3
    header = struct.pack('>IIBBBBB', len(rows[0]) // channels, len(rows), 8, 0 if gray else 2, 0, 0, 0)
    return (b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', header)
            + chunk(b'IDAT', zlib.compress(b''.join(b'\x00' + row for row in rows), 9))
            + chunk(b'IEND', b''))


def decode(data):
    """(width, height, color type, rows) of a PNG written by png(). Rejects anything else."""
    if data[:8] != b'\x89PNG\r\n\x1a\n':
        raise ValueError('not a PNG')
    pos, chunks = 8, []
    while pos < len(data):
        size, tag = struct.unpack_from('>I4s', data, pos)
        body = data[pos + 8:pos + 8 + size]
        if struct.unpack_from('>I', data, pos + 8 + size)[0] != zlib.crc32(tag + body):
            raise ValueError('bad CRC')
        chunks.append((tag, body))
        pos += 12 + size
    if [tag for tag, _ in chunks] != [b'IHDR', b'IDAT', b'IEND']:
        raise ValueError('unexpected chunks')
    width, height, depth, kind, compression, filtering, interlace = struct.unpack('>IIBBBBB', chunks[0][1])
    if depth != 8 or kind not in (0, 2) or (compression, filtering, interlace) != (0, 0, 0):
        raise ValueError('unsupported format')
    stride = width * (1 if kind == 0 else 3) + 1
    raw = zlib.decompress(chunks[1][1])
    if len(raw) != stride * height or any(raw[i] for i in range(0, len(raw), stride)):
        raise ValueError('unexpected scanlines')
    return width, height, kind, [raw[i + 1:i + stride] for i in range(0, len(raw), stride)]


def label(key, density):
    _, _, kind, rows = decode((HERE / 'labels' / f'{key}-{density}.png').read_bytes())
    if kind != 0:
        raise ValueError('labels are grayscale coverage masks')
    return rows


def eyes(canvas, cx, cy, s, width, height, gap, look=(0.0, 0.0)):
    offset = (width + gap) / 2 * s
    for side in (-1, 1):
        canvas.capsule(cx + side * offset + look[0] * s, cy + look[1] * s, width * s, height * s, EYES)


def logo(density, mode=None):
    """Menu header, 256 x 160 dp: Taku's eyes over the product name or the mode switch.

    mode None is logo_image (no fastbootd); 'recovery' and 'fastboot' are logo_image_switch
    and fastbootd, which mark the active half of the switch.
    """
    s = DENSITIES[density]
    canvas = Canvas(round(256 * s), round(160 * s))
    eyes(canvas, 128 * s, 54 * s, s, 12, 24, 10)
    if mode is None:
        canvas.mask(label('title', density), 128 * s, 112 * s, PALETTE['primary'])
        return canvas
    canvas.rounded_rect(128 * s, 110 * s, 176 * s, 36 * s, 18 * s, PALETTE['control'])
    for key, side in (('recovery', -1), ('fastboot', 1)):
        cx = (128 + side * 44) * s
        active = key == mode
        if active:
            canvas.rounded_rect(cx, 110 * s, 84 * s, 28 * s, 14 * s, PALETTE['selected'])
        canvas.mask(label(key, density), cx, 110 * s, PALETTE['on-selected' if active else 'tertiary'])
    return canvas


RING, DOTS, TRAIL = 72, 30, 8


def ring_points(s, size):
    for index in range(DOTS):
        c, n = cos_sin(index / DOTS - 0.25)  # dot 0 at twelve o'clock, then clockwise
        yield index, size / 2 + RING * s * c, size / 2 + RING * s * n


def progress_frames(density):
    """200 x 200 dp: open eyes inside a dot ring; a brand dot orbits once a second, eyes follow."""
    s = DENSITIES[density]
    size = round(200 * s)
    ring = Canvas(size, size)
    points = list(ring_points(s, size))
    for _, x, y in points:
        ring.circle(x, y, 2.5 * s, PALETTE['dots'])
    for frame in range(FRAMES):
        canvas = ring.copy()
        for index, x, y in points:
            age = (frame - index) % DOTS
            if age < TRAIL:
                t = age / TRAIL
                canvas.erase((x - 3.5 * s, y - 3.5 * s, x + 3.5 * s, y + 3.5 * s))
                canvas.circle(x, y, (3.5 + (2.5 - 3.5) * t) * s, mix(PALETTE['brand'], PALETTE['dots'], t))
        c, n = cos_sin(frame / DOTS - 0.25)
        eyes(canvas, size / 2, size / 2, s, 16, 32, 13, look=(2.5 * c, 2.5 * n))
        yield f'loop{frame:05d}', canvas


def error_icon(density):
    """Shown for errors and "No command": closed eyes inside a still, red dot ring."""
    s = DENSITIES[density]
    size = round(200 * s)
    canvas = Canvas(size, size)
    for _, x, y in ring_points(s, size):
        canvas.circle(x, y, 2.5 * s, PALETTE['red'])
    offset = (16 + 13) / 2 * s
    for side in (-1, 1):
        canvas.closed_eye(size / 2 + side * offset, size / 2, 7.2 * s, 0.8 * s, EYES)
    return canvas


def back_icon(density, selected):
    """Back button left of the header: Taku's chevron-left glyph on a round control."""
    size = BACK_SIZES[density]
    canvas = Canvas(size, size)
    canvas.circle(size / 2, size / 2, size / 2, PALETTE['brand' if selected else 'control'])
    unit = size * 0.6 / 24
    origin = size / 2 - 12 * unit
    points = [(origin + x * unit, origin + y * unit) for x, y in ((14.9, 6.9), (9.2, 12.0), (14.9, 17.1))]
    canvas.stroke(points, 2 * unit, PALETTE['on-brand' if selected else 'primary'])
    return canvas


def progress_bar(density, filled):
    s = DENSITIES[density]
    canvas = Canvas(round(160 * s), round(4 * s))
    canvas.rounded_rect(80 * s, 2 * s, 160 * s, 4 * s, 2 * s, PALETTE['brand' if filled else 'control'])
    return canvas


def stage_marker(filled):
    canvas = Canvas(50, 50)
    canvas.circle(25, 25, 8, PALETTE['primary' if filled else 'dots'])
    return canvas


def canvases():
    """(upstream-relative path, Canvas) for every replaced recovery image."""
    for density in DENSITIES:
        folder = f'res-{density}/images/'
        drawn = {
            'logo_image': logo(density), 'logo_image_switch': logo(density, 'recovery'),
            'fastbootd': logo(density, 'fastboot'), 'icon_error': error_icon(density),
            'ic_back': back_icon(density, False), 'ic_back_sel': back_icon(density, True),
            'progress_empty': progress_bar(density, False), 'progress_fill': progress_bar(density, True),
            'stage_empty': stage_marker(False), 'stage_fill': stage_marker(True),
        }
        drawn.update(progress_frames(density))
        for name, canvas in sorted(drawn.items()):
            yield folder + name + '.png', canvas


def images():
    """Upstream-relative path -> PNG bytes."""
    return {name: png(canvas.rows()) for name, canvas in canvases()}


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--check', action='store_true', help='compare with the committed images')
    args = parser.parse_args()
    if args.check:
        committed = sorted(p.relative_to(OUTPUT).as_posix() for p in OUTPUT.rglob('*.png'))
        count = 0
        for name, canvas in canvases():
            count += 1
            width, height, kind, rows = decode((OUTPUT / name).read_bytes())
            if (width, height, kind, rows) != (canvas.width, canvas.height, 2, canvas.rows()):
                raise SystemExit('stale recovery image: ' + name)
        if len(committed) != count:
            raise SystemExit('recovery image set differs; run image/recovery/generate.py')
        print(f'{count} recovery images match')
        return
    rendered = images()
    for name, data in rendered.items():
        path = OUTPUT / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
    print(f'{len(rendered)} recovery images written to {OUTPUT.relative_to(ROOT)}')


if __name__ == '__main__':
    main()
