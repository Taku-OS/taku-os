"""Fit three linear heads on Taku's frozen on-device embeddings and local token features.

Run from any directory after scripts/prepare-memory-vectors.py. No network or user data.
"""
from collections import Counter
from pathlib import Path
import re
import unicodedata

import numpy as np
import onnxruntime as ort
from tokenizers import Tokenizer

HERE = Path(__file__).resolve().parent
MEMORY = HERE.parents[1]
ENCODER = MEMORY / 'downloads/bekko-embedding-v1-a8m'
MODEL = MEMORY / 'res/raw/memory_intents.tsv'
TASKS = ('REPLY', 'REQUEST', 'SHORT')


def samples(path):
    for line in path.read_text(encoding='utf-8').splitlines():
        if not line or line.startswith('#'):
            continue
        if line.startswith('['):
            task, label = line[1:-1].split()
            assert task in TASKS and label in ('+', '-')
        else:
            yield task, 1 if label == '+' else -1, line


def training_data():
    # Vary only topics and times. These substitutions are never consulted at inference.
    slots = {
        'zh': ('咖啡馆', '展览', '酒店', '书店'),
        'en': ('cafe', 'hotel', 'museum', 'bakery'),
        'time': ('周三', '明天', '周末', '晚上六点'),
        'when': ('on Friday', 'next week', 'tonight', 'tomorrow'),
    }
    rows = list(samples(HERE / 'train.txt'))
    for task, label, template in samples(HERE / 'contrast.txt'):
        key = re.search(r'{(\w+)}', template)[1]
        for value in slots[key]:
            rows.append((task, label, template.format(**{key: value})))
    return list(dict.fromkeys(rows))


def features(text):
    # Same tokens as IntentModel. Adjacent pairs distinguish e.g. "I told" and "you told".
    text = unicodedata.normalize('NFKC', text).lower().replace('’', "'")
    terms = re.findall(r"[a-z]+(?:'[a-z]+)*|[\u3400-\u9fff]|\?", text)
    return set(terms) | {a + '_' + b for a, b in zip(terms, terms[1:])}


def encoder():
    tok = Tokenizer.from_file(str(ENCODER / 'tokenizer.json'))
    tok.enable_truncation(512)
    options = ort.SessionOptions()
    options.intra_op_num_threads = 2
    model = ort.InferenceSession(str(ENCODER / 'onnx/model.onnx'), options, providers=['CPUExecutionProvider'])

    def encode(text):
        ids = np.array([tok.encode(text).ids], dtype=np.int64)
        hidden = model.run(None, {'input_ids': ids, 'attention_mask': np.ones_like(ids)})[0]
        vector = hidden[0].mean(axis=0)
        return vector / np.linalg.norm(vector)

    return encode


def fit(corpus, encode):
    terms = [features(text) for _, _, text in corpus]
    freq = Counter(t for row in terms for t in row)
    vocab = sorted(t for t, count in freq.items() if count >= 2)
    sparse = np.array([[float(t in row) for t in vocab] for row in terms])
    sparse /= np.maximum(1, np.linalg.norm(sparse, axis=1, keepdims=True))
    dense = np.stack([encode(text) for _, _, text in corpus])
    # The same head must also work in the app's keyword-only mode. Train on both
    # views; keep the zero-vector examples at a lower weight.
    x = np.column_stack((np.ones(len(corpus)), sparse, dense))
    weights = []
    for task in TASKS:
        rows = [i for i, (name, _, _) in enumerate(corpus) if name == task]
        y = np.array([corpus[i][1] for i in rows])
        full = x[rows]
        words = full.copy()
        words[:, -dense.shape[1]:] = 0
        data = np.vstack((full, 0.5 * words))
        target = np.concatenate((y, 0.5 * y))
        # Ridge regression in the dual, with one coefficient per training view.
        alpha = np.linalg.solve(data @ data.T + 0.2 * np.eye(len(data)), target)
        weights.append(data.T @ alpha)
    return ['bias'] + vocab + [f'@{i}' for i in range(dense.shape[1])], np.column_stack(weights)


if __name__ == '__main__':
    corpus = training_data()
    keys, coefficients = fit(corpus, encoder())
    with MODEL.open('w', encoding='utf-8') as out:
        print('bekko-embedding-v1-a8m@c721113d', *TASKS, sep='\t', file=out)
        for key, weights in zip(keys, coefficients):
            print(key, *(f'{w:.6f}' for w in weights), sep='\t', file=out)
    print(f'{len(corpus)} examples, {len(keys)} features -> {MODEL.name}')
