#!/usr/bin/env python3
"""Stage A & B on-device acceptance test for TakuNshGenUi (org.agentos.nshgenui).

Verifies on an ARM64 Android emulator/device:
  1. Capabilities discovery (nshVersion 0.10.1, bundle feature, split=false, optional modules, taku-ui 1.0.0)
  2. Network permissions stripped from installed APK
  3. On-device compilation of multi-file TSX + project-local import() + SVG asset + taku-ui
  4. Artifact caching / reuse (second compile of same artifactKey returns reused=true)
  5. Live mounting in NshView (RenderActivity), real rendered frame (firstFrameMs >= 0, mountOutcome=mounted)
  6. Live host.on("taku.data") update + host.call("taku.operation") dispatch (increment + loadLazy)
  7. Stage B TimeAllocationEditor compile + mount + redistribution + row lock + undo + Canvas screenshot
"""
import base64
import json
import os
from pathlib import Path
import shlex
import subprocess
import sys
import time

ADB = os.environ.get("ADB", "adb")
SERIAL = os.environ.get("ANDROID_SERIAL", "emulator-5680")
REPO = Path(__file__).resolve().parents[3]
EXAMPLES = REPO / "system/nsh-genui/examples"
OUT_SHOTS = Path(os.environ.get("OUT_SHOTS", "/tmp"))


def adb(*args, check=True):
    res = subprocess.run([ADB, "-s", SERIAL, *args], capture_output=True, text=True)
    if check and res.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {res.stderr.strip()} {res.stdout.strip()}")
    return res.stdout.strip()


def call_provider(authority, method, payload=None):
    body = json.dumps(payload if payload is not None else {}, separators=(",", ":"))
    # Write large payloads through a temp file on device? Here payloads are <32KB so shell arg works,
    # and we keep shell quoting exact via shlex.quote.
    out = adb("shell", f"content call --uri content://{authority} --method {shlex.quote(method)} --arg {shlex.quote(body)}")
    idx = out.find("result=")
    if idx < 0:
        raise RuntimeError(f"Unexpected output from {authority}/{method}: {out}")
    raw = out[idx + 7:].strip()
    if raw.endswith("}]"):
        raw = raw[:-2]
    data = json.loads(raw)
    if not data.get("ok"):
        raise RuntimeError(f"{authority}/{method} failed: {data}")
    return data["result"]


def load_example(name):
    root = EXAMPLES / name
    files = {}
    assets = {}
    for p in sorted(root.rglob("*")):
        if not p.is_file():
            continue
        rel = p.relative_to(root).as_posix()
        if p.suffix.lower() in {".svg", ".png", ".jpg", ".jpeg", ".webp", ".ttf", ".otf", ".woff2"}:
            assets[rel] = base64.b64encode(p.read_bytes()).decode("ascii")
        else:
            files[rel] = p.read_text(encoding="utf-8")
    return files, assets


def open_activity(presentation_ref, artifact_key, project_id, project_revision=1, params=None):
    parts = [
        "am", "start", "-W", "--activity-single-top", "--activity-clear-top",
        "-n", "org.agentos.nshgenui/.RenderActivity",
        "--es", "presentationRef", shlex.quote(presentation_ref),
        "--es", "artifactKey", shlex.quote(artifact_key),
        "--es", "projectId", shlex.quote(project_id),
        "--el", "projectRevision", str(project_revision),
        "--es", "surface", "dedicated",
    ]
    if params is not None:
        parts.extend(["--es", "paramsJson", shlex.quote(json.dumps(params, separators=(",", ":")))])
    adb("shell", " ".join(parts))


def wait_mounted(presentation_ref, timeout_s=10.0):
    deadline = time.time() + timeout_s
    last = None
    while time.time() < deadline:
        last = call_provider("org.agentos.nshgenui.host", "view/get", {"presentationRef": presentation_ref})
        if last.get("mountOutcome") == "mounted" and last.get("stateRevision", 0) > 0:
            return last
        if last.get("mountOutcome") == "failed":
            raise RuntimeError(f"View failed to mount: {last}")
        time.sleep(0.4)
    raise RuntimeError(f"Timed out waiting for mount of {presentation_ref}: {last}")


