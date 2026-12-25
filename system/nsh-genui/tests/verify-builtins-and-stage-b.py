#!/usr/bin/env python3
"""
Device acceptance test for:
  1. Built-in NSH Feed templates & auto-seeding (Memory Evening, Memory Message,
     Dining Reservation, and Sample Feed cards).
  2. Stage B expressiveness: nsh/base/plot, Editor, RichEditor, nsh/i18n
     (en + zh-CN live switching), virtualized <List> (120 rows), and custom
     .ttf font asset (Space Grotesk).
"""
import base64
import json
import os
import shlex
import subprocess
import sys
import tempfile
import time

SERIAL = os.environ.get("ANDROID_SERIAL", "emulator-5680")
REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "../../.."))
ADB = os.environ.get("ADB", "adb")
SCRATCH = os.environ.get("NSH_SCRATCH") or tempfile.mkdtemp(prefix="nsh-stage-b-")


def adb(*args, check=True):
    cmd = [ADB, "-s", SERIAL, *args]
    r = subprocess.run(cmd, capture_output=True, text=True)
    if check and r.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed ({r.returncode}): {r.stdout}\n{r.stderr}")
    return r.stdout.strip()


def content_call(authority, method, payload):
    arg = json.dumps(payload, separators=(",", ":"))
    cmd = (
        f"content call --uri content://{authority} "
        f"--method {shlex.quote(method)} --arg {shlex.quote(arg)}"
    )
    out = adb("shell", cmd)
    prefix = "result="
    idx = out.find(prefix)
    if idx < 0:
        raise RuntimeError(f"Unexpected content call output: {out}")
    raw = out[idx + len(prefix):].strip()
    return json.JSONDecoder().raw_decode(raw)[0]


def start_render_activity(artifact_key, ref, project_id, params):
    pjson = json.dumps(params, separators=(",", ":"))
    cmd = (
        "am start --activity-single-top --activity-clear-top "
        "-n org.agentos.nshgenui/.RenderActivity "
        f"--es artifactKey {shlex.quote(artifact_key)} "
        f"--es presentationRef {shlex.quote(ref)} "
        f"--es projectId {shlex.quote(project_id)} "
        f"--es paramsJson {shlex.quote(pjson)}"
    )
    adb("shell", cmd)


def wait_mounted(ref, timeout=15.0):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        res = content_call("org.agentos.nshgenui.host", "view/get", {"presentationRef": ref})
        last = res
        if res.get("ok") and res["result"].get("mountOutcome") == "mounted":
            return res["result"]
        if res.get("ok") and res["result"].get("mountOutcome") == "failed":
            raise RuntimeError(f"View failed to mount {ref}: {res}")
        time.sleep(0.3)
    raise RuntimeError(f"Timed out waiting for mount of {ref}: {last}")


def screencap(filename):
    os.makedirs(SCRATCH, exist_ok=True)
    path = os.path.join(SCRATCH, filename)
    r = subprocess.run([ADB, "-s", SERIAL, "exec-out", "screencap", "-p"], capture_output=True)
    if r.returncode == 0 and r.stdout:
        with open(path, "wb") as f:
            f.write(r.stdout)
    return path


