#!/usr/bin/env python3
"""Run the shipping Codex binary through the candidate relay against a local fake model.
No account, remote inference, paid generation, app install, or execution screen is used.
Build first with build-speedup-tests.sh. ADB must already have access to /data/local/tmp.
"""
import argparse
import base64
import http.server
import json
from pathlib import Path
import queue
import shlex
import subprocess
import threading
import uuid
import struct
import zlib

parser = argparse.ArgumentParser()
parser.add_argument('--serial', required=True)
parser.add_argument('--adb-port', default='5037')
parser.add_argument('--evidence', required=True)
args = parser.parse_args()
adb = ['adb', '-P', args.adb_port, '-s', args.serial]
evidence = Path(args.evidence)
evidence.mkdir(parents=True, exist_ok=True)
remote = '/data/local/tmp/taku-speedup-' + uuid.uuid4().hex[:12]
processes = []
requests = []
failures = []
# Valid tiny PNG, entirely synthetic. The model is a local mock and never sees a user image.
def png_chunk(kind, data):
    return struct.pack('!I', len(data)) + kind + data + struct.pack('!I', zlib.crc32(kind + data))
png = (b'\x89PNG\r\n\x1a\n' + png_chunk(b'IHDR', struct.pack('!IIBBBBB', 2, 2, 8, 2, 0, 0, 0))
       + png_chunk(b'IDAT', zlib.compress(b'\0' + b'\xff\0\0' * 2 + b'\0' + b'\0\xff\0' * 2)) + png_chunk(b'IEND', b''))
PNG = 'data:image/png;base64,' + base64.b64encode(png).decode()


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *unused): pass
    def do_POST(self):
        try:
            size = int(self.headers['Content-Length'])
            body = self.rfile.read(size)
            payload = json.loads(body)
            inputs = payload.get('input', [])
            images = [p for item in inputs if isinstance(item.get('output'), list)
                      for p in item['output'] if p.get('type') == 'input_image']
            omitted = sum('Earlier background screenshot omitted' in p.get('text', '')
                          for item in inputs if isinstance(item.get('output'), list) for p in item['output'])
            requests.append({'route': self.path, 'bodyBytes': len(body), 'contentLength': size,
                             'inputItems': len(inputs), 'screenImages': len(images), 'omitted': omitted,
                             'previousResponseIdPresent': bool(payload.get('previous_response_id')),
                             'stream': payload.get('stream'), 'contentEncoding': self.headers.get('Content-Encoding')})
            step = len(requests)
            if step <= 5:
                item = {'type': 'function_call', 'id': f'fc_{step}', 'call_id': f'fixture_{step}',
                        'name': 'observe_background', 'arguments': '{}'}
            else:
                item = {'type': 'message', 'id': 'msg_fixture', 'role': 'assistant', 'status': 'completed',
                        'content': [{'type': 'output_text', 'text': 'Fixture completed.', 'annotations': []}]}
            events = [
                {'type': 'response.created', 'response': {'id': f'resp_{step}', 'status': 'in_progress', 'output': []}},
                {'type': 'response.output_item.added', 'output_index': 0, 'item': item},
                {'type': 'response.output_item.done', 'output_index': 0, 'item': item},
                {'type': 'response.completed', 'response': {'id': f'resp_{step}', 'status': 'completed', 'output': [item],
                  'usage': {'input_tokens': 10, 'output_tokens': 10, 'total_tokens': 20}}}]
            response = ''.join('event: ' + x['type'] + '\ndata: ' + json.dumps(x) + '\n\n' for x in events).encode()
            self.send_response(200)
            self.send_header('Content-Type', 'text/event-stream')
            self.send_header('Content-Length', str(len(response)))
            self.end_headers()
            self.wfile.write(response)
        except Exception as error:
            failures.append(type(error).__name__)
            self.send_error(500)

server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Handler)
threading.Thread(target=server.serve_forever, daemon=True).start()
reverse = None

def run(*parts):
    return subprocess.run(adb + list(parts), check=True, capture_output=True, text=True).stdout

def spawn(command):
    proc = subprocess.Popen(adb + ['shell', command], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                            stderr=subprocess.DEVNULL, text=True)
    processes.append(proc)
    return proc

