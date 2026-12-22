# Web card authoring experiments · 22 December 2026

The starting point is candidate f96dc065. Its previous held-out score was 17/24 layouts with one retry. All numbers below use only the 24 held entries of [split 51](WEB-CARDS-SPLIT-51.json). The author and behavior instructions came from the installed feed/describe on emulator-5586 and were unchanged throughout. These are repeated measurements on a fixed test set. The previous round already exposed its results. No new prompt wording was selected from these cases. The extra local button experiment followed a tuning-only check where 18 of 24 tuning files had named buttons and empty action maps.

## Models in use

Decision of the owner, 22 December 2026: speed first. Reasons and numbers are in [WEB-CARDS-PLAN.md](WEB-CARDS-PLAN.md) under "The fast model writes everything". It replaces the recommendation at the end of this report.

| Step | Model | Rounds |
|---|---|---|
| Choice of parts (`feat/decision-cards` only) | `google/gemini-decision-2`, low reasoning | 1, asked again once after 5 s without an answer |
| Words of the parts (`feat/decision-cards` only) | `openai/gpt-oss-120b` on Cerebras, low reasoning, JSON schema | 1, asked again once after 5 s without an answer, and once more when something was left out |
| Layout | `openai/gpt-oss-120b` on Cerebras, low reasoning  | 1 and up to 3 repairs |
| Behavior | `openai/gpt-oss-120b` on Cerebras, low reasoning | 1 and up to 3 repairs |
| Behavior, last resort | `google/gemini-helium`, low reasoning | once, with at least 5 s left |
| Everything without a key | the phone's own text model | the same, no last resort |

The two steps for parts come first and hand over to the layout author when the parts do not fit. No result on unseen requests exists for them. Rules, cut-offs and their origin are in [WEB-CARDS-PLAN.md](WEB-CARDS-PLAN.md) under "Cards made of parts".

`feed/authors` reads and replaces all of it. The whole job has one deadline of 20 s. The held-out result of this configuration is in [WEB-CARDS-PLAN.md](WEB-CARDS-PLAN.md) under "Fifth review".

## Method

- All authors received the same fixture-only instructions and request. The directory came from sources/list on the isolated AVD. A request builder serialized a strict object schema with required document fields, dynamic maps for actions and needs, enumerated capabilities and an anyOf over 27 exact source IDs paired with their published argument schemas. It requested structured outputs and required provider support. JSON Schema cannot parse the HTML string or compare arbitrary HTML names against map keys. The renderer and a separate HTML and argument check enforced those joins. An output with data-field on a source card must reference a declared alias. A local output can also be an ordinary DOM target. No model had live data.
- JSON mode used the baseline format. GPT-OSS used low reasoning, Helium minimal for layout, and Helium low for behavior. The extra Flash model is google/gemini-3-flash-preview. The harness allowed up to 4,000 completion tokens. A parse failure, rejection or HTTP failure counts as a miss. No fence stripping or hand repairs.
- The ordinary retry included the rejected file and existing error, with the generic format message for invalid arguments. The evidence variant kept the error verbatim, included all machine-detected validation failures and up to 420 characters of the offending element, map entry or presentation code. When there was no file, retry repeated the request. Table rows sharing a first attempt reuse that output. Each retry generated at most one more layout.
- Times run from starting model requests through successful feed/review, including retries and the ADB content call. The latter plus preview took about 0.96 seconds median. They exclude hydration and screen display. Only successes enter timing percentiles, using nearest rank for p90. Authors ran in batches, so network and provider load are uncontrolled. USD per admitted layout includes failed requests with reported cost and all competitors. The second cost includes one behavior call for the winning layout when needed. Blank or blocked functionality can still pass admission.
- The race sent three Cerebras requests with seeds 42, 43 and 44 and two Google requests together. Each took its own independent preview. The same-model and mixed-model columns use elapsed completion times of subsets of that concurrent run. Two requests can therefore contend with other branches in the first comparison. A separate repeat launched only the recommended pair per request. One evidence retry of the first GPT branch was counted only if every branch missed. No speculative cancellation savings assumed.
- A temporary AVD renderer recorded post-attachment fixture A, B and denied text, synthetic named input and local handler traces. It used the production preview and isolated state store. Behavior checks count unmet requests and failed attachments as failures. They require the expected source, changed readings and clearing for data cases, check heading, steps, pressure, light, ordered fixture lists and scale values, and reject degree units attached to sensor accuracy. Local smoke checks use handler state deltas, visible results for calculations and random choice, and named controls for the checklist and editable notes. These checks do not prove every action, countdown duration, persistence, accessibility, or factual claim. A press is simulated by calling its registered handler. No real external effects were executed.

## Results on the held-out 24

