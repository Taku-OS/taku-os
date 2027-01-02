"""TLS fixture restricted to the prepared catalog and its immutable objects."""
from contextlib import ExitStack
import http.server
import os
import re
import ssl
import time


class Server(http.server.ThreadingHTTPServer):
    def __init__(self, port, routes, certificate, key, mode):
        self.mode = mode
        self.context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        self.context.minimum_version = ssl.TLSVersion.TLSv1_2
        self.context.load_cert_chain(certificate, key)
        with ExitStack() as stack:
            self.files = {}
            for target, path in routes.items():
                # Keep the inode open even if the directory is later replaced.
                fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
                stack.callback(os.close, fd)
                self.files[target] = (fd, os.fstat(fd).st_size)
            super().__init__(('127.0.0.1', port), Handler)
            self.stack = stack.pop_all()

    def finish_request(self, request, address):
        request.settimeout(15)
        try:
            with self.context.wrap_socket(request, server_side=True) as tls:
                super().finish_request(tls, address)
        except (ConnectionError, TimeoutError, ssl.SSLError):
            pass

    def server_close(self):
        super().server_close()
        if hasattr(self, 'stack'):
            self.stack.close()


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def log_message(self, *args):
        pass  # Never log headers or arbitrary request targets.

    def headers_for(self, status, length, content_range=None):
        self.close_connection = True
        self.send_response(status)
        self.send_header('Connection', 'close')
        self.send_header('Content-Length', str(length))
        self.send_header('Accept-Ranges', 'bytes')
        self.send_header('Cache-Control', 'no-store')
        if content_range:
            self.send_header('Content-Range', content_range)
        self.end_headers()

    def do_HEAD(self):
        self.do_GET()

    def do_GET(self):
        if self.requestline.split()[1] != self.path or self.path not in self.server.files:
            return self.headers_for(404, 0)
        fd, total = self.server.files[self.path]
        mode = self.server.mode
        if mode == 'unavailable':
            return self.headers_for(503, 0)
        # Android's downloader requests a single open-ended range after interruption.
        start, end = 0, total - 1
        ranges = self.headers.get_all('Range', [])
        if ranges:
            match = re.fullmatch(r'bytes=(\d{1,18})-(\d{0,18})', ranges[0])
            if len(ranges) != 1 or not match:
                return self.headers_for(416, 0, f'bytes */{total}')
            start = int(match[1])
            if match[2]:
                end = min(end, int(match[2]))
            if start > end:
                return self.headers_for(416, 0, f'bytes */{total}')
        length = end - start + 1
        self.headers_for(206 if ranges else 200, length,
                         f'bytes {start}-{end}/{total}' if ranges else None)
        if self.command == 'HEAD':
            return
        catalog = self.path.endswith('.json')
        if catalog and mode == 'bad-signature':
            envelope = os.pread(fd, total, 0)
            pos = envelope.index(b'"signature":"') + len(b'"signature":"')
            damaged = envelope[:pos] + (b'A' if envelope[pos] != 65 else b'B') + envelope[pos + 1:]
            return self.wfile.write(damaged[start:end + 1])
        stop = min(length - 1, 1024 * 1024) if not catalog and mode == 'drop' else length
        sent = 0
        while sent < stop:
            data = os.pread(fd, min(128 * 1024, stop - sent), start + sent)
            if not data:
                return
            if not catalog and mode == 'corrupt' and not sent:
                data = bytes([data[0] ^ 1]) + data[1:]
            self.wfile.write(data)
            sent += len(data)
            if not catalog and mode == 'slow':
                time.sleep(len(data) / (2 * 1024 * 1024))


def serve(port, routes, certificate, key, mode):
    with Server(port, routes, certificate, key, mode) as server:
        print(f'QA HTTPS on 127.0.0.1:{port}, {len(routes)} paths, mode {mode}. Ctrl+C stops it.', flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass
