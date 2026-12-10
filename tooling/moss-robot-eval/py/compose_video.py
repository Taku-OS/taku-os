"""Turns one demo take (demo.py) into a captioned video: the continuous stage recording, with what was
fed to the engine as the user's speech, the model's transcript, every tool call and result, the
engine's notes to the model, and the simulator's ground truth. The archived audio (the synthesised
user speech and the model's own audio, both only ever written to files) is laid on the same timeline.

Usage (uno-q venv): python compose_video.py <take_dir> <out.mp4> [--title "..."]
"""
from __future__ import annotations

import argparse
import json
import subprocess
import sys
import wave
from pathlib import Path

import cv2
import numpy as np
from PIL import Image, ImageDraw, ImageFont

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from session import tts  # noqa: E402

FONT = "/System/Library/Fonts/Hiragino Sans GB.ttc"
W, H = 1920, 1080
FPS = 25
GOAL_FACE_X = 300.0

TOOL_ZH = {"robot_execute_motion": "走动", "robot_recover": "起身", "robot_stop": "停止", "robot_gesture": "手势", "robot_play_motion": "动作"}
NOTE_ZH = {
    "MOZI is still lying on the floor": "MOZI 倒在地上，请立即调用 robot_recover（引擎提示，非用户）",
    "you did not call a tool": "MOZI 已停下但你没调用工具，未到目标就继续走（引擎续步提醒）",
    "the user stopped MOZI": "用户已叫停 MOZI，在用户新指令前不得再动（引擎提示）",
    "stopped at the robot itself": "MOZI 在机器人端被停（引擎提示）",
}


def font(size: int) -> ImageFont.FreeTypeFont:
    return ImageFont.truetype(FONT, size)


def load_take(take: Path) -> dict:
    meta = json.loads((take / "meta.json").read_text())
    sdir = take / "session"
    events = [json.loads(l) for l in (sdir / "host_events.jsonl").read_text().splitlines() if l.strip()]
    truth = [json.loads(l) for l in (sdir / "truth.jsonl").read_text().splitlines() if l.strip()]
    marks = json.loads((sdir / "marks.json").read_text())
    return {"meta": meta, "events": events, "truth": truth, "marks": marks, "dir": sdir}


def timeline(t: dict) -> tuple[list, list, float]:
    """Log lines (time, kind, text) and live caption spans; times are seconds on the video."""
    off = t["meta"]["session_t0"] - t["meta"]["rec_t_start"]
    log, live = [], []
    said = {m["id"]: m["text"] for m in t["marks"] if m["mark"] == "say"}
    for m in t["marks"]:
        if m["mark"] == "push":
            log.append((m["wt"] + off, "测试", "测评程序在舞台里把 MOZI 推倒（模拟意外跌倒）"))
    calls = {}
    partial = None
    for e in t["events"]:
        vt = e["wt"] + off
        if e["type"] == "mic_start":
            text = said.get(e["data"]["id"], "")
            log.append((vt, "用户", f"{text}（程序合成语音，直接以 PCM 送入）"))
            live.append(("user", vt, vt + 4.5, text))
        if e["type"] != "ws_in" and e["type"] != "ws_out":
            continue
        f = e["data"].get("frame")
        if not isinstance(f, dict):
            continue
        a, d = f.get("action", ""), f.get("data") or {}
        if e["type"] == "ws_in":
            if a == "output.transcript.updated":
                partial = (vt, d.get("text", ""))
                live.append(("model", vt, vt + 3.0, d.get("text", "")))
            elif a == "output.transcript.done":
                log.append((vt, "模型", d.get("text", "").strip()))
                live.append(("model", vt, vt + 4.0, d.get("text", "").strip()))
            elif a == "input.transcript.done":
                log.append((vt, "识别", f"MOSS-Live 听到：{d.get('text', '')}"))
            elif a == "response.function_call_arguments.done":
                cid = d.get("call_id")
                if cid in calls:
                    continue
                calls[cid] = d.get("name")
                args = d.get("arguments") or "{}"
                try:
                    args = json.dumps(json.loads(args), ensure_ascii=False)
                except ValueError:
                    pass
                name = d.get("name", "")
                log.append((vt, "调用", f"{name}（{TOOL_ZH.get(name, '')}） {args}"))
                live.append(("tool", vt, vt + 6.0, f"调用 {name} {args}"))
        else:
            if a == "conversation.item.create" and (f.get("item") or {}).get("type") == "function_call_output":
                try:
                    o = json.loads(f["item"]["output"])
                except ValueError:
                    continue
                bits = [f"ok={o.get('ok')}"]
                for k in ("outcome", "code", "error"):
                    if o.get(k):
                        bits.append(f"{k}={o[k]}")
                tool = o.get("tool", "")
                log.append((vt, "结果", f"{tool} → " + ", ".join(bits)))
                live.append(("result", vt, vt + 6.0, f"结果 {tool}: " + ", ".join(bits)))
            elif a in ("session.commentary.append", "session.thinking.append"):
                text = f.get("content", "")
                zh = next((v for k, v in NOTE_ZH.items() if k in text), None)
                if zh:
                    log.append((vt, "引擎", zh))
    log.sort(key=lambda r: r[0])
    return log, live, off


