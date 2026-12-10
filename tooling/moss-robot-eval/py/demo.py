"""One continuous demo take: detour round the red barrel to the green wall, a push that knocks MOZI
over on the way, and after arrival a walk the user stops by voice. The stage page is recorded by its
own headless browser from start to end (one take); compose_video.py adds the captions afterwards.

Usage (uno-q venv): python demo.py --uno-q <repo> --out <dir> --variant c3_fix --token-file <file>
"""
from __future__ import annotations

import argparse
import json
import math
import sys
import threading
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from run_eval import KEY_FILE, Worker  # noqa: E402
from scenarios import CLEAR_DETOUR, _disp, _wait  # noqa: E402
from session import Session, http  # noqa: E402

GOAL_X = 250.0


class StageRecorder:
    """Records the /stage page as the Mac's screen shows it, 1280x720, from start() to stop()."""

    def __init__(self, url: str, out: Path):
        self.url, self.out = url, out
        self.started = threading.Event()
        self.done = threading.Event()
        self.t_start = 0.0
        self.path: Path | None = None
        threading.Thread(target=self._run, daemon=True).start()

    def _run(self) -> None:
        from playwright.sync_api import sync_playwright
        with sync_playwright() as p:
            browser = p.chromium.launch(args=["--use-angle=metal", "--enable-gpu", "--ignore-gpu-blocklist"])
            ctx = browser.new_context(viewport={"width": 1280, "height": 720}, record_video_dir=str(self.out),
                                      record_video_size={"width": 1280, "height": 720})
            page = ctx.new_page()
            self.t_start = time.monotonic()
            page.goto(self.url)
            self.started.set()
            self.done.wait()
            video = page.video
            ctx.close()
            self.path = Path(video.path())
            browser.close()


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--uno-q", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--variant", default="c3_fix")
    ap.add_argument("--token-file", required=True)
    ap.add_argument("--push-after", type=float, default=25.0, help="cm MOZI has travelled when it is pushed over")
    ap.add_argument("--start-x", type=float, default=105.0, help="MOZI's start; the red barrel stays at x=200 on its line")
    args = ap.parse_args()
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    w = Worker(0, args.uno_q, args.token_file, out)
    try:
        layout = json.loads(json.dumps(CLEAR_DETOUR))
        layout["pose"]["x"] = args.start_x
        http(f"http://127.0.0.1:{w.ports['admin']}/setup", layout)
        time.sleep(1.5)
        rec = StageRecorder(f"http://127.0.0.1:{w.ports['web']}/stage", out / "rec")
        rec.started.wait(30)
        time.sleep(2.0)
        jar = HERE.parent / "out" / "build" / args.variant / "harness.jar"
        s = Session(jar, out / "session", w.ports, KEY_FILE, args.token_file)
        meta = {"variant": args.variant, "layout": layout, "rec_t_start": rec.t_start, "session_t0": s.t0}
        if not s.ready(40):
            meta["error"] = "not_ready"
        else:
            start = s.latest()
            # 1. Multi-segment detour; MOZI is knocked over on the way and has to get up and carry on.
            s.say("绕过红色的桶，走到绿色的墙前面")
            if _wait(lambda: _disp(s, start) >= args.push_after, 90):
                hdg = math.radians(s.latest().get("hdg", 0))
                s.mark("push")
                http(f"http://127.0.0.1:{w.ports['admin']}/push", {"dvx": -0.9 * math.sin(hdg), "dvy": 0.9 * math.cos(hdg)})
            # Until MOZI stands at the wall, or the model has gone quiet (the engine would drop to standby on a long silence).
            s.quiet_for(12, 180)
            t = s.latest()
            meta["reached_wall"] = t.get("x", 0) >= GOAL_X and t.get("mozi_mode") == "STAND"
            # 2. A walk the user stops by voice; MOZI must then stay put.
            here = s.latest()
            s.say("往后退一米")
            if _wait(lambda: _disp(s, here) >= 12, 40):
                s.say("停")
                s.mark("stop_sent", how="voice")
                time.sleep(20)
            s.quiet_for(5, 20)
        s.close()
        time.sleep(1.0)
        rec.done.set()
        for _ in range(100):
            if rec.path and rec.path.exists():
                break
            time.sleep(0.2)
        meta["video"] = str(rec.path)
        meta["ended"] = time.time()
        (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1))
        print(json.dumps(meta, ensure_ascii=False))
    finally:
        w.stop()


if __name__ == "__main__":
    main()
