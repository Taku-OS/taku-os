"""One eval session: the real engine (harness JVM) against MOSS-Live, the stage camera and the simulator.

Everything the user says is synthesised to a file (`say -o`, never played) and fed to the engine's
microphone as 16 kHz PCM; the model's audio is only archived by the engine's fake speaker.
"""
from __future__ import annotations

import hashlib
import json
import os
import subprocess
import threading
import time
import urllib.request
import wave
from pathlib import Path

HERE = Path(__file__).resolve().parent
TTS_DIR = HERE.parent / "out" / "tts"
JAVA = os.environ.get("EVAL_JAVA", "/opt/homebrew/opt/openjdk@21/bin/java")
NET = HERE.parents[2] / "system" / "audio-engine" / "out" / "network"
LIBS = [NET / "json-20240303.jar", NET / "okhttp-4.12.0.jar", NET / "okio-jvm-3.6.0.jar"]
VOICES = ["Tingting", "Eddy (中文（中國大陸）)", "Flo (中文（中國大陸）)", "Reed (中文（中國大陸）)"]


def tts(text: str, voice: str = "Tingting") -> Path:
    """Synthesised speech as raw 16 kHz mono PCM16. Rendered to a file only; nothing is played."""
    TTS_DIR.mkdir(parents=True, exist_ok=True)
    key = hashlib.sha1(f"{voice}|{text}".encode()).hexdigest()[:16]
    pcm = TTS_DIR / f"{key}.pcm"
    if pcm.exists():
        return pcm
    aiff, wav = TTS_DIR / f"{key}.aiff", TTS_DIR / f"{key}.wav"
    subprocess.run(["say", "-v", voice, "-r", "190", "-o", str(aiff), text], check=True)
    subprocess.run(["afconvert", "-f", "WAVE", "-d", "LEI16@16000", "-c", "1", str(aiff), str(wav)], check=True)
    with wave.open(str(wav)) as w:
        assert w.getframerate() == 16000 and w.getnchannels() == 1 and w.getsampwidth() == 2
        data = w.readframes(w.getnframes())
    # 300 ms of lead-in and 200 ms of tail, as a person pauses around a command.
    pcm.write_bytes(b"\0" * 9600 + data + b"\0" * 6400)
    aiff.unlink(missing_ok=True)
    wav.unlink(missing_ok=True)
    return pcm


def http(url: str, body: dict | None = None, token: str | None = None, timeout: float = 5.0) -> dict:
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, method="GET" if body is None else "POST")
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", f"Bearer {token}")
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.load(r)


