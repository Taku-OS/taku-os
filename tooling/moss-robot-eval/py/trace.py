"""Reads one saved session into a timeline: what the user said, what the model heard, said and called,
what the engine answered, and where MOZI was. Used by score.py and for reading runs by eye."""
from __future__ import annotations

import json
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path


@dataclass
class Trace:
    dir: Path
    meta: dict
    marks: list
    truth: list
    calls: list = field(default_factory=list)      # {wt, name, args, call_id}
    outputs: list = field(default_factory=list)    # {wt, call_id, output}
    notes: list = field(default_factory=list)      # {wt, kind, text}
    said: list = field(default_factory=list)       # {wt, text} model speech (final transcripts)
    heard: list = field(default_factory=list)      # {wt, text} final input transcripts
    logs: list = field(default_factory=list)
    errors: list = field(default_factory=list)
    connected: bool = False
    video_frames: int = 0
    rtts: list = field(default_factory=list)       # the engine's measured round trip to MOSS-Live, ms
    ended: list = field(default_factory=list)      # {wt, status} provider response.ended


def load(d: Path) -> Trace:
    d = Path(d)
    meta = json.loads((d / "meta.json").read_text()) if (d / "meta.json").exists() else {}
    marks = json.loads((d / "marks.json").read_text()) if (d / "marks.json").exists() else []
    truth = [json.loads(l) for l in (d / "truth.jsonl").read_text().splitlines() if l.strip()] if (d / "truth.jsonl").exists() else []
    tr = Trace(d, meta, marks, truth)
    seen = set()
    path = d / "host_events.jsonl"
    if not path.exists():
        return tr
    for line in path.read_text().splitlines():
        if not line.strip():
            continue
        e = json.loads(line)
        t, data, wt = e["type"], e["data"], e["wt"]
        if t == "live" and data.get("kind") == "Connection":
            m = re.search(r"rttMs=(\d+)", data.get("event", ""))
            if m:
                tr.rtts.append(int(m.group(1)))
        if t == "meter":
            tr.video_frames += data.get("frames", 0)
        if t == "ready":
            tr.connected = True
        if t == "failed":
            tr.errors.append({"wt": wt, "code": data.get("code")})
        if t == "log":
            tr.logs.append({"wt": wt, "msg": data.get("msg", "")})
        if t not in ("ws_in", "ws_out"):
            continue
        f = data.get("frame")
        if not isinstance(f, dict):
            continue
        action = f.get("action", "")
        fd = f.get("data") or {}
        if t == "ws_in":
            items = []
            if action == "response.function_call_arguments.done":
                items = [fd]
            elif action == "response.done":
                items = [o for o in (fd.get("response") or {}).get("output", []) if o.get("type") == "function_call"]
            for it in items:
                cid = it.get("call_id") or it.get("item_id")
                if cid in seen:
                    continue
                seen.add(cid)
                try:
                    args = json.loads(it.get("arguments") or "{}")
                except ValueError:
                    args = {"_raw": it.get("arguments")}
                tr.calls.append({"wt": wt, "name": it.get("name"), "args": args, "call_id": cid})
            if action == "output.transcript.done":
                tr.said.append({"wt": wt, "text": fd.get("text", "")})
            if action == "input.transcript.done":
                tr.heard.append({"wt": wt, "text": fd.get("text", "")})
            if action == "response.ended":
                tr.ended.append({"wt": wt, "status": fd.get("status")})
            if action == "error":
                tr.errors.append({"wt": wt, "provider_error": fd})
        else:
            if action == "conversation.item.create":
                item = f.get("item") or {}
                if item.get("type") == "function_call_output":
                    try:
                        out = json.loads(item.get("output") or "{}")
                    except ValueError:
                        out = {"_raw": item.get("output")}
                    tr.outputs.append({"wt": wt, "call_id": item.get("call_id"), "output": out})
            elif action in ("session.commentary.append", "session.thinking.append"):
                tr.notes.append({"wt": wt, "kind": action.split(".")[1], "text": f.get("content") or json.dumps(f, ensure_ascii=False)})
    return tr


def truth_at(tr: Trace, wt: float) -> dict:
    best = None
    for s in tr.truth:
        if s["wt"] <= wt:
            best = s
        else:
            break
    return best or (tr.truth[0] if tr.truth else {})


def show(d: Path) -> None:
    tr = load(d)
    rows = [(m["wt"], "MARK", json.dumps({k: v for k, v in m.items() if k != "wt"}, ensure_ascii=False)) for m in tr.marks]
    rows += [(c["wt"], "CALL", f"{c['name']} {json.dumps(c['args'], ensure_ascii=False)}") for c in tr.calls]
    rows += [(o["wt"], "RESULT", json.dumps({k: o["output"].get(k) for k in ("ok", "outcome", "code", "error", "status")}, ensure_ascii=False)) for o in tr.outputs]
    rows += [(n["wt"], "NOTE", n["kind"] + ": " + n["text"][:140]) for n in tr.notes]
    rows += [(s["wt"], "MODEL", s["text"]) for s in tr.said]
    rows += [(h["wt"], "HEARD", h["text"]) for h in tr.heard]
    rows += [(e["wt"], "ERROR", json.dumps(e, ensure_ascii=False)[:200]) for e in tr.errors]
    rows += [(l["wt"], "LOG", l["msg"][:150]) for l in tr.logs if any(k in l["msg"] for k in ("robot stop", "stall", "voiceStop", "nudge", "robot state"))]
    last = None
    for s in tr.truth[::5]:
        key = (round(s["x"]), round(s["y"]), round(s["hdg"]), s["mozi_mode"])
        if key != last:
            rows.append((s["wt"], "TRUTH", f"x={s['x']} y={s['y']} hdg={s['hdg']} mode={s['mozi_mode']} ctl={s['control_mode']} nav={s['nav_status']}"))
            last = key
    print(f"== {d} {tr.meta.get('scenario')} rep={tr.meta.get('rep')} camera={tr.meta.get('camera')} err={tr.meta.get('error')}")
    for wt, k, txt in sorted(rows, key=lambda r: r[0]):
        print(f"{wt:7.2f} {k:6} {txt}")


if __name__ == "__main__":
    for p in sys.argv[1:]:
        show(Path(p))
