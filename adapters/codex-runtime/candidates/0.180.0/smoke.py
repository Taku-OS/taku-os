#!/usr/bin/env python3
"""Exercise the ARM64 app-server and plugin transaction on an isolated build host."""
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import queue
from pathlib import Path
import select
import shutil
import subprocess
import sys
import tempfile
import threading
import time


@contextmanager
def server(binary, root):
    scratch = root / 'tmp'
    scratch.mkdir(exist_ok=True)
    env = dict(HOME=str(root), CODEX_HOME=str(root / 'home'), TMPDIR=str(scratch), PATH='/usr/bin:/bin')
    with subprocess.Popen([binary, 'app-server'], cwd=root, env=env, stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE, bufsize=0) as process:
        def request(method, params):
            process.stdin.write(json.dumps(dict(id=method, method=method, params=params)).encode() + b'\n')
            end = time.monotonic() + 30
            while select.select([process.stdout], [], [], max(0, end - time.monotonic()))[0]:
                line = process.stdout.readline()
                if not line:
                    raise RuntimeError('Server exited during ' + method)
                response = json.loads(line)
                if response.get('id') == method:
                    if 'error' in response:
                        raise RuntimeError(f"{method} failed: {response['error']}")
                    return response['result']
            raise RuntimeError(method + ' timed out')

        try:
            request('initialize', dict(clientInfo=dict(name='taku-build-test', version='1'),
                                       capabilities=dict(experimentalApi=True)))
            process.stdin.write(b'{"method":"initialized"}\n')
            yield request
        finally:
            process.stdin.close()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()


def require(condition, detail):
    if not condition:
        raise RuntimeError(detail)


def check_dynamic_tools(binary):
    # Observe the actual Responses request without needing an account or remote endpoint.
    received = queue.Queue()

    class Capture(BaseHTTPRequestHandler):
        def do_POST(self):
            received.put(json.loads(self.rfile.read(int(self.headers['Content-Length']))))
            event = dict(type='response.completed', response=dict(id='r1', status='completed', output=[]))
            data = ('event: response.completed\ndata: ' + json.dumps(event) + '\n\n').encode()
            self.send_response(200)
            self.send_header('Content-Type', 'text/event-stream')
            self.send_header('Content-Length', str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def log_message(self, *args):
            pass

    with ThreadingHTTPServer(('127.0.0.1', 0), Capture) as http, tempfile.TemporaryDirectory() as scratch:
        root = Path(scratch)
        home = root / 'home'
        home.mkdir()
        (home / 'config.toml').write_text(f"""
model = "gpt-5.2"
sandbox_mode = "read-only"
model_provider = "localtest"
[model_providers.localtest]
name = "Test"
base_url = "http://127.0.0.1:{http.server_port}/v1"
wire_api = "responses"
request_max_retries = 0
stream_max_retries = 0
""")
        threading.Thread(target=http.serve_forever, daemon=True).start()
        try:
            with server(binary, root) as request:
                tools = [dict(name=name, description='Hook', inputSchema=dict(type='object', properties={}))
                         for name in ('taku_panel', 'taku_panel_retired', 'taku_panelled', 'taku_existing')]
                started = request('thread/start', dict(dynamicTools=tools, model='gpt-5.2', ephemeral=True))
                request('turn/start', dict(threadId=started['thread']['id'], input=[dict(type='text', text='test')]))
                payload = received.get(timeout=15)
                names = [t['name'] for t in payload['tools'] if t.get('name', '').startswith('taku_')]
                require(sorted(names) == ['taku_existing', 'taku_panelled'], 'Wrong dynamic tool filtering')
        finally:
            http.shutdown()
    print('Retired panel tools filtered from the model request. Other tools remain available.')


def smoke(folder, fixture):
    binary = folder / 'codex-aarch64-unknown-linux-musl'
    companion = folder / 'codex-code-mode-host'
    version = subprocess.check_output([binary, '--version'], text=True).strip()
    require(version == 'codex-cli 0.180.0', 'Unexpected Codex version')
    require('grpc+stdio://' in subprocess.check_output([companion, '--help'], text=True),
            'Missing code-mode stdio endpoint')
    with tempfile.TemporaryDirectory() as scratch:
        root = Path(scratch)
        (root / 'home').mkdir()
        local = root / 'fixture'
        shutil.copytree(fixture, local)
        relative = Path('.codex-plugin/plugin.json')
        cache = root / 'home/plugins/cache/taku-test-marketplace/taku-local-example'
        install = dict(marketplacePath=str(local / '.agents/plugins/marketplace.json'),
                       pluginName='taku-local-example')
        plugin = dict(pluginId='taku-local-example@taku-test-marketplace')
        with server(binary, root) as request:
            request('plugin/install', install)
            require((cache / '1.0.0' / relative).is_file(), 'Initial install failed')
            manifest = local / 'plugin' / relative
            manifest.write_text(json.dumps(dict(json.loads(manifest.read_text()), version='2.0.0')))
            request('plugin/install', install)
            require((cache / '2.0.0' / relative).is_file(), 'Upgrade failed')
            request('plugin/rollback', plugin)
            require((cache / '1.0.0' / relative).is_file(), 'Rollback failed')
        with server(binary, root) as request:
            request('plugin/list', dict(cwds=[str(local)]))
            require((cache / '.taku-rollback-pin').is_file(), 'Lost pin on restart')
            require((cache / '1.0.0' / relative).is_file(), 'Lost rolled-back version')
            request('plugin/uninstall', plugin)
            request('plugin/install', install)
            require((cache / '2.0.0' / relative).is_file(), 'Reinstall failed')
    check_dynamic_tools(binary)
    print(f'{version} and code-mode-host started. Plugin install, upgrade, rollback, restart and reinstall passed.')


if __name__ == '__main__':
    smoke(Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve())
