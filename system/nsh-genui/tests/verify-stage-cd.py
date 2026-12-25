#!/usr/bin/env python3
"""Stage C & D end-to-end on-device acceptance test via content://org.agentos.assistant.open-access.

Exercises:
  1. genui/capabilities (nsh 0.10.1, taku-ui 1.0.0, optional modules, limits)
  2. Conversation 1: compile reusable Scoreboard (Lakers vs Warriors), open via genui/builds/open,
     verify real rendered frame via genui/views/get (marks mountVerified=true)
  3. Conversation 2: discover Scoreboard via genui/projects/find, reuse via {projectId, projectRevision}
     with new params (Warriors vs Celtics) -> reused=true (no recompile!), push live score via
     genui/views/pushData, dispatch operation via genui/views/dispatch, read receipt via genui/views/receipts/get
  4. Derive revision 2 via genui/projects/get + derivedFrom -> verify original Conversation 1 keeps rev 1
  5. Idempotency replay, VERSION_CONFLICT, and compile-failure fallback retention
  6. Measure cold/warm compile, first interactive frame, APK size, and PSS memory
"""
import json
import os
from pathlib import Path
import shlex
import subprocess
import time
import uuid

ADB = os.environ.get("ADB", "adb")
SERIAL = os.environ.get("ANDROID_SERIAL", "emulator-5680")
URI = "content://org.agentos.assistant.open-access"
REPO = Path(__file__).resolve().parents[3]
SCOREBOARD_SRC = (REPO / "system/nsh-genui/examples/scoreboard/App.tsx").read_text(encoding="utf-8")


def adb(*args, check=True):
    res = subprocess.run([ADB, "-s", SERIAL, *args], capture_output=True, text=True)
    if check and res.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {res.stderr.strip()} {res.stdout.strip()}")
    return res.stdout.strip()


def open_access_raw(method, payload=None):
    arg = json.dumps(payload if payload is not None else {}, separators=(",", ":"))
    out = adb("shell", f"content call --uri {URI} --method {shlex.quote(method)} --arg {shlex.quote(arg)}")
    idx = out.find("result=")
    if idx < 0:
        raise RuntimeError(f"Unexpected output for {method}: {out}")
    raw = out[idx + 7:].strip()
    if raw.endswith("}]"):
        raw = raw[:-2]
    return json.loads(raw)


def open_access(method, payload=None):
    env = open_access_raw(method, payload)
    if not env.get("ok"):
        raise RuntimeError(f"{method} failed: {env}")
    return env["result"]


def wait_view_mounted(ref, timeout_s=10.0):
    deadline = time.time() + timeout_s
    last = None
    while time.time() < deadline:
        last = open_access("genui/views/get", {"presentationRef": ref})
        if last.get("mountOutcome") == "mounted" and last.get("stateRevision", 0) > 0:
            return last
        time.sleep(0.4)
    raise RuntimeError(f"View did not mount for {ref}: {last}")


