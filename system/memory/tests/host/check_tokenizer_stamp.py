"""Run the same tokenizer staging command as build.sh with a tiny, local BPE model."""
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile


def model(token):
    specials = [dict(id=i, content=s, special=True, normalized=False, single_word=False,
                     lstrip=False, rstrip=False) for i, s in enumerate(['<bos>', '<eos>'])]
    return dict(model=dict(type='BPE', byte_fallback=True, unk_token='<unk>',
                           vocab={'<unk>': 2, token: 3}, merges=[]),
                normalizer=dict(type='Replace', pattern={'String': ' '}, content='▁'),
                pre_tokenizer=dict(type='Metaspace', replacement='▁', prepend_scheme='always', split=True),
                added_tokens=specials)


def check(root):
    tool = root / 'tokenizer_bin.py'
    shutil.copyfile(Path(__file__).resolve().parents[2] / 'tools/tokenizer_bin.py', tool)
    src, cached, output = (root / name for name in ['tokenizer.json', 'tokenizer.bin', 'shipped.bin'])
    stamp = root / 'tokenizer.bin.sha256'
    command = [sys.executable, tool, src, output, '--prepared', cached]

    def stage():
        subprocess.run(command, check=True)
        return output.read_bytes()

    def mark():
        stamp.write_text(' '.join(hashlib.sha256(p.read_bytes()).hexdigest() for p in [src, tool]) + '\n')

    src.write_text(json.dumps(model('a')))
    first = stage()
    assert first.startswith(b'TKBPE001')
    cached.write_bytes(b'cache hit')
    assert stage() == first, 'unstamped binaries must not be copied'
    mark()
    assert stage() == b'cache hit', 'matching cache should be reused'
    cached.write_bytes(first)
    src.write_text(json.dumps(model('b')))
    fresh = root / 'fresh.bin'
    subprocess.run([sys.executable, tool, src, fresh], check=True)
    expected = fresh.read_bytes()
    assert expected != first and stage() == expected, 'changed vocabulary must be reconverted'
    mark()
    tool.write_bytes(tool.read_bytes() + b'\n# new converter version\n')
    assert stage() == expected, 'changed converter must invalidate the cache'


if __name__ == '__main__':
    with tempfile.TemporaryDirectory() as directory:
        check(Path(directory))
    print('TakuMemory tokenizer stamp checks passed')
