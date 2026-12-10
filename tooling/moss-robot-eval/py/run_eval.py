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
        if not self.camera.ready.wait(60):
            self.stop()
            raise RuntimeError(f"worker {idx}: the stage camera did not start")

    def run(self, jar: Path, out: Path, scenario: str, rep: int, camera_mode: str) -> dict:
        spec = SCENARIOS[scenario]
        out.mkdir(parents=True, exist_ok=True)
        layout = spec["layout"](rep)
        truth0 = setup_admin(self.ports, layout)
        time.sleep(1.5)
        mode = spec.get("camera", camera_mode)
        self.camera.set_effects(mode, seed=hash((scenario, rep)) & 0xFFFF)
        meta = {"scenario": scenario, "rep": rep, "camera": mode, "layout": layout, "truth0": truth0, "started": time.time(),
                "provenance": provenance(jar)}
        retries = 0
        while True:
            if not BUDGET.take(out, attempt=retries):
                meta["error"] = "budget_exhausted"
                (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1))
                return meta
            s = Session(jar, out, self.ports, KEY_FILE, self.token_file)
            ok = s.ready(40)
            limited = not ok and any(e["type"] == "failed" and e["data"].get("code") == "PROVIDER_RATE_LIMITED" for e in s.events)
            BUDGET.note(out, ok=ok, rate_limited=limited)
            if ok:
                break
            s.close()
            # HTTP 429 means two sessions are already open on this key: wait and retry a bounded number of times,
            # every attempt counted against the same budget. Anything else is not retried.
            if not limited or retries >= 2:
                break
            retries += 1
            time.sleep(20 * retries)
        meta["rate_limited_retries"] = retries
        try:
            if not ok:
                meta["error"] = "not_ready"
            else:
                time.sleep(1.0)
                if self.camera.last_sent_jpeg:
                    (out / "first_frame_model_view.jpg").write_bytes(self.camera.last_sent_jpeg)
                spec["run"](s, rep)
                if self.camera.last_sent_jpeg:
                    (out / "last_frame_model_view.jpg").write_bytes(self.camera.last_sent_jpeg)
        except Exception as e:  # recorded, the run goes on
            meta["error"] = f"{type(e).__name__}: {e}"
            (out / "error.txt").write_text(traceback.format_exc())
        finally:
            s.close()
        meta["ended"] = time.time()
        (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1))
        return meta

    def stop(self) -> None:
        if hasattr(self, "camera"):
            self.camera.stop()
            self.camera._server.join(timeout=5)
            self.camera._capturer.join(timeout=15)
        self.sim.terminate()
        try:
            self.sim.wait(timeout=10)
        except subprocess.TimeoutExpired:
            self.sim.kill()
            self.sim.wait(timeout=5)


class Budget:
    """Every connection attempt to MOSS-Live, retries included, counts; nothing starts once `limit` is reached.
    Each attempt is logged to attempts.jsonl next to the run."""

    def __init__(self) -> None:
        self.limit = 0
        self.used = 0
        self.lock = threading.Lock()
        self.log: Path | None = None

    def take(self, out: Path, attempt: int) -> bool:
        with self.lock:
            if self.limit and self.used >= self.limit:
                return False
            self.used += 1
            self._write({"t": time.time(), "session": str(out), "attempt": attempt, "n": self.used, "event": "connect"})
            return True

    def note(self, out: Path, ok: bool, rate_limited: bool) -> None:
        with self.lock:
            self._write({"t": time.time(), "session": str(out), "ok": ok, "rate_limited": rate_limited, "event": "result"})

    def _write(self, row: dict) -> None:
        if self.log:
            with self.log.open("a") as f:
                f.write(json.dumps(row) + "\n")


BUDGET = Budget()


