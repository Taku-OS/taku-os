#!/usr/bin/env python3
"""Exercise the actual ClawJobs CLI in separate JVMs. No network model or service calls."""
import base64
import json
import os
from pathlib import Path
import shlex
import struct
import subprocess
from tempfile import TemporaryDirectory
import zlib

from host import A, B, GAME, command, compile_classes, digest, glb, png


def figure_bytes(color):
    """A real 1024px PNG with no external assets or labels."""
    def chunk(kind, body):
        return struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body))
    row = b"\0" + bytes([color, 180, 20]) * 1024
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 1024, 1024, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(row * 1024, 1)) + chunk(b"IEND", b""))


def figure(ws, index, color, *, content=None):
    source = ws / "input" / f"{index}.png"
    folder = Path(str(source) + ".vinyl-v1")
    folder.mkdir(exist_ok=True)
    data = content if content is not None else figure_bytes(color)
    result = folder / f"figure-{digest(source.read_bytes())}-{digest(data)}.png"
    result.write_bytes(data)
    return result


def model(ws, task, color):
    folder = ws / "models" / task
    folder.mkdir(exist_ok=True)
    result = folder / "asset.glb"
    result.write_bytes(glb(color))
    return result


class Runner:
    def __init__(self, root):
        self.root = root
        self.java = compile_classes(root)
        self.counter = 0
        # The final shell reads tasks.tsv, not the order in which downloads completed.
        (root / "game").mkdir()
        for script in ["game.sh", "game/assemble.sh"]:
            text = (GAME.parent / script).read_text().replace("export PATH=/system/bin", "")
            text = text.replace("work=/data/local/agentos/work", "work=" + shlex.quote(str(root / "work")))
            text = text.replace("base64 -w 0 ", "openssl base64 -A -in ").replace("sha256sum <", "shasum -a 256 <")
            (root / script).write_text(text)
        (root / "game/shell.html").write_bytes((GAME / "shell.html").read_bytes())
        (root / "runtime.sh").write_text('claw_runtime() {\n  cls=$1; shift\n  '
                + shlex.join(self.java) + ' "org.agentos.assistant.$cls" "$@"\n}\n')
        command(root, "content", '''[ "$*" = "query --user 0 --uri content://org.agentos.assistant.claw.owner/owner" ]
owner="$MOCK_OWNER"
if [ -n "${MOCK_SWITCH:-}" ]; then
    if [ -e "$MOCK_SWITCH" ]; then owner="$MOCK_OTHER"; else touch "$MOCK_SWITCH"; fi
fi
printf 'Row: 0 owner=%s\\n' "$owner"''')

    def call(self, *args, owner=A, fail=None, switch=False):
        env = dict(os.environ, MOCK_OWNER=owner, MOCK_OTHER=B,
                   MOCK_SWITCH=str(self.root / f"switch-{self.counter}") if switch else "")
        res = subprocess.run([*self.java, "org.agentos.assistant.ClawJobs", *args],
                             env=env, capture_output=True, text=True, timeout=15)
        if fail is not None:
            assert res.returncode != 0 and not res.stdout and res.stderr.strip() == fail, (args, fail, res)
            return
        assert res.returncode == 0 and not res.stderr, (args, res)
        if args[0] == "start":
            ws = Path(res.stdout.strip())
            assert ws.parent == self.root / "work" and ws.is_dir()
            assert (ws / "owner").read_text() == owner + "\n"
            return ws
        if args[0] in ("init", "verify"):
            assert not res.stdout
            return
        plan = json.loads(res.stdout)
        assert plan["workspace"] == str(args[1])
        assert owner not in res.stdout
        return plan

    def cache_snapshot(self, owner=A):
        folder = self.root / "work" / ".claw-models-v2" / owner
        return {p.name: p.read_bytes() for p in folder.iterdir() if p.name != ".lock"}

    def finish(self, ws, colors):
        cmd = ["sh", self.root / "game.sh", "finish", ws]
        result = subprocess.run(cmd, env=dict(os.environ, MOCK_OWNER=A), capture_output=True, text=True, timeout=30)
        assert result.returncode == 0, result
        receipt = json.loads(result.stdout)
        html = (ws / "game.html").read_bytes()
        assert receipt == dict(workspace=str(ws), count=len(colors), html=str(ws / "game.html"),
                               sha256=digest(html), published=False)
        assert (ws / "artifact.sha256").read_text().strip() == digest(html)
        doc = json.loads(html.split(b'<script type="application/json" id="machine">', 1)[1].split(b"</script>", 1)[0])
        assert len(doc["toys"]) == len(colors)
        for toy, color in zip(doc["toys"], colors):
            assert base64.b64decode(toy["image"].split(",", 1)[1], validate=True) == png(color)
            assert base64.b64decode(toy["embedded"], validate=True) == glb(color)

    def selection(self, colors):
        self.counter += 1
        selected = self.root / "work" / f"wa.{self.counter:08d}"
        selected.mkdir()
        rows = []
        for i, k in enumerate(colors, 1):
            data = png(k)
            (selected / f"{i}.png").write_bytes(data)
            rows.append(f"{i}\t{digest(b'webp:' + data)}\t{digest(data)}")
        (selected / "selection.tsv").write_text("\n".join(rows) + "\n")
        return selected

    def start(self, colors, **options):
        return self.call("start", self.selection(colors), **options)

    def plan(self, ws, *receipts, **options):
        return self.call("vinyl-record" if receipts else "vinyl-plan", ws, *receipts, **options)


