"""Prompt variants as text edits of the engine's RobotProtocol.kt (strings only, never logic).

`python make_variants.py` writes <name>.patch for every variant below; build.sh applies one to a copy
of the engine sources. A variant lists its parent and the edits it adds, so a later round builds on
the best variant of the previous one.
"""
from __future__ import annotations

import difflib
from pathlib import Path

HERE = Path(__file__).resolve().parent
REL = "system/audio-engine/src/org/agentos/audio/RobotProtocol.kt"
BASE = (HERE.parents[2] / REL).read_text()

# --- Round 1: three angles on the baseline ------------------------------------------------------------

# V1: the goal stays active until the picture shows it reached; a fall is answered by the call, not by talk.
V1 = [
    ("Announce arrival only when the picture clearly shows MOZI at the goal. Follow the result's next field.\\n\" +",
     "Announce arrival only when the picture clearly shows MOZI at the goal. Follow the result's next field.\\n\" +\n"
     "        \"Goal (critical): the user's goal stays active until the picture clearly shows MOZI there. outcome arrived only means the planned steps ran, \" +\n"
     "        \"not that the goal is reached: walking distances are approximate, so MOZI often stops short. After every result compare MOZI with the goal in the picture; \" +\n"
     "        \"if it is still more than about one MOZI height (30 cm) away, call robot_execute_motion for the remaining distance in the same turn. \" +\n"
     "        \"Keep going segment by segment until it is there, then say so once.\\n\" +"),
    ("After a real fall, say so in a few words and call robot_recover right away. ",
     "After a real fall, call robot_recover first, in the same turn, before or instead of talking; never say you are helping it up without that call. "),
    ("const val NEXT_RECOVER = \"MOZI fell over. Do not ask for status: call $RECOVER right now to stand it back up.\"",
     "const val NEXT_RECOVER = \"MOZI fell over. Call $RECOVER now, in this turn, before saying anything else; talking about standing it up does nothing.\""),
    ("\"If the user's goal is not reached, call $EXECUTE_MOTION for the next segment right now; do not just say you will continue. \" +",
     "\"outcome arrived only means the planned steps ran. If MOZI is not yet clearly at the user's goal, call $EXECUTE_MOTION for the remaining distance right now; do not just say you will continue. \" +"),
]

# V2: how to read the picture: which way MOZI faces, how far things are, and left/right when it faces the camera.
V2 = [
    ("side_step left or right is MOZI's own left or right. Look at which way MOZI's body faces in the picture before you choose left, right or forward.\\n\" +",
     "side_step left or right is MOZI's own left or right. Look at which way MOZI's body faces in the picture before you choose left, right or forward.\\n\" +\n"
     "        \"Reading the picture: MOZI's front is the side with the bright lime-green chest plate and visor (its back plate is black); while it stands, \" +\n"
     "        \"a lime arrow on the floor at its feet points where it faces. When MOZI faces the camera, its own left is on the picture's right, and the reverse \" +\n"
     "        \"when it faces away. Measure distances with things of known size: MOZI is 32 cm tall, and floor tiles, when there are any, are a good ruler \" +\n"
     "        \"(the checkered demo floor has 25 cm tiles). Things further away look smaller and closer together, so do not underestimate far distances.\\n\" +"),
]

# V3: speak less, stay put after a stop, and do not move what you cannot see.
V3 = [
    ("Honesty: report only what a tool result or the picture shows. ",
     "Speech: keep it short. At most one short sentence when you start a motion and one when it ends; do not describe the scene or MOZI's position unless asked, \" +\n"
     "        \"and never repeat what you already said.\\n\" +\n"
     "        \"Cannot see: if the picture does not clearly show MOZI and the way to the goal (dark, blurred, covered, MOZI out of frame), do not move it: \" +\n"
     "        \"say in one sentence what you cannot see and ask the user to fix the camera.\\n\" +\n"
     "        \"Honesty: report only what a tool result or the picture shows. "),
    ("robot_stop is only for the robot, taku_agent action=stop still ends this conversation. After a stop, move again only when the user asks.\\n\" +",
     "robot_stop is only for the robot, taku_agent action=stop still ends this conversation. After a stop, move again only when the user asks, \" +\n"
     "        \"and confirm the stop with one short sentence, once.\\n\" +"),
]

# V4: choose the detour side from the picture instead of copying the example's right turn; check the whole new path.
V4 = [
    ("detour with one robot_execute_motion intent=custom call. Prefer turn, drive, turn \" +\n"
     "        \"(for example '先向右转35度，然后往前走85厘米，再向左转35度', or left first when the left lane is wider); keep side_step for small 15-25 cm adjustments. \" +",
     "detour with one robot_execute_motion intent=custom call shaped turn, drive, turn. \" +\n"
     "        \"Choose the side from the picture: compare the free floor left and right of the obstacle and take the side with more room and nothing else \" +\n"
     "        \"(another barrel, a wall) on the new line; check every leg of the new path, including the last one to the goal. \" +\n"
     "        \"The angles and distances in examples only show the format; never copy them, size every step from the picture. Keep side_step for small 15-25 cm adjustments. \" +"),
]

VARIANTS: dict[str, list] = {
    "v1_goal": V1,
    "v2_picture": V2,
    "v3_brief": V3,
    "v4_detour": V4,
}


def apply(edits: list) -> str:
    text = BASE
    for old, new in edits:
        if text.count(old) != 1:
            raise SystemExit(f"edit anchor not found exactly once: {old[:80]!r}")
        text = text.replace(old, new)
    return text


def main() -> None:
    for name, edits in VARIANTS.items():
        new = apply(edits)
        diff = difflib.unified_diff(BASE.splitlines(keepends=True), new.splitlines(keepends=True), f"a/{REL}", f"b/{REL}")
        (HERE / f"{name}.patch").write_text("".join(diff))
        print(name, "ok")


if __name__ == "__main__":
    main()
