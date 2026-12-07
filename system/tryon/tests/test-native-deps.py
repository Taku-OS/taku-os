#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Dependency retries retain the locked-byte and offline boundaries."""
import hashlib
import importlib.util
import io
import json
import sys
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import urllib.error

SPEC = importlib.util.spec_from_file_location('native_deps', Path(__file__).resolve().parents[1] / 'app/prepare-native-deps.py')
deps = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(deps)


def error(code, headers=None):
    return urllib.error.HTTPError('https://repo.maven.apache.org/maven2/test.jar', code, 'test', headers or {}, None)


class PartialTransfer(io.BytesIO):
    def read(self, size=-1):
        if self.tell():
            raise TimeoutError('interrupted transfer')
        return super().read(2)


class NativeDependenciesTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.root = Path(self.folder.name)
        self.target = self.root / 'test.jar'
        self.data = b'valid test dependency'
        self.artifact = {'file': 'test.jar', 'url': 'https://repo.maven.apache.org/maven2/test.jar',
                         'bytes': len(self.data), 'sha256': hashlib.sha256(self.data).hexdigest()}

    def test_transient_http_recovery(self):
        for code in (429, 503):
            with self.subTest(code=code), patch.object(deps.urllib.request, 'urlopen', side_effect=[error(code), io.BytesIO(self.data)]) as request, patch.object(deps.time, 'sleep') as sleep:
                deps.fetch_verified(self.target, self.artifact)
                self.assertEqual(self.target.read_bytes(), self.data)
                self.assertEqual(request.call_count, 2)
                sleep.assert_called_once_with(2)
                self.assertEqual(list(self.root.iterdir()), [self.target])

    def test_partial_transfer_is_discarded_before_retry(self):
        with patch.object(deps.urllib.request, 'urlopen', side_effect=[PartialTransfer(self.data), io.BytesIO(self.data)]), patch.object(deps.time, 'sleep'):
            deps.fetch_verified(self.target, self.artifact)
        self.assertEqual(self.target.read_bytes(), self.data)
        self.assertEqual(list(self.root.iterdir()), [self.target])

    def test_exhaustion_has_bounded_retry_after_and_leaves_no_files(self):
        with patch.object(deps.urllib.request, 'urlopen', side_effect=error(429, {'Retry-After': '3600'})) as request, patch.object(deps.time, 'sleep') as sleep:
            with self.assertRaises(urllib.error.HTTPError):
                deps.fetch_verified(self.target, self.artifact)
        self.assertEqual(request.call_count, 6)
        self.assertEqual([call.args[0] for call in sleep.call_args_list], [60] * 5)
        self.assertEqual(list(self.root.iterdir()), [])

    def test_permanent_failure_is_not_retried(self):
        with patch.object(deps.urllib.request, 'urlopen', side_effect=error(404)) as request, patch.object(deps.time, 'sleep') as sleep:
            with self.assertRaises(urllib.error.HTTPError):
                deps.fetch_verified(self.target, self.artifact)
        self.assertEqual(request.call_count, 1)
        sleep.assert_not_called()
        self.assertEqual(list(self.root.iterdir()), [])

    def test_invalid_bytes_are_not_cached_or_retried(self):
        for data in (b'x' * len(self.data), self.data[:-1], self.data + b'oversize'):
            with self.subTest(data=data), patch.object(deps.urllib.request, 'urlopen', return_value=io.BytesIO(data)) as request, patch.object(deps.time, 'sleep') as sleep:
                with self.assertRaisesRegex(ValueError, 'differs from lock'):
                    deps.fetch_verified(self.target, self.artifact)
                self.assertEqual(request.call_count, 1)
                sleep.assert_not_called()
                self.assertEqual(list(self.root.iterdir()), [])

    def run_rtc_dependency_step(self):
        module = Path(__file__).resolve().parents[1]
        # Exercise the actual shell entry point's Python block without compiling Android code.
        source = (module / 'test-rtc-cleanup.sh').read_text().split("<<'PYDEPS'\n", 1)[1].split('\nPYDEPS', 1)[0]
        with patch.object(sys, 'argv', ['-', str(self.target), str(module / 'app/prepare-native-deps.py')]):
            exec(compile(source, 'rtc-dependency-step', 'exec'), {})

    def test_rtc_entry_retries_but_does_not_accept_unpinned_bytes(self):
        with patch.object(deps.urllib.request, 'urlopen', side_effect=[error(429), io.BytesIO(b'untrusted')]) as request, patch.object(deps.time, 'sleep') as sleep:
            with self.assertRaisesRegex(ValueError, 'differs from lock'):
                self.run_rtc_dependency_step()
            self.assertEqual(request.call_count, 2)
            sleep.assert_called_once_with(2)
        self.assertEqual(list(self.root.iterdir()), [])

    def test_rtc_entry_rejects_corrupt_cache_without_downloading(self):
        self.target.write_bytes(b'corrupt')
        with patch.object(deps.urllib.request, 'urlopen') as request:
            with self.assertRaisesRegex(ValueError, 'cached test dependency differs from pin'):
                self.run_rtc_dependency_step()
            request.assert_not_called()
        self.assertEqual(self.target.read_bytes(), b'corrupt')

    def test_offline_and_invalid_cache_never_fetch(self):
        (self.root / 'dependencies.lock.json').write_text(json.dumps({'artifacts': [self.artifact]}))
        output = self.root / 'output'
        with patch.object(deps, 'HERE', self.root), patch.object(deps.urllib.request, 'urlopen') as request:
            with self.assertRaisesRegex(ValueError, 'missing offline dependency'):
                deps.prepare(output)
            cached = output / 'downloads/test.jar'
            cached.parent.mkdir(parents=True)
            cached.write_bytes(b'bad')
            with self.assertRaisesRegex(ValueError, 'cached dependency differs'):
                deps.prepare(output, download=True)
            request.assert_not_called()
            self.assertEqual(cached.read_bytes(), b'bad')


if __name__ == '__main__':
    unittest.main()
