#!/usr/bin/env python3
"""Exercise the installed Home + TakuMusic APKs on a disposable emulator without touching its UI."""
import argparse
import json
import re
import shlex
import subprocess


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("emulator", help="adb serial of an emulator with no music widgets placed")
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-\d+", args.emulator):
        parser.error("an emulator serial is required")

    def shell(*cmd):
        return subprocess.check_output(["adb", "-s", args.emulator, "shell", shlex.join(cmd)], text=True)

    def call(method, **params):
        raw = shell("content", "call", "--uri", "content://org.agentos.agent.home-layout",
                    "--method", method, "--arg", json.dumps(params))
        return json.JSONDecoder().raw_decode(raw.split("result=", 1)[1])[0]

    initial = call("widgets/list")["result"]
    package = "org.taku.musicwidgets/"
    assert not any(item["provider"].startswith(package) for item in initial["widgets"] + initial["pending"])
    start = shell("date", "+%m-%d %H:%M:%S.000").strip()
    placed = []
    try:
        for kind, source in [("Vinyl", "spotify"), ("Video", "youtube_music")]:
            result = call("widgets/add", provider=package + "." + kind, source=source)["result"]
            placed.append(result["appWidgetId"])
            assert (result["status"], result["source"]) == ("added", source), result
        vinyl, video = placed
        assert call("widgets/configure", appWidgetId=vinyl, source="youtube_music")["code"] == "SOURCE_IN_USE"
        assert call("widgets/add", provider=package + ".Video")["code"] == "SOURCE_IN_USE"
        assert call("widgets/configure", appWidgetId=video, source="spotify")["code"] == "UNSUPPORTED_SOURCE"
        assert call("widgets/configure", appWidgetId=vinyl)["result"]["source"] == "spotify"
        state = call("widgets/list")["result"]
        assert state["pending"] == initial["pending"]
        assert {w["appWidgetId"] for w in state["widgets"]} == {w["appWidgetId"] for w in initial["widgets"]} | set(placed)
        assert call("widgets/remove", appWidgetId=video)["ok"]
        placed.remove(video)
        assert call("widgets/configure", appWidgetId=vinyl, source="youtube_music")["result"]["source"] == "youtube_music"
        events = shell("logcat", "-b", "events", "-T", start, "-d", "-s", "wm_create_activity:I", "wm_resume_activity:I")
        assert "WidgetSetupActivity" not in events and "org.taku.musicwidgets/.Setup" not in events, events
        print("PASS: both widgets placed without setup, conflicting add rolled back, existing binding preserved, source changed")
    finally:
        for widget in placed:
            assert call("widgets/remove", appWidgetId=widget)["ok"]


if __name__ == "__main__":
    main()
