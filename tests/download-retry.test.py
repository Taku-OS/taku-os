#!/usr/bin/env python3
"""Transient downloads recover; permanent errors and bad JAR inputs fail closed."""
import io
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
import urllib.error

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts'))
from download_retry import download, source


def http_error(code, headers=None):
    return urllib.error.HTTPError('https://example.invalid/input', code, 'test', headers or {}, None)


class MavenMirrorTest(unittest.TestCase):
    CENTRAL = 'https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar'

    def test_mirror_replaces_only_the_maven_central_prefix(self):
        with patch.dict('os.environ', {'TAKU_MAVEN_MIRROR': 'https://mirror.example/maven2/'}):
            self.assertEqual(source(self.CENTRAL), 'https://mirror.example/maven2/org/json/json/20240303/json-20240303.jar')
            other = 'https://android.googlesource.com/platform/build/+/x/key?format=TEXT'
            self.assertEqual(source(other), other)

    def test_no_mirror_keeps_the_pinned_url(self):
        with patch.dict('os.environ', {}, clear=True):
            self.assertEqual(source(self.CENTRAL), self.CENTRAL)

    def test_a_plain_http_mirror_is_refused(self):
        with patch.dict('os.environ', {'TAKU_MAVEN_MIRROR': 'http://mirror.example/maven2'}):
            with self.assertRaises(ValueError):
                source(self.CENTRAL)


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

    def test_bad_jar_bytes_after_retry_are_not_written(self):
        script = (ROOT / 'system/assistant/test-proactive-events-host.sh').read_text()
        fetch = script.split("<<'PY'\n", 1)[1].split('\nPY', 1)[0]
        with tempfile.TemporaryDirectory() as folder, \
                patch.object(sys, 'argv', ['-', str(Path(folder) / 'dependency.jar')]), \
                patch('urllib.request.urlopen', side_effect=[http_error(429), io.BytesIO(b'bad')]), \
                patch('download_retry.time.sleep'):
            with self.assertRaises(AssertionError):
                exec(compile(fetch, 'proactive-jar-download', 'exec'), {})
            self.assertEqual(list(Path(folder).iterdir()), [])


if __name__ == '__main__':
    unittest.main()
