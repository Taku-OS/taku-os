#!/usr/bin/env python3
"""Transient downloads recover; permanent errors and bad signing inputs fail closed."""
import base64
import io
from pathlib import Path
import runpy
import sys
import tempfile
import unittest
from unittest.mock import patch
import urllib.error

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts'))
from download_retry import download


def http_error(code, headers=None):
    return urllib.error.HTTPError('https://example.invalid/input', code, 'test', headers or {}, None)


class DownloadRetryTest(unittest.TestCase):
    def test_transient_http_errors_recover(self):
        for code in (429, 503):
            with self.subTest(code=code), patch('urllib.request.urlopen', side_effect=[
                http_error(code), io.BytesIO(b'pinned bytes')
            ]) as request, patch('download_retry.time.sleep') as sleep:
                self.assertEqual(download('https://example.invalid/input'), b'pinned bytes')
                self.assertEqual(request.call_count, 2)
                sleep.assert_called_once_with(1)

    def test_timeout_recovers(self):
        with patch('urllib.request.urlopen', side_effect=[TimeoutError(), io.BytesIO(b'ok')]), \
                patch('download_retry.time.sleep'):
            self.assertEqual(download('https://example.invalid/input'), b'ok')

    def test_permanent_http_error_not_retried(self):
        with patch('urllib.request.urlopen', side_effect=http_error(404)) as request, \
                patch('download_retry.time.sleep') as sleep:
            with self.assertRaises(urllib.error.HTTPError):
                download('https://example.invalid/input')
            self.assertEqual(request.call_count, 1)
            sleep.assert_not_called()

    def test_rate_limit_is_bounded_and_failure_propagates(self):
        with patch('urllib.request.urlopen', side_effect=http_error(429, {'Retry-After': '3600'})) as request, \
                patch('download_retry.time.sleep') as sleep:
            with self.assertRaises(urllib.error.HTTPError):
                download('https://example.invalid/input')
            self.assertEqual(request.call_count, 4)
            self.assertEqual([c.args[0] for c in sleep.call_args_list], [30, 30, 30])

    def test_bad_signing_bytes_after_retry_are_not_written(self):
        with tempfile.TemporaryDirectory() as folder, \
                patch.object(sys, 'argv', ['aosp-test-keys.py', folder]), \
                patch('urllib.request.urlopen', side_effect=[http_error(503), io.BytesIO(base64.b64encode(b'bad'))]), \
                patch('download_retry.time.sleep'):
            with self.assertRaisesRegex(SystemExit, 'integrity mismatch'):
                runpy.run_path(str(ROOT / 'scripts/aosp-test-keys.py'), run_name='__main__')
            self.assertEqual(list(Path(folder).iterdir()), [])


if __name__ == '__main__':
    unittest.main()