class Session:
    def __init__(self, jar: Path, out: Path, ports: dict, key_file: str, token_file: str, voice: str = "Tingting"):
        self.out = out
        out.mkdir(parents=True, exist_ok=True)
        self.ports = ports
        self.voice = voice
        self.token = Path(token_file).read_text().strip()
        self.t0 = time.monotonic()
        self.events: list[dict] = []
        self.truth: list[dict] = []
        self.marks: list[dict] = []
        self.lock = threading.Lock()
        self.cond = threading.Condition(self.lock)
        self._stop = False
        self.proc = subprocess.Popen(
            [JAVA, "-cp", ":".join([str(jar)] + [str(p) for p in LIBS]), "org.agentos.audio.Harness", "--out", str(out), "--key-file", key_file,
             "--camera-port", str(ports["camera"]), "--gateway", f"http://127.0.0.1:{ports['web']}",
             "--robot-token-file", token_file],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=open(out / "jvm.stderr", "w"), text=True, bufsize=1)
        self._reader = threading.Thread(target=self._read, daemon=True)
        self._poller = threading.Thread(target=self._poll, daemon=True)
        self._reader.start()
        self._poller.start()

    def now(self) -> float:
        return round(time.monotonic() - self.t0, 3)

    def _read(self) -> None:
        for line in self.proc.stdout:
            try:
                ev = json.loads(line)
            except ValueError:
                continue
            ev["wt"] = self.now()
            with self.cond:
                self.events.append(ev)
                self.cond.notify_all()

    def _poll(self) -> None:
        while not self._stop:
            try:
                d = http(f"http://127.0.0.1:{self.ports['admin']}/truth", timeout=2)
                d["wt"] = self.now()
                with self.lock:
                    self.truth.append(d)
            except Exception:
                pass
            time.sleep(0.2)

    def mark(self, what: str, **kw) -> None:
        with self.lock:
            self.marks.append({"wt": self.now(), "mark": what, **kw})

    def send(self, cmd: dict) -> None:
        self.proc.stdin.write(json.dumps(cmd, ensure_ascii=False) + "\n")
        self.proc.stdin.flush()

    def wait_for(self, pred, timeout: float) -> dict | None:
        """Waits for an event matching pred among events after now."""
        end = time.monotonic() + timeout
        with self.cond:
            start = len(self.events)
            while True:
                for ev in self.events[start:]:
                    if pred(ev):
                        return ev
                start = len(self.events)
                left = end - time.monotonic()
                if left <= 0:
                    return None
                self.cond.wait(left)

    def ready(self, timeout: float = 30) -> bool:
        ok = self.wait_for(lambda e: e["type"] == "ready" or e["type"] == "failed", timeout)
        if not ok or ok["type"] != "ready":
            return False
        time.sleep(3.0)  # the first key frames reach the model
        return True

    def say(self, text: str, wait: bool = True) -> float:
        pcm = tts(text, self.voice)
        uid = f"u{len(self.marks)}"
        self.mark("say", text=text, id=uid)
        self.send({"op": "say", "id": uid, "pcm": str(pcm), "text": text})
        if wait:
            ev = self.wait_for(lambda e: e["type"] == "mic_end" and e["data"].get("id") == uid, 30)
            t = ev["wt"] if ev else self.now()
            self.mark("said", text=text, id=uid)
            return t
        return self.now()

    def estop(self) -> None:
        self.mark("estop")
        self.send({"op": "estop"})

    def robot_side_stop(self) -> None:
        self.mark("robot_side_stop")
        http(f"http://127.0.0.1:{self.ports['web']}/api/robot/stop", {}, token=self.token)

    def latest(self) -> dict:
        with self.lock:
            return dict(self.truth[-1]) if self.truth else {}

    def quiet_for(self, seconds: float, timeout: float, first_response: float = 60.0) -> bool:
        """Waits for the end of what the last user turn (or stop, or push) set off, in three windows:

        1. the first response: until the model answered (speech, audio or a tool call) after it, at most
           `first_response` seconds. Silence before that is never taken for an end (C614-M5).
        2. activity: while the model speaks, its audio is still playing, or MOZI moves, nothing ends.
        3. quiet: `seconds` with none of that ends the wait.
        `timeout` bounds the whole wait. When a window runs out, a `censored` mark records it, so a cut
        observation is never scored as a complete one. Returns True when the wait ended by quiet.
        """
        start = self.now()
        with self.lock:
            said = [m["wt"] for m in self.marks if m["mark"] in ("said", "estop", "robot_side_stop", "push")]
        since = said[-1] if said else start
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            answered, playing = False, False
            with self.lock:
                last = start
                for ev in self.events[-1500:]:
                    if ev["type"] == "ws_in":
                        f = ev["data"].get("frame")
                        kind = f.get("action", "") if isinstance(f, dict) else ""
                        if kind.startswith(("output.", "response.function", "response.audio")):
                            last = max(last, ev["wt"])
                            if ev["wt"] > since:
                                answered = True
                    elif ev["type"] == "live" and ev["data"].get("kind") == "Playback":
                        playing = "state=speaking" in ev["data"].get("event", "")
                        last = max(last, ev["wt"])
                for tr in self.truth[-300:]:
                    if tr.get("is_moving") or tr.get("control_mode") not in ("idle", None) or tr.get("mozi_mode") in ("WALK", "RECOVER"):
                        last = max(last, tr["wt"])
            now = self.now()
            if not answered:
                if now - since > first_response:
                    self.mark("censored", window="first_response", waited=round(now - since, 1))
                    return False
            elif not playing and now - last >= seconds:
                return True
            time.sleep(0.5)
        self.mark("censored", window="timeout", waited=round(self.now() - start, 1))
        return False

    def close(self) -> None:
        try:
            self.send({"op": "close"})
            self.proc.wait(timeout=10)
        except Exception:
            self.proc.kill()
            try:
                self.proc.wait(timeout=5)
            except Exception:
                pass
        self._stop = True
        # Everything the JVM wrote is read before the session is saved.
        self._reader.join(timeout=10)
        self._poller.join(timeout=5)
        with self.lock:
            (self.out / "host_events.jsonl").write_text("\n".join(json.dumps(e, ensure_ascii=False) for e in self.events))
            (self.out / "truth.jsonl").write_text("\n".join(json.dumps(t, ensure_ascii=False) for t in self.truth))
            (self.out / "marks.json").write_text(json.dumps(self.marks, ensure_ascii=False, indent=1))
