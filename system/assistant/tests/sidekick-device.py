#!/usr/bin/env python3
"""Exercise the real Sidekick broker and Notebook provider on a disposable Taku AVD."""
import argparse
import json
import re
import shlex
import subprocess
import time
import uuid

ASSISTANT = "content://org.agentos.assistant.open-access"
NOTEBOOK = "content://org.agentos.notebook"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--image", action="store_true", help="also analyze a synthetic Settings screenshot with System AI")
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-[0-9]+", args.serial):
        parser.error("Use an isolated emulator")

    def shell(*command):
        return subprocess.check_output(["adb", "-s", args.serial, "shell", shlex.join(command)],
                                       text=True, timeout=20).strip()

    def call(uri, method, **params):
        payload = json.dumps(params, ensure_ascii=False, separators=(",", ":"))
        raw = shell("content", "call", "--uri", uri, "--method", method, "--arg", payload)
        match = re.search(r"result=(\{.*\})\}\]", raw, re.S)
        if not match:
            raise AssertionError(f"Invalid response for {method}")
        result = json.loads(match[1])
        if not result.get("ok"):
            raise AssertionError((method, result.get("code") or result.get("error")))
        return result["result"]

    def sidekick(method, **params):
        return call(ASSISTANT, "shortcuts/sidekick/" + method, **params)

    def recent():
        return call(NOTEBOOK, "list", limit=10)["items"]

    if shell("getprop", "ro.product.device") not in {"taku_emu64a", "taku_emu64x"}:
        parser.error("Expected a Taku emulator image")
    # Give each run a distinct all-CJK passage, even when previous test entries remain.
    passage = "".join(chr(0x4e00 + b) for b in uuid.uuid4().bytes) + "汉" * 2984
    enabled = sidekick("status")["enabled"]
    try:
        if not enabled:
            sidekick("setEnabled", enabled=True)
        receipt = sidekick("quickAction", action="save", text=passage)["note"]
        rows = [row for row in recent() if row["description"] == passage]
        assert len(rows) == 1 and rows[0]["id"] == receipt["id"] and rows[0]["summary"] == passage
        assert rows[0]["title"] == receipt["title"]
        print("3000 CJK characters saved once, both stored fields intact and receipt matched")
        if not args.image:
            return
        shell("am", "start", "-W", "-a", "android.settings.SETTINGS")
        time.sleep(1)
        prior = sidekick("status").get("selection")
        shell("input", "keyevent", "KEYCODE_SYSRQ")
        for _ in range(50):
            time.sleep(0.25)
            current = sidekick("status").get("selection")
            if current and current["scene"] == "screenshot" and current != prior:
                break
        else:
            raise AssertionError("New screenshot did not reach Sidekick")
        selection = current["selectionId"]
        start = time.monotonic()
        op = sidekick("quickAction", action="extract_text", selectionId=selection)
        assert op["state"] == "pending"
        handle = dict(operationId=op["operationId"], selectionId=selection)
        try:
            assert any(row["id"] == receipt["id"] for row in recent())
            elapsed = time.monotonic() - start
            assert elapsed < 5, "Notebook read blocked on image analysis"
            print(f"Image operation returned pending and Notebook remained readable in {elapsed:.2f}s")
        finally:
            assert sidekick("cancel", **handle)["state"] == "cancelled"
    finally:
        if not enabled:
            sidekick("setEnabled", enabled=False)


if __name__ == "__main__":
    main()