| Experiment | First | After retry | Attached or static | Behavior | Median s | p90 s | Layout USD | With logic USD |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| GPT-OSS · Cerebras JSON | 16 | 19 | 19 | 16 | 2.02 | 3.84 | 0.00361 | 0.00766 |
| GPT-OSS · Cerebras JSON + evidence | 16 | 17 | 17 | 16 | 1.96 | 2.90 | 0.00405 | 0.00842 |
| GPT-OSS · Groq schema | 5 | 6 | 6 | 0 | 2.75 | 4.98 | 0.01084 | 0.01084 |
| GPT-OSS · Groq schema + evidence | 5 | 5 | 5 | 0 | 2.71 | 2.84 | 0.01285 | 0.01285 |
| Gemini 3.1 Flash-Lite | 8 | 13 | 13 | 11 | 6.59 | 11.61 | 0.01666 | 0.01984 |
| Gemini Helium minimal | 21 | 23 | 22 | 22 | 7.11 | 9.84 | 0.0208 | 0.02631 |
| DeepSeek V4.1 Flash | 19 | 22 | 22 | 22 | 9.38 | 24.28 | 0.00218 | 0.01042 |
| Gemini 3 Flash preview | 17 | 19 | 19 | 16 | 7.23 | 12.58 | 0.01106 | 0.01708 |
| Groq schema + derive local buttons | 22 | 23 | 19 | 12 | 2.73 | 3.16 | 0.00181 | 0.00753 |
| Cerebras JSON + derive local buttons | 16 | 17 | 16 | 16 | 1.95 | 2.85 | 0.00405 | 0.00857 |
| GPT-OSS · Groq JSON control | 15 | 16 | 16 | 16 | 2.28 | 3.37 | 0.00224 | 0.00682 |
| Race · GPT × 1 | 14 | 16 | 16 | 14 | 2.22 | 5.29 | 0.00464 | 0.00946 |
| Race · GPT × 2 | 17 | 18 | 17 | 15 | 2.05 | 5.28 | 0.00657 | 0.01082 |
| Race · GPT × 3 | 17 | 18 | 17 | 15 | 2.04 | 5.28 | 0.00947 | 0.01401 |
| Race · GPT + Helium | 23 | 23 | 23 | 22 | 3.87 | 8.24 | 0.0195 | 0.02489 |
| Race · GPT + Helium + Flash | 23 | 23 | 23 | 20 | 3.87 | 7.85 | 0.02343 | 0.02905 |
| Independent GPT + Helium repeat | 23 | 24 | 23 | 23 | 2.55 | 9.33 | 0.0185 | 0.02382 |

All non-GPT authors used the full schema and evidence retry. The Groq JSON control used ordinary retry. Button derivation replays the same files and evidence retries under the simplified interpretation. It derives local script capabilities from named buttons and their accessible label or text. Native effects always require explicit declarations. The schema on its own changed routing, so compare Groq JSON to Groq schema as well as the deployed Cerebras route.

## What failed

The schema guaranteed much less than the application needs. On the primary Groq structured arm 22/24 returned schema-valid JSON and two returned HTTP 400. All 22 had empty action maps, 17 had buttons requiring actions, and five data requests had no needs. A dynamic object can validly be empty. Groq JSON without the schema had only one button mismatch. Cerebras JSON had four undeclared aliases, three bad source IDs and one mismatched button, with overlapping errors. On Helium all three initial failures were presentation exceptions on a pending value. Five Flash-Lite and five DeepSeek first responses could not be parsed. The default script author can also change the DOM, so a valid layout may still fail at attachment.

Provider evidence is specific to this route and date. Independent validation of full-schema first responses found 24/24 conforming on Google Helium and Google Flash preview, 19/24 on Google Flash-Lite. DeepSeek had 7/7 on CoreWeave, 7/7 on InferenceNet, 5/6 on River and 0/4 on Cohere. Those misses were parse failures. The endpoint did not prove the reason for truncation or failure. In conflicting-output probes Groq rejected the conflict with a schema error, Google AI Studio and Cerebras followed a small enum, and CoreWeave, River and Cohere returned conforming full documents. The full schema forced to Cerebras gave HTTP 400. Google and InferenceNet could not be individually pinned with those exact labels for the full conflict probe. OpenRouter's require_parameters is a routing filter. None of these observations proves universal enforcement or constrained decoding. No relaxation of local validation is warranted.

Deriving script actions removed a real cross-reference error but left the source directory unused on several requests. On Groq this gave 23 admissions and only 12 behavioral passes. On Cerebras there was no admission gain. A data-source attribute could remove a join for simple scalars but would still need shared arguments, sample delivery and module access for lists. Do not add it or adopt the button variant in production on this evidence. The strict schema, evidence retry, simplified buttons and dispatch experiments stay in the benchmark.

## Recommendation and limits

Superseded by "Models in use" above. Kept as the record of this experiment.

Race Cerebras GPT-OSS-120B JSON with Google Gemini Helium minimal under the directory schema. If both fail, retry GPT once with the evidence. Keep Helium low for script. Do not race a third author. In the two-way subset the fast model won 13 times and Helium ten. The 18:30 countdown failed on both routes and on retry. The font-scale card stopped reacting after script attachment. In the separate repeat GPT won 14, Helium nine, and the retry recovered the combined battery and network card. The weekly piano counter failed because attachment changed its structure. The usage list followed A then B and C in descending order and cleared on denial. The heading and step card followed 37 to 215 degrees and 312 to 1,749 steps. Only 5/24 repeat requests reached admission in two seconds including the shell and preview. This is not evidence of the Pixel first-paint target.

For tomorrow keep the installed 73210aee for a rehearsed, limited demonstration. The recommended race is an experiment, not an installed release. The unmodified f96dc065 author is too inconsistent for open-ended live creation. None of the three has demonstrated arbitrary correct requests in two seconds.

The local run directory is ~/Repo/live-cards-backup/web-spikes/eval60. results.csv records per-request winners, costs, times and probe outcomes. The temporary renderer was replaced with the archived signed f96dc065 renderer and its installed SHA-256 matched. The Pixel was untouched. OpenRouter usage records totaled $3.94 in saved responses plus about $0.03 estimated for four overlapping duplicate hydration calls. Treat $3.97 as an estimate. Rejections without usage data are not included.
