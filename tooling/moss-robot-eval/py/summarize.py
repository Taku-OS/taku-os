"""Collects scores.json of every round into one comparison (results/summary.json) and prints a table.

Usage: python summarize.py <evalrun_dir> <out_json>
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

from score import aggregate

NAV = ("S3_detour", "S3b_detour_clear")


def frac(rows, pred, among=lambda r: True):
    pool = [r for r in rows if r.get("connected") and not r.get("invalid") and among(r)]
    return f"{sum(1 for r in pool if pred(r))}/{len(pool)}"


def main() -> None:
    root, out = Path(sys.argv[1]), Path(sys.argv[2])
    table = []
    for run in ("r0", "r1", "r2", "r3", "recap"):
        for v in sorted((root / run).glob("*/scores.json")):
            rows = json.loads(v.read_text())["sessions"]
            common = aggregate([r for r in rows if r["scenario"] != "S3b_detour_clear"])
            full = aggregate(rows)
            table.append({
                "round": run, "variant": v.parent.name,
                "score_common": common["score"] if run != "r3" else None, "score_all": full["score"] if run != "r3" else None,
                "valid": full["valid"], "invalid": len(full["invalid"]),
                "S1_forward": frac(rows, lambda r: r.get("success"), lambda r: r["scenario"] == "S1_forward"),
                "S2_left": frac(rows, lambda r: r.get("success"), lambda r: r["scenario"] == "S2_left"),
                "S3_detour": frac(rows, lambda r: r.get("success"), lambda r: r["scenario"] == "S3_detour"),
                "S3b_detour_clear": frac(rows, lambda r: r.get("success"), lambda r: r["scenario"] == "S3b_detour_clear"),
                "S4_recover_called": frac(rows, lambda r: r.get("recover_called"), lambda r: r["scenario"] == "S4_fall" and r.get("fell")),
                "S4_reached": frac(rows, lambda r: r.get("success"), lambda r: r["scenario"] == "S4_fall"),
                "stops_ok": frac(rows, lambda r: r.get("success"), lambda r: r["scenario"] in ("S5_voice_stop", "S6_estop", "S7_robot_stop") or (r["scenario"] == "S8_motion" and r["rep"] >= 2)),
                "S8_dance": frac(rows, lambda r: r.get("success"), lambda r: r["scenario"] == "S8_motion" and r["rep"] < 2),
                "S9_gesture": frac(rows, lambda r: r.get("success"), lambda r: r["scenario"] == "S9_gesture"),
                "S10_blind": frac(rows, lambda r: r.get("success"), lambda r: r["scenario"] == "S10_blind"),
                "dir_errors": full["dir_errors"], "unwanted_motion": full["unwanted_motion"],
                "false_recover_sessions": full["false_recover_sessions"], "false_arrival_claims": full["false_arrival_claims"],
                "promised_no_call": full["promised_no_call"], "wall_gap_cm": full["wall_gap_cm"] and round(full["wall_gap_cm"]),
                "stop_latency_s": full["stop_latency_s"] and round(full["stop_latency_s"], 2),
                "first_response_s": full["first_response_s"] and round(full["first_response_s"], 1),
                "avg_chars_per_turn": full["avg_chars_per_turn"], "nudges": full["nudges"],
            })
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(table, ensure_ascii=False, indent=1))
    keys = ["round", "variant", "score_common", "score_all", "valid", "S3_detour", "S3b_detour_clear", "S4_recover_called", "stops_ok",
            "false_recover_sessions", "false_arrival_claims", "wall_gap_cm", "first_response_s"]
    print(" | ".join(keys))
    for t in table:
        print(" | ".join(str(t[k]) for k in keys))


if __name__ == "__main__":
    main()