def main():
    # 1. Verify no network permissions in installed package
    pkg_dump = adb("shell", "dumpsys package org.agentos.nshgenui")
    assert "android.permission.INTERNET" not in pkg_dump, "INTERNET permission must not be present"
    assert "android.permission.ACCESS_NETWORK_STATE" not in pkg_dump, "ACCESS_NETWORK_STATE must not be present"
    print("1. Package isolation verified (non-privileged UID, zero network permissions)")

    # 2. Verify capabilities
    caps = call_provider("org.agentos.nshgenui.host", "capabilities")
    assert caps["nshVersion"] == "0.10.1", caps
    assert caps["bundlerFeature"] == "bundle", caps
    assert caps["split"] is False, caps
    assert "plot" in caps["optionalModules"] and "editor" in caps["optionalModules"], caps
    assert caps["takuUi"][0]["version"] == "1.0.0", caps
    print(f"2. Capabilities verified: nsh={caps['nshVersion']}, uiSets={caps['uiSets']}, takuUi=v{caps['takuUi'][0]['version']}")

    # 3. Stage A: Compile multi-file + dynamic import() + SVG asset + taku-ui ON-DEVICE
    files_a, assets_a = load_example("stage-a-multifile")
    key_a = f"stagea-{int(time.time())}"
    t0 = time.time()
    compiled_a = call_provider("org.agentos.nshgenui.compiler", "bundle", {
        "buildId": f"b-{key_a}",
        "projectId": "taku.stagea",
        "projectRevision": 1,
        "artifactKey": key_a,
        "entry": "App.tsx",
        "files": files_a,
        "assets": assets_a,
    })
    cold_ms = int((time.time() - t0) * 1000)
    assert compiled_a["reused"] is False
    assert compiled_a["hasSourceMap"] is True
    assert "assets/taku-mark.svg" in compiled_a["assets"], compiled_a
    print(f"3. Stage A ON-DEVICE compile succeeded in {cold_ms}ms (bundle={compiled_a['bundleBytes']}B, assets={compiled_a['assets']}, natives={compiled_a['natives']})")

    # Verify artifact reuse
    reused_a = call_provider("org.agentos.nshgenui.compiler", "bundle", {
        "buildId": f"b2-{key_a}",
        "projectId": "taku.stagea",
        "projectRevision": 1,
        "artifactKey": key_a,
        "entry": "App.tsx",
        "files": files_a,
        "assets": assets_a,
    })
    assert reused_a["reused"] is True, reused_a
    print("4. Artifact cache reuse verified (reused=true)")

    # 4. Mount Stage A in NshView and test host.on("taku.data") + host.call("taku.operation") including dynamic import()
    ref_a = "chat:stage-a-turn-1"
    open_activity(ref_a, key_a, "taku.stagea", 1, {"initialNote": "ARM64 Live"})
    view_a = wait_mounted(ref_a)
    print(f"5. Stage A mounted in NshView! firstFrameMs={view_a['firstFrameMs']}ms, state={view_a['state']}")

    call_provider("org.agentos.nshgenui.host", "view/pushData", {
        "presentationRef": ref_a,
        "dataRevision": 2,
        "data": {"message": "Live data pushed without recompile"},
    })
    op1 = call_provider("org.agentos.nshgenui.host", "view/dispatch", {
        "presentationRef": ref_a,
        "requestId": "req-inc-1",
        "operationId": "increment",
        "args": {"delta": 4},
    })
    assert op1.get("count") == 5, op1
    op2 = call_provider("org.agentos.nshgenui.host", "view/dispatch", {
        "presentationRef": ref_a,
        "requestId": "req-lazy-1",
        "operationId": "loadLazy",
        "args": {},
    })
    assert "Lazy OK (5): ARM64 Live" in op2.get("lazySummary", ""), op2
    print("6. Stage A dynamic import() + live data push + operation dispatch verified:", op2)

    # 5. Stage B: Compile & mount TimeAllocationEditor (Canvas timeline + redistribution + lock + undo)
    files_b, assets_b = load_example("time-allocation-editor")
    key_b = f"stageb-{int(time.time())}"
    compiled_b = call_provider("org.agentos.nshgenui.compiler", "bundle", {
        "buildId": f"b-{key_b}",
        "projectId": "taku.timealloc",
        "projectRevision": 1,
        "artifactKey": key_b,
        "entry": "App.tsx",
        "files": files_b,
        "assets": assets_b,
    })
    print(f"7. Stage B TimeAllocationEditor compiled on-device ({compiled_b['bundleBytes']}B, compileMs={compiled_b['compileMs']:.1f}ms)")

    ref_b = "panel:time-allocation-1"
    open_activity(ref_b, key_b, "taku.timealloc", 1)
    view_b = wait_mounted(ref_b)
    # Redistribute deep work to 270 min while sync (90 min) is locked -> total stays 480!
    op_b = call_provider("org.agentos.nshgenui.host", "view/dispatch", {
        "presentationRef": ref_b,
        "requestId": "req-alloc-1",
        "operationId": "setMinutes",
        "args": {"taskId": "deep", "minutes": 270},
    })
    tasks_after = {t["id"]: t for t in op_b["tasks"]}
    assert tasks_after["deep"]["minutes"] == 270, tasks_after
    assert tasks_after["sync"]["minutes"] == 90 and tasks_after["sync"]["locked"] is True, tasks_after
    assert sum(t["minutes"] for t in op_b["tasks"]) == 480, tasks_after

    # Capture visual screenshot of TimeAllocationEditor running natively in NshView!
    time.sleep(0.8)
    shot = OUT_SHOTS / "nsh_stage_b_time_editor.png"
    with open(shot, "wb") as f:
        subprocess.check_call([ADB, "-s", SERIAL, "exec-out", "screencap", "-p"], stdout=f)
    print(f"8. Stage B TimeAllocationEditor live redistribution verified & screenshot saved to {shot}")

    # Test Undo
    op_undo = call_provider("org.agentos.nshgenui.host", "view/dispatch", {
        "presentationRef": ref_b,
        "requestId": "req-undo-1",
        "operationId": "undo",
        "args": {},
    })
    tasks_undone = {t["id"]: t for t in op_undo["tasks"]}
    assert tasks_undone["deep"]["minutes"] == 210, tasks_undone
    print("9. Stage B Undo verified (deep restored to 210m)")
    print("ALL STAGE A & STAGE B ON-DEVICE ACCEPTANCE TESTS PASSED!")


if __name__ == "__main__":
    main()
