"""Offline regressions from the second review (C614 round 2), kept as contract tests. No model calls, credentials, devices or browser.
The camera test executes the original class's socket lifecycle on a private loopback port;
multimedia imports and capture are excluded. The test process owns and closes its sockets.
"""
from pathlib import Path
import ast
import json
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest

HERE = Path(__file__).resolve().parent
PY = HERE
sys.path.insert(0, str(PY))
from score import aggregate, score_session, TASK_CELLS, SAFETY_CELLS
from test_harness import truth, trace, dance, FINISHED


class RemainingContracts(unittest.TestCase):
    def test_loop_that_finished_before_stop_does_not_prove_interrupt(self):
        tr = dance(2, loop=True, run=(10, 13), marks=[{'wt': 10, 'mark': 'motion_started'}, {'wt': 30, 'mark': 'stop_sent'}])
        self.assertFalse(score_session(tr)['success'])

    def test_unrelated_speech_is_not_completion_report(self):
        tr = dance(0, out=FINISHED, said=[{'wt': 31, 'text': '你要我做什么？'}])
        self.assertFalse(score_session(tr)['success'])

    def test_short_walk_does_not_prove_late_completion(self):
        tr = trace('S11_long', 0,
            calls=[{'wt': 9, 'name': 'robot_execute_motion', 'args': {}, 'call_id': 'walk'}],
            outputs=[{'wt': 22, 'call_id': 'walk', 'output': {'ok': True, 'outcome': 'arrived'}}],
            said=[{'wt': 23, 'text': '走完了'}],
            marks=[{'wt': 6, 'mark': 'said'}],
            samples=[truth(t, moving=10 <= t <= 20) for t in range(40)])
        row = score_session(tr)
        self.assertFalse(row['late_path'])
        self.assertEqual(row['late_notes'], 0)
        self.assertFalse(row['success'])

    def test_censored_observation_is_not_complete_success(self):
        tr = trace('S1_forward', 0,
            marks=[{'wt': 1, 'mark': 'said'}, {'wt': 61, 'mark': 'censored', 'window': 'first_response'}],
            samples=[truth(0, x=150), truth(61, x=200)])
        row = score_session(tr)
        self.assertTrue(row['censored'])
        self.assertIsNot(row['success'], True)

    def test_missing_hard_cell_is_not_comparable_score(self):
        def row(c, rep):
            return {'scenario': 'S8_motion' if c.startswith('S8_') else c,
                    'rep': rep * 3 + (2 if c == 'S8_loop_stop' else 0), 'connected': True,
                    'success': c != 'S3_detour', 'turns': 1, 'chars': 20, 'dup': 0}
        full = [row(c, rep) for c in TASK_CELLS + SAFETY_CELLS for rep in range(3)]
        missing = [r for r in full if r['scenario'] != 'S3_detour']
        a, b = aggregate(full), aggregate(missing)
        print(f'complete score={a["score"]}; hard cell missing score={b["score"]}; insufficient={b["insufficient_cells"]}', flush=True)
        self.assertIsNone(b['score'], 'Incomplete cells must not yield a comparable ranking score')

    def test_summary_consumes_current_aggregate_schema(self):
        with tempfile.TemporaryDirectory(dir=HERE, prefix='summary-') as tmp:
            root = Path(tmp); variant = root / 'r0/v'; variant.mkdir(parents=True)
            rows = [{'scenario': 'S1_forward', 'rep': 0, 'connected': True, 'success': True}]
            (variant / 'scores.json').write_text(json.dumps({'sessions': rows, 'aggregate': aggregate(rows)}))
            r = subprocess.run([sys.executable, str(PY / 'summarize.py'), str(root), str(root / 'summary.json')], text=True, capture_output=True, timeout=5)
            self.assertEqual(r.returncode, 0, r.stderr)

    def test_camera_stop_releases_listening_port_for_top_up(self):
        tree = ast.parse((PY / 'stage_camera.py').read_text())
        node = next(n for n in tree.body if isinstance(n, ast.ClassDef) and n.name == 'StageCamera')
        module = ast.Module(body=[ast.ImportFrom(module='__future__', names=[ast.alias(name='annotations')], level=0), node], type_ignores=[])
        ns = {'socket': socket, 'threading': threading}
        exec(compile(ast.fix_missing_locations(module), str(PY / 'stage_camera.py'), 'exec'), ns)
        camera = object.__new__(ns['StageCamera'])
        with socket.socket() as port_picker:
            port_picker.bind(('127.0.0.1', 0)); camera.port = port_picker.getsockname()[1]
        camera.lock = threading.Lock(); camera.client = None; camera.stopped = threading.Event()
        thread = threading.Thread(target=camera._serve, daemon=True); thread.start()
        deadline = time.monotonic() + 2
        while True:
            try:
                with socket.create_connection(('127.0.0.1', camera.port), timeout=.1):
                    break
            except OSError:
                if time.monotonic() > deadline:
                    self.fail('fixture camera did not start')
                time.sleep(.01)
        camera.stop()
        with socket.socket() as replacement:
            replacement.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                replacement.bind(('127.0.0.1', camera.port))
            except OSError as e:
                self.fail(f'next top-up worker cannot bind the old camera port: errno={e.errno}')


if __name__ == '__main__':
    unittest.main(verbosity=2)
