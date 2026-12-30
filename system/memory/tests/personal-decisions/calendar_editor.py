"""First notification grant and picker re-entry on a disposable English API 36 AVD.
Pass the emulator serial and writable test calendar ID. Start with notifications allowed
and no followed occurrences. The synthetic event must fit on the first picker screen.
"""
import re
import sys
import time
import uuid
import xml.etree.ElementTree as ET

from calendar_delivery import app, insert, permission, provider
from replay import assistant, call, memory, serial, shell


def find(label):
    path = "/data/local/tmp/taku-calendar-editor.xml"
    for _ in range(5):
        shell("uiautomator", "dump", path)
        root = ET.fromstring(shell("cat", path))
        for node in root.iter("node"):
            if node.get("text", "").startswith(label):
                return node
    raise AssertionError(f"Missing UI element {label}")


def tap(label):
    node = find(label)
    left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
    shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))
    time.sleep(.5)


def run(calendar):
    assert serial.startswith("emulator-") and shell("getprop", "ro.hardware") == "ranchu"
    assert shell("settings", "get", "global", "airplane_mode_on") == "1"
    assert permission + ": granted=true" in shell("dumpsys", "package", app)
    assert not any(r["kind"] == "calendar" for r in call(memory, "decisions/sources")["items"])
    title = "Review-" + uuid.uuid4().hex[:6]
    start = (int(time.time() // 60) + 35) * 60000
    try:
        insert("events", calendar_id=calendar, title=title, dtstart=start,
               dtend=start + 1800000, eventTimezone="UTC")
        shell("pm", "revoke", app, permission)
        shell("pm", "clear-permission-flags", app, permission, "user-set", "user-fixed")
        shell("am", "start", "-W", "-n", app + "/.MemoryActivity", "--es", "page", "sources")
        tap("Choose from calendar")
        tap(title)
        tap("Remind me")
        tap("SAVE THIS")
        tap("ALLOW")
        find(title)
        selected = next(r for r in call(assistant, "decisions/sources")["items"] if r.get("title") == title)
        assert selected["notify"] and selected["owner"] == "memory", selected
        tap("Choose from calendar")
        tap(title)
        assert find("Remind me").get("checked") == "true"
        tap("SAVE THIS")
        find(title)
        check = next(r for r in call(memory, "decisions/calendar")["items"] if r["title"] == title)
        assert check["notify"] and check["version"] > selected["version"], check
        print("PASS first permission grant, both Agent reads and reselect without resetting alert")
    finally:
        shell("pm", "grant", app, permission)
        shell("content", "delete", "--uri", provider + "events", "--where", f"title='{title}'")
        shell("rm", "-f", "/data/local/tmp/taku-calendar-editor.xml")
        call(memory, "decisions/sources")


if __name__ == "__main__":
    run(int(sys.argv[2]))
