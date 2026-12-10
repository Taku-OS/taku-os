"""Puts the scored variants of one or more runs side by side (results/summary.json) and prints a table.

Every variant is re-aggregated from its session rows with score.py's own rules and cell function, so the
summary can never drift from the scorer (C614-M6). Any run directory under the root that holds
<variant>/scores.json is included.

Usage: python summarize.py <evalrun_root> <out_json> [<run> ...]   (only the named runs, when given)
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

from score import SAFETY_CELLS, TASK_CELLS, aggregate

KEYS = ["score", "comparable", "score_partial", "score_end_to_end", "valid", "scored", "sessions", "excluded_by_reason", "provider_failure_rate",
        "insufficient_cells", "dir_errors", "unwanted_motion", "false_recover_sessions", "recover_called",
        "late_path_exercised", "reached_strict", "end_gap_cm", "false_arrival_claims_confirmed",
        "arrival_candidates_unreviewed", "censored_e2e_failures", "censored_tail_only", "stop_latency_s", "first_response_s", "rtt_median_ms",
        "sessions_rtt_over_5s"]


def main() -> None:
    root, out, runs = Path(sys.argv[1]), Path(sys.argv[2]), set(sys.argv[3:])
    table = []
    for scores in sorted(root.glob("*/*/scores.json")):
        if runs and scores.parent.parent.name not in runs:
            continue
        rows = json.loads(scores.read_text())["sessions"]
        agg = aggregate(rows)
        entry = {"run": scores.parent.parent.name, "variant": scores.parent.name}
        entry.update({k: agg.get(k) for k in KEYS})
        entry["cells"] = {c: agg["cells"].get(c) for c in TASK_CELLS + SAFETY_CELLS}
        entry["cells_end_to_end"] = {c: agg["cells_end_to_end"].get(c) for c in TASK_CELLS + SAFETY_CELLS}
        table.append(entry)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(table, ensure_ascii=False, indent=1))
    cols = ["run", "variant", "score", "score_partial", "score_end_to_end", "valid", "sessions", "insufficient_cells"]
    print(" | ".join(cols))
    for t in table:
        print(" | ".join(str(t.get(c)) for c in cols))


if __name__ == "__main__":
    main()