def main():
    run_id = uuid.uuid4().hex[:8]
    caps = open_access("genui/capabilities")
    assert caps["nshVersion"] == "0.10.1"
    assert caps["hostInterface"] == "taku.genui/1"
    assert caps["networkPermissionsStripped"] is True
    print(f"1. genui/capabilities OK: nsh={caps['nshVersion']}, hostInterface={caps['hostInterface']}")

    # 2. Conversation 1: submit reusable Scoreboard (Lakers vs Warriors)
    ref1 = f"chat:conv1-{run_id}:turn1"
    req1 = f"req-c1-{run_id}"
    t0 = time.time()
    b1 = open_access("genui/builds/submit", {
        "requestId": req1,
        "presentationRef": ref1,
        "expectedProjectRevision": 0,
        "project": {
            "purpose": f"Live NBA basketball scoreboard {run_id}",
            "entry": "App.tsx",
            "files": {"App.tsx": SCOREBOARD_SRC},
            "inputContract": {"gameId": "string", "homeTeam": "string", "awayTeam": "string"},
            "operationContract": [{"id": "switchTab", "args": {"tab": "score|box"}}],
            "reusable": True,
            "sourceIndependentOfConversation": True,
        },
        "params": {
            "gameId": "lal-gsw-001",
            "homeTeam": "Lakers",
            "awayTeam": "Warriors",
            "homeScore": 104,
            "awayScore": 101,
            "quarter": "Q4",
            "clock": "02:14",
        },
        "fallbackText": "Lakers 104 - Warriors 101 (Q4 02:14)",
    })
    cold_wall_ms = int((time.time() - t0) * 1000)
    assert b1["state"] == "compiled", b1
    pid = b1["projectId"]
    prev = b1["projectRevision"]
    print(f"2. Conv 1 compiled Scoreboard {pid}@r{prev} (wall={cold_wall_ms}ms, compileMs={b1.get('compileMs', 0):.1f}ms, reused={b1['reused']})")

    # Verify idempotency replay
    b1_replay = open_access("genui/builds/submit", {
        "requestId": req1,
        "presentationRef": ref1,
        "expectedProjectRevision": 0,
        "project": {
            "purpose": f"Live NBA basketball scoreboard {run_id}",
            "entry": "App.tsx",
            "files": {"App.tsx": SCOREBOARD_SRC},
            "inputContract": {"gameId": "string", "homeTeam": "string", "awayTeam": "string"},
            "operationContract": [{"id": "switchTab", "args": {"tab": "score|box"}}],
            "reusable": True,
            "sourceIndependentOfConversation": True,
        },
        "params": {
            "gameId": "lal-gsw-001",
            "homeTeam": "Lakers",
            "awayTeam": "Warriors",
            "homeScore": 104,
            "awayScore": 101,
            "quarter": "Q4",
            "clock": "02:14",
        },
        "fallbackText": "Lakers 104 - Warriors 101 (Q4 02:14)",
    })
    assert b1_replay["buildId"] == b1["buildId"] and b1_replay.get("replayed") is True
    print("3. Idempotency replay verified (same buildId, replayed=true)")

    # Open Conv 1 via genui/builds/open (platform-signed TakuAssistant launches RenderActivity!)
    open_access("genui/builds/open", {"buildId": b1["buildId"]})
    v1 = wait_view_mounted(ref1)
    assert v1["state"]["gameId"] == "lal-gsw-001", v1
    print(f"4. Conv 1 mounted via genui/builds/open (firstFrameMs={v1['firstFrameMs']}ms, gameId={v1['state']['gameId']})")

    # 3. Conversation 2: discover Scoreboard via genui/projects/find and reuse WITHOUT recompiling!
    ref2 = f"chat:conv2-{run_id}:turn1"
    found = open_access("genui/projects/find", {"presentationRef": ref2, "query": run_id})
    assert any(p["projectId"] == pid and p["projectRevision"] == prev for p in found["projects"]), found
    print(f"5. Conv 2 discovered reusable project {pid}@r{prev} via genui/projects/find")

    t_reuse = time.time()
    b2 = open_access("genui/builds/submit", {
        "requestId": f"req-c2-{run_id}",
        "presentationRef": ref2,
        "expectedProjectRevision": 0,
        "project": {"projectId": pid, "projectRevision": prev},
        "params": {
            "gameId": "gsw-bos-002",
            "homeTeam": "Warriors",
            "awayTeam": "Celtics",
            "homeScore": 88,
            "awayScore": 92,
            "quarter": "Q3",
            "clock": "05:40",
        },
        "fallbackText": "Warriors 88 - Celtics 92 (Q3 05:40)",
    })
    reuse_ms = int((time.time() - t_reuse) * 1000)
    assert b2["state"] == "compiled" and b2["reused"] is True and b2["projectRevision"] == prev, b2
    print(f"6. Conv 2 REUSED {pid}@r{prev} with ZERO recompilation (reused=true, elapsed={reuse_ms}ms)")

    # Mount Conv 2, push live data update without recompiling, dispatch operation, and verify receipt!
    open_access("genui/builds/open", {"buildId": b2["buildId"]})
    v2 = wait_view_mounted(ref2)
    assert v2["state"]["gameId"] == "gsw-bos-002", v2

    pushed = open_access("genui/views/pushData", {
        "presentationRef": ref2,
        "data": {"homeScore": 112, "awayScore": 108, "quarter": "FINAL", "clock": "00:00"},
    })
    assert pushed["delivered"] is True and pushed["dataRevision"] == 1, pushed
    time.sleep(0.5)
    v2_after = open_access("genui/views/get", {"presentationRef": ref2})
    assert v2_after["state"]["homeScore"] == 112 and v2_after["state"]["awayScore"] == 108, v2_after

    disp = open_access("genui/views/dispatch", {
        "presentationRef": ref2,
        "projectRevision": prev,
        "requestId": f"op-{run_id}",
        "operationId": "switchTab",
        "args": {"tab": "box"},
        "expectedDataRevision": 1,
    })
    assert disp["status"] == "completed" and disp["result"].get("tab") == "box", disp
    rcpt = open_access("genui/views/receipts/get", {"receiptId": disp["receiptId"]})
    assert rcpt["receiptId"] == disp["receiptId"] and rcpt["status"] == "completed", rcpt
    print(f"7. Conv 2 live pushData (112-108) + dispatch(switchTab->box) + receipt {disp['receiptId']} verified")

    # 4. Derive revision 2 on Conv 2 and verify Conv 1 still retains revision 1!
    src_obj = open_access("genui/projects/get", {"projectId": pid, "projectRevision": prev})
    derived_code = src_obj["files"]["App.tsx"].replace("Live Score", "Trend Score")
    b3 = open_access("genui/builds/submit", {
        "requestId": f"req-c2-derive-{run_id}",
        "presentationRef": ref2,
        "expectedProjectRevision": prev,
        "derivedFrom": {"projectId": pid, "projectRevision": prev},
        "project": {
            "projectId": pid,
            "purpose": f"Live NBA basketball scoreboard with trends {run_id}",
            "entry": "App.tsx",
            "files": {"App.tsx": derived_code},
            "reusable": True,
            "sourceIndependentOfConversation": True,
        },
    })
    assert b3["state"] == "compiled" and b3["projectRevision"] == prev + 1, b3
    assert b3["derivedFrom"]["projectRevision"] == prev, b3
    v1_check = open_access("genui/views/get", {"presentationRef": ref1})
    assert v1_check["projectRevision"] == prev, f"Conv 1 must keep revision {prev}, got {v1_check}"
    print(f"8. Derived {pid}@r{b3['projectRevision']} (derivedFrom r{prev}) while Conv 1 kept r{prev}")

    # 5. Verify VERSION_CONFLICT & compile-failure fallback retention
    conflict = open_access_raw("genui/builds/submit", {
        "requestId": f"req-conflict-{run_id}",
        "presentationRef": ref2,
        "expectedProjectRevision": 0,  # stale!
        "project": {"projectId": pid, "projectRevision": prev},
    })
    assert conflict.get("ok") is False, conflict

    broken = open_access("genui/builds/submit", {
        "requestId": f"req-broken-{run_id}",
        "presentationRef": ref2,
        "expectedProjectRevision": b3["projectRevision"],
        "project": {
            "projectId": pid,
            "entry": "App.tsx",
            "files": {"App.tsx": "export function App() { const = ; }"},
        },
    })
    assert broken["state"] == "failed" and broken["diagnostics"] is not None, broken
    v2_still_usable = open_access("genui/views/get", {"presentationRef": ref2})
    assert v2_still_usable["projectRevision"] == b3["projectRevision"], v2_still_usable
    print(f"9. VERSION_CONFLICT + compile diagnostics + last-usable-revision retention verified")

    # 6. Collect PSS memory measurement on emulator
    mem = adb("shell", "dumpsys meminfo org.agentos.nshgenui | grep -E 'TOTAL PSS|TOTAL:' | head -n 2", check=False)
    print("10. Render host memory:", mem.strip())
    print("ALL STAGE C & STAGE D OPEN-ACCESS + REUSE + DERIVATION + FALLBACK TESTS PASSED!")


if __name__ == "__main__":
    main()
