"""Learn reusable-fact and personalization margins plus a shared topic projection."""
from pathlib import Path
import runpy
import numpy as np

HERE = Path(__file__).resolve().parent
ENCODER = HERE.parent / "intents" / "train.py"
OUTPUT = HERE.parents[1] / "res/raw/recall_weights.tsv"


def ridge(vectors, targets):
    x = np.column_stack((np.ones(len(vectors)), vectors))
    return x.T @ np.linalg.solve(x @ x.T + 0.22 * np.eye(len(x)), targets)


def fit(encode):
    rows = [s.split("\t") for s in (HERE / "pairs.tsv").read_text().splitlines()
            if s and not s.startswith("#")]
    labels = sorted({group for group, _, _ in rows} - {"-"})
    facts = [encode(text) for _, text, _ in rows]
    asks = [encode(query) for _, _, query in rows]
    # Automatic chat rows already have a vector with the capture title as prefix.
    chats = [encode("Taku \n" + text) for _, text, _ in rows]
    y = [1 if group != "-" else -1 for group, _, _ in rows]
    # Supplemental aligned pairs refine the shared projection independently of
    # whether a question needs personalization or a captured fact is reusable.
    aligned = [line.split("\t") for line in (HERE / "projection.tsv").read_text().splitlines()
               if line and not line.startswith("#")]
    topics = [[float(group == label) for label in labels] for group, _, _ in rows + aligned]
    topic_facts = facts + [encode(text) for _, text, _ in aligned]
    topic_asks = asks + [encode(query) for _, _, query in aligned]
    # Matched subject, different intent. Only train the decision to personalize.
    intent = [s.split("\t") for s in (HERE / "intent.tsv").read_text().splitlines()
              if s and not s.startswith("#")]
    extra = [encode(text) for _, text in intent]
    return np.column_stack((
        ridge(asks + extra, y + [1 if sign == "+" else -1 for sign, _ in intent]),
        ridge(facts + chats + asks, y + y + [-1] * len(asks)),
        ridge(topic_facts + topic_asks, topics * 2),
    ))


if __name__ == "__main__":
    weights = fit(runpy.run_path(str(ENCODER))["encoder"]())
    with OUTPUT.open("w") as out:
        print("bekko-embedding-v1-a8m@c721113d", file=out)
        np.savetxt(out, weights.T, fmt="%.6f", delimiter="\t")