def main():
    print(f"=== Verifying Built-in Feed Templates + Stage B Expressiveness on {SERIAL} ===")

    # Clear cached artifacts for clean auto-seeding verification
    content_call("org.agentos.nshgenui.compiler", "pruneArtifacts", {"keepKeys": []})
    adb("logcat", "-c")

    # 1. Verify built-in templates auto-seed on demand via artifact/get & RenderActivity
    builtins = [
        (
            "taku-memory-evening-v1",
            "taku.memory.evening",
            {
                "heading": "Tomorrow's brief",
                "title": "Thu",
                "items": ["Review NSH GenUI PR", "Book dentist appointment", "Buy coffee beans", "Call Alex"],
            },
        ),
        (
            "taku-memory-message-v1",
            "taku.memory.message",
            {
                "sender": "Maya",
                "message": "Can we move lunch to 12:30 tomorrow?",
                "say": "Conflicts with your 12:00 design review.",
                "kind": "CONFLICT",
            },
        ),
        (
            "taku-dining-reservation-v1",
            "taku.dining.reservation",
            {
                "restaurantName": "Bar Kismet",
                "scheduled": "2026-12-25 · 19:30 · 4 guests",
                "seating": "Patio · Window booth",
            },
        ),
        (
            "taku-sample-sleep-last-night-v1",
            "taku.sample.sleep-last-night",
            {"app": "Sleep", "summary": "You slept 8h21m last night (11:48 PM – 8:09 AM)."},
        ),
        (
            "taku-sample-starbucks-reorder-v1",
            "taku.sample.starbucks-reorder",
            {"app": "Starbucks", "summary": "Reorder your usual Iced Latte for $5.50."},
        ),
    ]

    for key, pid, params in builtins:
        ref = f"test:{key}"
        art = content_call("org.agentos.nshgenui.host", "artifact/get", {"artifactKey": key})
        assert art.get("ok"), f"Auto-seed failed for {key}: {art}"
        manifest = art["result"]
        print(f"[AUTO-SEED] {key}: compileMs={manifest.get('compileMs'):.1f}ms bytes={manifest.get('bundleBytes')}")
        start_render_activity(key, ref, pid, params)
        snap = wait_mounted(ref)
        assert snap.get("error") is None, f"Runtime error in {key}: {snap}"
        print(f"[MOUNTED]   {key}: firstFrameMs={snap.get('firstFrameMs')}ms state={snap.get('state')}")

    # Dispatch setPage on memory-evening to verify live operation on built-in template
    start_render_activity(
        "taku-memory-evening-v1",
        "test:memory-evening-op",
        "taku.memory.evening",
        builtins[0][2],
    )
    wait_mounted("test:memory-evening-op")
    op = content_call(
        "org.agentos.nshgenui.host",
        "view/dispatch",
        {
            "presentationRef": "test:memory-evening-op",
            "requestId": "req-page-1",
            "operationId": "setPage",
            "args": {"page": 1},
        },
    )
    assert op.get("ok") and op["result"]["result"]["page"] == 1, f"setPage failed: {op}"
    print(f"[OP]        memory-evening setPage(1) -> {op['result']}")

    # 2. Compile & mount Stage B expressiveness (Plot, Editor, RichEditor, i18n, List, Custom .ttf Font)
    ex_dir = os.path.join(REPO, "system/nsh-genui/examples/stage-b-expressiveness")
    with open(os.path.join(ex_dir, "App.tsx"), "r", encoding="utf-8") as f:
        app_tsx = f.read()
    with open(os.path.join(ex_dir, "locales/en.json"), "r", encoding="utf-8") as f:
        en_json = f.read()
    with open(os.path.join(ex_dir, "locales/zh-CN.json"), "r", encoding="utf-8") as f:
        zh_json = f.read()
    with open(os.path.join(ex_dir, "fonts/space_grotesk_regular.ttf"), "rb") as f:
        font_b64 = base64.b64encode(f.read()).decode("ascii")

    bundle_payload = {
        "buildId": "stage-b-exp-1",
        "projectId": "taku.test.stage-b-expressiveness",
        "projectRevision": 1,
        "artifactKey": "stage-b-expressiveness-v1",
        "entry": "App.tsx",
        "files": {
            "App.tsx": app_tsx,
            "locales/en.json": en_json,
            "locales/zh-CN.json": zh_json,
        },
        "assets": {
            "fonts/space_grotesk_regular.ttf": font_b64,
        },
    }
    # Push payload via file -> stdin? content call --arg supports ~100KB; font is ~70KB base64.
    # Let's check size and pass via adb shell content call using a temp file on device if large.
    arg_json = json.dumps(bundle_payload, separators=(",", ":"))
    tmp_local = os.path.join(SCRATCH, "stage-b-bundle-req.json")
    os.makedirs(SCRATCH, exist_ok=True)
    with open(tmp_local, "w", encoding="utf-8") as f:
        f.write(arg_json)
    adb("push", tmp_local, "/data/local/tmp/stage-b-req.json")
    raw_out = adb(
        "shell",
        'content call --uri content://org.agentos.nshgenui.compiler --method bundle --arg "$(cat /data/local/tmp/stage-b-req.json)"',
    )
    idx = raw_out.find("result=")
    assert idx >= 0, f"Unexpected bundle output: {raw_out}"
    raw_str = raw_out[idx + len("result="):].strip()
    bundle_res = json.JSONDecoder().raw_decode(raw_str)[0]
    assert bundle_res.get("ok"), f"Stage B bundle failed: {bundle_res}"
    manifest = bundle_res["result"]
    print(
        f"[STAGE-B BUNDLE] compileMs={manifest.get('compileMs'):.1f}ms "
        f"bytes={manifest.get('bundleBytes')} assets={manifest.get('assets')} natives={manifest.get('natives')}"
    )
    assert "fonts/space_grotesk_regular.ttf" in manifest.get("assets", []), f"Font asset missing: {manifest}"

    ref = "test:stage-b-expressiveness"
    start_render_activity("stage-b-expressiveness-v1", ref, "taku.test.stage-b-expressiveness", {})
    snap = wait_mounted(ref)
    assert snap.get("error") is None, f"Stage B mount error: {snap}"
    state = snap.get("state", {})
    assert state.get("customFontLoaded") is True, f"Custom font not loaded: {state}"
    assert "en" in state.get("locales", []) and "zh-CN" in state.get("locales", []), f"Locales missing: {state}"
    print(f"[STAGE-B PLOT]   firstFrameMs={snap.get('firstFrameMs')}ms state={state}")
    time.sleep(0.5)
    p1 = screencap("stage-b-plot.png")

    # Switch locale to zh-CN via nsh/i18n setLocale
    loc_res = content_call(
        "org.agentos.nshgenui.host",
        "view/dispatch",
        {
            "presentationRef": ref,
            "requestId": "req-loc-zh",
            "operationId": "setLocale",
            "args": {"locale": "zh-CN"},
        },
    )
    assert loc_res.get("ok") and loc_res["result"].get("title") == "阶段 B 能力验证", f"i18n switch failed: {loc_res}"
    print(f"[STAGE-B i18n]   zh-CN title={loc_res['result'].get('title')}")

    # Exercise Editor, RichEditor, and virtualized List tabs
    for tab in ["editor", "rich", "list"]:
        res = content_call(
            "org.agentos.nshgenui.host",
            "view/dispatch",
            {
                "presentationRef": ref,
                "requestId": f"req-tab-{tab}",
                "operationId": "setTab",
                "args": {"tab": tab},
            },
        )
        assert res.get("ok") and res["result"].get("tab") == tab, f"Tab {tab} failed: {res}"
        time.sleep(0.5)
        snap = content_call("org.agentos.nshgenui.host", "view/get", {"presentationRef": ref})["result"]
        assert snap.get("error") is None, f"JS error on tab {tab}: {snap}"
        print(f"[STAGE-B {tab.upper():<6}] ok, error=None")
        if tab == "list":
            p2 = screencap("stage-b-list-zh.png")

    print(f"Screenshots saved: {p1}, {p2}")
    print("ALL BUILTIN TEMPLATES + STAGE B EXPRESSIVENESS CHECKS PASSED!")


if __name__ == "__main__":
    main()
