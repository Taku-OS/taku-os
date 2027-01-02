"""Run on a fresh rooted Android 16 AVD. Uses synthetic entries, no account."""
import concurrent.futures
import json
import os
from pathlib import Path
import shlex
import subprocess
import time

ROOT = Path(__file__).resolve().parents[3]
SERIAL = os.environ["ANDROID_SERIAL"]
SOURCE = "/data/user/0/org.agentos.notebook/no_backup/notebook"
DEST = "/data/user/0/org.agentos.memory/no_backup"
PREFERENCES = "/data/user/0/org.agentos.notebook/shared_prefs"
DERIVED = ("notebook_resolved_places", "notebook_arrival_intents")
IMAGE = "a" * 64


def adb(*args):
    return subprocess.check_output(["adb", "-s", SERIAL, *args], text=True, timeout=60).strip()


def shell(command):
    return adb("shell", "set -e; " + command)


def call(method, arg=None):
    command = "content call --uri content://org.agentos.notebook --method " + method
    if arg:
        command += " --arg " + shlex.quote(json.dumps(arg))
    return json.JSONDecoder().raw_decode(shell(command).split("result=", 1)[1])[0]


def wait():
    for _ in range(100):
        state = call("transferStatus")["result"]
        if state["state"] != "pending":
            return state
        time.sleep(.1)
    raise AssertionError("Transfer stalled")


def gone(path):
    """The old library goes on its own once Memory has read the new one back, a moment after the transfer completes."""
    for _ in range(100):
        if shell(f"if [ -e {path} ]; then echo present; fi") == "":
            return True
        time.sleep(.1)
    return False


def install(path):
    adb("install", "--no-incremental", "-r", ROOT / path)


def main():
    assert SERIAL.startswith("emulator-") and shell("getprop ro.hardware") == "ranchu"
    assert shell("id -u") == "0"
    assert not shell("pm list packages org.agentos.notebook; pm list packages org.agentos.memory")
    install("system/notebook/out/TakuNotebook.apk")
    note = call("saveNote", {"title": "Migration", "summary": "Text survives"})["result"]
    shell("am force-stop org.agentos.notebook")
    assert shell(f"sqlite3 {SOURCE}/catalog.db 'PRAGMA user_version'") == "8", "The fixture is the plain version 8 library"
    assert shell(f"sqlite3 {SOURCE}/catalog.db 'SELECT summary FROM entries'") == "Text survives"
    original = "/data/local/tmp/transfer-test.png"
    size = shell(f"screencap -p {original}; stat -c %s {original}")
    digest = shell(f"sha256sum {original}").split()[0]
    sql = ("INSERT INTO entries(id,title,source_package,source_label,captured_at,sha256,mime_type,"
           "size_bytes,summary,list_id,description,saved_at) VALUES "
           f"('{IMAGE}','Screen','','Screenshot',1,'{digest}','image/png',{size},'','inbox','',1)")
    shell(f"cd {SOURCE}; sqlite3 catalog.db " + shlex.quote(sql))
    # Places and arrival times the old app derived in plain text, next to settings that are not derived from anything.
    shell(f"mkdir -p {PREFERENCES}; cd {PREFERENCES}; for name in {' '.join(DERIVED)} notebook_settings; do "
          "echo '<map/>' > $name.xml; cp $name.xml $name.xml.bak; "
          f"chown $(stat -c %u {SOURCE}/catalog.db) $name.xml $name.xml.bak; done; restorecon -RF .")
    install("system/notebook/out/transfer/TakuNotebookTransfer.apk")
    install("system/memory/out/TakuMemory.apk")
    for length, corrupt in [(120, False), (size, True), (size, False)]:
        assert wait()["error"] == "NOTEBOOK_ORIGINAL_INCOMPLETE"
        assert not call("list")["ok"]
        assert gone(f"{DEST}/notebook-transfer"), "A failed move leaves no plain copy"
        shell(f"cd {SOURCE}; mkdir -p {IMAGE}; cp {original} {IMAGE}/original; "
              f"truncate -s {length} {IMAGE}/original; chown -R $(stat -c %u catalog.db) {IMAGE}; "
              f"restorecon -RF {IMAGE}")
        if corrupt:
            shell(f"cd {SOURCE}; printf X | dd of={IMAGE}/original bs=1 conv=notrunc 2>/dev/null")
            assert shell(f"stat -c %s {SOURCE}/{IMAGE}/original") == size
            assert shell(f"sha256sum {SOURCE}/{IMAGE}/original").split()[0] != digest
        if length == 120 or corrupt:
            call("retryTransfer")
    print("PASS missing, truncated and same-size corrupt originals block acknowledgement")
    # Simulate process death just after rename, with an unreadable pending SQLite copy.
    shell(f"am force-stop org.agentos.memory; cd {DEST}; mkdir notebook; touch notebook/.receipt-pending; "
          "echo broken > notebook/catalog.db; chown -R $(stat -c %u:%g .) notebook; restorecon -RF notebook")
    pid = shell("pidof org.agentos.notebook")
    try:
        shell("kill -STOP " + pid)
        with concurrent.futures.ThreadPoolExecutor(4) as pool:
            answers = list(pool.map(call, ["transferStatus", "list", "list", "retryTransfer"]))
        for result in answers:
            assert (result.get("error") == "NOTEBOOK_TRANSFER_PENDING"
                    or result.get("result", {}).get("state") == "pending"), result
    finally:
        shell("kill -CONT " + pid)
    assert wait()["state"] == "complete"
    rows = {entry["id"]: entry for entry in call("list")["result"]["items"]}
    assert rows[note["id"]]["summary"] == "Text survives" and rows[IMAGE]["hasImage"]
    assert shell(f"content read --uri content://org.agentos.notebook/images/{IMAGE} | sha256sum").split()[0] == digest
    assert gone(SOURCE), "The old plain library is gone"
    assert call("transferStatus")["result"]["oldCopy"] == "", "No reason is left to keep the old library"
    for name in DERIVED:
        assert gone(f"{PREFERENCES}/{name}.xml") and gone(f"{PREFERENCES}/{name}.xml.bak"), "Derived plain text is gone"
    assert shell(f"ls {PREFERENCES}/notebook_settings.xml"), "Settings stay with the old package"
    assert gone(f"{DEST}/notebook/{IMAGE}/original"), "No plain image is left in the new library"
    assert shell(f"sha256sum {DEST}/notebook/{IMAGE}/sealed").split()[0] != digest, "The installed image is encrypted"
    assert shell(f"grep -rlF 'Text survives' {DEST}/notebook || true") == "", "No plain text is left in the new library"
    shell(f"rm {original}; am force-stop org.agentos.memory")
    assert wait()["state"] == "complete" and len(call("list")["result"]["items"]) == 2
    print("PASS concurrent reads, interrupted installation, mixed library and restart")


if __name__ == "__main__":
    main()
