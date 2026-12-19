#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""A local-network 3D printer simulator speaking Moonraker or OctoPrint over HTTP (Python 3 stdlib only).

It stands in for a real printer when testing Taku's lan_printer tools on a computer or VM. Files are kept
in memory, prints advance in real time, and /_sim/* lets a test read counters or change the printer's
state from outside (as someone at the printer would). It prints "LISTENING <port>" once it accepts
connections.
"""
import argparse
import hashlib
import json
import re
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, unquote, urlsplit

GCODE = ('.gcode', '.gco', '.g')
# Controls for how the next print start or cancel is answered after the printer applied it (see answer_write).
WRITE_REPLIES = {'drop_write_reply': 'drop', 'corrupt_write_reply': 'corrupt', 'oversize_write_reply': 'oversize',
                 'http_5xx_write_reply': 'http_5xx', 'bare_value_write_reply': 'bare_value',
                 'bare_key_write_reply': 'bare_key', 'invalid_utf8_write_reply': 'invalid_utf8'}
# 200 answers that are not one strict JSON object, though a lenient parser or decoder would take them for one.
GARBLED_WRITE_REPLIES = {'corrupt': b'{"result": "ok"', 'bare_value': b'{"result":bad}', 'bare_key': b'{result:ok}',
                         'invalid_utf8': b'{"result":"ok\xff"}'}
# The raw request counter each write endpoint's requests count in, whether applied, refused or not.
RAW_COUNTERS = ('upload_requests', 'start_requests', 'cancel_requests')


class Printer:
    """Printer state shared by all request threads; every access holds `lock`."""

    def __init__(self, args):
        self.args = args
        self.lock = threading.Lock()
        self.files = {}
        self.job = None
        self.history = []
        self.state = 'standby'
        self.klippy = 'ready'
        self.connected = True
        self.job_origin_hidden = False
        self.write_reply = None
        self.refuse_write = None
        self.replace_armed = False
        self.replace_grows = False
        self.replace_target = None
        self.job_reply_delay = 0.0
        self.download_stall = None
        self.starts = self.cancels = self.uploads = 0
        self.http_requests = 0
        self.raw = dict.fromkeys(RAW_COUNTERS, 0)
        self.redirect_pending = args.redirect_once

    def advance(self):
        """A running print completes once it has printed for --print-seconds."""
        job = self.job
        if job and self.state == 'printing' and time.monotonic() - job['resumed'] + job['printed'] >= self.args.print_seconds:
            self.finish('complete')

    def finish(self, outcome):
        job = self.job
        if job:
            job['printed'] = self.print_time()
            job['status'] = 'completed' if outcome == 'complete' else 'cancelled'
            job['end_time'] = time.time()
        self.state = outcome if self.args.mode == 'moonraker' else 'standby'
        self.job = None

    def print_time(self):
        job = self.job
        if not job:
            return 0
        running = time.monotonic() - job['resumed'] if self.state == 'printing' else 0
        return job['printed'] + running

    def start(self, name, by_api=True):
        """Starts a print: through the API, or (by_api False) at the printer itself."""
        stored = self.files[name]
        self.job = {
            'job_id': '%06X' % (len(self.history) + 1), 'filename': name, 'status': 'in_progress',
            'start_time': time.time(), 'end_time': None, 'printed': 0.0, 'resumed': time.monotonic(),
            'size': stored['size'], 'date': stored['date'],
        }
        self.history.insert(0, self.job)
        self.state = 'printing'
        if by_api:
            self.starts += 1

    def store(self, name, data):
        if self.args.corrupt_upload and data:
            data = bytes([data[0] ^ 0xFF]) + data[1:]
        self.files[name] = stored_file(data)
        self.uploads += 1
        return self.files[name]

    def uploaded(self, name):
        """A successful upload of `name`: replace_on_next_state now applies to this file."""
        if self.replace_armed:
            self.replace_armed, self.replace_target = False, name

    def state_read(self):
        """A printer state query arrived: the file armed by replace_on_next_state is now replaced at the printer,
        by content of the same length (one visible byte changed) or, with grow, by a longer one."""
        name, self.replace_target = self.replace_target, None
        if name in self.files:
            data = self.files[name]['data']
            if self.replace_grows:
                data += b'G1 X1 ; replaced at the printer\n'
            else:
                changed = next(i for i, byte in enumerate(data) if 0x21 <= byte <= 0x7E)
                data = data[:changed] + (b'X' if data[changed] != ord('X') else b'Y') + data[changed + 1:]
            date = self.files[name]['date']
            self.files[name] = stored_file(data)
            self.files[name]['date'] = date

    def snapshot(self):
        return {
            'mode': self.args.mode, 'state': self.state, 'klippy': self.klippy, 'connected': self.connected,
            'starts': self.starts, 'cancels': self.cancels, 'uploads': self.uploads,
            'http_requests': self.http_requests, **self.raw,
            'job': None if not self.job else {k: self.job[k] for k in ('job_id', 'filename', 'start_time')},
            'files': {name: {k: f[k] for k in ('size', 'sha256', 'sha1')} for name, f in self.files.items()},
        }


def stored_file(data):
    return {'data': data, 'size': len(data), 'sha256': hashlib.sha256(data).hexdigest(),
            'sha1': hashlib.sha1(data).hexdigest(), 'date': int(time.time())}


def multipart(body, content_type):
    match = re.search(r'boundary="?([^";]+)"?', content_type or '')
    if not match:
        raise ValueError('multipart boundary missing')
    delimiter = b'--' + match.group(1).encode('ascii')
    fields, files = {}, {}
    for part in body.split(delimiter)[1:]:
        if part.startswith(b'--'):
            break
        part = part[2:] if part.startswith(b'\r\n') else part
        head, _, data = part.partition(b'\r\n\r\n')
        data = data[:-2] if data.endswith(b'\r\n') else data
        disposition = next((line for line in head.decode('utf-8').split('\r\n')
                            if line.lower().startswith('content-disposition:')), '')
        name = re.search(r'\bname="([^"]*)"', disposition)
        filename = re.search(r'\bfilename="([^"]*)"', disposition)
        if not name:
            raise ValueError('multipart part without a name')
        if filename:
            files[name.group(1)] = (filename.group(1), data)
        else:
            fields[name.group(1)] = data.decode('utf-8')
    return fields, files


class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    printer: Printer = None

    def log_message(self, fmt, *args):
        if self.printer.args.verbose:
            sys.stderr.write('printer-sim: ' + (fmt % args) + '\n')

    # ---- plumbing

    def reply(self, status, body=None):
        data = b'' if body is None else json.dumps(body).encode('utf-8')
        self.send_response(status)
        if body is not None:
            self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(data)))
        # A refused request may leave its body unread: never reuse the connection.
        self.send_header('Connection', 'close')
        self.close_connection = True
        self.end_headers()
        self.wfile.write(data)

    def reply_bytes(self, status, data, content_type):
        self.send_response(status)
        self.send_header('Content-Type', content_type)
        self.send_header('Content-Length', str(len(data)))
        self.send_header('Connection', 'close')
        self.close_connection = True
        self.end_headers()
        self.wfile.write(data)

    def refused_write(self):
        """Answers the next print start or cancel with refuse_next_write's status and a text body, without applying it."""
        printer = self.printer
        with printer.lock:
            status, printer.refuse_write = printer.refuse_write, None
        if status is None:
            return False
        self.body()
        self.reply_bytes(status, b'Refused by the printer simulator', 'text/plain')
        return True

    def answer_write(self, status, body=None):
        """Answers a print start or cancel the printer already applied: after --start-delay, or as the one
        write_reply control set asks (no HTTP answer, a broken or oversized 200, or a 502 page)."""
        printer = self.printer
        with printer.lock:
            mode, printer.write_reply = printer.write_reply, None
        if mode == 'drop':
            self.close_connection = True
            return
        time.sleep(printer.args.start_delay)
        if mode in GARBLED_WRITE_REPLIES:
            return self.reply_bytes(200, GARBLED_WRITE_REPLIES[mode], 'application/json')
        if mode == 'oversize':
            return self.reply_bytes(200, json.dumps({'result': 'ok', 'pad': 'x' * (300 * 1024)}).encode('ascii'), 'application/json')
        if mode == 'http_5xx':
            return self.reply_bytes(502, b'<html><body><h1>502 Bad Gateway</h1></body></html>', 'text/html')
        self.reply(status, body)

    def serve_download(self, name, not_found):
        """Serves a stored file as the real interfaces do. stall_next_download holds this answer back once:
        before its headers, or (phase body) `lead` seconds after them, after its first half."""
        printer = self.printer
        with printer.lock:
            stored = printer.files.get(name)
            stall, printer.download_stall = printer.download_stall, None
        if not stored:
            return not_found()
        data = stored['data']
        try:
            if stall and stall['phase'] == 'headers':
                time.sleep(stall['seconds'])
            self.send_response(200)
            self.send_header('Content-Type', 'application/octet-stream')
            self.send_header('Content-Length', str(len(data)))
            self.send_header('Connection', 'close')
            self.close_connection = True
            self.end_headers()
            if stall and stall['phase'] == 'body':
                time.sleep(stall['lead'])
                self.wfile.write(data[:len(data) // 2])
                self.wfile.flush()
                time.sleep(stall['seconds'])
                data = data[len(data) // 2:]
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError):
            pass  # The client gave up while the answer was held back.

    def moonraker_error(self, status, message):
        self.reply(status, {'error': {'code': status, 'message': message}})

    def body(self):
        length = int(self.headers.get('Content-Length') or 0)
        return self.rfile.read(length) if length else b''

    def discard_body(self):
        # A client may still be streaming the multipart upload. Closing with unread
        # bytes can reset the socket before the client receives the refusal.
        length = self.headers.get('Content-Length', '')
        if not re.fullmatch(r'[0-9]{1,10}', length):
            return
        remaining = int(length)
        self.connection.settimeout(5)
        try:
            while remaining:
                chunk = self.rfile.read(min(remaining, 65536))
                if not chunk:
                    break
                remaining -= len(chunk)
        except (TimeoutError, ConnectionResetError):
            return

    def json_body(self):
        raw = self.body()
        return json.loads(raw) if raw else {}

    def handle_any(self, method):
        url = urlsplit(self.path)
        path, query = unquote(url.path), parse_qs(url.query, keep_blank_values=True)
        printer = self.printer
        if path.startswith('/_sim/'):
            return self.control(method, path)
        routes = MOONRAKER if printer.args.mode == 'moonraker' else OCTOPRINT
        route = next(((action, match.groups(), counter) for route_method, pattern, action, counter in routes
                      if route_method == method and (match := re.fullmatch(pattern, path))), None)
        # Counted on arrival, before a redirect or a missing key refuses it.
        with printer.lock:
            printer.http_requests += 1
            if route and route[2]:
                printer.raw[route[2]] += 1
            redirect, printer.redirect_pending = printer.redirect_pending, False
        if redirect:
            self.discard_body()
            self.send_response(302)
            self.send_header('Location', 'http://198.51.100.7/elsewhere')
            self.send_header('Content-Length', '0')
            self.send_header('Connection', 'close')
            self.close_connection = True
            self.end_headers()
            return None
        key = printer.args.api_key
        if key and self.headers.get('X-Api-Key') != key:
            self.discard_body()
            return self.reply(401 if printer.args.mode == 'moonraker' else 403, {'error': 'Unauthorized'})
        if not route:
            self.discard_body()
            return self.reply(404, {'error': 'Not found'})
        action, groups, _ = route
        return action(self, query, *groups)

    def do_GET(self):
        self.handle_any('GET')

    def do_POST(self):
        self.handle_any('POST')

    def control(self, method, path):
        printer = self.printer
        with printer.lock:
            printer.advance()
            if method == 'GET' and path == '/_sim/state':
                return self.reply(200, printer.snapshot())
            if method != 'POST' or path != '/_sim/control':
                return self.reply(404, {'error': 'Not found'})
            command = self.json_body()
            action = command.get('action')
            if action == 'start':
                name = command.get('file') or 'external.gcode'
                if name not in printer.files:
                    printer.files[name] = stored_file(b'G28\nG1 X10\n')
                printer.start(name, by_api=False)
                printer.job['printed'] = float(command.get('printed', 0))
            elif action == 'finish':
                printer.finish('complete')
            elif action == 'klippy':
                printer.klippy = command['state']
            elif action == 'connected':
                printer.connected = bool(command['value'])
            elif action == 'job_origin':
                printer.job_origin_hidden = bool(command['hidden'])
            elif action in WRITE_REPLIES:
                printer.write_reply = WRITE_REPLIES[action]
            elif action == 'refuse_next_write':
                printer.refuse_write = int(command['status'])
            elif action == 'replace_on_next_state':
                printer.replace_armed = True
                printer.replace_grows = bool(command.get('grow', False))
            elif action == 'stall_next_download':
                printer.download_stall = {'phase': command['phase'], 'seconds': float(command['seconds']),
                                          'lead': float(command.get('lead', 0))}
            elif action == 'slow_job_reply':
                printer.job_reply_delay = float(command['seconds'])
            else:
                return self.reply(400, {'error': 'Unknown control action'})
            return self.reply(200, printer.snapshot())

    # ---- Moonraker

    def mr_server_info(self, query):
        with self.printer.lock:
            self.reply(200, {'result': {'klippy_connected': True, 'klippy_state': self.printer.klippy,
                                        'components': ['file_manager', 'history'], 'moonraker_version': 'v0.9.3-sim',
                                        'api_version': [1, 5, 0]}})

    def mr_printer_info(self, query):
        with self.printer.lock:
            self.printer.state_read()
            self.reply(200, {'result': {'state': self.printer.klippy, 'state_message': 'Printer is ' + self.printer.klippy,
                                        'hostname': 'printer-sim', 'software_version': 'v0.12.0-sim'}})

    def mr_objects(self, query):
        printer = self.printer
        with printer.lock:
            printer.advance()
            printer.state_read()
            job = printer.job
            status = {}
            if 'print_stats' in query:
                status['print_stats'] = {'state': printer.state, 'filename': job['filename'] if job else '',
                                         'print_duration': printer.print_time(), 'total_duration': printer.print_time()}
            if 'virtual_sdcard' in query:
                progress = min(1.0, printer.print_time() / printer.args.print_seconds) if job else 0.0
                status['virtual_sdcard'] = {'progress': progress, 'is_active': printer.state == 'printing'}
            self.reply(200, {'result': {'eventtime': time.monotonic(), 'status': status}})

    def mr_history(self, query):
        printer = self.printer
        with printer.lock:
            printer.advance()
            limit = int(query.get('limit', ['50'])[0])
            jobs = [{k: job[k] for k in ('job_id', 'filename', 'status', 'start_time', 'end_time')}
                    for job in printer.history[:limit]]
            self.reply(200, {'result': {'count': len(printer.history), 'jobs': jobs}})

    def mr_upload(self, query):
        printer = self.printer
        try:
            fields, files = multipart(self.body(), self.headers.get('Content-Type'))
        except ValueError as error:
            return self.moonraker_error(400, str(error))
        if 'file' not in files or fields.get('root', 'gcodes') != 'gcodes':
            return self.moonraker_error(400, 'A gcodes file upload is required')
        name, data = files['file']
        if not name.lower().endswith(GCODE):
            return self.moonraker_error(400, 'Invalid file extension for the gcodes root')
        with printer.lock:
            stored = printer.store(name, data)
            if 'checksum' in fields and fields['checksum'] != stored['sha256']:
                del printer.files[name]
                return self.moonraker_error(422, 'File checksum mismatch')
            printer.uploaded(name)
            self.reply(201, {'result': {'item': {'path': name, 'root': 'gcodes', 'size': stored['size']},
                                        'print_started': False, 'action': 'create_file'}})

    def mr_download(self, query, name):
        self.serve_download(name, lambda: self.moonraker_error(404, 'File does not exist'))

    def mr_start(self, query):
        printer = self.printer
        if self.refused_write():
            return None
        body = self.json_body()
        name = body.get('filename') or query.get('filename', [''])[0]
        with printer.lock:
            printer.advance()
            if name not in printer.files:
                return self.moonraker_error(404, 'File does not exist')
            if printer.klippy != 'ready' or printer.state in ('printing', 'paused'):
                return self.moonraker_error(409, 'Printer is busy')
            printer.start(name)
        self.answer_write(200, {'result': 'ok'})

    def mr_cancel(self, query):
        printer = self.printer
        if self.refused_write():
            return None
        self.body()
        with printer.lock:
            printer.advance()
            if printer.state not in ('printing', 'paused'):
                return self.moonraker_error(409, 'No print in progress')
            printer.finish('cancelled')
            printer.cancels += 1
        self.answer_write(200, {'result': 'ok'})

    # ---- OctoPrint

    def op_version(self, query):
        self.reply(200, {'api': '0.1', 'server': '1.10.3', 'text': 'OctoPrint 1.10.3 (sim)'})

    def op_flags(self):
        state = self.printer.state
        return {'operational': True, 'printing': state == 'printing', 'paused': state == 'paused', 'pausing': False,
                'cancelling': False, 'error': False, 'closedOrError': False, 'ready': state == 'standby',
                'sdReady': False, 'finishing': False, 'resuming': False}

    def op_text(self):
        return {'printing': 'Printing', 'paused': 'Paused'}.get(self.printer.state, 'Operational')

    def op_printer(self, query):
        printer = self.printer
        with printer.lock:
            printer.advance()
            printer.state_read()
            if not printer.connected:
                return self.reply(409, {'error': 'Printer is not operational'})
            self.reply(200, {'state': {'text': self.op_text(), 'flags': self.op_flags()}, 'temperature': {}})

    def op_job(self, query):
        """The job as it was when the request arrived, answered slow_job_reply seconds later (once)."""
        printer = self.printer
        with printer.lock:
            printer.advance()
            printer.state_read()
            body = self.op_job_body()
            delay, printer.job_reply_delay = printer.job_reply_delay, 0.0
        time.sleep(delay)
        self.reply(200, body)

    def op_job_body(self):
        printer = self.printer
        if not printer.connected:
            return {'job': {'file': {'name': None}}, 'progress': {}, 'state': 'Offline'}
        job = printer.job
        if not job:
            return {'job': {'file': {'name': None, 'path': None, 'origin': None, 'date': None}},
                    'progress': {'completion': None, 'printTime': None}, 'state': 'Operational'}
        printed = printer.print_time()
        hidden = printer.job_origin_hidden
        return {'job': {'file': {'name': job['filename'], 'path': None if hidden else job['filename'],
                                 'origin': None if hidden else 'local', 'date': job['date'], 'size': job['size']}},
                'progress': {'completion': min(100.0, 100 * printed / printer.args.print_seconds),
                             'printTime': int(printed), 'printTimeLeft': None},
                'state': self.op_text()}

    def op_upload(self, query):
        printer = self.printer
        try:
            fields, files = multipart(self.body(), self.headers.get('Content-Type'))
        except ValueError as error:
            return self.reply(400, {'error': str(error)})
        if 'file' not in files:
            return self.reply(400, {'error': 'No file included'})
        name, data = files['file']
        lower = name.lower()
        if not lower.endswith(GCODE + ('.stl',)) or lower.endswith('.stl') and printer.args.no_slicer:
            return self.reply(415, {'error': 'Could not upload the file, unsupported type or no slicer'})
        with printer.lock:
            printer.advance()
            if fields.get('print') == 'true' and printer.state in ('printing', 'paused'):
                return self.reply(409, {'error': 'Printer is busy'})
            printer.store(name, data)
            printer.uploaded(name)
            self.reply(201, {'done': True, 'files': {'local': {'name': name, 'origin': 'local', 'path': name}}})

    def op_file(self, query, name):
        printer = self.printer
        with printer.lock:
            stored = printer.files.get(name)
            if not stored:
                return self.reply(404, {'error': 'File not found'})
            self.reply(200, {'name': name, 'display': name, 'path': name, 'origin': 'local', 'size': stored['size'],
                             'hash': stored['sha1'], 'date': stored['date'],
                             'type': 'model' if name.lower().endswith('.stl') else 'machinecode'})

    def op_download(self, query, name):
        self.serve_download(name, lambda: self.reply(404, {'error': 'File not found'}))

    def op_file_command(self, query, name):
        printer = self.printer
        if self.refused_write():
            return None
        command = self.json_body()
        with printer.lock:
            printer.advance()
            if name not in printer.files:
                return self.reply(404, {'error': 'File not found'})
            if command.get('command') != 'select':
                return self.reply(400, {'error': 'Unknown command'})
            if name.lower().endswith('.stl') or printer.state in ('printing', 'paused') or not printer.connected:
                return self.reply(409, {'error': 'Printer is not operational or the file cannot be printed'})
            if command.get('print'):
                printer.start(name)
        self.answer_write(204)

    def op_job_command(self, query):
        printer = self.printer
        if self.refused_write():
            return None
        command = self.json_body()
        with printer.lock:
            printer.advance()
            if command.get('command') != 'cancel':
                return self.reply(400, {'error': 'Unknown command'})
            if printer.state not in ('printing', 'paused'):
                return self.reply(409, {'error': 'Printer is not printing'})
            printer.finish('cancelled')
            printer.cancels += 1
        self.answer_write(204)


# (method, path pattern, handler, the raw request counter its requests count in)
MOONRAKER = [
    ('GET', r'/server/info', Handler.mr_server_info, None),
    ('GET', r'/printer/info', Handler.mr_printer_info, None),
    ('GET', r'/printer/objects/query', Handler.mr_objects, None),
    ('GET', r'/server/history/list', Handler.mr_history, None),
    ('POST', r'/server/files/upload', Handler.mr_upload, 'upload_requests'),
    ('GET', r'/server/files/gcodes/(.+)', Handler.mr_download, None),
    ('POST', r'/printer/print/start', Handler.mr_start, 'start_requests'),
    ('POST', r'/printer/print/cancel', Handler.mr_cancel, 'cancel_requests'),
]
OCTOPRINT = [
    ('GET', r'/api/version', Handler.op_version, None),
    ('GET', r'/api/printer', Handler.op_printer, None),
    ('GET', r'/api/job', Handler.op_job, None),
    ('POST', r'/api/files/local', Handler.op_upload, 'upload_requests'),
    ('GET', r'/api/files/local/([^/]+)', Handler.op_file, None),
    ('POST', r'/api/files/local/([^/]+)', Handler.op_file_command, 'start_requests'),
    ('GET', r'/downloads/files/local/([^/]+)', Handler.op_download, None),
    ('POST', r'/api/job', Handler.op_job_command, 'cancel_requests'),
]


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--mode', choices=('moonraker', 'octoprint'), required=True)
    parser.add_argument('--host', default='127.0.0.1', help='address to listen on (default 127.0.0.1)')
    parser.add_argument('--port', type=int, default=0, help='port to listen on (default: any free port)')
    parser.add_argument('--api-key', default='', help='require this X-Api-Key (Moonraker answers 401, OctoPrint 403)')
    parser.add_argument('--no-slicer', action='store_true', help='OctoPrint refuses STL uploads with 415')
    parser.add_argument('--redirect-once', action='store_true', help='answer the first API request with a 302')
    parser.add_argument('--corrupt-upload', action='store_true', help='store each upload with its first byte flipped')
    parser.add_argument('--start-delay', type=float, default=0, help='seconds to wait before answering start/cancel')
    parser.add_argument('--print-seconds', type=float, default=600, help='how long a print runs before it completes')
    parser.add_argument('--verbose', action='store_true', help='log each request to stderr')
    args = parser.parse_args(argv)

    Handler.printer = Printer(args)
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    server.daemon_threads = True
    print('LISTENING %d' % server.server_address[1], flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == '__main__':
    main()
