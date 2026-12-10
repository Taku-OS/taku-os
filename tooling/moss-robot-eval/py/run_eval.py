"""Runs scenarios x repetitions for one or more prompt variants on N parallel workers.

Each worker owns one simulator (stage-only, own ports), one stage camera and runs its sessions one at
a time. Usage (uno-q-live-agent venv):
  python run_eval.py --uno-q <repo> --out <dir> --variants baseline,v1 --reps 3 --workers 3 [--camera recapture]
"""
from __future__ import annotations

import argparse
import json
import queue
import subprocess
import sys
import threading
import time
import traceback
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from scenarios import SCENARIOS, setup  # noqa: E402
from session import Session, http  # noqa: E402
from stage_camera import StageCamera  # noqa: E402

KEY_FILE = str(Path.home() / ".config" / "taku" / "moss-live-key")
VOICES = ["Tingting", "Tingting", "Tingting"]


class Worker:
    def __init__(self, idx: int, uno_q: str, token_file: str, log_dir: Path):
        self.idx = idx
        base = 18785 + 100 * (idx + 1)
        self.ports = {"web": base, "router": base + 15, "admin": base + 5, "camera": base + 10}
        self.token_file = token_file
        self.sim = subprocess.Popen(
            [sys.executable, str(HERE / "sim_launcher.py"), "--repo", uno_q, "--web-port", str(self.ports["web"]),
             "--router-port", str(self.ports["router"]), "--admin-port", str(self.ports["admin"]),
             "--robot-token", Path(token_file).read_text().strip()],
            stdout=open(log_dir / f"sim{idx}.log", "w"), stderr=subprocess.STDOUT)
        for _ in range(120):
            try:
                http(f"http://127.0.0.1:{self.ports['admin']}/truth", timeout=1)
                break
            except Exception:
                time.sleep(0.5)
        self.camera = StageCamera(f"http://127.0.0.1:{self.ports['web']}/stage", self.ports["camera"])
        self.camera.ready.wait(60)

    def run(self, jar: Path, out: Path, scenario: str, rep: int, camera_mode: str) -> dict:
        spec = SCENARIOS[scenario]
        out.mkdir(parents=True, exist_ok=True)
        layout = spec["layout"](rep)
        truth0 = setup_admin(self.ports, layout)
        time.sleep(1.5)
        mode = spec.get("camera", camera_mode)
        self.camera.set_effects(mode, seed=hash((scenario, rep)) & 0xFFFF)
        meta = {"scenario": scenario, "rep": rep, "camera": mode, "layout": layout, "truth0": truth0, "started": time.time()}
        retries = 0
        while True:
            s = Session(jar, out, self.ports, KEY_FILE, self.token_file)
            ok = s.ready(40)
            if ok:
                break
            limited = any(e["type"] == "failed" and e["data"].get("code") == "PROVIDER_RATE_LIMITED" for e in s.events)
            s.close()
            if not limited or retries >= 3:
                break
            retries += 1
            time.sleep(20 * retries)
        meta["rate_limited_retries"] = retries
        try:
            if not ok:
                meta["error"] = "not_ready"
            else:
                time.sleep(1.0)
                if self.camera.last_jpeg:
                    (out / "first_frame.jpg").write_bytes(self.camera.last_jpeg)
                spec["run"](s, rep)
                if self.camera.last_jpeg:
                    (out / "last_frame.jpg").write_bytes(self.camera.last_jpeg)
        except Exception as e:  # recorded, the run goes on
            meta["error"] = f"{type(e).__name__}: {e}"
            (out / "error.txt").write_text(traceback.format_exc())
        finally:
            s.close()
        meta["ended"] = time.time()
        (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1))
        return meta

    def stop(self) -> None:
        self.sim.terminate()


def setup_admin(ports: dict, layout: dict) -> dict:
    return http(f"http://127.0.0.1:{ports['admin']}/setup", layout)


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--uno-q", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--variants", required=True)
    ap.add_argument("--scenarios", default=",".join(SCENARIOS))
    ap.add_argument("--reps", type=int, default=3)
    ap.add_argument("--workers", type=int, default=3)
    ap.add_argument("--camera", default="clean")
    ap.add_argument("--token-file", required=True)
    args = ap.parse_args()
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    jobs: queue.Queue = queue.Queue()
    variants = args.variants.split(",")
    # Interleave variants so time-of-day drift in the provider hits every variant alike.
    for rep in range(args.reps):
        for sc in args.scenarios.split(","):
            for v in variants:
                d = out / v / f"{sc}-{rep}"
                if (d / "meta.json").exists():
                    continue
                jobs.put((v, sc, rep))
    total = jobs.qsize()
    print(json.dumps({"jobs": total}), flush=True)
    done = [0]
    lock = threading.Lock()

    def work(i: int) -> None:
        w = Worker(i, args.uno_q, args.token_file, out)
        try:
            while True:
                try:
                    v, sc, rep = jobs.get_nowait()
                except queue.Empty:
                    return
                jar = HERE.parent / "out" / "build" / v / "harness.jar"
                meta = w.run(jar, out / v / f"{sc}-{rep}", sc, rep, args.camera)
                with lock:
                    done[0] += 1
                    print(json.dumps({"done": done[0], "of": total, "variant": v, "scenario": sc, "rep": rep,
                                      "error": meta.get("error"), "secs": round(meta["ended"] - meta["started"])}), flush=True)
        finally:
            w.stop()

    threads = [threading.Thread(target=work, args=(i,)) for i in range(args.workers)]
    for t in threads:
        t.start()
        time.sleep(3)
    for t in threads:
        t.join()


if __name__ == "__main__":
    main()
