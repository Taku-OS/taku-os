#!/usr/bin/env python3
"""Check an unlocked test device with the matching Assistant installed.

    python3 system/assistant/tests/activity-history-device.py --serial emulator-5554

Switch between two apps first or pass --exercise-switch to visit Settings and Home.
The default is read-only. No screen capture, injected data, permissions changes,
raw activity logging, phone numbers or message content. Queries use device time.
"""
import argparse
import json
import os
import re
import shlex
import subprocess
import time

URI = "content://org.agentos.assistant.activity-history"


def require(value, message):
    if not value:
        raise SystemExit(message)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial")
    parser.add_argument("--exercise-switch", action="store_true",
                        help="Visit Settings and Home, then verify only the new time window")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--sessions-only", action="store_true", help="Check only P0, including on builds without the timeline")
    mode.add_argument("--check-recorder", action="store_true", help="Also verify recording metadata on a build with Recorder")
    args = parser.parse_args()
    adb = [os.environ.get("ADB", "adb")]
    if args.serial:
        adb += ["-s", args.serial]

    def shell(*command):
        try:
            run = subprocess.run([*adb, "shell", shlex.join(command)], capture_output=True,
                                 timeout=15, text=True, check=False)
        except (OSError, subprocess.TimeoutExpired):
            raise SystemExit("ADB shell unavailable or timed out") from None
        require(run.returncode == 0, "ADB unavailable. Check the server and device connection.")
        return run.stdout.strip()

    user = shell("am", "get-current-user")
    require(user.isdigit(), "No foreground Android user")
    if args.exercise_switch:
        home = shell("cmd", "package", "resolve-activity", "--brief", "--user", user,
                     "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME")
        target = re.search(r"^([A-Za-z][A-Za-z0-9_.]+)/[^\s]+$", home, re.MULTILINE)
        require(target and target[1] not in ("android", "com.android.settings"), "No default launcher")
        shell("input", "keyevent", "KEYCODE_HOME")
        time.sleep(1)
        start = int(shell("date", "+%s")) * 1000
        opened = shell("am", "start", "-W", "--user", user, "-a", "android.settings.SETTINGS",
                       "-p", "com.android.settings")
        require("Status: ok" in opened, "Settings did not open")
        time.sleep(3)
        shell("input", "keyevent", "KEYCODE_HOME")
        time.sleep(3)
        require(shell("am", "get-current-user") == user, "Android user changed")
    end = int(shell("date", "+%s")) * 1000
    window = {"from": start if args.exercise_switch else end - 3600000, "to": end, "limit": 10}

    def read(method, data, expected_error=None):
        deadline = time.monotonic() + 35
        while True:
            raw = shell("content", "call", "--user", user, "--uri", URI, "--method", method,
                        "--arg", json.dumps(data, separators=(",", ":")))
            require("result=" in raw, "Activity provider unavailable. Check the installed Assistant build.")
            try:
                answer, _ = json.JSONDecoder().raw_decode(raw.split("result=", 1)[1])
            except ValueError:
                raise SystemExit("Invalid activity provider reply") from None
            if not answer["ok"]:
                code = answer.get("code", "")
                label = code if re.fullmatch(r"[A-Z][A-Z0-9_]{2,80}", str(code)) else "UNKNOWN"
                require(expected_error and code == expected_error, "Provider error: " + label)
                return
            page = answer["result"]
            if not page.get("pending"):
                require(not expected_error, "Invalid input was accepted")
                return page
            require(time.monotonic() < deadline, "Provider timed out")
            method, data = "operation/status", {"operationId": page["operationId"]}
            time.sleep(0.1)

    sessions = read("sessions", window)
    require(sessions["coverage"] == "lower_bound", "Missed coverage caveat")
    require(sessions["items"], "No recent app sessions. Switch apps and repeat on the test device.")
    if args.exercise_switch:
        packages = [row["packageName"] for row in sessions["items"]]
        require(any(pkg == "com.android.settings" and target[1] in packages[:index]
                    for index, pkg in enumerate(packages)), "Missing Settings to Home transition")
    previous = end
    for row in sessions["items"]:
        require(window["from"] <= row["startMs"] < row["endMs"] <= previous, "Order or window mismatch")
        require(row["endMs"] - row["startMs"] == row["durationMs"], "Duration mismatch")
        previous = row["startMs"]
    # Reuse a fixed window for paging and filtering, even while the foreground app changes.
    if len(sessions["items"]) > 1:
        first = read("sessions", dict(window, limit=1))
        require(first["nextOffset"] == 1, "Missing next page")
        second = read("sessions", dict(window, limit=1, offset=first["nextOffset"]))
        require(first["items"] + second["items"] == sessions["items"][:2], "Unstable session pages")
    package = next((r["packageName"] for r in sessions["items"] if len(r["packageName"]) <= 120
                    and re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+", r["packageName"])), None)
    if package:
        filtered = read("sessions", dict(window, packageName=package))
        expected = [r for r in sessions["items"] if r["packageName"] == package]
        require(filtered["items"][:len(expected)] == expected and
                all(r["packageName"] == package for r in filtered["items"]), "Package filter mismatch")
    read("sessions", dict(window, limit=51), "INVALID_LIMIT")
    print("P0 session checks passed", flush=True)
    if args.sessions_only:
        require(shell("am", "get-current-user") == user, "Android user changed")
        return

    activity = read("list", dict(window, types=["app_session"]))
    require(not activity["partial"], "Missing app history")
    fields = ("packageName", "startMs", "endMs", "durationMs")
    require([[r[k] for k in fields] for r in activity["items"]] ==
            [[r[k] for k in fields] for r in sessions["items"]], "Session adapter mismatch")
    page = read("list", window)
    require(not {"sms", "recorder"}.intersection(page["sources"]), "Default included an opt-in source")
    require(not page["partial"], "A default source failed or reached its scan limit")
    previous = end
    for row in page["items"]:
        require(window["from"] <= row["timeMs"] <= previous and row["timeMs"] < end, "Timeline order mismatch")
        require(row["type"] not in ("sms", "recording_added"), "Default included an opt-in record")
        require(not {"body", "number", "address", "contactName"}.intersection(row), "Private fields returned")
        previous = row["timeMs"]
    if args.check_recorder:
        recordings = read("list", dict(window, types=["recording_added"]))
        require(not recordings["partial"] and recordings["sources"]["recorder"]["status"] == "ok",
                "Recording source incomplete or unavailable")
        for row in recordings["items"]:
            require(row["type"] == "recording_added" and row["timeBasis"] == "dateAddedMs"
                    and window["from"] <= row["timeMs"] < end and row["resourceId"] > 0,
                    "Recording metadata mismatch")
    read("list", dict(window, types=["unknown"]), "INVALID_ACTIVITY_TYPES")
    require(shell("am", "get-current-user") == user, "Android user changed")
    print("P1 timeline checks passed", flush=True)


if __name__ == "__main__":
    main()
