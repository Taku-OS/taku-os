#!/usr/bin/env python3
"""Read-only check on an unlocked test device with the matching Assistant installed.

    python3 system/assistant/tests/activity-history-device.py --serial emulator-5554

Switch between two apps first. No screen capture, injected data, permissions changes,
raw activity logging, phone numbers or message content. Queries use device time.
"""
import argparse
import json
import os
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
    end = int(shell("date", "+%s")) * 1000
    window = {"from": end - 3600000, "to": end, "limit": 10}

    def read(method, data, expected_error=None):
        deadline = time.monotonic() + 35
        while True:
            raw = shell("content", "call", "--user", user, "--uri", URI, "--method", method,
                        "--arg", json.dumps(data, separators=(",", ":")))
            require("result=" in raw, "Activity provider unavailable. Check the installed Assistant build.")
            answer, _ = json.JSONDecoder().raw_decode(raw.split("result=", 1)[1])
            if not answer["ok"]:
                require(expected_error and answer["code"] == expected_error, "Unexpected provider error")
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
    previous = end
    for row in sessions["items"]:
        require(window["from"] <= row["startMs"] < row["endMs"] <= previous, "Order or window mismatch")
        require(row["endMs"] - row["startMs"] == row["durationMs"], "Duration mismatch")
        previous = row["startMs"]

    activity = read("list", dict(window, types=["app_session"]))
    require(not activity["partial"], "Missing app history")
    fields = ("packageName", "startMs", "endMs", "durationMs")
    require([[r[k] for k in fields] for r in activity["items"]] ==
            [[r[k] for k in fields] for r in sessions["items"]], "Session adapter mismatch")
    page = read("list", window)
    require("sms" not in page["sources"], "Default included SMS")
    require(not page["partial"], "A default source failed or reached its scan limit")
    previous = end
    for row in page["items"]:
        require(window["from"] <= row["timeMs"] <= previous and row["timeMs"] < end, "Timeline order mismatch")
        require(not {"body", "number", "address", "contactName"}.intersection(row), "Private fields returned")
        previous = row["timeMs"]
    read("list", dict(window, types=["unknown"]), "INVALID_ACTIVITY_TYPES")
    read("sessions", dict(window, limit=51), "INVALID_LIMIT")
    require(shell("am", "get-current-user") == user, "Android user changed")
    print("Activity history device checks passed")


if __name__ == "__main__":
    main()
