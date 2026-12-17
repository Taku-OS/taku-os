#!/usr/bin/env python3
"""Isolated JDK 17 tests. Only temporary copies of Android command paths and UID are substituted."""
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import shutil
import socket
import struct
import subprocess
from tempfile import TemporaryDirectory
import time
from urllib.request import urlopen
import zlib

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
ASSISTANT = ROOT / "system/assistant"
JAVA = ASSISTANT / "src/org/agentos/assistant"
GAME = ASSISTANT / "assets/skills/taku-sticker-claw/scripts/game"
A, B = (sha256(s.encode()).hexdigest() for s in ("local-account-a", "local-account-b"))
JSON_SHA = "3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed"


def digest(data):
    return sha256(data).hexdigest()


def compile_classes(tmp):
    jar = tmp / "json.jar"
    if os.environ.get("TAKU_TEST_JSON_JAR"):
        shutil.copyfile(os.environ["TAKU_TEST_JSON_JAR"], jar)
    else:
        with urlopen("https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar", timeout=30) as res:
            jar.write_bytes(res.read())
    assert digest(jar.read_bytes()) == JSON_SHA, "unexpected org.json test dependency"
    work = tmp / "work"
    work.mkdir()
    sources = []
    for name in ["ClawDocument", "ClawIdentity", "ClawJobs", "ClawHandoff"]:
        src = (JAVA / (name + ".java")).read_text()
        src = src.replace('"/data/local/agentos/work/claw[.]',
                          'Pattern.quote(' + json.dumps(str(work)) + ') + "/claw[.]')
        src = src.replace('"/data/local/agentos/work"', json.dumps(str(work)))
        src = src.replace('"/data/local/agentos/home/.codex/skills/taku-sticker-claw/scripts/game/shell.html"',
                          json.dumps(str(GAME / "shell.html")))
        for command in ("cmd", "content"):
            src = src.replace(f'"/system/bin/{command}"', json.dumps(str(tmp / command)))
        src = src.replace("android.os.Process.myUid()", 'Integer.getInteger("mock.uid", 1000)')
        out = tmp / (name + ".java")
        out.write_text(src)
        sources.append(out)
    subprocess.run(["javac", "--release", "17", "-encoding", "UTF-8", "-cp", jar, "-d", tmp,
                    *sources, *HERE.glob("*Test.java")], check=True)
    return ["java", "-ea", "-cp", os.pathsep.join(map(str, [tmp, jar]))]


def command(tmp, name, script):
    file = tmp / name
    file.write_text("#!/bin/sh\nset -eu\n" + script + "\n")
    file.chmod(0o700)


def png(i):
    def chunk(key, data):
        return struct.pack(">I", len(data)) + key + data + struct.pack(">I", zlib.crc32(key + data))
    header = struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0)
    return (bytes.fromhex("89504e470d0a1a0a") + chunk(b"IHDR", header)
            + chunk(b"IDAT", zlib.compress(bytes([0, i, 20, 30]))) + chunk(b"IEND", b""))


def glb(i):
    binary = struct.pack("<9f", 0, 0, 0, 1, 0, 0, 0, i, 0)
    doc = {"asset": {"version": "2.0"}, "scene": 0, "scenes": [{"nodes": [0]}], "nodes": [{"mesh": 0}],
           "buffers": [{"byteLength": len(binary)}], "bufferViews": [{"buffer": 0, "byteLength": len(binary)}],
           "accessors": [{"bufferView": 0, "componentType": 5126, "count": 3, "type": "VEC3",
                          "min": [0, 0, 0], "max": [1, i, 0]}],
           "meshes": [{"primitives": [{"attributes": {"POSITION": 0}}]}]}
    meta = json.dumps(doc).encode()
    meta += b" " * (-len(meta) % 4)
    return (struct.pack("<4sIII4s", b"glTF", 2, 28 + len(meta) + len(binary), len(meta), b"JSON")
            + meta + struct.pack("<I4s", len(binary), b"BIN\0") + binary)


def assemble(tmp, n):
    folder = tmp / "work" / f"claw.{n:08d}"
    folder.mkdir()
    script = (GAME / "assemble.sh").read_text().replace("export PATH=/system/bin", "")
    script = script.replace("base64 -w 0 ", "openssl base64 -A -in ").replace("sha256sum <", "shasum -a 256 <")
    (folder / "assemble.sh").write_text(script)
    shutil.copyfile(GAME / "shell.html", folder / "shell.html")
    pairs = ["claw-v1|表情娃娃机|CLAW CLUB|" + "12345678"[:n]]
    for i in range(1, n+1):
        picture, model = png(i), glb(i)
        (folder / f"{i}.png").write_bytes(picture)
        (folder / f"{i}.glb").write_bytes(model)
        pairs.append(f"{i}|{digest(picture)}|{digest(model)}||")
    (folder / "pairs.txt").write_text("\n".join(pairs) + "\n")
    game = folder / "game.html"
    state = subprocess.check_output(["sh", folder / "assemble.sh", folder, game], text=True)
    expected = digest(game.read_bytes())
    assert state.strip() == f"OK count={n} sha256={expected}"
    (folder / "owner").write_text(A + "\n")
    (folder / "artifact.sha256").write_text(expected + "\n")
    return game