def wrap(draw: ImageDraw.ImageDraw, text: str, f: ImageFont.FreeTypeFont, width: int) -> list[str]:
    lines, cur = [], ""
    for ch in text:
        if draw.textlength(cur + ch, font=f) > width:
            lines.append(cur)
            cur = ch
        else:
            cur += ch
    if cur:
        lines.append(cur)
    return lines


COLORS = {"用户": (255, 214, 102), "模型": (125, 211, 252), "调用": (190, 242, 100), "结果": (226, 232, 240),
          "引擎": (251, 146, 60), "识别": (148, 163, 184), "测试": (248, 113, 113)}


def audio_track(t: dict, off: float, seconds: float, path: Path) -> None:
    rate = 48000
    track = np.zeros(int((seconds + 2) * rate), np.float32)
    said = {m["id"]: m["text"] for m in t["marks"] if m["mark"] == "say"}
    voice = "Tingting"
    for e in t["events"]:
        if e["type"] == "mic_start":
            pcm = np.frombuffer(tts(said[e["data"]["id"]], voice).read_bytes(), np.int16).astype(np.float32) / 32768
            up = np.interp(np.arange(len(pcm) * 3) / 3.0, np.arange(len(pcm)), pcm)
            i = int((e["wt"] + off) * rate)
            track[i:i + len(up)] += up[: max(0, len(track) - i)]
    # The model's audio: every piece the fake speaker took, at the time it took it (harness clock mapped to the session's).
    idx = t["dir"] / "model_audio_index.txt"
    raw = t["dir"] / "model_audio_48000hz_s16le.pcm"
    if idx.exists() and raw.exists():
        pairs = [(e["t"], e["wt"]) for e in t["events"] if "t" in e]
        shift = float(np.median([wt - ht / 1000 for ht, wt in pairs]))
        data = np.frombuffer(raw.read_bytes(), np.int16).astype(np.float32) / 32768
        pos = 0
        for line in idx.read_text().split("\n"):
            if not line.strip():
                continue
            ms, r, n = (int(x) for x in line.split())
            n //= 2
            chunk = data[pos:pos + n]
            pos += n
            if r != rate:
                continue
            i = int((ms / 1000 + shift + off) * rate)
            if 0 <= i < len(track):
                track[i:i + len(chunk)] += chunk[: len(track) - i]
    pcm16 = (np.clip(track, -1, 1) * 32767).astype(np.int16)
    with wave.open(str(path), "w") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(rate)
        w.writeframes(pcm16.tobytes())


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("take")
    ap.add_argument("out")
    ap.add_argument("--title", default="")
    args = ap.parse_args()
    t = load_take(Path(args.take))
    log, live, off = timeline(t)
    cap = cv2.VideoCapture(t["meta"]["video"])
    frames = []
    while True:
        ok, img = cap.read()
        if not ok:
            break
        frames.append((cap.get(cv2.CAP_PROP_POS_MSEC) / 1000.0, img))
    end = min(frames[-1][0], t["truth"][-1]["wt"] + off) if frames else 0
    wav = Path(args.out).with_suffix(".wav")
    audio_track(t, off, end, wav)
    ff = subprocess.Popen(["/opt/homebrew/bin/ffmpeg", "-y", "-loglevel", "error", "-f", "rawvideo", "-pix_fmt", "rgb24", "-s", f"{W}x{H}",
                           "-r", str(FPS), "-i", "-", "-i", str(wav), "-c:v", "libx264", "-preset", "medium", "-crf", "20", "-pix_fmt", "yuv420p",
                           "-c:a", "aac", "-b:a", "128k", "-shortest", "-movflags", "+faststart", args.out], stdin=subprocess.PIPE)
    f_title, f_log, f_cap, f_small = font(26), font(19), font(30), font(20)
    truth = t["truth"]
    ti = fi = 0
    n = int(end * FPS)
    for k in range(n):
        now = k / FPS
        while fi + 1 < len(frames) and frames[fi + 1][0] <= now:
            fi += 1
        while ti + 1 < len(truth) and truth[ti + 1]["wt"] + off <= now:
            ti += 1
        canvas = Image.new("RGB", (W, H), (15, 18, 24))
        stage = cv2.cvtColor(frames[fi][1], cv2.COLOR_BGR2RGB)
        canvas.paste(Image.fromarray(stage).resize((1280, 720)), (0, 56))
        d = ImageDraw.Draw(canvas)
        d.text((16, 12), args.title, font=f_title, fill=(240, 240, 240))
        d.text((W - 190, 12), f"{int(now // 60):02d}:{now % 60:05.2f}", font=f_title, fill=(240, 240, 240))
        tr = truth[ti]
        gap = GOAL_FACE_X - tr["x"]
        d.text((16, 56 + 720 + 8), f"模拟器真值：MOZI 中心距绿墙 {gap:.0f} cm · 姿态 {tr['mozi_mode']} · 朝向 {tr['hdg']:.0f}°（仅供观看，模型看不到）",
               font=f_small, fill=(148, 163, 184))
        # Event log, newest at the bottom.
        x0, y0, wpanel = 1296, 60, W - 1296 - 16
        d.text((x0, y0), "事件记录（程序注入的指令 / 模型 / 工具 / 引擎）", font=f_small, fill=(200, 200, 200))
        rows = []
        for vt, kind, text in log:
            if vt > now:
                break
            for i, line in enumerate(wrap(d, f"{int(vt // 60):02d}:{vt % 60:04.1f} [{kind}] {text}", f_log, wpanel)):
                rows.append((kind, line if i == 0 else "      " + line))
        y = y0 + 34
        for kind, line in rows[-30:]:
            d.text((x0, y), line, font=f_log, fill=COLORS.get(kind, (220, 220, 220)))
            y += 25
        # Live captions under the stage.
        yb = 56 + 720 + 44
        for who, label, color in (("user", "用户（程序注入）", COLORS["用户"]), ("model", "模型（转写）", COLORS["模型"]), ("tool", "工具", COLORS["调用"]), ("result", "结果", COLORS["结果"])):
            cur = [c for c in live if c[0] == who and c[1] <= now <= c[2]]
            if cur:
                text = f"{label}：{cur[-1][3]}"
                for line in wrap(d, text, f_cap, 1240)[:2]:
                    d.text((16, yb), line, font=f_cap, fill=color)
                    yb += 40
        ff.stdin.write(canvas.tobytes())
    ff.stdin.close()
    ff.wait()
    wav.unlink(missing_ok=True)
    print(json.dumps({"out": args.out, "seconds": round(end, 1), "frames": n}))


if __name__ == "__main__":
    main()
