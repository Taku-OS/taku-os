# SPDX-License-Identifier: Apache-2.0
import json
from pathlib import Path
import re
import sys
import unicodedata


def tokens(text, mixed):
    text = unicodedata.normalize("NFKC", text).casefold()
    parts = re.findall(r"[a-z]+|[0-9]+|[^\W_]", text)
    return parts if mixed else list("".join(parts))


def edits(a, b):
    prev = list(range(len(b)+1))
    for i, x in enumerate(a, 1):
        row = [i]
        for j, y in enumerate(b, 1):
            row.append(min(row[-1]+1, prev[j]+1, prev[j-1]+(x != y)))
        prev = row
    return prev[-1]


def report(kind):
    refs = json.loads(Path("refs.json").read_text())
    rows = {}
    rss = None
    for line in Path(kind+".tsv").read_text().splitlines():
        if line.startswith("clip\t"):
            _, key, samples, ns, clips, blank, text = line.split("\t", 6)
            assert int(samples) == refs[key]["samples"] and key not in rows
            rows[key] = (int(samples)/16000, int(ns)/1e9, int(clips), int(blank), text)
        if line.startswith("VmHWM:"):
            rss = int(line.split()[1])/1024
    print(kind, len(rows), "of", len(refs), "peak MiB", rss)
    for group in "ab":
        keys = [k for k in rows if k[3] == group]
        if not keys:
            continue
        for mixed in (False, True):
            errors = total = 0
            for key in keys:
                ref = tokens(refs[key]["label"], mixed)
                errors += edits(ref, tokens(rows[key][-1], mixed))
                total += len(ref)
            print(group, "MER" if mixed else "CER", errors, total, round(errors*100/total, 2))
    if rows:
        seconds, work, clips, blanks = [sum(x) for x in list(zip(*rows.values()))[:4]]
        print(seconds, work, "RTF", round(work/seconds, 4), clips, blanks,
              "punctuated", sum(bool(re.search("[，。！？,.!?]", row[-1])) for row in rows.values()))
    cost = Path(kind+".cost").read_text()
    for field in ["temperature", "level", "Charge counter", "Thermal Status"]:
        values = [int(v) for v in re.findall(r"^ *"+field+r": (\d+)", cost, re.M)]
        print(field, values[0], max(values), values[-1])


if __name__ == "__main__":
    for kind in sys.argv[1:]:
        report(kind)
