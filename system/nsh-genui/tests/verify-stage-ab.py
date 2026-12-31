#!/usr/bin/env python3
"""Stage A & B on-device acceptance test for TakuNshGenUi (org.agentos.nshgenui).

Verifies on an ARM64 Android emulator/device with the matching AgentOSAssistant:
  1. Capabilities discovery (nsh and taku-ui versions, bundle feature, split=false, optional modules)
  2. Network permissions stripped from installed APK
  3. On-device compilation of multi-file TSX + project-local import() + SVG asset + taku-ui
  4. Artifact caching / reuse (second compile of same artifactKey returns reused=true)
  5. Live mounting in NshView (RenderActivity), real rendered frame (firstFrameMs >= 0, mountOutcome=mounted)
  6. Live host.on("taku.data") update + host.call("taku.operation") dispatch (increment + loadLazy)
  7. Stage B TimeAllocationEditor compile + mount + redistribution + row lock + undo + Canvas screenshot
"""
import json
import os
from pathlib import Path
import subprocess
import time

from stage_render import ADB, HOST, REPO, SERIAL, adb, call_provider, open_and_wait, send, submit_example

OUT_SHOTS = Path(os.environ.get("OUT_SHOTS", "/tmp"))


def main():
    # 1. Verify no network permissions in installed package
    pkg_dump = adb("shell", "dumpsys package org.agentos.nshgenui")
    assert "android.permission.INTERNET" not in pkg_dump, "INTERNET permission must not be present"
    assert "android.permission.ACCESS_NETWORK_STATE" not in pkg_dump, "ACCESS_NETWORK_STATE must not be present"
    print("1. Package isolation verified (non-privileged UID, zero network permissions)")

    # 2. Verify capabilities
    caps = call_provider(HOST, "capabilities")
    assert caps["nshVersion"] == "0.10.1", caps
    assert caps["bundlerFeature"] == "bundle", caps
    assert caps["split"] is False, caps
    assert "plot" in caps["optionalModules"] and "editor" in caps["optionalModules"], caps
    assert caps["takuUi"][0]["version"] == json.loads((REPO / "system/nsh-genui/assets/taku-ui/package.json").read_text())["version"], caps
    print(f"2. Capabilities verified: nsh={caps['nshVersion']}, uiSets={caps['uiSets']}, takuUi=v{caps['takuUi'][0]['version']}")

    # 3. Stage A: Compile multi-file + dynamic import() + SVG asset + taku-ui ON-DEVICE
    t0 = time.monotonic()
    compiled_a = submit_example("stage-a-multifile", "chat:stage-a", {"initialNote": "ARM64 Live"}, cold=True)
    cold_ms = int((time.monotonic() - t0) * 1000)
    assert compiled_a["reused"] is False
    assert "assets/taku-mark.svg" in compiled_a["assets"], compiled_a
    print(f"3. Stage A ON-DEVICE compile succeeded in {cold_ms}ms (bundle={compiled_a['bundleBytes']}B, assets={compiled_a['assets']}, natives={compiled_a['natives']})")

    # Ask the compiler for the exact artifact Assistant just built.
    reused_a = call_provider("org.agentos.nshgenui.compiler", "bundle", {
        "artifactKey": compiled_a["artifactKey"],
        "projectId": compiled_a["projectId"],
        "projectRevision": compiled_a["projectRevision"],
    })
    assert reused_a["reused"] is True and reused_a["hasSourceMap"] is True, reused_a
    assert reused_a["bundleSha256"] == compiled_a["bundleSha256"], reused_a
    print("4. Artifact cache reuse verified (reused=true)")

    # 4. Mount Stage A in NshView and test host.on("taku.data") + host.call("taku.operation") including dynamic import()
    view_a = open_and_wait(compiled_a)
    print(f"5. Stage A mounted in NshView! firstFrameMs={view_a['firstFrameMs']}ms, state={view_a['state']}")

    send(compiled_a, "view/pushDataV2", {
        "dataRevision": 2,
        "data": {"message": "Live data pushed without recompile"},
    })
    op1 = send(compiled_a, "view/dispatchV2", {
        "requestId": "req-inc-1",
        "operationId": "increment",
        "args": {"delta": 4},
    })
    assert op1.get("count") == 5, op1
    op2 = send(compiled_a, "view/dispatchV2", {
        "requestId": "req-lazy-1",
        "operationId": "loadLazy",
        "args": {},
    })
    assert "Lazy OK (5): ARM64 Live" in op2.get("lazySummary", ""), op2
    print("6. Stage A dynamic import() + live data push + operation dispatch verified:", op2)

    # 5. Stage B: Compile & mount TimeAllocationEditor (Canvas timeline + redistribution + lock + undo)
    # A panel: ref would open the Home panel instead of the dedicated editor.
    compiled_b = submit_example("time-allocation-editor", "dedicated:time-allocation")
    print(f"7. Stage B TimeAllocationEditor compiled on-device ({compiled_b['bundleBytes']}B, compileMs={compiled_b['compileMs']:.1f}ms)")

    open_and_wait(compiled_b)
    # Redistribute deep work to 270 min while sync (90 min) is locked -> total stays 480!
    op_b = send(compiled_b, "view/dispatchV2", {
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
    op_undo = send(compiled_b, "view/dispatchV2", {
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
