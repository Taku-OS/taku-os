"""Touch real Taku Agent chat buttons on an isolated emulator. No answer RPCs from the test."""
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

DEVICE = ["adb", "-s", os.environ["ANDROID_SERIAL"]]
OUT = Path(sys.argv[1])
OUT.mkdir(parents=True, exist_ok=True)
SWITCHES = ("enabled", "takuChats", "queryEnabled", "analysisEnabled")
DB = "/data/data/org.agentos.memory/databases/memories.db"


def shell(*args):
    return subprocess.check_output(DEVICE + ["shell", shlex.join(args)], text=True).strip()


def call(method, **args):
    data = shell("content", "call", "--uri", "content://org.agentos.memory.open-access",
                 "--method", method, "--arg", json.dumps(args))
    result, _ = json.JSONDecoder().raw_decode(data.split("result=", 1)[1])
    assert result["ok"], result
    return result["result"]


def switches():
    config = call("status")
    return {key: config[key] for key in SWITCHES}


def library():
    # The trusted list intentionally cannot show private content or tombstones.
    return json.loads(shell("sqlite3", DB, "SELECT json_group_array(json_object('id',id,'body',body,"
                            "'allowed',allowed,'revision',revision)) FROM explicit_memory ORDER BY id"))


def visible(text):
    path = "/data/local/tmp/memory-chat-ui.xml"
    for _ in range(6):
        time.sleep(0.4)
        shell("uiautomator", "dump", path)
        elements = ET.fromstring(shell("cat", path)).iter("node")
        views = [v for v in elements if v.get("package") in ("org.agentos.agent", "org.agentos.memory")]
        for view in views:
            if text in (view.get("content-desc"), view.get("text")):
                return view, [v.get("text") for v in views]
    raise AssertionError("UI did not display " + text)


def screenshot(name):
    (OUT / (name + ".png")).write_bytes(subprocess.check_output(DEVICE + ["exec-out", "screencap", "-p"]))


def tap_choice(tag, label, quote):
    cmd = "CLASSPATH=/data/local/tmp/chat-turn.jar:/data/local/tmp/task-broker.jar " + shlex.join(
        ["app_process", "/system/bin", "org.agentos.lab.MemoryChatTurn", quote])
    with subprocess.Popen(DEVICE + ["shell", "-T", cmd], stdout=subprocess.PIPE, text=True) as turn:
        line = next(s for s in turn.stdout if s.startswith("THREAD "))
        shell("am", "force-stop", "org.agentos.agent")
        shell("am", "start", "-W", "-n", "org.agentos.agent/.MainActivity", "--es", "threadId", line.split()[1])
        view, texts = visible(label)
        assert any(quote in s for s in texts if s), texts
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", view.get("bounds")))
        screenshot(tag + "-chat")
        shell("input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
        result = next((s for s in turn.stdout if s.startswith("RECEIPT ")), None)
        assert result, "The Broker did not return a receipt for " + label
        envelope = json.loads(result.split(" ", 1)[1])
        assert envelope["success"], envelope
        return json.loads(envelope["contentItems"][0]["text"])


def verify():
    baseline = switches()
    assert not any(baseline.values()) and not library() and call("status")["count"] == 0, "Use a fresh test library with all switches off"
    cases = [("cancel", "Cancel", "I prefer coffee", None),
             ("private", "Save privately", "I prefer tea", False),
             ("shared", "Save and allow use", "I avoid dairy", True)]
    expected = {}
    evidence = []
    for tag, label, quote, allow in cases:
        receipt = tap_choice(tag, label, quote)
        if allow is None:
            assert receipt == {"cancelled": True}
        else:
            assert receipt["created"] and receipt["source"] == "taku-chat"
            assert receipt["allowUse"] is allow and receipt["revision"] == 1
            key = receipt["id"]
            assert key not in expected
            expected[key] = {"id": key, "body": quote, "allowed": int(allow), "revision": 1}
        rows = library()
        assert len(rows) == len(expected) and {r["id"]: r for r in rows} == expected, rows
        items = call("explicitList")["items"]
        assert {r["id"]: r["body"] for r in items} == {k: r["body"] for k, r in expected.items() if r["allowed"]}
        assert switches() == baseline and shell("getenforce") == "Enforcing"
        shell("am", "force-stop", "org.agentos.memory")
        shell("am", "start", "-W", "-n", "org.agentos.memory/.MemoryActivity", "--es", "page", "explicit")
        _, texts = visible("Saved memories" if allow is None else quote)
        assert all(r["body"] in texts for r in rows) and "I prefer coffee" not in texts
        screenshot(tag + "-library")
        evidence.append(dict(tap=label, receipt=receipt, library=rows, visible=[r["id"] for r in items],
                             switches=switches(), selinux=shell("getenforce")))
        print("PASS", label, "rows", len(rows), "shared", len(items))
        (OUT / "results.json").write_text(json.dumps({"before": baseline, "choices": evidence}, indent=2)+"\n")


def verify_bulk():
    # Start after the three chat choices. Keep the private row throughout.
    evidence = []
    for history in (False, True):
        # Setting queryEnabled=false would itself withdraw all current grants.
        if history:
            call("configure", queryEnabled=True)
        before = switches()
        assert before["queryEnabled"] == history
        for i in range(2):
            tag = "bulk-" + str(history) + "-" + str(i)
            receipt = tap_choice(tag, "Save and allow use", "Synthetic preference " + tag)
            assert receipt["created"] and receipt["allowUse"] and receipt["revision"] == 1
        prior = {row["id"]: row for row in library()}
        granted = len(call("explicitList")["items"])
        assert granted == (2 if history else 3)
        count = call("explicitRevokeAll")["revoked"]
        assert count == granted and call("explicitList")["items"] == []
        assert call("explicitRevokeAll")["revoked"] == 0
        assert switches() == before
        after = {row["id"]: row for row in library()}
        assert prior.keys() == after.keys()
        for key, old in prior.items():
            assert after[key] == dict(old, allowed=0, revision=old["revision"] + old["allowed"])
        shell("am", "force-stop", "org.agentos.memory")
        shell("am", "start", "-W", "-n", "org.agentos.memory/.MemoryActivity", "--es", "page", "explicit")
        _, texts = visible("Private to this device")
        assert "Allowed in answers" not in texts and "Stop using all saved memories" not in texts
        evidence.append(dict(before=before, after=switches(), revoked=count, retained=len(after),
                             visible=call("explicitList")["items"]))
        print("PASS revoke all, general reads", history, "revoked", count, "retained", len(after))
    call("configure", queryEnabled=False)
    (OUT / "bulk.json").write_text(json.dumps(evidence, indent=2)+"\n")


if __name__ == "__main__":
    verify()
    verify_bulk()
