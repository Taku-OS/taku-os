# SPDX-License-Identifier: Apache-2.0
"""Taku recovery branding: real pinned patch, palette, images and integration. No device or network."""
import hashlib
import json
from pathlib import Path
import re
import runpy
import shutil
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = 'image/apply-recovery-branding.py'
FIXTURES = ROOT / 'tests/fixtures/recovery-branding'
LAYER = runpy.run_path(str(ROOT / SCRIPT))
GENERATOR = runpy.run_path(str(ROOT / 'image/recovery/generate.py'))


def sha(data):
    return hashlib.sha256(data).hexdigest()


def patched_sources(temp):
    manifest, patch, _ = LAYER['load_contract']()
    for name in LAYER['SOURCES']:
        (temp / name).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(FIXTURES / name, temp / name)
    subprocess.run(['git', 'apply', '--no-index', '--whitespace=error'], cwd=temp, input=patch, check=True)
    return manifest, {name: (temp / name).read_text() for name in LAYER['SOURCES']}


class RecoveryBrandingTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.temp = Path(tmp.name).resolve()

    def test_registered_and_pinned_to_platform_manifest(self):
        self.assertEqual(runpy.run_path(str(ROOT / 'image/core/integrate.py'))['PATCHES'].count(Path(SCRIPT).name), 1)
        manifest, _, images = LAYER['load_contract']()
        project, = ET.parse(ROOT / 'image/manifests/platform.xml').findall('project[@path="bootable/recovery"]')
        self.assertEqual(project.get('name'), 'LineageOS/android_bootable_recovery')
        self.assertEqual(manifest['revision'], project.get('revision'))
        self.assertEqual(len(images), 200)
        self.assertIn("'image/recovery/manifest.json'", (ROOT / 'image/check-incremental.py').read_text())
        self.assertIn("'recovery-branding-integration.json'", (ROOT / 'scripts/pixel9-image.py').read_text())

    def test_real_patch_round_trips_on_pinned_upstream_sources(self):
        manifest, patch, _ = LAYER['load_contract']()
        for item in manifest['files']:
            self.assertEqual(sha((FIXTURES / item['path']).read_bytes()), item['beforeSha256'], item['path'])
        LAYER['check_patch'](FIXTURES, manifest['files'], patch)
        _, texts = patched_sources(self.temp)
        for item in manifest['files']:
            self.assertEqual(sha(texts[item['path']].encode()), item['afterSha256'], item['path'])

    def test_ui_only_and_trust_store_untouched(self):
        manifest, patch, _ = LAYER['load_contract']()
        paths = [item['path'] for item in manifest['files'] + manifest['images']]
        self.assertTrue(all(p.startswith(('res-', 'recovery_ui/')) or p == 'recovery.cpp' for p in paths))
        edits = [line[1:] for line in patch.decode().splitlines()
                 if line.startswith(('+', '-')) and not line.startswith(('+++ ', '--- '))]
        for forbidden in ('otacerts', 'verify', 'Verify', 'Install', 'Wipe', 'KEY_', 'ShowMenu', 'abort', 'Device::'):
            self.assertFalse([line for line in edits if forbidden in line], forbidden)
        # recovery.cpp only changes how the title line is built.
        _, texts = patched_sources(self.temp)
        original = (FIXTURES / 'recovery.cpp').read_text()
        self.assertEqual(original.count('\n') + 1, texts['recovery.cpp'].count('\n'))
        self.assertIn('"ro.taku.product.version"', texts['recovery.cpp'])

    def test_no_lineage_branding_left_in_owned_sources_and_labels(self):
        _, texts = patched_sources(self.temp)
        for name, text in texts.items():
            for literal in re.findall(r'"(?:[^"\\\n]|\\.)*"', text):
                if 'lineage' in literal.lower():
                    # Only the build-date property may still be read; it is never shown as text.
                    self.assertEqual(literal, '"ro.lineage.version"', name)
            visible_comments = [line for line in text.splitlines()
                                if 'lineage' in line.lower() and 'Copyright' not in line
                                and 'lineage_logo_' not in line and 'ro.lineage.version' not in line
                                and 'LINEAGE_VERSION_APPEND_TIME_OF_DAY' not in line]
            self.assertEqual(visible_comments, [], name)
        self.assertNotIn('ro.lineage.build.version', texts['recovery.cpp'])
        for name, text in texts.items():  # license headers are kept as they were
            original = (FIXTURES / name).read_text()
            self.assertEqual(text.split('*/', 1)[0], original.split('*/', 1)[0], name)
        for text, _, _ in GENERATOR['LABELS'].values():
            self.assertNotIn('lineage', text.lower())
        self.assertEqual(GENERATOR['LABELS']['title'][0], 'Taku Recovery')

    def test_ui_palette_is_the_dark_token_set(self):
        _, texts = patched_sources(self.temp)
        source = texts['recovery_ui/screen_ui.cpp']
        token, background = GENERATOR['token'], GENERATOR['BACKGROUND']
        tagged = re.findall(r'gr_color\(0x(\w\w), 0x(\w\w), 0x(\w\w), 255\);  // ([\w.-]+)', source)
        self.assertGreaterEqual(len(tagged), 12)
        for *rgb, role in tagged:
            self.assertEqual(tuple(int(v, 16) for v in rgb), token('color.' + role), role)
        helper = source[source.index('static void SetTakuBackground() {'):]
        self.assertIn('gr_color(0x%02x, 0x%02x, 0x%02x, 255);' % background, helper[:120])
        self.assertEqual(source.count('SetTakuBackground();'), 5)
        set_color = source[source.index('void ScreenRecoveryUI::SetColor'):]
        set_color = set_color[:set_color.index('\n}\n')]
        self.assertNotIn('fastbootd_logo_enabled_', set_color)
        for lineage in ('0x7c, 0x4d, 0xff', '0xf8, 0x90, 0xff', '0, 156, 100', '0xe6, 0x51, 0x00', '0xfd, 0xd8'):
            self.assertNotIn(lineage, source)

    def test_images_are_minui_loadable_opaque_and_reproducible(self):
        _, _, images = LAYER['load_contract']()
        sizes = {'logo_image': (256, 160), 'logo_image_switch': (256, 160), 'fastbootd': (256, 160),
                 'icon_error': (200, 200), 'progress_empty': (160, 4), 'progress_fill': (160, 4)}
        rendered = dict(GENERATOR['canvases']())
        self.assertEqual(sorted(rendered), sorted(images))
        for name, data in images.items():
            width, height, kind, rows = GENERATOR['decode'](data)
            density, image = re.fullmatch(r'res-(\w+)/images/(\w+)\.png', name).groups()
            s = GENERATOR['DENSITIES'][density]
            if image.startswith('loop'):
                expected = (round(200 * s),) * 2
            elif image.startswith('stage_'):
                expected = (50, 50)
            elif image.startswith('ic_back'):
                expected = (GENERATOR['BACK_SIZES'][density],) * 2
            else:
                expected = tuple(round(v * s) for v in sizes[image])
            self.assertEqual((width, height, kind), (*expected, 2), name)
            if not image.startswith(('progress', 'ic_back')):
                self.assertEqual(rows[0][:3], bytes(GENERATOR['BACKGROUND']), name)
            canvas = rendered[name]
            self.assertEqual(rows, canvas.rows(), 'stale image, run image/recovery/generate.py: ' + name)
        for label in (ROOT / 'image/recovery/labels').iterdir():
            self.assertEqual(GENERATOR['decode'](label.read_bytes())[2], 0, label.name)
        # Every progress frame differs, so the brand dot visibly moves.
        frames = [images[f'res-xxhdpi/images/loop{f:05d}.png'] for f in range(30)]
        self.assertEqual(len(set(map(lambda f: tuple(GENERATOR['decode'](f)[3]), frames[:3]))), 3)


