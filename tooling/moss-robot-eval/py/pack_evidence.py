"""Packs the raw evidence of runs for review: per session the events (engine log lines, provider and engine
frames, live events), ground truth, marks and meta, plus each run's attempts.jsonl. Audio is left out.

The MOSS key never enters these files (the engine logs only `•••• last4`); this script still refuses to
write an archive if the key, a Bearer header or the robot token appears anywhere in it.

Usage: python pack_evidence.py <out.tar.gz> <key-file> <robot-token-file> <run_dir> [<run_dir> ...]
"""
from __future__ import annotations

import gzip
import io
import json
import sys
import tarfile
from pathlib import Path

KEEP = ("host_events.jsonl", "truth.jsonl", "marks.json", "meta.json", "scores.json", "attempts.jsonl")


def main() -> None:
    out, key_file, token_file, *runs = sys.argv[1:]
    secrets = [Path(key_file).read_text().strip().encode(), Path(token_file).read_text().strip().encode()]
    buf = io.BytesIO()
    files = 0
    with tarfile.open(fileobj=buf, mode="w") as tar:
        for run in runs:
            root = Path(run)
            for path in sorted(root.rglob("*")):
                if not path.is_file() or path.name not in KEEP:
                    continue
                data = path.read_bytes()
                if any(s in data for s in secrets) or b"Bearer " in data:
                    raise SystemExit(f"refusing: secret material in {path}")
                info = tarfile.TarInfo(str(Path(root.name) / path.relative_to(root)))
                info.size = len(data)
                tar.addfile(info, io.BytesIO(data))
                files += 1
    Path(out).write_bytes(gzip.compress(buf.getvalue(), 9))
    print(json.dumps({"archive": out, "files": files, "bytes": Path(out).stat().st_size}))


if __name__ == "__main__":
    main()