def batch(state, stage, expected):
    assert state["stage"] == stage and state["indices"] == expected, state
    assert 1 <= len(expected) <= 4
    paths = list(map(Path, json.loads(state["images_json"])))
    ws = Path(state["workspace"])
    assert len(paths) == len(expected)
    # A changed prompt, Rodin preset or account must never accidentally inherit a paid ID.
    recipe = ("9c8636c549483dc4d6fd3ad3f3a4601a1ef5bf8bf7a42118b209e7cf16c932b9"
              if stage == "vinyl_batch" else "5246778b36bf2c45ac1a8853d38ec1c0707fea37b77813cdf5956432860d5d7d")
    owner = (ws / "owner").read_text().strip()
    assert state["request_ids"] == [
        "taku-claw-" + digest(f"{owner}|{recipe}|{digest(p.read_bytes())}".encode()) for p in paths]
    for i, p in zip(expected, paths):
        original = ws / "input" / f"{i}.png"
        if stage == "vinyl_batch":
            assert p == original
        else:
            assert p.parent == Path(str(original) + ".vinyl-v1")
            assert p.name == f"figure-{digest(original.read_bytes())}-{digest(p.read_bytes())}.png"


def complete(r, count):
    colors = list(range(count * 10, count * 10 + count))
    ws = r.start(colors)
    r.call("verify", ws)
    state = r.plan(ws)
    tasks = [f"test-{k}" for k in colors]
    assert state["count"] == count
    for stage in ("vinyl_batch", "rodin_batch"):
        for pos in range(1, count + 1, 4):
            indices = list(range(pos, min(count + 1, pos + 4)))
            batch(state, stage, indices)
            assert state["figures"] == (pos - 1 if stage == "vinyl_batch" else count)
            assert state["models"] == 0
            if stage == "vinyl_batch":
                for i in reversed(indices):
                    figure(ws, i, colors[i - 1])
                state = r.plan(ws)
            else:
                state = r.plan(ws, *(f"{i}:{tasks[i - 1]}" for i in reversed(indices)))
    expected_tasks = "".join(f"{i}\t{task}\n" for i, task in enumerate(tasks, 1))
    assert (ws / "tasks.tsv").read_text() == expected_tasks
    assert state["stage"] == "download"
    assert state == r.plan(ws)  # Process restart must never propose another paid batch.
    assert state["items"] == [{"index": i, "task_uuid": task, "save_dir": str(ws / "models" / task)}
                              for i, task in enumerate(tasks, 1)]
    for task, color in reversed(list(zip(tasks, colors))):
        model(ws, task, color)
    done = r.plan(ws)
    assert done["stage"] == "finish" and done["models"] == done["figures"] == count and not done["items"]
    assert done == r.plan(ws)
    other = r.start(colors[::-1])
    restored = r.plan(other)
    assert restored["stage"] == "finish" and restored["restored"] == count
    assert r.plan(other)["restored"] == 0
    for i, (task, color) in enumerate(reversed(list(zip(tasks, colors))), 1):
        assert (other / "input" / f"{i}.png").read_bytes() == png(color)
        assert (other / "models" / task / "model.glb").read_bytes() == glb(color)
        line = (other / f"vinyl-{i}.tsv").read_text().strip().split("\t")
        assert line == [digest(figure_bytes(color)), task]
    assert (other / "tasks.tsv").read_text() == "".join(
        f"{i}\t{task}\n" for i, task in enumerate(reversed(tasks), 1))
    r.finish(other, colors[::-1])
    print(f"OK: {count} distinct figures, fixed request IDs, final HTML, ordered two-stage batches, reverse completion and reordered reuse")


