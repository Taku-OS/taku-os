"""Run the installed shell selection paths and real ClawJobs planner against a warm cache."""
import hashlib
import json
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile

assistant = Path(__file__).resolve().parents[1]
scripts = assistant / "assets/skills/taku-sticker-claw/scripts"
jar = Path(sys.argv[1]).resolve()
jdk = Path(os.environ["JAVA_HOME"]) / "bin"


def sha(data):
    return hashlib.sha256(data).hexdigest()


def verify(work):
    # Only replace the Android work root, account, Recents input and app_process launcher.
    android = "/data/local/agentos/work"
    planner = (assistant / "src/org/agentos/assistant/ClawJobs.java").read_text()
    (work / "ClawJobs.java").write_text(planner.replace(android, str(work)))
    (work / "ClawIdentity.java").write_text(
        'package org.agentos.assistant; class ClawIdentity { static String current(){return "a".repeat(64);} }')
    subprocess.run([jdk / "javac", "--release", "17", "-cp", jar, "-d", work,
                    work / "ClawJobs.java", work / "ClawIdentity.java"], check=True)
    for script in ("game.sh", "from-chat.sh", "select.sh"):
        text = (scripts / script).read_text().replace(android, str(work))
        (work / script).write_text(text.replace("PATH=/system/bin", 'PATH="$PATH"'))
    (work / "runtime.sh").write_text("""
claw_runtime(){
 case "$1" in
  StickerRecents) echo "$FIXTURE";;
  ClawJobs) shift; "$JAVA_HOME/bin/java" -cp "$HOST_CP" org.agentos.assistant.ClawJobs "$@";;
  *) exit 1;;
 esac
}
""")
    panel = work / "wa.12345678"
    panel.mkdir()
    images = sorted((assistant / "res").glob("mipmap-*/*.png"))
    rows = []
    for i, file in enumerate(images[:8], 1):
        data = file.read_bytes()
        (panel / f"{i}.png").write_bytes(data)
        (panel / f"candidate-{i}.png").write_bytes(data)
        rows.append(f"{i}\t{sha(data)}\t{sha(data)}\n")
    (panel / "selection.tsv").write_text("".join(rows))
    (panel / "candidates.tsv").write_text("".join(row.replace("\t", "\t0\t", 1) for row in rows))

    def run(script, *args, error=None):
        env = dict(os.environ, FIXTURE=str(panel), HOST_CP=os.pathsep.join(map(str, (work, jar))))
        result = subprocess.run(["sh", work / script, *args], cwd=work, env=env, capture_output=True, text=True)
        if error:
            assert result.returncode and error in result.stderr, result
            return
        assert result.returncode == 0, result.stderr
        return json.loads(result.stdout.strip().splitlines()[-1])

    def start(*args):
        return run("from-chat.sh", *args)

    def plan(ws):
        return start("resume", ws)

    # Seed the old, unscoped cache with a complete pair. Verify the control would reuse it.
    old = work / "claw.00000000"
    (old / "input").mkdir(parents=True)
    (old / "owner").write_text("a" * 64)
    png = (panel / "1.png").read_bytes()
    (old / "input/1.png").write_bytes(png)
    (old / "input.tsv").write_text("1\t" + sha(png) + "\n")
    figures = old / "input/1.png.vinyl-v1"
    figures.mkdir()
    fixture = png[:16] + struct.pack(">II", 1024, 1024) + png[24:]
    (figures / f"figure-{sha(png)}-{sha(fixture)}.png").write_bytes(fixture)
    model = old / "models/old-task"
    model.mkdir(parents=True)
    (model / "model.glb").write_bytes(struct.pack("<5I", 0x46546C67, 2, 32, 12, 0x4E4F534A) + b"{}          ")
    assert run("game.sh", "vinyl-record", old, "1:old-task")["stage"] == "finish"
    assert plan(old)["mode"] == "reuse"

    first, second = start(), start("all")
    assert first["count"] == second["count"] == 8
    ws = Path(first["workspace"])
    single = run("game.sh", "prepare", ws / "input/1.png")
    assert json.loads(single["images_json"]) == [single["workspace"] + "/input/1.png"]
    assert single["count"] == 1 and single["mode"] == "all"
    latest = run("select.sh", "--game", panel, "1")
    assert latest["count"] == 1 and latest["observed"] == 1
    ranked = run("select.sh", "--game", panel, "2", "1", "1")
    assert ranked["count"] == 2 and ranked["frequencies"] == [2, 1]
    assert (Path(ranked["workspace"]) / "input/1.png").read_bytes() == png
    selected = [first, second, plan(single["workspace"]), plan(latest["workspace"]),
                plan(ranked["workspace"]), start("all", old)]
    for item in selected:
        assert item["stage"] == "vinyl_batch" and item["mode"] == "all", item
        assert item["figures"] == item["restored"] == item["models"] == 0, item
        assert plan(item["workspace"]) == item
    for field in ("jobId", "workspace"):
        assert len({item[field] for item in selected}) == len(selected)
    assert len({item["request_ids"][0] for item in selected}) == len(selected)
    assert (old / "tasks.tsv").read_text().strip() == "1\told-task" and plan(old)["stage"] == "finish"
    assert start("models", old)["stage"] == "rodin_batch"
    run("from-chat.sh", "reuse", error="NEW_SELECTION_REQUIRES_REMAKE")
    run("game.sh", "prepare", panel / "1.png", panel / "1.png", error="DUPLICATE_IMAGE")
    (panel / "selection.tsv").write_text("".join(rows[:3]))
    assert start()["count"] == 3
    print("PASS fresh selections, 8 and 3 recents, single PNG, verified chat, ranking, warm cache, resume and reopen")


with tempfile.TemporaryDirectory() as tmp:
    verify(Path(tmp).resolve())
