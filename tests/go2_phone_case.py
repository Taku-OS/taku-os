"""One disposable TLS identity and random loopback port per offline test suite."""
import http.client
import json
from pathlib import Path
import secrets
import socket
import ssl
import subprocess
import sys
import tempfile
import time
import unittest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'tooling/go2-lab'))
import phone_session


class PhoneCase(unittest.TestCase):
    observation_only = False

    @classmethod
    def setUpClass(cls):
        temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temp.cleanup)
        cls.secret = secrets.token_hex(32)
        phone_session.issue(temp.name, cls.secret)
        cls.context = ssl.create_default_context(cafile=temp.name + '/cert.pem')
        with socket.socket() as sock:
            sock.bind(('127.0.0.1', 0))
            cls.port = sock.getsockname()[1]
        program = ("import sys,asyncio;sys.path[:0]=['tooling/go2-lab/phone','tooling/go2-lab'];"
                   "import runtime,bridge;runtime.PORT=bridge.PORT=int(sys.argv[1]);"
                   "asyncio.run(runtime.serve('simulation',None,directory=sys.argv[2],"
                   "secret=runtime.phone_session.read_secret(),external_motion_control=sys.argv[3]=='True'))")
        proc = subprocess.Popen([sys.executable, '-B', '-c', program, str(cls.port), temp.name,
                                 str(cls.observation_only)], cwd=ROOT, stdin=subprocess.PIPE, text=True)

        def stop():
            proc.terminate()
            try:
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
        cls.addClassCleanup(stop)
        with proc.stdin:
            proc.stdin.write(cls.secret + '\n')
        for _ in range(150):
            if proc.poll() is not None:
                break
            try:
                if cls.http('GET', '/api/phone')[0] == 200:
                    return
            except OSError:
                pass
            time.sleep(.05)
        raise RuntimeError('Offline simulator failed to start')

    @classmethod
    def http(cls, method, path, value=None, **headers):
        c = http.client.HTTPSConnection('127.0.0.1', cls.port, timeout=4, context=cls.context)
        try:
            c.request(method, path, None if value is None else json.dumps(value),
                      {'Content-Type': 'application/json', 'Authorization': 'Bearer '+cls.secret, **headers})
            response = c.getresponse()
            data = response.read()
            return response.status, json.loads(data) if response.getheader('Content-Type','').startswith('application/json') else data
        finally:
            c.close()

    @classmethod
    def req(cls, path, body=None):
        return cls.http('GET' if body is None else 'POST', path, body)