try:
    run('shell', 'mkdir -p ' + remote)
    run('push', 'out/speedup-device/probe.jar', remote + '/probe.jar')
    base = f'CLASSPATH={remote}/probe.jar app_process /system/bin '
    policy = run('shell', base + 'org.agentos.lab.ScreenScreenshotWindowTest')
    config = run('shell', base + 'org.agentos.lab.SpeedupDeviceProbe config ' + remote + '/config-home')
    (evidence / 'device-policy.log').write_text(policy)
    (evidence / 'device-config.log').write_text(config)
    reverse = run('reverse', 'tcp:0', 'tcp:' + str(server.server_port)).strip()
    relay = spawn(base + 'org.agentos.lab.SpeedupDeviceProbe relay ' + reverse)
    connection = json.loads(relay.stdout.readline()) # Synthetic token is held in memory; never saved.
    run('shell', 'mkdir -p ' + remote + '/runtime-home')
    cmd = ['env', f'HOME={remote}', f'CODEX_HOME={remote}/runtime-home', f'TMPDIR={remote}',
           'FIXTURE_WORKER_TOKEN=' + connection['token'],
           '/system_ext/bin/codex-aarch64-unknown-linux-musl', 'app-server',
           '-c', 'model_provider="fixture"', '-c', 'model="fixture"',
           '-c', 'model_providers.fixture.name="Fixture"',
           '-c', f'model_providers.fixture.base_url="http://127.0.0.1:{connection["port"]}/v1"',
           '-c', 'model_providers.fixture.wire_api="responses"',
           '-c', 'model_providers.fixture.env_key="FIXTURE_WORKER_TOKEN"',
           '-c', 'model_providers.fixture.requires_openai_auth=false',
           '-c', 'model_providers.fixture.supports_websockets=false',
           '-c', 'features.code_mode=false']
    runtime = spawn(shlex.join(cmd))
    inbox = queue.Queue()
    def read():
        for line in runtime.stdout:
            try: inbox.put(json.loads(line))
            except json.JSONDecodeError: pass
        inbox.put({'fixture_eof': True})
    threading.Thread(target=read, daemon=True).start()
    def send(value):
        runtime.stdin.write(json.dumps(value) + '\n'); runtime.stdin.flush()
    def rpc(i, method, params):
        send({'id': i, 'method': method, 'params': params})
        while True:
            response = inbox.get(timeout=60)
            if response.get('fixture_eof'): raise AssertionError('fixture runtime exited')
            if response.get('id') == i:
                assert 'error' not in response, 'fixture RPC failed: ' + method
                return response['result']
    rpc(1, 'initialize', {'clientInfo': {'name': 'speedup-fixture', 'version': '1'}, 'capabilities': {'experimentalApi': True}})
    send({'method': 'initialized'})
    thread = rpc(2, 'thread/start', {'model': 'fixture', 'modelProvider': 'fixture', 'cwd': remote,
        'approvalPolicy': 'never', 'sandbox': 'danger-full-access', 'ephemeral': True,
        'dynamicTools': [{'type': 'function', 'name': 'observe_background', 'description': 'Synthetic fixture screenshot',
                          'inputSchema': {'type': 'object', 'properties': {}, 'additionalProperties': False}}]})['thread']['id']
    rpc(3, 'turn/start', {'threadId': thread, 'input': [{'type': 'text', 'text': 'Run the synthetic fixture.'}]})
    calls = 0
    while True:
        message = inbox.get(timeout=60)
        if message.get('fixture_eof'): raise AssertionError('fixture runtime exited during turn')
        if message.get('method') == 'item/tool/call':
            calls += 1
            metadata = {'takuScreenshot': 'background-v1', 'displayId': 10, 'screenKey': 'fixture-screen',
                        'generation': 'fixture-generation', 'frame': {'frameSequence': calls}}
            send({'id': message['id'], 'result': {'success': True, 'contentItems': [
                {'type': 'inputText', 'text': json.dumps(metadata)}, {'type': 'inputImage', 'imageUrl': PNG}]}})
        if message.get('method') == 'turn/completed':
            assert message['params']['turn']['status'] == 'completed', 'fixture turn failed'
            break
    assert not failures, failures
    assert calls == 5 and len(requests) == 6, (calls, len(requests))
    assert [r['screenImages'] for r in requests] == [0, 1, 2, 3, 3, 3], requests
    assert [r['omitted'] for r in requests] == [0, 0, 0, 0, 1, 2], requests
    assert all(not r['previousResponseIdPresent'] and r['bodyBytes'] == r['contentLength'] for r in requests)
    report = {'device': args.serial, 'runtime': 'shipping Codex binary', 'model': 'localhost synthetic fixture only',
              'toolCalls': calls, 'requests': requests, 'result': 'PASS'}
    (evidence / 'device-wire.json').write_text(json.dumps(report, indent=2) + '\n')
    print('Pixel runtime → candidate relay → local fake model: 6 requests, 5 tools, latest 3 images retained; PASS')
finally:
    for proc in reversed(processes):
        try: proc.stdin.close()
        except (BrokenPipeError, OSError): pass
        try: proc.wait(timeout=5)
        except subprocess.TimeoutExpired: proc.terminate(); proc.wait(timeout=5)
    if reverse: run('reverse', '--remove', 'tcp:' + reverse)
    run('shell', 'rm -rf ' + remote)
    server.shutdown()