def interrupted(r):
    ws = r.start([111, 112, 113])
    r.plan(ws, "1:not-ready", fail="MISSING_FIGURE")
    figure(ws, 3, 113)
    batch(r.plan(ws), "vinyl_batch", [1, 2])
    figure(ws, 1, 111)
    figure(ws, 2, 112)
    batch(r.plan(ws), "rodin_batch", [1, 2, 3])
    r.plan(ws, "1:task-a", "1:task-b", fail="BAD_RECEIPT_MAP")
    r.plan(ws, "1:task-a", "3:task-a", fail="DUPLICATE_TASK")
    r.plan(ws, "4:task-z", fail="BAD_RECEIPT_MAP")
    r.plan(ws, "1:../bad", fail="BAD_RECEIPT_MAP")
    assert not list(ws.glob("vinyl-*.tsv"))
    partial = r.plan(ws, "3:task-c", "1:task-a")
    batch(partial, "rodin_batch", [2])
    assert not (ws / "tasks.tsv").exists()
    assert partial == r.plan(ws) == r.plan(ws, "1:task-a")
    r.plan(ws, "1:other", fail="RECEIPT_CONFLICT")
    r.plan(ws, "2:task-a", fail="DUPLICATE_TASK")
    r.plan(ws, "2:task-b", switch=True, fail="ACCOUNT_CHANGED")
    assert not (ws / "vinyl-2.tsv").exists()
    assert not (ws / "tasks.tsv").exists()
    # An interrupted run can restart in another workspace, with receipts at new positions.
    retry = r.start([112, 113, 111])
    batch(r.plan(retry), "rodin_batch", [1])
    state = r.plan(retry, "1:task-b")
    assert [item["task_uuid"] for item in state["items"]] == ["task-b", "task-c", "task-a"]
    model(retry, "task-a", 111)
    progress = r.plan(retry)
    assert progress["models"] == 1 and [item["index"] for item in progress["items"]] == [1, 2]
    assert progress == r.plan(retry)
    model(retry, "task-c", 113)
    model(retry, "task-b", 112)
    assert r.plan(retry)["stage"] == "finish"
    assert r.plan(ws)["restored"] == 3
    replay = r.start([114])
    figure(replay, 1, 114)
    before = r.cache_snapshot()
    r.plan(replay, "1:task-a", fail="RECEIPT_CONFLICT")
    assert not (replay / "vinyl-1.tsv").exists() and r.cache_snapshot() == before
    # Only the next successful plan may commit the figure for a new workspace.
    batch(r.plan(replay), "rodin_batch", [1])
    # Changing user cannot reuse a model or even query another user's local workspace.
    r.plan(ws, owner=B, fail="ACCOUNT_OR_WORK_CHANGED")
    r.call("verify", ws, owner=B, fail="ACCOUNT_OR_WORK_CHANGED")
    isolated = r.start([111, 112, 113], owner=B)
    batch(r.plan(isolated, owner=B), "vinyl_batch", [1, 2, 3])
    mixed = r.start([110, 112, 114])
    batch(r.plan(mixed), "vinyl_batch", [1])
    figure(mixed, 1, 110)
    batch(r.plan(mixed), "rodin_batch", [1, 3])
    print("OK: partial acceptance, resume missing only, replay conflicts, mixed cache hits and owner isolation")


