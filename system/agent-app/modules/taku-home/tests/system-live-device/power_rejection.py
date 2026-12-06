#!/usr/bin/env python3
"""Real Power route plus production provider API, without opening a Live provider.

Run only on a new disposable Taku ARM64 AVD with no configured Live provider.
The caller specifies an installed foreground fixture; no policy or roles are changed.
"""
import argparse
import json
import re
import shlex
import subprocess
import time


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--foreground", required=True, help="fixture package/activity")
    parser.add_argument("--adb", default="adb")
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-\d+", args.serial):
        parser.error("explicit emulator serial required")
    if not re.fullmatch(r"[\w.]+/[\w.$]+", args.foreground):
        parser.error("explicit fixture component required")

    def shell(*command):
        return subprocess.check_output(
            [args.adb, "-s", args.serial, "shell", shlex.join(command)],
            text=True, timeout=30,
        ).strip()

    def call(authority, method, payload=None):
        command = ["content", "call", "--uri", "content://" + authority, "--method", method]
        if payload is not None:
            command += ["--arg", json.dumps(payload, separators=(",", ":"))]
        raw = shell(*command)
        marker = "result="
        if marker not in raw:
            raise RuntimeError(f"{method}: no Bundle result")
        result, _ = json.JSONDecoder().raw_decode(raw.split(marker, 1)[1])
        if result.get("ok") is not True:
            raise RuntimeError(f"{method}: {result.get('code', 'unknown')}")
        return result["result"]

    def assistant(method, payload=None):
        return call("org.agentos.agent.home-assistant", "assistant/" + method, payload)

    def snapshot():
        return assistant("live-get").get("liveTalk") or {}

    def idle():
        assert snapshot().get("lifecycle") in (None, "closed"), "existing Live session"

    def foreground():
        activities = shell("dumpsys", "activity", "activities")
        candidates = [line.strip() for line in activities.splitlines()
                      if "topResumedActivity=" in line or "mResumedActivity:" in line]
        assert candidates, "cannot identify resumed Activity"
        return candidates[-1]

    package = args.foreground.split("/")[0]
    assert package not in ("org.agentos.agent", "org.agentos.audio"), "use an independent fixture"
    assert shell("getprop", "ro.product.device") == "taku_emu64a", "not the Taku emulator product"
    assert shell("getprop", "ro.product.cpu.abi") == "arm64-v8a", "not ARM64"
    assert shell("settings", "get", "global", "power_button_long_press") == "5"
    assert "org.agentos.agent" in shell("settings", "get", "secure", "voice_interaction_service")
    settings = call("org.agentos.audio.open-access", "settings", {"action": "read"})
    assert settings.get("enabled") is True and settings.get("audioEnabled") is True
    assert settings.get("live", {}).get("configured") is False, "use an unconfigured test fixture"
    idle()

    def await_failure(previous):
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            live = snapshot()
            if live.get("sessionId") != previous and live.get("lifecycle") == "failed":
                assert live.get("error") == "PROVIDER_NOT_CONFIGURED", live.get("error")
                assert live.get("threadId") is None and not live.get("capturing")
                assert live.get("video", {}).get("source") == "none"
                return live["sessionId"]
            time.sleep(0.25)
        raise AssertionError("no fresh provider rejection")

    shell("am", "start", "-W", "-n", args.foreground)
    before = foreground()
    assert package + "/" in before, "fixture not resumed"
    try:
        initial = snapshot().get("sessionId")
        shell("input", "keyevent", "--duration", "1500", "KEYCODE_POWER")
        first = await_failure(initial)
        assert package + "/" in foreground(), "power entry switched away from fixture"
        assistant("live-stop", {"sessionId": first})
        idle()
        assistant("live-start", {"detached": True})
        second = await_failure(first)
        assert package + "/" in foreground(), "detached API switched away from fixture"
        assistant("live-stop", {"sessionId": second})
        idle()
        print("PASS actual power invocation and detached start/get/stop: missing provider, no Activity switch")
    finally:
        current = snapshot()
        if current.get("sessionId") and current.get("lifecycle") != "closed":
            assistant("live-stop", {"sessionId": current["sessionId"]})


if __name__ == "__main__":
    main()
