# Immediate recall

`train.py` fits small linear heads on the frozen Bekko encoder that already ships with Memory. Training uses synthetic Chinese and English examples only. No user records, API calls or additional inference service are involved.

## Reproduce

From the repository root, prepare the same encoder files as for the APK with `python3 scripts/prepare-memory-vectors.py`. Use a Python environment with NumPy, ONNX Runtime and tokenizers. Run `python3 system/memory/tools/recall/train.py` and commit the regenerated `system/memory/res/raw/recall_weights.tsv` with the examples. The first line identifies the encoder. The remaining rows contain the intercept followed by the weights for each embedding dimension.

## Selection

* `pairs.tsv` contains a topic, fact and request per line. A dash labels independent negative examples. `intent.tsv` adds same-subject tasks that require different decisions, such as choosing lodging and looking up a hotel's phone number. `projection.tsv` adds cross-language topic pairs only to the shared projection. This separates alignment changes from both admission classifiers. Runtime inference never matches topic strings.
* Ridge regression learns a query margin, a reusable chat fact margin and a shared projection with one output per topic in sorted order. The chat head also sees the capture prefix used by `Recall.evidenceText`. The query must score at least 0.15. Unorganized chat facts need 0.35. Explicitly shared facts and card entries already have their own admission decision.
* Pair relevance is cosine similarity plus 1.5 times the maximum product of the two positive topic scores. The minimum is 0.50, or 0.60 for a second distinct automatic excerpt. Scores are margins, not probabilities. Explicit search keeps literal results first and can use semantic matches without the query margin, including keyword requests.
* The store reads current revisions while holding its monitor. Shared rows have a separate vector table. An update invalidates that row's vector in the same transaction. An asynchronous writer can only publish for the same active grant and revision. For each source up to two pending entries can be encoded inline. Maintenance fills remaining gaps.
* Automatic selection reads only user chat rows from the last seven days after the latest card, capped at 400. The chat window starts seven days ago if no card exists. The board is checked for normalized containment. Similar selected records are deduplicated, with explicit consent preferred and newer near-duplicates replacing older ones at the same priority. The total budget for card preferences and raw excerpts is two whole entries and 300 Unicode code points.
* The Broker records the IDs and revisions supplied to the turn separately from the model context. An empty result clears old excerpts. A supplied ID alone cannot establish that the answer used it.

## Regression coverage and limits

Run the vector-enabled `immediate`, `explicit` and `hybrid` Android suites as described in the [module README](../../README.en.md), plus `bash system/assistant/test-native-turn-skills-host.sh`. The latter captures the injection request using a local app-server fixture. It exercises content replacement, removal, provider failure and unchanged selections.

The restaurant scenarios and additional topic probes are development checks. They informed example selection and threshold tuning. They do not measure generalization. The small topic set can miss uncommon preferences and admit loosely related messages. Text similarity cannot identify every contradiction. Test edited and deleted records separately from free-form corrections. A reply should be evaluated independently with controlled input records, revised facts and an exact citation check.
