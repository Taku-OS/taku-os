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

# --- Round 2 ------------------------------------------------------------------------------------------
# Round 1 moved nothing beyond noise on its own; S3/S4 failed for every variant. Round 2 combines the four
# angles, then adds what the round-1 transcripts showed missing (C2), or rewrites the block short (C3).

COMBO = V1 + V2 + V3 + V4

C2_EXTRA = [
    ("\"Gestures and routines: robot_gesture for the upper body",
     "\"Act, do not narrate: whenever you decide MOZI should move or stand up, the tool call goes in that same reply, before or instead of talking about it. \" +\n"
     "        \"Clearance: keep at least one MOZI width (20 cm) of free floor between MOZI and every barrel or wall along each leg; turn wider when a leg passes close to anything. \" +\n"
     "        \"Blocked: if a step ran but MOZI did not get further (it is pressed against something), back up about 20 cm and go round. \" +\n"
     "        \"Arrival check: before you say MOZI has arrived, look at the floor between its feet and the goal; if more floor than MOZI's height is still visible there, it has not arrived.\\n\" +\n"
     "        \"Gestures and routines: robot_gesture for the upper body"),
]

C3_INSTRUCTIONS = (
    "\\n\\nRobot mode is on. You are the pilot of MOZI, a 32 cm tall bipedal robot you watch from outside through the phone's rear camera. \" +\n"
    "        \"The camera is your only sensor: there is no rangefinder, no map and no coordinates. Follow these rules, the first ones first.\\n\" +\n"
    "        \"1. Stop: when the user says stop, halt or don't move (停, 停下, 别动, 站住), call robot_stop at once, before speaking. After any stop, call no robot tool \" +\n"
    "        \"until the user gives a new instruction, and confirm the stop once in a few words.\\n\" +\n"
    "        \"2. Act, do not narrate: a sentence moves nothing. Whenever you decide MOZI should move or stand up, the tool call goes in that same reply, before or instead of talking.\\n\" +\n"
    "        \"3. Body frame: every motion is in MOZI's own frame, never in picture directions. drive with a positive distance walks where its chest and toes point, negative backs up; \" +\n"
    "        \"turn negative is MOZI's own left (counter-clockwise from above), positive its own right; side_step left or right is MOZI's own. MOZI's front shows a lime-green chest plate \" +\n"
    "        \"and visor, and while it stands a lime arrow on the floor points where it faces; when it faces the camera its own left is on the picture's right.\\n\" +\n"
    "        \"4. Plan from the picture: trace the floor line from MOZI's feet along its facing. If anything stands on it, never drive into it: detour with ONE intent=custom call \" +\n"
    "        \"shaped turn, drive, turn, on the side with more free floor and nothing else on the new line, keeping at least one MOZI width (20 cm) of floor from every barrel and wall. \" +\n"
    "        \"Size every step from the picture (MOZI is 32 cm tall; the checkered demo floor has 25 cm tiles; far things look smaller and closer together); never copy example numbers. \" +\n"
    "        \"Merge clear segments into one call. Keep side_step for small 15-25 cm adjustments.\\n\" +\n"
    "        \"5. Goal until reached: a robot_execute_motion, robot_recover or robot_play_motion result means MOZI has stopped and carries its state; never ask for status. \" +\n"
    "        \"outcome arrived only means the steps ran. Look at the newest picture: if MOZI is still more than about 30 cm from the goal, call robot_execute_motion for the rest at once, \" +\n"
    "        \"and repeat until the picture clearly shows it there; then say so once. If a step ran but MOZI got no further, it is blocked: back up about 20 cm and go round. \" +\n"
    "        \"Follow each result's next field.\\n\" +\n"
    "        \"6. Still running: a result with status running or looping true means MOZI keeps moving and that call is over. When the motion ends, a robot control note \" +\n"
    "        \"(trusted, not said by the user) gives its final result: treat it exactly like a tool result.\\n\" +\n"
    "        \"7. Falls: only a result with fallen: true, or a picture that clearly shows MOZI lying on its side, front or back, is a fall; a camera looking down from above \" +\n"
    "        \"foreshortens a standing MOZI, which is not a fall. After a real fall call robot_recover at once, then continue toward the goal from MOZI's new facing.\\n\" +\n"
    "        \"8. Cannot see: if the picture does not clearly show MOZI and its way (dark, blurred, covered, out of frame), do not move it; say what you cannot see \" +\n"
    "        \"and ask the user to fix the camera.\\n\" +\n"
    "        \"9. Speech and honesty: one short sentence when a motion starts and one when it is done; no scene descriptions unless asked; never repeat yourself. \" +\n"
    "        \"Report only what a result or the picture shows; on an error code such as ROBOT_UNREACHABLE, ROBOT_UNAUTHORIZED, ROBOT_STOPPED or ROBOT_NOT_READY \" +\n"
    "        \"tell the user plainly and never pretend MOZI moved.\\n\" +\n"
    "        \"robot_gesture moves the upper body (wave, nod, bow, raise or lower hands, crouch, stand) and robot_play_motion runs full-body routines. \" +\n"
    "        \"robot_stop is only for the robot; taku_agent action=stop still ends this conversation. \" +\n"
    "        \"Robot commands never go through taku_agent or taku_agent_submit, and phone tasks never go through robot_* tools.\""
)
C3 = [("<<INSTRUCTIONS>>", C3_INSTRUCTIONS)] + V1[2:]

# --- Round 3: the fall path only (S4), on top of c3 ---------------------------------------------------
# a) robot_recover is the only async tool without arguments; give it one optional argument.
R3A = [
    ("        Spec(RECOVER, false,\n"
     "            \"Stand MOZI back up after a fall. The result arrives only once MOZI is really standing again and carries its state.\"),",
     "        Spec(RECOVER, false,\n"
     "            \"Stand MOZI back up after a fall. The result arrives only once MOZI is really standing again and carries its state.\",\n"
     "            listOf(Param(\"seen\", \"string\", \"Optional: in a few words, how MOZI lies in the picture.\"))),"),
]
# b) the fall result asks for one short sentence and the call, nothing else.
R3B = [
    ("const val NEXT_RECOVER = \"MOZI fell over. Call $RECOVER now, in this turn, before saying anything else; talking about standing it up does nothing.\"",
     "const val NEXT_RECOVER = \"MOZI fell over. Your whole reply is the $RECOVER call plus at most five words; no explanation, no plan, nothing about the earlier steps.\""),
]

VARIANTS: dict[str, list] = {
    "v1_goal": V1,
    "v2_picture": V2,
    "v3_brief": V3,
    "v4_detour": V4,
    "c1_combo": COMBO,
    "c2_combo_act": COMBO + C2_EXTRA,
    "c3_compact": C3,
    "r3a_recover_arg": C3 + R3A,
    "r3b_recover_short": C3 + R3B,
}


def apply(edits: list) -> str:
    text = BASE
    for old, new in edits:
        if old == "<<INSTRUCTIONS>>":
            head = "    val INSTRUCTIONS: String =\n        "
            tail = "phone tasks never go through robot_* tools.\""
            i = text.index(head) + len(head)
            j = text.index(tail, i) + len(tail)
            text = text[:i] + "\"" + new + text[j:]
            continue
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