def provenance(jar: Path) -> dict:
    """What a session ran: the harness jar, the prompt patch and the repository commit, by hash."""
    import hashlib
    variant = jar.parent.name
    patch = HERE.parent / "variants" / f"{variant}.patch"
    head = subprocess.run(["git", "-C", str(HERE), "rev-parse", "HEAD"], capture_output=True, text=True).stdout.strip()
    return {"variant": variant, "jar_sha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
            "patch_sha256": hashlib.sha256(patch.read_bytes()).hexdigest() if patch.exists() else None, "repo_head": head}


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
    ap.add_argument("--max-connections", type=int, default=0, help="budget for this run, every attempt counted (0: none)")
    ap.add_argument("--min-valid", type=int, default=0, help="re-run a cell until it has this many valid sessions (bounded by the budget)")
    args = ap.parse_args()
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    BUDGET.limit = args.max_connections
    BUDGET.log = out / "attempts.jsonl"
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
    done = [0]
    lock = threading.Lock()

    def run_jobs() -> None:
        total = jobs.qsize()
        print(json.dumps({"jobs": total, "budget_used": BUDGET.used, "budget": BUDGET.limit}), flush=True)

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
                        print(json.dumps({"done": done[0], "variant": v, "scenario": sc, "rep": rep, "error": meta.get("error"),
                                          "secs": round(meta.get("ended", meta["started"]) - meta["started"]), "budget_used": BUDGET.used}), flush=True)
            finally:
                w.stop()

        threads = [threading.Thread(target=work, args=(i,)) for i in range(args.workers)]
        for t in threads:
            t.start()
            time.sleep(3)
        for t in threads:
            t.join()

    run_jobs()
    # Top up: every scenario gets `min_valid` valid sessions, spread over its sub-cases (rep % 3: orientation,
    # gesture, dance kind), as far as the budget goes. Invalid sessions stay in the data and count as failures
    # of the service, not of the prompt.
    from score import MIN_VALID, SUBCASES, cell, score_session
    from trace import load
    for _ in range(4):
        if not args.min_valid or (BUDGET.limit and BUDGET.used >= BUDGET.limit):
            break
        for v in variants:
            for sc in args.scenarios.split(","):
                dirs = [d for d in (out / v).glob(f"{sc}-*") if (d / "meta.json").exists()]
                reps = {int(d.name.rsplit("-", 1)[1]) for d in dirs}
                rows = [score_session(load(d)) for d in dirs]
                # A valid sample is complete: connected, not failed by the service, not censored, and scored (C614-M5).
                valid = [r for r in rows if r.get("connected") and not r.get("invalid") and r.get("success") is not None]
                # The same cells as the scorer (S8 dance and endless dance apart, by rep % 3) and every sub-case once (C614-M3/M6).
                need_by_mod: dict = {}
                if sc == "S8_motion":
                    dance_n = sum(1 for r in valid if cell(r) == "S8_dance")
                    loop_n = sum(1 for r in valid if cell(r) == "S8_loop_stop")
                    need_by_mod = {0: max(0, args.min_valid - dance_n), 2: max(0, args.min_valid - loop_n)}
                else:
                    total_need = max(0, args.min_valid - len(valid))
                    mods = SUBCASES.get(sc, 0)
                    seen = {r["rep"] % 3 for r in valid}
                    for m in range(3):
                        if mods and m not in seen:
                            need_by_mod[m] = 1
                    extra = total_need - sum(need_by_mod.values())
                    for _k in range(max(0, extra)):
                        m = min(range(3), key=lambda k: (need_by_mod.get(k, 0) + sum(1 for r in valid if r["rep"] % 3 == k)))
                        need_by_mod[m] = need_by_mod.get(m, 0) + 1
                nxt = max(reps, default=-1) + 1
                for m, n in need_by_mod.items():
                    for _k in range(n):
                        while nxt % 3 != m or nxt in reps:
                            nxt += 1
                        jobs.put((v, sc, nxt))
                        reps.add(nxt)
        if jobs.empty():
            break
        run_jobs()


if __name__ == "__main__":
    main()
