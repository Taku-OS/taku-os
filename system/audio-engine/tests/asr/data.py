# SPDX-License-Identifier: Apache-2.0
"""Run from out/bench with the files listed in README.md."""
import io
import json
from pathlib import Path
import re
import pyarrow.parquet as pq
from praatio import textgrid
import soundfile as sf

refs = {}
Path("data").mkdir(exist_ok=True)


def save(key, pcm, label, source):
    sf.write(f"data/{key}.wav", pcm, 16000, subtype="PCM_16")
    refs[key] = dict(label=label, source=source, samples=len(pcm))


def spread(items, count):
    n = min(len(items), count)
    return [items[i*len(items)//n] for i in range(n)]


for j, stem in enumerate(["L_R003S01C02", "L_R004S01C01"]):
    grid = textgrid.openTextgrid(stem+".TextGrid", includeEmptyIntervals=False)
    entries = sorted(e for tier in grid.tiers for e in tier.entries)
    eligible = [(a, b, re.sub("<[^>]*>", "", s)) for a, b, s in entries
                if 2 <= b-a <= 10 and re.search("[一-鿿]", s)]
    with sf.SoundFile(stem+".flac") as f:
        assert f.samplerate == 16000
        for i, (a, b, s) in enumerate(spread(eligible, 100)):
            f.seek(round(a*16000))
            pcm = f.read(round(b*16000)-f.tell(), dtype="int16")[:, 0]
            save(f"{i:03}a{j}", pcm, s, [stem, a, b])

rows = pq.read_table("test.parquet").to_pylist()
mixed = [r for r in rows if r["language"] == "mixed" and
         re.search("[a-zA-Z]", r["transcription"]) and re.search("[一-鿿]", r["transcription"])]
for i, r in enumerate(spread(mixed, 200)):
    pcm, rate = sf.read(io.BytesIO(r["audio"]["bytes"]), dtype="int16")
    assert rate == 16000 and pcm.ndim == 1
    save(f"{i:03}b", pcm, r["transcription"], r["id"])
Path("refs.json").write_text(json.dumps(refs, ensure_ascii=False, indent=2))
for group in "ab":
    sizes = [v["samples"] for k,v in refs.items() if k[3] == group]
    print(group, len(sizes), sum(sizes)/16000)
