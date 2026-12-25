#!/usr/bin/env python3
"""Exercise the trusted invitation boundary on a disposable Taku emulator with the Broker running."""
import argparse
import json
import shlex
import subprocess

MEMORY = "org.agentos.memory.open-access"
PERMISSIONS = "org.agentos.assistant.permissions"
PACKAGE = "org.agentos.memorytests"
LISTENER = "org.agentos.memory/.NotificationTap"
SCOPES = ("memory.read", "memory.write")


def shell(*args):
    return subprocess.check_output(["adb", "-s", serial, "shell", shlex.join(args)], text=True).strip()


def call(authority, method, **params):
    line = shell("content", "call", "--uri", "content://" + authority, "--method", method,
                 "--arg", json.dumps(params, separators=(",", ":")))
    result, _ = json.JSONDecoder().raw_decode(line.split("result=", 1)[1])
    if not result.get("ok"):
        raise AssertionError((method, result))
    return result["result"]


def app(snapshot):
    return next(row for row in snapshot["apps"] if row["packageName"] == PACKAGE)


def exercise(source, granted):
    setup = call(MEMORY, "invitationStatus")["home"]
    scopes = app(call(PERMISSIONS, "read"))["effectiveScopes"]
    assert all(scopes[key] == granted for key in SCOPES), scopes
    output = shell("am", "instrument", "-w", "-e", "fixture", "synthetic-emulator", "-e",
                   "access", "granted" if granted else "denied", PACKAGE + "/org.agentos.memory.OpenAccessQueryTests")
    print(output, flush=True)
    assert '"passed":true' in output and "INSTRUMENTATION_CODE: -1" in output, output
    status = call(MEMORY, "invitationStatus")
    assert status["source"] == source and status["home"] == setup
    assert "items" in call(MEMORY, "invitationChanges", after=0)
    ref = call(MEMORY, "invitationCheck", decisionId="d-test", decisionRevision=1)
    assert ref["state"] == "unavailable"
    for action in ("detail", "ignore", "draft", "correct"):
        result = call(MEMORY, "invitationAction", decisionId="d-test", decisionRevision=1, action=action)
        assert result == {"state": "unavailable"}
    print("PASS trusted reads and unchanged source, ordinary read/write grants =", granted, flush=True)


def main():
    if not serial.startswith("emulator-") or shell("getprop", "ro.hardware") != "ranchu":
        raise RuntimeError("Use a disposable synthetic Android emulator")
    initial = call(PERMISSIONS, "read")
    before = call(MEMORY, "invitationStatus")
    if initial["mode"] != "deny" or app(initial)["grantSource"] != "default" or before["source"]:
        raise RuntimeError("Requires an ungranted fixture app, default deny mode and no selected source")
    try:
        if not before["notificationAccess"]:
            shell("cmd", "notification", "allow_listener", LISTENER)
        call(MEMORY, "configure", invitationCards=False)
        assert call(MEMORY, "invitationStatus")["home"]["state"] == "disabled"
        call(MEMORY, "configure", invitationCards=True)
        home = call(MEMORY, "invitationStatus")["home"]
        assert home["enabled"]
        assert home["state"] == ("source_required" if home["supported"] else "home_update_required")
        source = "com.android.messaging"
        selected = call(MEMORY, "invitationSource", packageName=source)
        assert selected["source"] == source
        state = call(MEMORY, "invitationStatus")["home"]["state"]
        if home["supported"]:
            assert state in ("plan_required", "ready"), state
        else:
            assert state == "home_update_required", state
        print("PASS trusted setup status, selected app state =", state, flush=True)
        exercise(source, False)
        try:
            for scope in SCOPES:
                call(PERMISSIONS, "setScope", packageName=PACKAGE, scope=scope, allowed=True)
            call(PERMISSIONS, "setMode", mode="manual")
            exercise(source, True)
        finally:
            call(PERMISSIONS, "setMode", mode="deny")
            call(PERMISSIONS, "reset", packageName=PACKAGE)
    finally:
        try:
            call(MEMORY, "invitationSource", packageName="")
        finally:
            call(MEMORY, "configure", invitationCards=before["home"]["enabled"])
            if not before["notificationAccess"]:
                shell("cmd", "notification", "disallow_listener", LISTENER)
    restored = call(PERMISSIONS, "read")
    assert restored["mode"] == initial["mode"] and app(restored)["grantSource"] == "default"
    current = call(MEMORY, "invitationStatus")
    assert not current["source"] and current["home"] == before["home"]
    print("PASS trusted source selection and cleanup")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    serial = parser.parse_args().serial
    main()
