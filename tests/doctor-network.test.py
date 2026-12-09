#!/usr/bin/env python3
"""doctor --rom --network must catch a published asset whose size differs from the lock."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
from pathlib import Path
import threading
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / 'scripts/doctor.py'
spec = importlib.util.spec_from_file_location('doctor', SCRIPT)
doctor = importlib.util.module_from_spec(spec)
spec.loader.exec_module(doctor)

BODY = b'x' * 1000


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path == '/missing':
            self.send_error(404)
            return
        if self.path == '/no-range':
            self.send_response(200)
            self.send_header('Content-Length', str(len(BODY)))
            self.end_headers()
            self.wfile.write(BODY)
            return
        self.send_response(206)
        self.send_header('Content-Range', 'bytes 0-0/' + str(len(BODY)))
        self.send_header('Content-Length', '1')
        self.end_headers()
        self.wfile.write(BODY[:1])

    def log_message(self, *args):
        pass


class DoctorNetworkTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()
        cls.base = 'http://127.0.0.1:' + str(cls.server.server_address[1])

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()

    def probe(self, path, size):
        return doctor.probe_asset({'url': self.base + path, 'bytes': size})

    def test_matching_size_passes(self):
        ok, hint = self.probe('/asset', len(BODY))
        self.assertTrue(ok, hint)
        self.assertIn('size matches the lock', hint)

    def test_truncated_asset_fails(self):
        ok, hint = self.probe('/asset', len(BODY) + 500)
        self.assertFalse(ok)
        self.assertIn('truncated or was replaced', hint)
        self.assertIn('Do not edit the lock', hint)

    def test_full_response_without_range_support_is_size_checked(self):
        self.assertTrue(self.probe('/no-range', len(BODY))[0])
        self.assertFalse(self.probe('/no-range', len(BODY) - 1)[0])

    def test_http_error_fails(self):
        ok, hint = self.probe('/missing', len(BODY))
        self.assertFalse(ok)
        self.assertIn('HTTP 404', hint)


if __name__ == '__main__':
    unittest.main()