def rejected(r):
    r.start([120, 120], fail="INVALID_SELECTION")
    r.start(range(121, 130), fail="INVALID_COUNT")
    source = r.selection([130])
    (source / "1.png").write_bytes(png(131))
    r.call("start", source, fail="IMAGE_CHANGED")
    other = r.selection([132])
    (other / "1.png").unlink()
    (other / "1.png").symlink_to(source / "1.png")
    r.call("start", other, fail="UNSAFE_FILE")
    ws = r.start([133])
    (ws / "input/1.png").write_bytes(png(134))
    r.plan(ws, fail="IMAGE_CHANGED")
    ws = r.start([135])
    figure(ws, 1, 135, content=png(135))
    r.plan(ws, fail="INVALID_FIGURE")
    ws = r.start([136])
    figure(ws, 1, 136).rename(ws / "input/1.png.vinyl-v1/wrong.png")
    r.plan(ws, fail="FIGURE_CHANGED")
    # The first valid figure must not enter the account cache if the rest of the
    # batch is invalid, or if the account changed between plan and commit.
    before = r.cache_snapshot()
    ws = r.start([137, 138])
    figure(ws, 1, 137)
    duplicate = figure(ws, 2, 137)
    r.plan(ws, fail="DUPLICATE_FIGURE")
    assert r.cache_snapshot() == before
    duplicate.unlink()
    figure(ws, 2, 138)
    batch(r.plan(ws), "rodin_batch", [1, 2])
    before = r.cache_snapshot()
    ws = r.start([143, 144])
    figure(ws, 1, 143)
    figure(ws, 2, 144, content=png(144))
    r.plan(ws, "1:bad-batch", fail="INVALID_FIGURE")
    assert r.cache_snapshot() == before and not list(ws.glob("vinyl-*.tsv"))
    ws = r.start([145])
    figure(ws, 1, 145)
    r.plan(ws, "1:switch-at-end", switch=True, fail="ACCOUNT_CHANGED")
    assert r.cache_snapshot() == before and not list(ws.glob("vinyl-*.tsv"))
    assert not (ws / "tasks.tsv").exists()
    print("OK: duplicate and corrupt batches, identity change during commit leave cache and receipts untouched")
    ws = r.start([139])
    ref = figure(ws, 1, 139)
    r.plan(ws, "1:prior-paid")
    ref.unlink()
    r.plan(ws, fail="CHECK_PAID_RECEIPT")
    ws = r.start([140, 141])
    figure(ws, 1, 140)
    figure(ws, 2, 141)
    r.plan(ws, "1:asset-a", "2:asset-b")
    a = model(ws, "asset-a", 140)
    b = model(ws, "asset-b", 140)
    r.plan(ws, fail="MODEL_CHANGED")
    b.write_bytes(b"invalid")
    r.plan(ws, fail="INVALID_GLB")
    b.write_bytes(glb(141))
    assert r.plan(ws)["stage"] == "finish"
    a.write_bytes(glb(142))
    r.plan(ws, fail="MODEL_CHANGED")
    a.write_bytes(glb(140))
    (ws / "tasks.tsv").write_text("1\tasset-b\n2\tasset-a\n")
    r.plan(ws, fail="RECEIPT_CONFLICT")
    print("OK: invalid selection, symlink, tampering, missing paid result, duplicate figures/GLBs and swapped map")


def main():
    with TemporaryDirectory(prefix="claw-jobs-") as temp:
        runner = Runner(Path(temp).resolve())
        for count in (1, 6, 7, 8):
            complete(runner, count)
        interrupted(runner)
        rejected(runner)


if __name__ == "__main__":
    main()
