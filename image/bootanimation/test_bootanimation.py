# SPDX-License-Identifier: Apache-2.0
"""Validate the exact boot archive that the product installs, without a device."""
import io
from pathlib import Path
import struct
import tempfile
import unittest
import zipfile
import zlib

import generate
import invalidate


class BootAnimationTest(unittest.TestCase):
    def pixels(self, png):
        # Compare RGB data across zlib versions. The generator uses a single
        # IDAT, unfiltered scanlines and no ancillary chunks.
        self.assertEqual(png[:8], b'\x89PNG\r\n\x1a\n')
        pos = 8
        chunks = {}
        for kind in (b'IHDR', b'IDAT', b'IEND'):
            size, name = struct.unpack_from('>I4s', png, pos)
            self.assertEqual(name, kind)
            pos += 8
            data = png[pos:pos + size]
            chunks[kind] = data
            pos += size
            self.assertEqual(struct.unpack_from('>I', png, pos)[0], zlib.crc32(name + data))
            pos += 4
        self.assertEqual(pos, len(png))
        self.assertEqual(struct.unpack('>IIBBBBB', chunks[b'IHDR']), (180, 20, 8, 2, 0, 0, 0))
        raw = zlib.decompress(chunks[b'IDAT'])
        stride = 1 + 180 * 3
        self.assertEqual(len(raw), 20 * stride)
        self.assertEqual(raw[::stride], bytes(20))
        return [raw[i + 1:i + stride] for i in range(0, len(raw), stride)]

    def test_archive_and_handoff(self):
        rendered = io.BytesIO()
        generate.build(rendered)
        with zipfile.ZipFile(rendered) as rebuilt, zipfile.ZipFile(generate.HERE / 'bootanimation.zip') as product:
            self.assertEqual(product.namelist(), rebuilt.namelist())
            self.assertEqual(product.read('desc.txt'), b'400 400 60\nc 1 0 part0 #0C0C0E\np 0 0 part1 #0C0C0E\n')
            self.assertEqual(len(product.namelist()), 76)  # 73 frames, two trims and the descriptor.
            self.assertTrue(all(f.compress_type == zipfile.ZIP_STORED for f in product.infolist()))
            for name in ('desc.txt', 'part0/trim.txt', 'part1/trim.txt'):
                self.assertEqual(product.read(name), rebuilt.read(name))
            brightness = []
            for part, count in [('part0', 72), ('part1', 1)]:
                self.assertEqual(product.read(part + '/trim.txt'), b'180x20+110+190\n' * count)
                for n in range(count):
                    path = f'{part}/{n:03d}.png'
                    rows = self.pixels(product.read(path))
                    self.assertEqual(rows, self.pixels(rebuilt.read(path)), path)
                    brightness.append(rows[10][32 * 3])
            self.assertEqual(brightness, sorted(brightness))
            self.assertEqual(brightness[0], 12)
            self.assertEqual(product.read('part0/071.png'), product.read('part1/000.png'))

        # W01 starts with two symmetric 56.7 × 12.6 px closed eyes. Include
        # the partial edge pixels when checking their horizontal extent.
        self.assertEqual(rows[0], bytes.fromhex('0C0C0E') * 180)
        self.assertEqual(rows[10][32 * 3:33 * 3], bytes.fromhex('FFF7EC'))
        self.assertEqual(rows, rows[::-1])
        self.assertEqual(rows[10][::3], rows[10][::3][::-1])
        self.assertEqual([x for x, r in enumerate(rows[10][::3]) if r > 12],
                         [*range(3, 61), *range(119, 177)])
        self.assertEqual([y for y, row in enumerate(rows) if row[32 * 3] > 12], list(range(3, 17)))


class IncrementalBootAnimationTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        self.expected = (generate.HERE / 'bootanimation.zip').read_bytes()
        source = self.root / 'vendor/taku/image/bootanimation/bootanimation.zip'
        source.parent.mkdir(parents=True)
        source.write_bytes(self.expected)
        intermediates = self.root / 'out/soong/.intermediates/vendor/lineage/bootanimation'
        self.generated = intermediates / 'gen-bootanimation.zip/gen/bootanimation.zip'
        self.prebuilt = intermediates / 'bootanimation.zip/android_common/bootanimation.zip'
        self.unrelated = intermediates / 'unrelated/android_common/bootanimation.zip'

    def write(self, path, data):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)

    def test_fresh_build(self):
        self.assertEqual(invalidate.invalidate(self.root), [])

    def test_stale_outputs_are_regenerated_selectively(self):
        self.write(self.generated, b'old genrule output')
        self.write(self.prebuilt, b'old prebuilt output')
        self.write(self.unrelated, b'other module')
        self.assertCountEqual(invalidate.invalidate(self.root), [self.generated, self.prebuilt])
        self.assertFalse(self.generated.exists())
        self.assertFalse(self.prebuilt.exists())
        self.assertEqual(self.unrelated.read_bytes(), b'other module')
        self.assertEqual(invalidate.invalidate(self.root), [])

    def test_matching_outputs_are_preserved(self):
        self.write(self.generated, self.expected)
        self.write(self.prebuilt, self.expected)
        self.assertEqual(invalidate.invalidate(self.root), [])
        self.assertEqual(self.generated.read_bytes(), self.expected)
        self.assertEqual(self.prebuilt.read_bytes(), self.expected)

        self.write(self.prebuilt, b'old prebuilt output')
        self.assertEqual(invalidate.invalidate(self.root), [self.prebuilt])
        self.assertEqual(self.generated.read_bytes(), self.expected)

    def test_symlink_is_not_removed(self):
        self.write(self.unrelated, b'other module')
        self.generated.parent.mkdir(parents=True)
        self.generated.symlink_to(self.unrelated)
        with self.assertRaisesRegex(ValueError, 'Unexpected boot animation intermediate'):
            invalidate.invalidate(self.root)
        self.assertTrue(self.generated.is_symlink())
        self.assertEqual(self.unrelated.read_bytes(), b'other module')

    def test_full_builds_invalidate_before_compiling(self):
        image = generate.HERE.parent
        command = 'python3 /taku/image/bootanimation/invalidate.py --source-root /src'
        for script, compile_command in (
            ('devices/emu64a/build.sh', 'droid apksigner'),
            ('devices/tokay/build.sh', 'target-files-package bacon'),
            ('gsi/build.sh', 'droid checkvintf simg2img debugfs'),
        ):
            with self.subTest(script=script):
                build = (image / script).read_text()
                self.assertLess(build.index(command), build.index(compile_command))


if __name__ == '__main__':
    unittest.main()