def handoff(tmp, java, game):
    folder = game.parent
    original = game.read_bytes()
    expected = digest(original)
    app = "ai.taku.lab.claw"
    main = [*java, "org.agentos.assistant.ClawHandoff", folder]
    launch = tmp / "launch"
    env = dict(os.environ, MOCK_ROW="Row: 0 owner=" + A, MOCK_MARKER=str(launch))
    command(tmp, "cmd", f'''[ "$*" = "package list packages -U --user 0 {app}" ]
echo "package:{app} uid:10900"''')

    def denied(reason, **changes):
        res = subprocess.run([*main, digest(game.read_bytes())], env={**env, **changes},
                             capture_output=True, text=True, timeout=8)
        assert res.returncode != 0 and res.stderr.strip() == "CLAW_HANDOFF_FAILED " + reason, res
        assert not launch.exists()

    denied("ACCOUNT_CHANGED", MOCK_ROW="Row: 0 owner=" + B)
    for row in ["", "Row: 1 owner=" + A, "Row: 0 owner=" + A.upper(), "Row: 0 owner=" + A + "\nRow: 1 owner=" + B]:
        denied("IOException", MOCK_ROW=row)
    denied("IOException", MOCK_EXIT="1")
    for reply, reason in [("PERMISSION_REQUIRED", "PREVIEW_PERMISSION_REQUIRED"),
                          ("UNTRUSTED", "PREVIEW_UNTRUSTED"),
                          ("ACCOUNT_CHANGED", "ACCOUNT_CHANGED"),
                          ("UNEXPECTED", "LAUNCH_FAILED")]:
        denied(reason, MOCK_PREVIEW=reply)
    receipt = folder / "artifact.sha256"
    game.write_bytes(original + b"<script>bad</script>")
    denied("INVALID_RECEIPT")
    receipt.write_text(digest(game.read_bytes()) + "\n")
    denied("IOException")
    game.write_bytes(original)
    receipt.write_text(expected + "\n")
    with subprocess.Popen([*main, expected], env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                          text=True) as process:
        try:
            deadline = time.monotonic() + 7
            while not launch.exists() and process.poll() is None and time.monotonic() < deadline:
                time.sleep(.01)
            assert launch.exists(), "valid export never reached preview provider"
            args = launch.read_text().splitlines()
            assert args[:9] == ["call", "--user", "0", "--uri", "content://org.agentos.assistant.claw",
                                "--method", "preview", "--arg", expected]
            assert args[9::2] == ["--extra"] * 3
            extras = dict(arg.split(":", 1) for arg in args[10::2])
            assert extras["owner"] == "s:" + A and extras["port"].startswith("i:")
            assert extras["channel"].startswith("s:")
            extras = {name: value[2:] for name, value in extras.items()}
            assert re.fullmatch("[a-f0-9]{64}", extras["channel"])
            with socket.create_connection(("127.0.0.1", int(extras["port"])), timeout=5) as peer:
                peer.sendall(extras["channel"].encode())
                with peer.makefile("rb") as stream:
                    size, = struct.unpack(">I", stream.read(4))
                    assert size == len(original) and stream.read(size) == original
                    peer.sendall(bytes([1]))
            out, err = process.communicate(timeout=7)
            assert process.returncode == 0 and out.strip() == "CLAW_PREVIEW_DELIVERED", err
        finally:
            if process.poll() is None:
                process.kill()
    print("OK: account query, owner mismatch, invalid receipt, invalid HTML and one-shot loopback transfer")


def main():
    with TemporaryDirectory(prefix="claw-host-") as name:
        tmp = Path(name).resolve()
        java = compile_classes(tmp)
        command(tmp, "content", '''if [ "$1" = call ]; then
    reply=${MOCK_PREVIEW:-OPENED}
    if [ "$reply" = OPENED ]; then
        printf '%s\\n' "$@" > "$MOCK_MARKER.tmp"
        mv "$MOCK_MARKER.tmp" "$MOCK_MARKER"
    fi
    printf 'Result: Bundle[{preview=%s}]\\n' "$reply"
    exit 0
fi
[ "$*" = "query --user 0 --uri content://org.agentos.assistant.claw.owner/owner" ]
printf '%s\\n' "$MOCK_ROW"
exit "${MOCK_EXIT:-0}"''')
        test = tmp / "handoff"
        test.mkdir()
        subprocess.run([*java, "org.agentos.assistant.ClawHandoffTest", test], check=True)
        games = [assemble(tmp, n) for n in (1, 7, 8)]
        subprocess.run([*java, "org.agentos.assistant.ClawDocumentTest", GAME / "shell.html", *games], check=True)
        handoff(tmp, java, games[-1])


if __name__ == "__main__":
    main()