class RecoveryIntegrationTest(unittest.TestCase):
    """Apply into a throwaway git checkout. Image preimages are placeholders with rewritten pins."""

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        for name in (SCRIPT, 'image/manifests/platform.xml'):
            (self.root / name).parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(ROOT / name, self.root / name)
        shutil.copytree(ROOT / 'image/recovery', self.root / 'image/recovery')
        manifest_path = self.root / 'image/recovery/manifest.json'
        manifest = json.loads(manifest_path.read_text())
        self.repo = self.root / 'src/bootable/recovery'
        for name in LAYER['SOURCES']:
            (self.repo / name).parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(FIXTURES / name, self.repo / name)
        for item in manifest['images']:
            placeholder = ('upstream ' + item['path']).encode()
            item['beforeSha256'] = sha(placeholder)
            (self.repo / item['path']).parent.mkdir(parents=True, exist_ok=True)
            (self.repo / item['path']).write_bytes(placeholder)
        manifest_path.write_text(json.dumps(manifest, indent=2) + '\n')
        self.manifest = manifest
        git = ['git', '-C', str(self.repo), '-c', 'user.name=t', '-c', 'user.email=t@t', '-c', 'commit.gpgsign=false']
        subprocess.run(git[:3] + ['init', '-q'], check=True)
        subprocess.run(git + ['add', '-A'], check=True)
        subprocess.run(git + ['commit', '-qm', 'upstream'], check=True)
        self.layer = runpy.run_path(str(self.root / SCRIPT))
        self.apply = self.layer['apply']
        real = self.apply.__globals__['git']
        self.revision = self.layer['REVISION']

        def fake(repo, *args, input=None):
            if args == ('rev-parse', 'HEAD'):
                return (self.revision + '\n').encode()
            return real(repo, *args, input=input)
        self.apply.__globals__['git'] = fake
        self.results = self.root / 'results'

    def snapshot(self):
        return {p: (p.stat().st_mtime_ns, p.read_bytes()) for p in self.repo.rglob('*')
                if p.is_file() and '.git' not in p.parts}

    def test_verify_only_apply_and_idempotent_repeat(self):
        before = self.snapshot()
        with self.assertRaisesRegex(ValueError, 'not integrated'):
            self.apply(self.root / 'src', self.results, verify_only=True)
        self.assertEqual(before, self.snapshot())
        report = json.loads(self.apply(self.root / 'src', self.results).read_text())
        self.assertEqual((report['imagesVerified'], report['deviceVerified']), (200, False))
        for item in self.manifest['files'] + self.manifest['images']:
            self.assertEqual(sha((self.repo / item['path']).read_bytes()), item['afterSha256'])
        after = self.snapshot()
        self.apply(self.root / 'src', self.results)
        self.apply(self.root / 'src', self.results, verify_only=True)
        self.assertEqual(after, self.snapshot())
        self.assertFalse(list(self.repo.rglob('.*.taku')))

    def test_partial_drift_symlink_and_pin_are_rejected_without_writes(self):
        self.apply(self.root / 'src', self.results)
        image = self.repo / self.manifest['images'][7]['path']
        image.write_bytes(('upstream ' + self.manifest['images'][7]['path']).encode())
        with self.assertRaisesRegex(ValueError, 'partial integration'):
            self.apply(self.root / 'src', self.results)
        image.write_bytes(b'local')
        with self.assertRaisesRegex(ValueError, 'local edit'):
            self.apply(self.root / 'src', self.results)
        self.assertEqual(image.read_bytes(), b'local')
        image.unlink()
        image.symlink_to(self.root / 'outside.png')
        with self.assertRaisesRegex(ValueError, 'symlink'):
            self.apply(self.root / 'src', self.results)
        self.assertFalse((self.root / 'outside.png').exists())
        self.revision = '0' * 40
        with self.assertRaisesRegex(ValueError, 'HEAD differs'):
            self.apply(self.root / 'src', self.results)
        (self.root / 'image/manifests/platform.xml').write_text('<manifest/>')
        with self.assertRaisesRegex(ValueError, 'platform pin'):
            self.apply(self.root / 'src', self.results)

    def test_committed_asset_drift_is_rejected(self):
        asset = self.root / 'image/recovery/res' / self.manifest['images'][0]['path']
        asset.write_bytes(asset.read_bytes() + b'x')
        with self.assertRaisesRegex(ValueError, 'generated image drift'):
            self.apply(self.root / 'src', self.results)
        self.assertEqual(sha((self.repo / 'recovery.cpp').read_bytes()), self.manifest['files'][0]['beforeSha256'])


if __name__ == '__main__':
    unittest.main()
