# SPDX-License-Identifier: Apache-2.0
"""Check the on-device point data against the v0.6 dot motion rules."""
import json
from pathlib import Path
import unittest

ASSET = Path(__file__).resolve().parents[1] / 'res/raw/setup_dots.json'
GLYPHS = {glyph['id']: glyph for glyph in json.loads(ASSET.read_text())}


class SetupDotsTest(unittest.TestCase):
    def test_grids_and_end_times(self):
        for name, count, size, radius, duration, end in (
                ('signal', 90, 96, 2, 420, 900),
                ('restore', 58, 96, 2, 420, 940),
                ('fingerprint', 87, 96, 2, 280, 520),
                ('star', 57, 116, 3.625, 850, 1102)):
            with self.subTest(name=name):
                glyph = GLYPHS[name]
                self.assertEqual((glyph['size'], glyph['radius']), (size, radius))
                self.assertEqual(len(glyph['points']), count)
                self.assertEqual(len(glyph['delay']), count)
                self.assertEqual(max(glyph['delay']) + duration, end)
                for x, y in glyph['points']:
                    self.assertTrue(radius <= x <= size - radius and radius <= y <= size - radius)

    def test_signal_columns_rise_from_bottom(self):
        glyph = GLYPHS['signal']
        self.assertEqual(glyph['delay'], [85 * int(x // 20) + 10 * (83 - y) / 5 for x, y in glyph['points']])

    def test_restore_arcs_and_arrowheads(self):
        arc = [round(520 * i / 18) for i in range(19)]
        wing = [420 + 20 * i for i in range(5)]
        self.assertEqual(GLYPHS['restore']['delay'], (arc + wing + wing) * 2)

    def test_fingerprint_rows_scan_down(self):
        glyph = GLYPHS['fingerprint']
        self.assertEqual(glyph['delay'], [round(240 * (y - 3) / 5 / 18) for _, y in glyph['points']])

    def test_star_spreads_from_center(self):
        glyph = GLYPHS['star']
        self.assertEqual(glyph['delay'], [
            42 * (abs(x - 58) + abs(y - 58)) / 9.0625 for x, y in glyph['points']])


if __name__ == '__main__':
    unittest.main()
