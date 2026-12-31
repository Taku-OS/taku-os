#!/usr/bin/env python3
"""
Device acceptance test for stage B expressiveness with the matching AgentOSAssistant: nsh/base/plot, Editor, RichEditor,
nsh/i18n (en + zh-CN live switching), virtualized <List> (120 rows), and a custom
.ttf font asset (Space Grotesk).
"""
import os
import subprocess
import tempfile
import time

from stage_render import ADB, HOST, SERIAL, call_provider, open_and_wait, send, submit_example

SCRATCH = os.environ.get("NSH_SCRATCH") or tempfile.mkdtemp(prefix="nsh-stage-b-")


def screencap(filename):
    os.makedirs(SCRATCH, exist_ok=True)
    path = os.path.join(SCRATCH, filename)
    r = subprocess.run([ADB, "-s", SERIAL, "exec-out", "screencap", "-p"], capture_output=True)
    if r.returncode == 0 and r.stdout:
        with open(path, "wb") as f:
            f.write(r.stdout)
    return path


def main():
    print(f"=== Verifying Stage B Expressiveness on {SERIAL} ===")

    manifest = submit_example("stage-b-expressiveness", "dedicated:stage-b")
    print(
        f"[STAGE-B BUNDLE] compileMs={manifest.get('compileMs'):.1f}ms "
        f"bytes={manifest.get('bundleBytes')} assets={manifest.get('assets')} natives={manifest.get('natives')}"
    )
    assert "fonts/space_grotesk_regular.ttf" in manifest.get("assets", []), f"Font asset missing: {manifest}"

    ref = manifest["presentationRef"]
    snap = open_and_wait(manifest, timeout_s=15.0)
    assert snap.get("error") is None, f"Stage B mount error: {snap}"
    state = snap.get("state", {})
    assert state.get("customFontLoaded") is True, f"Custom font not loaded: {state}"
    assert "en" in state.get("locales", []) and "zh-CN" in state.get("locales", []), f"Locales missing: {state}"
    print(f"[STAGE-B PLOT]   firstFrameMs={snap.get('firstFrameMs')}ms state={state}")
    time.sleep(0.5)
    p1 = screencap("stage-b-plot.png")

    # Switch locale to zh-CN via nsh/i18n setLocale
    loc_res = send(
        manifest,
        "view/dispatchV2",
        {
            "requestId": "req-loc-zh",
            "operationId": "setLocale",
            "args": {"locale": "zh-CN"},
        },
    )
    assert loc_res.get("title") == "阶段 B 能力验证", f"i18n switch failed: {loc_res}"
    print(f"[STAGE-B i18n]   zh-CN title={loc_res.get('title')}")

    # Exercise Editor, RichEditor, and virtualized List tabs
    for tab in ["editor", "rich", "list"]:
        res = send(
            manifest,
            "view/dispatchV2",
            {
                "requestId": f"req-tab-{tab}",
                "operationId": "setTab",
                "args": {"tab": tab},
            },
        )
        assert res.get("tab") == tab, f"Tab {tab} failed: {res}"
        time.sleep(0.5)
        snap = call_provider(HOST, "view/get", {"presentationRef": ref})
        assert snap.get("error") is None, f"JS error on tab {tab}: {snap}"
        print(f"[STAGE-B {tab.upper():<6}] ok, error=None")
        if tab == "list":
            p2 = screencap("stage-b-list-zh.png")

    print(f"Screenshots saved: {p1}, {p2}")
    print("ALL STAGE B EXPRESSIVENESS CHECKS PASSED!")


if __name__ == "__main__":
    main()
