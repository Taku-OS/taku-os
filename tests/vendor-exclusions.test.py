#!/usr/bin/env python3
"""The tokay product leaves out Pixel's Quick Share extension (MoseyApp), which crash-loops on Taku."""
import importlib.util
import json
import pathlib
import subprocess
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SCRIPT = ROOT / 'image/apply-vendor-exclusions.py'
spec = importlib.util.spec_from_file_location('vendor_exclusions', SCRIPT)
exclusions = importlib.util.module_from_spec(spec)
spec.loader.exec_module(exclusions)

VENDOR_MK = '''PRODUCT_COPY_FILES += \\
    vendor/google/tokay/proprietary/system_ext/etc/init/mosey.rc:$(TARGET_COPY_OUT_SYSTEM_EXT)/etc/init/mosey.rc

PRODUCT_PACKAGES += \\
    libmosey_daemon_ffi \\
    MaestroQSB \\
    MoseyApp \\
    MyVerizonServices \\
    mosey_server
'''


class VendorExclusionTests(unittest.TestCase):
    def run_script(self, text, *args):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            target = root / 'src' / exclusions.TARGET
            target.parent.mkdir(parents=True)
            target.write_text(text, encoding='utf-8')
            results = root / 'results'
            result = subprocess.run([sys.executable, str(SCRIPT), '--source-root', str(root / 'src'),
                                     '--results-dir', str(results), *args], capture_output=True, text=True)
            report = (results / exclusions.REPORT_NAME)
            return (result, target.read_text(encoding='utf-8'),
                    json.loads(report.read_text(encoding='utf-8')) if report.exists() else None)

    def test_removes_only_the_app_and_keeps_the_list_valid(self):
        result, patched, report = self.run_script(VENDOR_MK)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn('    MoseyApp \\', patched)
        self.assertIn('    MaestroQSB \\\n    MyVerizonServices \\\n', patched)
        self.assertIn('mosey_server', patched)
        self.assertIn('libmosey_daemon_ffi', patched)
        self.assertEqual(report['removedNow'], ['MoseyApp'])

    def test_is_idempotent(self):
        once, _ = exclusions.exclude(VENDOR_MK)
        result, patched, report = self.run_script(once)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(patched, once)
        self.assertEqual(report['removedNow'], [])

    def test_last_list_entry_is_refused_instead_of_joining_lines(self):
        text = 'PRODUCT_PACKAGES += \\\n    MaestroQSB \\\n    MoseyApp\n\nPRODUCT_COPY_FILES += a:b\n'
        result, patched, _ = self.run_script(text)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(patched, text)

    def test_verify_only_rejects_unpatched_makefile_without_modifying_it(self):
        result, patched, report = self.run_script(VENDOR_MK, '--verify-only')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('MoseyApp', result.stderr)
        self.assertEqual(patched, VENDOR_MK)
        self.assertIsNone(report)

    def test_verify_only_accepts_patched_makefile_without_writing_report(self):
        once, _ = exclusions.exclude(VENDOR_MK)
        result, patched, report = self.run_script(once, '--verify-only')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(patched, once)
        self.assertIsNone(report)

    def test_build_runs_it_and_artifact_check_rejects_the_app(self):
        build = (ROOT / 'image/devices/tokay/build.sh').read_text(encoding='utf-8')
        integrate = build.split('integrate_taku() {', 1)[1].split('\n}\n', 1)[0]
        self.assertIn('python3 /taku/image/apply-vendor-exclusions.py --source-root /src --results-dir /results', integrate)
        resume = build.split('phase resume-check', 1)[1].split('\nelse\n', 1)[0]
        self.assertIn('python3 /taku/image/apply-vendor-exclusions.py --source-root /src --results-dir /results --verify-only', resume)
        verify = (ROOT / 'image/devices/tokay/verify-device-artifacts.py').read_text(encoding='utf-8')
        self.assertIn("n.startswith('SYSTEM_EXT/priv-app/MoseyApp/')", verify)


if __name__ == '__main__':
    unittest.main()
